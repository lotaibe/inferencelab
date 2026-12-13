from __future__ import annotations

import asyncio
import math
import random
import time
from collections import OrderedDict, deque
from dataclasses import dataclass, field
from typing import Protocol

from prometheus_client import CollectorRegistry, Counter, Gauge, Histogram

LAT_BUCKETS = (
    0.005,
    0.01,
    0.02,
    0.04,
    0.06,
    0.08,
    0.1,
    0.25,
    0.5,
    0.75,
    1.0,
    2.5,
    5.0,
    7.5,
    10.0,
    20.0,
    40.0,
    80.0,
)


@dataclass
class SimConfig:
    # Defaults approximate Mistral-7B bf16 on a 24 GB card.
    num_gpu_blocks: int = 4096
    block_size: int = 16
    max_num_seqs: int = 256
    max_num_batched_tokens: int = 2048
    scheduling_policy: str = "fcfs"
    enable_prefix_caching: bool = False
    max_model_len: int = 16384
    step_base_s: float = 0.045
    prefill_per_token_s: float = 0.00025
    decode_per_seq_s: float = 0.0003
    per_context_token_s: float = 4e-7
    time_scale: float = 1.0
    model_name: str = "mock-mistral-7b"


@dataclass
class Faults:
    slow_factor: float = 1.0
    error_rate: float = 0.0
    unavailable: bool = False
    drop_after_tokens: int = 0
    metrics_down: bool = False
    engine_dead: bool = False


@dataclass(eq=False)
class CachedBlocks:
    """Whole blocks of a prompt prefix, kept after their last reader leaves until space is needed."""

    key: str
    end: int
    blocks: int
    readers: int = 0
    ready: bool = False


@dataclass
class SimRequest:
    rid: str
    prompt_tokens: int
    max_tokens: int
    target_output: int
    priority: int = 0
    prefix: list[tuple[str, int]] = field(default_factory=list)
    arrival: float = field(default_factory=time.monotonic)
    generated: int = 0
    computed: int = 0
    blocks: int = 0
    first_scheduled: float | None = None
    first_token: float | None = None
    last_token: float | None = None
    finished: bool = False
    aborted: bool = False
    preemptions: int = 0
    cached_tokens: int = 0
    shared: list[CachedBlocks] = field(default_factory=list)
    out: asyncio.Queue = field(default_factory=asyncio.Queue)

    @property
    def context(self) -> int:
        return self.prompt_tokens + self.generated

    @property
    def prefilling(self) -> bool:
        return self.computed < self.context


class SchedulingPolicy(Protocol):
    accepts_priority: bool

    def next_waiting(self, waiting: deque[SimRequest]) -> SimRequest: ...

    def victim(self, running: list[SimRequest]) -> SimRequest: ...


class FirstComeFirstServed:
    accepts_priority = False

    def next_waiting(self, waiting: deque[SimRequest]) -> SimRequest:
        return waiting[0]

    def victim(self, running: list[SimRequest]) -> SimRequest:
        return running[-1]


class LowestPriorityFirst:
    accepts_priority = True

    def next_waiting(self, waiting: deque[SimRequest]) -> SimRequest:
        return min(waiting, key=lambda r: (r.priority, r.arrival))

    def victim(self, running: list[SimRequest]) -> SimRequest:
        return max(running, key=lambda r: (r.priority, r.arrival))


POLICIES: dict[str, SchedulingPolicy] = {"fcfs": FirstComeFirstServed(), "priority": LowestPriorityFirst()}


