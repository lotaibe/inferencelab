from __future__ import annotations

import random
from collections.abc import Iterable, Iterator

from ..prompts import build_prompt
from ..tokenizer import Tokenizer
from ..workloads.profiles import SessionProfile, draw
from .client import PlannedRequest

ACK = "Understood."


def session_turns(
    profile: SessionProfile, start_s: float, session: int, tok: Tokenizer, seed: int, user: str
) -> Iterator[PlannedRequest]:
    """Every turn re-sends the history so far. Earlier replies are written in advance, so the
    history is the same whatever the model said, and each turn's prompt extends the last one."""
    rng = random.Random(seed * 1_000_003 + session)
    turns = rng.randint(*profile.turns)
    preamble = build_prompt(tok, profile.preamble_tokens, seed)
    document = build_prompt(tok, draw(profile.document, rng), rng.randrange(1 << 30))
    history = [
        {"role": "user", "content": preamble},
        {"role": "assistant", "content": ACK},
    ]
    for turn in range(turns):
        question = build_prompt(tok, draw(profile.question, rng), rng.randrange(1 << 30))
        content = f"{document}\n\n{question}" if turn == 0 else question
        messages = [*history, {"role": "user", "content": content}]
        yield PlannedRequest(
            idx=-1,
            arrival_s=start_s + turn * profile.think_s,
            klass="agent",
            input_tokens=sum(tok.count(m["content"]) for m in messages),
            output_tokens=draw(profile.output, rng),
            user=user,
            prompt="",
            messages=messages,
            session=session,
            turn=turn,
            turns=turns,
            task_id=f"{seed}-{session}",
        )
        reply = build_prompt(tok, draw(profile.reply, rng), rng.randrange(1 << 30))
        history = [*messages, {"role": "assistant", "content": reply}]


def plan_sessions(
    profile: SessionProfile,
    starts: Iterable[float],
    tok: Tokenizer,
    seed: int,
    num_users: int,
    until_s: float | None,
) -> list[PlannedRequest]:
    """Turns from all sessions, in arrival order. Turns after until_s are dropped, unless the
    profile waits for replies: then a session that starts in the window sends all its turns."""
    rng = random.Random(seed)
    reqs = [
        r
        for i, start in enumerate(starts)
        for r in session_turns(profile, start, i, tok, seed, f"user-{rng.randrange(num_users)}")
        if until_s is None or (start if profile.wait_for_reply else r.arrival_s) < until_s
    ]
    reqs.sort(key=lambda r: r.arrival_s)
    for i, r in enumerate(reqs):
        r.idx = i
    return reqs
