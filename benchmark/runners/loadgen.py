from __future__ import annotations

import asyncio
import itertools
import math
import random
import time
from collections import defaultdict
from collections.abc import Awaitable, Callable, Iterable, Iterator
from dataclasses import dataclass, replace

from ..prompts import build_prompt
from ..tokenizer import Tokenizer
from ..workloads.profiles import Profile, SessionProfile
from .client import PlannedRequest, Record
from .sessions import plan_sessions, session_turns


@dataclass
class Pattern:
    kind: str
    duration_s: float = 120.0
    rate: float = 1.0
    concurrency: int = 1
    num_requests: int = 0
    burst_rate: float = 0.0
    burst_start_s: float = 30.0
    burst_len_s: float = 10.0
    burst_every_s: float = 0.0
    ramp_to: float = 0.0


def rate_at(p: Pattern, t: float) -> float:
    if p.kind in ("poisson", "constant"):
        return p.rate
    if p.kind == "burst":
        if t < p.burst_start_s:
            return p.rate
        rel = t - p.burst_start_s
        if p.burst_every_s > 0:
            rel %= p.burst_every_s
        return p.burst_rate if rel < p.burst_len_s else p.rate
    if p.kind == "ramp":
        return p.rate + (p.ramp_to - p.rate) * min(1.0, t / p.duration_s)
    raise ValueError(p.kind)


def arrival_times(p: Pattern, rng: random.Random) -> list[float]:
    if p.kind == "constant":
        n = int(p.duration_s * p.rate)
        return [i / p.rate for i in range(n)]
    lam_max = max(p.rate, p.burst_rate, p.ramp_to)
    out, t = [], 0.0
    while True:
        t += rng.expovariate(lam_max)
        if t >= p.duration_s:
            return out
        if rng.random() * lam_max <= rate_at(p, t):
            out.append(t)


def plan_iter(
    profile: Profile | SessionProfile, pattern: Pattern, tok: Tokenizer, seed: int, num_users: int = 8
) -> Iterator[PlannedRequest]:
    if isinstance(profile, SessionProfile):
        yield from _session_iter(profile, pattern, tok, seed, num_users)
        return
    rng = random.Random(seed)
    if pattern.kind == "closed":
        times: Iterable[float] = (
            itertools.repeat(0.0, pattern.num_requests) if pattern.num_requests else itertools.repeat(0.0)
        )
    else:
        times = arrival_times(pattern, random.Random(seed + 1))
    for i, t in enumerate(times):
        s = profile.sample(rng)
        user = f"user-{rng.randrange(num_users)}"
        prompt_seed = seed * 1_000_003 + i
        yield PlannedRequest(
            i,
            t,
            s.klass,
            s.input_tokens,
            s.output_tokens,
            user,
            build_prompt(tok, s.input_tokens, prompt_seed),
        )


def _session_iter(
    profile: SessionProfile, pattern: Pattern, tok: Tokenizer, seed: int, num_users: int
) -> Iterator[PlannedRequest]:
    if pattern.kind != "closed":
        # Rates are requests per second for every profile, so sessions start at rate / mean turns.
        per_session = sum(profile.turns) / 2
        sessions = replace(
            pattern,
            rate=pattern.rate / per_session,
            burst_rate=pattern.burst_rate / per_session,
            ramp_to=pattern.ramp_to / per_session,
        )
        starts = arrival_times(sessions, random.Random(seed + 1))
        yield from plan_sessions(profile, starts, tok, seed, num_users, pattern.duration_s)
        return
    turns = (
        r
        for i in itertools.count()
        for r in session_turns(profile, 0.0, i, tok, seed, f"user-{i % num_users}")
    )
    for idx, r in enumerate(itertools.islice(turns, pattern.num_requests or None)):
        r.idx = idx
        yield r


def plan(
    profile: Profile | SessionProfile, pattern: Pattern, tok: Tokenizer, seed: int, num_users: int = 8
) -> list[PlannedRequest]:
    assert pattern.kind != "closed" or pattern.num_requests, "unbounded closed loop: use plan_iter"
    return list(plan_iter(profile, pattern, tok, seed, num_users))


SendFn = Callable[[PlannedRequest, float], Awaitable[Record]]


async def run_open(
    reqs: list[PlannedRequest], send: SendFn, on_record: Callable[[Record], None], max_outstanding: int = 4096
) -> dict:
    # Hitting max_outstanding means the load is no longer open, so the run is flagged.
    t0 = time.perf_counter()
    sem = asyncio.Semaphore(max_outstanding)
    cap_hits = 0
    tasks = []

    async def one(p: PlannedRequest):
        try:
            on_record(await send(p, t0))
        finally:
            sem.release()

    for p in reqs:
        delay = p.arrival_s - (time.perf_counter() - t0)
        if delay > 0:
            await asyncio.sleep(delay)
        if sem.locked():
            cap_hits += 1
        await sem.acquire()
        tasks.append(asyncio.create_task(one(p)))
    await asyncio.gather(*tasks)
    return {"wall_s": time.perf_counter() - t0, "client_cap_hits": cap_hits}


async def run_sessions(
    reqs: list[PlannedRequest],
    send: SendFn,
    on_record: Callable[[Record], None],
    think_s: float,
    deadline_s: float,
) -> dict:
    """Each session sends its next turn think_s after the previous reply and stops at the first turn
    that does not succeed. Turns still running at deadline_s are cancelled and recorded as such."""
    t0 = time.perf_counter()
    sessions: dict[int, list[PlannedRequest]] = defaultdict(list)
    for p in reqs:
        sessions[p.session].append(p)
    elapsed = lambda: time.perf_counter() - t0

    async def one(turns: list[PlannedRequest]) -> None:
        for p in sorted(turns, key=lambda p: p.turn):
            wait = p.arrival_s - elapsed() if p.turn == 0 else think_s
            if elapsed() + max(wait, 0) >= deadline_s:
                return
            await asyncio.sleep(max(wait, 0))
            p.arrival_s = elapsed()
            try:
                rec = await asyncio.wait_for(send(p, t0), deadline_s - elapsed())
            except TimeoutError:
                rec = Record(
                    p.idx,
                    p.klass,
                    p.user,
                    p.input_tokens,
                    p.output_tokens,
                    p.arrival_s,
                    send_s=p.arrival_s,
                    outcome="cancelled",
                    session=p.session,
                    turn=p.turn,
                    turns=p.turns,
                )
            on_record(rec)
            if rec.outcome != "ok":
                return

    await asyncio.gather(*(one(t) for t in sessions.values()))
    return {"wall_s": elapsed(), "client_cap_hits": 0}


async def run_closed(
    reqs: Iterable[PlannedRequest],
    send: SendFn,
    on_record: Callable[[Record], None],
    concurrency: int,
    duration_s: float,
) -> dict:
    t0 = time.perf_counter()
    it = iter(reqs)
    sent = 0

    async def worker():
        nonlocal sent
        for p in it:
            if duration_s and time.perf_counter() - t0 >= duration_s:
                return
            sent += 1
            p.arrival_s = time.perf_counter() - t0
            on_record(await send(p, t0))

    await asyncio.gather(*(worker() for _ in range(concurrency)))
    return {"wall_s": time.perf_counter() - t0, "sent": sent}


def offered_rate(reqs: list[PlannedRequest], duration_s: float) -> float:
    return len(reqs) / duration_s if duration_s else math.nan
