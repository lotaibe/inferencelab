from __future__ import annotations

import argparse
import asyncio
import contextlib
import dataclasses
import hashlib
import json
import random
import time
import uuid
from collections.abc import AsyncIterator
from dataclasses import dataclass

import uvicorn
from prometheus_client import generate_latest
from starlette.applications import Starlette
from starlette.requests import Request
from starlette.responses import JSONResponse, PlainTextResponse, Response, StreamingResponse
from starlette.routing import Route

from benchmark.tokenizer import WordTokenizer

from .engine import Faults, MockEngine, SimConfig

CHAT_TEMPLATE_OVERHEAD_PER_MESSAGE = 4
_tok = WordTokenizer()


def _err(status: int, message: str, typ: str = "BadRequestError") -> JSONResponse:
    return JSONResponse({"error": {"message": message, "type": typ, "code": status}}, status_code=status)


def _sse(obj: dict) -> str:
    return f"data: {json.dumps(obj, separators=(',', ':'))}\n\n"


@dataclass
class Completion:
    chat: bool
    rid: str
    model: str
    prompt_tokens: int
    req: object
    created: int = dataclasses.field(default_factory=lambda: int(time.time()))

    @property
    def object(self) -> str:
        return "chat.completion" if self.chat else "text_completion"

    def envelope(self, choices: list, chunk: bool = False, **extra) -> dict:
        obj = self.object + ".chunk" if chunk and self.chat else self.object
        return {
            "id": self.rid,
            "object": obj,
            "created": self.created,
            "model": self.model,
            "choices": choices,
            **extra,
        }

    def usage(self) -> dict:
        n = self.req.generated
        usage = {
            "prompt_tokens": self.prompt_tokens,
            "completion_tokens": n,
            "total_tokens": self.prompt_tokens + n,
        }
        if self.req.prefix:
            usage["prompt_tokens_details"] = {"cached_tokens": self.req.cached_tokens}
        return usage

    def finish_reason(self) -> str:
        return "length" if self.req.generated >= self.req.max_tokens else "stop"

    def delta(self, text: str | None, finish: str | None = None) -> dict:
        if self.chat:
            body = {"delta": {"content": text}} if text is not None else {"delta": {}}
        else:
            body = {"text": text or ""}
        return {"index": 0, **body, "finish_reason": finish}

    def final(self, text: str) -> dict:
        body = {"message": {"role": "assistant", "content": text}} if self.chat else {"text": text}
        return {"index": 0, **body, "finish_reason": self.finish_reason()}


def count_prompt(body: dict, chat: bool) -> int:
    if chat:
        return sum(_message_tokens(m) for m in body["messages"])
    prompt = body["prompt"]
    if isinstance(prompt, list) and prompt and isinstance(prompt[0], int):
        return len(prompt)
    return _tok.count(prompt if isinstance(prompt, str) else " ".join(prompt))


def prompt_prefix(body: dict) -> list[tuple[str, int]]:
    """A boundary after each message: a hash of the messages so far and their tokens. Nothing is shared
    when there is a system message, which Mistral's template moves into the last user turn."""
    if any(m.get("role") == "system" for m in body["messages"]):
        return []
    h, tokens, out = hashlib.sha256(), 0, []
    for m in body["messages"]:
        h.update(json.dumps(m, sort_keys=True).encode())
        tokens += _message_tokens(m)
        out.append((h.hexdigest(), tokens))
    return out


def _message_tokens(message: dict) -> int:
    content = message.get("content") or ""
    if isinstance(content, list):
        content = " ".join(p.get("text", "") for p in content if isinstance(p, dict))
    return _tok.count(content) + CHAT_TEMPLATE_OVERHEAD_PER_MESSAGE


def injected_failure(faults: Faults) -> Response | None:
    if faults.unavailable:
        return _err(503, "service unavailable (fault injected)", "ServiceUnavailable")
    if faults.engine_dead:
        return _err(500, "EngineDeadError: CUDA out of memory (fault injected)", "InternalServerError")
    return None


def invalid_body(body: dict, chat: bool) -> Response | None:
    if chat and not isinstance(body.get("messages"), list):
        return _err(400, "'messages' is required")
    if not chat and "prompt" not in body:
        return _err(400, "'prompt' is required")
    return None


def context_overflow(cfg: SimConfig, prompt_tokens: int, max_tokens: int) -> Response | None:
    # vLLM refuses to start if max_model_len exceeds KV capacity; clamp instead.
    max_len = min(cfg.max_model_len, cfg.num_gpu_blocks * cfg.block_size)
    if prompt_tokens + max_tokens <= max_len:
        return None
    return _err(
        400,
        f"This model's maximum context length is {max_len} tokens. "
        f"However, you requested {prompt_tokens + max_tokens} tokens "
        f"({prompt_tokens} in the messages, {max_tokens} in the completion).",
    )