class MockEngine:
    def __init__(self, cfg: SimConfig | None = None, registry: CollectorRegistry | None = None) -> None:
        self.cfg = cfg or SimConfig()
        if self.cfg.scheduling_policy not in POLICIES:
            raise ValueError(
                f"unknown scheduling policy {self.cfg.scheduling_policy!r}, expected one of {sorted(POLICIES)}"
            )
        self.policy = POLICIES[self.cfg.scheduling_policy]
        self.faults = Faults()
        self.free_blocks = self.cfg.num_gpu_blocks
        self.cache: dict[str, CachedBlocks] = {}
        self.idle: OrderedDict[str, CachedBlocks] = OrderedDict()
        self.waiting: deque[SimRequest] = deque()
        self.running: list[SimRequest] = []
        self._wake = asyncio.Event()
        self._task: asyncio.Task | None = None
        self.registry = registry or CollectorRegistry()
        self._init_metrics()

    def _init_metrics(self) -> None:
        r, m = self.registry, ["model_name"]
        self.m_running = Gauge("vllm:num_requests_running", "running", m, registry=r)
        self.m_waiting = Gauge("vllm:num_requests_waiting", "waiting", m, registry=r)
        self.m_kv = Gauge("vllm:kv_cache_usage_perc", "KV cache usage (0-1)", m, registry=r)
        self.m_preempt = Counter("vllm:num_preemptions", "preemptions", m, registry=r)
        self.m_prompt = Counter("vllm:prompt_tokens", "prompt tokens", m, registry=r)
        self.m_gen = Counter("vllm:generation_tokens", "generation tokens", m, registry=r)
        self.m_success = Counter("vllm:request_success", "finished", m + ["finished_reason"], registry=r)
        self.m_ttft = Histogram(
            "vllm:time_to_first_token_seconds", "ttft", m, buckets=LAT_BUCKETS, registry=r
        )
        self.m_itl = Histogram("vllm:inter_token_latency_seconds", "itl", m, buckets=LAT_BUCKETS, registry=r)
        self.m_e2e = Histogram("vllm:e2e_request_latency_seconds", "e2e", m, buckets=LAT_BUCKETS, registry=r)
        self.m_cache_queries = Counter("vllm:prefix_cache_queries", "prompt tokens looked up", m, registry=r)
        self.m_cache_hits = Counter("vllm:prefix_cache_hits", "prompt tokens found cached", m, registry=r)
        self.m_queue = Histogram(
            "vllm:request_queue_time_seconds", "queue", m, buckets=LAT_BUCKETS, registry=r
        )
        info = Gauge("vllm:cache_config_info", "cache config", ["block_size", "num_gpu_blocks"], registry=r)
        info.labels(str(self.cfg.block_size), str(self.cfg.num_gpu_blocks)).set(1)
        self._lbl = {"model_name": self.cfg.model_name}
        for c in (self.m_preempt, self.m_prompt, self.m_gen, self.m_cache_queries, self.m_cache_hits):
            c.labels(**self._lbl)

    def _update_gauges(self) -> None:
        self.m_running.labels(**self._lbl).set(len(self.running))
        self.m_waiting.labels(**self._lbl).set(len(self.waiting))
        self.m_kv.labels(**self._lbl).set(self.used_blocks() / self.cfg.num_gpu_blocks)

    def start(self) -> None:
        if self._task is None:
            self._task = asyncio.create_task(self._loop(), name="mock-engine-loop")

    async def stop(self) -> None:
        if self._task:
            self._task.cancel()
            try:
                await self._task
            except asyncio.CancelledError:
                pass
            self._task = None

    def submit(
        self,
        rid: str,
        prompt_tokens: int,
        max_tokens: int,
        ignore_eos: bool,
        priority: int = 0,
        prefix: list[tuple[str, int]] | None = None,
    ) -> SimRequest:
        if ignore_eos:
            target = max_tokens
        else:
            target = max(1, int(max_tokens * random.Random(rid).uniform(0.3, 1.0)))
        req = SimRequest(rid, prompt_tokens, max_tokens, target, priority, prefix or [])
        self.waiting.append(req)
        self._update_gauges()
        self._wake.set()
        return req

    def abort(self, req: SimRequest) -> None:
        if req.finished:
            return
        req.aborted = True
        req.finished = True
        if req in self.running:
            self.running.remove(req)
        elif req in self.waiting:
            self.waiting.remove(req)
        self._free(req)
        self.m_success.labels(finished_reason="abort", **self._lbl).inc()
        self._update_gauges()

    def used_blocks(self) -> int:
        """Blocks held by requests. Cached blocks no request reads are free to vLLM, so they are not counted."""
        return self.cfg.num_gpu_blocks - self.free_blocks - sum(c.blocks for c in self.idle.values())

    def state(self) -> dict:
        return {
            "running": len(self.running),
            "waiting": len(self.waiting),
            "free_blocks": self.free_blocks,
            "num_gpu_blocks": self.cfg.num_gpu_blocks,
            "cached_blocks": sum(c.blocks for c in self.cache.values()),
            "kv_usage": self.used_blocks() / self.cfg.num_gpu_blocks,
        }

    def _blocks_for(self, tokens: int) -> int:
        return math.ceil(tokens / self.cfg.block_size)

    def _reserve(self, blocks: int) -> bool:
        while self.free_blocks < blocks and self.idle:
            _, evicted = self.idle.popitem(last=False)
            del self.cache[evicted.key]
            self.free_blocks += evicted.blocks
        if blocks > self.free_blocks:
            return False
        self.free_blocks -= blocks
        return True

    def _grow(self, req: SimRequest, tokens: int) -> bool:
        need = self._blocks_for(tokens) - req.blocks - sum(c.blocks for c in req.shared)
        if need <= 0:
            return True
        if not self._reserve(need):
            return False
        req.blocks += need
        return True

    def _attach(self, req: SimRequest) -> bool:
        """Reads cached prefix blocks and claims new ones for the rest of the shareable prefix."""
        if not self.cfg.enable_prefix_caching or req.shared:
            return True
        size, start, hit, shared = self.cfg.block_size, 0, 0, []
        for key, tokens in req.prefix:
            end = tokens // size * size
            if end <= start:
                continue
            c = self.cache.get(key)
            if c is None:
                if not self._reserve((end - start) // size):
                    self._detach(shared)
                    return False
                c = self.cache[key] = CachedBlocks(key, end, (end - start) // size)
            elif c.ready and hit == start:
                hit = end
            self.idle.pop(key, None)
            c.readers += 1
            shared.append(c)
            start = end
        req.shared = shared
        # vLLM always computes the last prompt token, so the block that holds it is never a hit.
        hit = min(hit, (req.prompt_tokens - 1) // size * size)
        req.computed = max(req.computed, hit)
        if req.first_scheduled is None:
            req.cached_tokens = hit
            self.m_cache_queries.labels(**self._lbl).inc(req.prompt_tokens)
            self.m_cache_hits.labels(**self._lbl).inc(hit)
        return True

    def _detach(self, shared: list[CachedBlocks]) -> None:
        for c in shared:
            c.readers -= 1
            if c.readers:
                continue
            if c.ready:
                self.idle[c.key] = c
            else:
                del self.cache[c.key]
                self.free_blocks += c.blocks

    def _free(self, req: SimRequest) -> None:
        self.free_blocks += req.blocks
        req.blocks = 0
        self._detach(req.shared)
        req.shared = []

    def _preempt(self, victim: SimRequest) -> None:
        # vLLM v1 preempts by recompute: free all KV and requeue at the front.
        self.running.remove(victim)
        self._free(victim)
        victim.computed = 0
        victim.preemptions += 1
        self.waiting.appendleft(victim)
        self.m_preempt.labels(**self._lbl).inc()

    def _schedule(self) -> list[tuple[SimRequest, int]]:
        budget = self.cfg.max_num_batched_tokens
        batch: list[tuple[SimRequest, int]] = []
        i = 0
        while i < len(self.running) and budget > 0:
            req = self.running[i]
            n = min(req.context - req.computed, budget) if req.prefilling else 1
            while not self._grow(req, req.computed + n):
                victim = self.policy.victim(self.running)
                self._preempt(victim)
                if victim is req:
                    break
            else:
                batch.append((req, n))
                budget -= n
                i += 1
                continue
        while self.waiting and budget > 0 and len(self.running) < self.cfg.max_num_seqs:
            req = self.policy.next_waiting(self.waiting)
            if not self._attach(req):
                break
            n = min(req.context - req.computed, budget)
            if not self._grow(req, req.computed + n):
                self._free(req)
                break
            self.waiting.remove(req)
            self.running.append(req)
            if req.first_scheduled is None:
                req.first_scheduled = time.monotonic()
                self.m_queue.labels(**self._lbl).observe(req.first_scheduled - req.arrival)
            batch.append((req, n))
            budget -= n
        return batch

    def _step_time(self, batch: list[tuple[SimRequest, int]]) -> float:
        c = self.cfg
        prefill = sum(n for r, n in batch if r.prefilling)
        decode = sum(1 for r, _ in batch if not r.prefilling)
        ctx = sum(r.context for r, _ in batch)
        t = c.step_base_s + c.prefill_per_token_s * prefill + c.decode_per_seq_s * decode
        t += c.per_context_token_s * ctx
        return t * c.time_scale * self.faults.slow_factor

    async def _loop(self) -> None:
        while True:
            if not self.waiting and not self.running:
                self._update_gauges()
                self._wake.clear()
                await self._wake.wait()
            batch = self._schedule()
            self._update_gauges()
            if not batch:
                await asyncio.sleep(0.001)
                continue
            await asyncio.sleep(self._step_time(batch))
            now = time.monotonic()
            for req, n in batch:
                if req.finished:
                    continue
                was_prefilling = req.prefilling
                req.computed += n
                for c in req.shared:
                    c.ready = c.ready or req.computed >= c.end
                if was_prefilling and req.prefilling:
                    continue
                req.generated += 1
                self.m_gen.labels(**self._lbl).inc()
                if req.first_token is None:
                    req.first_token = now
                    self.m_ttft.labels(**self._lbl).observe(now - req.arrival)
                    self.m_prompt.labels(**self._lbl).inc(req.prompt_tokens)
                else:
                    self.m_itl.labels(**self._lbl).observe(now - req.last_token)
                req.last_token = now
                req.out.put_nowait(1)
                if req.generated >= req.target_output:
                    reason = "length" if req.generated >= req.max_tokens else "stop"
                    self._finish(req, reason)
            self._update_gauges()

    def _finish(self, req: SimRequest, reason: str) -> None:
        req.finished = True
        if req in self.running:
            self.running.remove(req)
        self._free(req)
        self.m_e2e.labels(**self._lbl).observe(time.monotonic() - req.arrival)
        self.m_success.labels(finished_reason=reason, **self._lbl).inc()
        req.out.put_nowait(None)
