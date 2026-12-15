from __future__ import annotations

import json
import time
from collections.abc import Callable
from dataclasses import asdict, dataclass, field

import httpx


@dataclass
class PlannedRequest:
    idx: int
    arrival_s: float
    klass: str
    input_tokens: int
    output_tokens: int
    user: str
    prompt: str
    messages: list[dict] | None = None
    session: int | None = None
    turn: int | None = None
    turns: int | None = None
    task_id: str | None = None


@dataclass
class Record:
    idx: int
    klass: str
    user: str
    planned_input: int
    planned_output: int
    scheduled_s: float
    send_s: float = 0.0
    first_token_s: float | None = None
    end_s: float | None = None
    status: int | None = None
    outcome: str = "pending"  # ok | rejected | error | timeout | cancelled | client_error
    error: str | None = None
    prompt_tokens: int | None = None
    completion_tokens: int | None = None
    chunks: int = 0
    finish_reason: str | None = None
    token_times_s: list[float] = field(default_factory=list)
    session: int | None = None
    turn: int | None = None
    turns: int | None = None
    cached_tokens: int | None = None
    gateway_queue_ms: float | None = None
    retry_after_s: float | None = None

    @property
    def ttft(self) -> float | None:
        return None if self.first_token_s is None else self.first_token_s - self.send_s

    @property
    def e2e(self) -> float | None:
        return None if self.end_s is None else self.end_s - self.send_s

    def to_json(self) -> str:
        d = asdict(self)
        d["token_times_s"] = [round(t, 5) for t in self.token_times_s]
        d["ttft"] = self.ttft
        d["e2e"] = self.e2e
        return json.dumps(d, separators=(",", ":"))


PriorityKey = Callable[[PlannedRequest], int]

PRIORITY_KEYS: dict[str, PriorityKey] = {
    "demand": lambda p: p.input_tokens + p.output_tokens,
}


def priority_key(name: str | None) -> PriorityKey | None:
    if name is None:
        return None
    if name not in PRIORITY_KEYS:
        raise ValueError(f"unknown priority {name!r}, expected one of {sorted(PRIORITY_KEYS)}")
    return PRIORITY_KEYS[name]


def build_body(
    p: PlannedRequest, model: str, stream: bool, api: str, priority: PriorityKey | None = None
) -> dict:
    body: dict = {
        "model": model,
        "max_tokens": p.output_tokens,
        "stream": stream,
        "ignore_eos": True,
        "temperature": 0.0,
    }
    if priority:
        body["priority"] = priority(p)
    if stream:
        body["stream_options"] = {"include_usage": True}
    if api == "chat":
        body["messages"] = p.messages or [{"role": "user", "content": p.prompt}]
    elif p.messages:
        raise ValueError("multi-message requests need api: chat")
    else:
        body["prompt"] = p.prompt
    return body


async def send(
    client: httpx.AsyncClient,
    base_url: str,
    p: PlannedRequest,
    *,
    model: str,
    t0: float,
    stream: bool = True,
    api: str = "chat",
    timeout_s: float = 600.0,
    priority: PriorityKey | None = None,
) -> Record:
    rec = Record(
        p.idx,
        p.klass,
        p.user,
        p.input_tokens,
        p.output_tokens,
        p.arrival_s,
        session=p.session,
        turn=p.turn,
        turns=p.turns,
    )
    path = "/v1/chat/completions" if api == "chat" else "/v1/completions"
    headers = {"X-User-Id": p.user, "X-Request-Id": f"bench-{p.idx}"}
    if p.task_id:
        headers["X-Task-Id"] = p.task_id
    elapsed = lambda: time.perf_counter() - t0
    rec.send_s = elapsed()
    try:
        async with client.stream(
            "POST",
            base_url + path,
            json=build_body(p, model, stream, api, priority),
            headers=headers,
            timeout=httpx.Timeout(timeout_s, connect=10.0),
        ) as resp:
            rec.status = resp.status_code
            if q := resp.headers.get("x-gateway-queue-ms"):
                rec.gateway_queue_ms = float(q)
            if resp.status_code != 200:
                await _read_failure(rec, resp, elapsed)
            elif stream:
                await _read_stream(rec, resp, elapsed)
            else:
                await _read_whole(rec, resp, elapsed)
    except httpx.TimeoutException as e:
        rec.end_s = elapsed()
        rec.outcome, rec.error = "timeout", type(e).__name__
    except (httpx.HTTPError, json.JSONDecodeError) as e:
        rec.end_s = elapsed()
        rec.outcome, rec.error = "error", f"{type(e).__name__}: {e}"[:300]
    return rec


async def _read_failure(rec: Record, resp: httpx.Response, elapsed) -> None:
    raw = await resp.aread()
    rec.end_s = elapsed()
    rec.error = raw[:300].decode(errors="replace")
    if ra := resp.headers.get("retry-after"):
        rec.retry_after_s = float(ra)
    if resp.status_code in (429, 503):
        rec.outcome = "rejected"
    else:
        rec.outcome = "client_error" if 400 <= resp.status_code < 500 else "error"


async def _read_whole(rec: Record, resp: httpx.Response, elapsed) -> None:
    data = json.loads(await resp.aread())
    rec.end_s = rec.first_token_s = elapsed()
    _usage(rec, data.get("usage"))
    rec.finish_reason = (data.get("choices") or [{}])[0].get("finish_reason")
    rec.outcome = "ok"


async def _read_stream(rec: Record, resp: httpx.Response, elapsed) -> None:
    async for line in resp.aiter_lines():
        if not line.startswith("data:"):
            continue
        payload = line[5:].strip()
        if payload == "[DONE]":
            break
        _on_chunk(rec, json.loads(payload), elapsed())
    rec.end_s = elapsed()
    rec.outcome = "ok" if rec.finish_reason else "error"
    if rec.outcome == "error":
        rec.error = "stream ended without finish_reason"


def _on_chunk(rec: Record, chunk: dict, now: float) -> None:
    if chunk.get("usage"):
        _usage(rec, chunk["usage"])
    for ch in chunk.get("choices") or []:
        text = (ch.get("delta") or {}).get("content") if "delta" in ch else ch.get("text")
        if text:
            if rec.first_token_s is None:
                rec.first_token_s = now
            rec.token_times_s.append(now)
            rec.chunks += 1
        if ch.get("finish_reason"):
            rec.finish_reason = ch["finish_reason"]


def _usage(rec: Record, usage: dict | None) -> None:
    if usage:
        rec.prompt_tokens = usage.get("prompt_tokens")
        rec.completion_tokens = usage.get("completion_tokens")
        rec.cached_tokens = (usage.get("prompt_tokens_details") or {}).get("cached_tokens")