async def stream(c: Completion, engine: MockEngine, include_usage: bool) -> AsyncIterator[str]:
    try:
        if c.chat:
            yield _sse(
                c.envelope(
                    [{"index": 0, "delta": {"role": "assistant", "content": ""}, "finish_reason": None}], True
                )
            )
        n = 0
        while await c.req.out.get() is not None:
            n += 1
            if engine.faults.drop_after_tokens and n > engine.faults.drop_after_tokens:
                raise ConnectionResetError("stream dropped (fault injected)")
            yield _sse(c.envelope([c.delta(f" w{n}")], True))
        yield _sse(c.envelope([c.delta(None, c.finish_reason())], True))
        if include_usage:
            yield _sse(c.envelope([], True, usage=c.usage()))
        yield "data: [DONE]\n\n"
    finally:
        engine.abort(c.req)


async def complete(c: Completion, engine: MockEngine, request: Request) -> Response:
    try:
        while True:
            try:
                if await asyncio.wait_for(c.req.out.get(), timeout=0.1) is None:
                    break
            except TimeoutError:
                if await request.is_disconnected():
                    engine.abort(c.req)
                    return Response(status_code=499)
    except asyncio.CancelledError:
        engine.abort(c.req)
        raise
    text = "".join(f" w{i + 1}" for i in range(c.req.generated))
    return JSONResponse(c.envelope([c.final(text)], usage=c.usage()))


async def handle(request: Request, chat: bool) -> Response:
    engine: MockEngine = request.app.state.engine
    if failure := injected_failure(engine.faults):
        return failure
    try:
        body = await request.json()
    except json.JSONDecodeError:
        return _err(400, "invalid JSON body")
    if invalid := invalid_body(body, chat):
        return invalid
    if engine.faults.error_rate and random.random() < engine.faults.error_rate:
        return _err(500, "internal error (fault injected)", "InternalServerError")

    prompt_tokens = count_prompt(body, chat)
    max_tokens = int(body.get("max_tokens") or body.get("max_completion_tokens") or 256)
    if overflow := context_overflow(engine.cfg, prompt_tokens, max_tokens):
        return overflow

    priority = int(body.get("priority") or 0)
    if priority and not engine.policy.accepts_priority:
        return _err(400, "Got priority != 0 but the scheduling policy is not priority.")

    rid = ("chatcmpl-" if chat else "cmpl-") + uuid.uuid4().hex[:24]
    prefix = prompt_prefix(body) if chat and engine.cfg.enable_prefix_caching else []
    req = engine.submit(rid, prompt_tokens, max_tokens, bool(body.get("ignore_eos", False)), priority, prefix)
    c = Completion(chat, rid, body.get("model") or engine.cfg.model_name, prompt_tokens, req)
    if body.get("stream"):
        include_usage = bool((body.get("stream_options") or {}).get("include_usage"))
        return StreamingResponse(stream(c, engine, include_usage), media_type="text/event-stream")
    return await complete(c, engine, request)


async def chat_completions(request: Request) -> Response:
    return await handle(request, chat=True)


async def completions(request: Request) -> Response:
    return await handle(request, chat=False)


async def health(request: Request) -> Response:
    faults = request.app.state.engine.faults
    return Response(status_code=503 if faults.unavailable or faults.engine_dead else 200)


async def metrics(request: Request) -> Response:
    engine = request.app.state.engine
    if engine.faults.metrics_down:
        return PlainTextResponse("metrics unavailable (fault injected)", status_code=503)
    return Response(generate_latest(engine.registry), media_type="text/plain; version=0.0.4")


async def models(request: Request) -> Response:
    return JSONResponse(
        {"object": "list", "data": [{"id": request.app.state.engine.cfg.model_name, "object": "model"}]}
    )


async def faults(request: Request) -> Response:
    current = request.app.state.engine.faults
    if request.method == "POST":
        for k, v in (await request.json()).items():
            if not hasattr(current, k):
                return _err(400, f"unknown fault {k}")
            setattr(current, k, type(getattr(current, k))(v))
    return JSONResponse(dataclasses.asdict(current))


async def state(request: Request) -> Response:
    return JSONResponse(request.app.state.engine.state())


def create_app(cfg: SimConfig | None = None) -> Starlette:
    engine = MockEngine(cfg)

    @contextlib.asynccontextmanager
    async def lifespan(_app):
        engine.start()
        yield
        await engine.stop()

    app = Starlette(
        routes=[
            Route("/v1/chat/completions", chat_completions, methods=["POST"]),
            Route("/v1/completions", completions, methods=["POST"]),
            Route("/v1/models", models),
            Route("/health", health),
            Route("/metrics", metrics),
            Route("/admin/faults", faults, methods=["GET", "POST"]),
            Route("/admin/state", state),
        ],
        lifespan=lifespan,
    )
    app.state.engine = engine
    return app


def main() -> None:
    p = argparse.ArgumentParser(description="Mock vLLM engine (test double, not for findings)")
    p.add_argument("--host", default="127.0.0.1")
    p.add_argument("--port", type=int, default=8000)
    for f in dataclasses.fields(SimConfig):
        flag = "--" + f.name.replace("_", "-")
        if isinstance(f.default, bool):
            p.add_argument(flag, action=argparse.BooleanOptionalAction, default=f.default)
        else:
            p.add_argument(flag, type=type(f.default), default=f.default)
    a = p.parse_args()
    cfg = SimConfig(**{f.name: getattr(a, f.name) for f in dataclasses.fields(SimConfig)})
    uvicorn.run(create_app(cfg), host=a.host, port=a.port, log_level="warning")


if __name__ == "__main__":
    main()
