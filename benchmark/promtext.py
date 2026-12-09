from __future__ import annotations

import math
import re

_LINE = re.compile(r"^([a-zA-Z_:][a-zA-Z0-9_:]*)(\{[^}]*\})?\s+(\S+)")
_LABEL = re.compile(r'([a-zA-Z_][a-zA-Z0-9_]*)="((?:[^"\\]|\\.)*)"')


def parse(text: str) -> list[tuple[str, dict[str, str], float]]:
    out = []
    for line in text.splitlines():
        if not line or line[0] == "#":
            continue
        m = _LINE.match(line)
        if not m:
            continue
        name, labels, value = m.groups()
        try:
            v = float(value)
        except ValueError:
            continue
        out.append((name, dict(_LABEL.findall(labels or "")), v))
    return out


def total(samples, name: str, **match: str) -> float:
    vals = [v for n, lbl, v in samples if n == name and all(lbl.get(k) == x for k, x in match.items())]
    return sum(vals) if vals else math.nan


def first_present(samples, *names: str) -> float:
    # vLLM renamed several metrics across versions.
    for n in names:
        v = total(samples, n)
        if not math.isnan(v):
            return v
    return math.nan


def histogram_quantile(samples, name: str, q: float) -> float:
    buckets: dict[float, float] = {}
    for n, lbl, v in samples:
        if n == name + "_bucket" and "le" in lbl:
            le = math.inf if lbl["le"] in ("+Inf", "Inf") else float(lbl["le"])
            buckets[le] = buckets.get(le, 0.0) + v
    if not buckets:
        return math.nan
    les = sorted(buckets)
    count = buckets[les[-1]]
    if count == 0:
        return math.nan
    rank, prev_le, prev_c = q * count, 0.0, 0.0
    for le in les:
        c = buckets[le]
        if c >= rank:
            if math.isinf(le):
                return prev_le
            return prev_le + (le - prev_le) * ((rank - prev_c) / (c - prev_c) if c > prev_c else 0)
        prev_le, prev_c = le, c
    return les[-2] if len(les) > 1 else math.nan


KV_USAGE = ("vllm:kv_cache_usage_perc", "vllm:gpu_cache_usage_perc")
PREEMPTIONS = ("vllm:num_preemptions_total", "vllm:num_preemptions")
RUNNING = ("vllm:num_requests_running",)
WAITING = ("vllm:num_requests_waiting",)
