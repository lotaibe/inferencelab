"""Replays a 009 sharing run's request timelines and reports the mean share of the KV cache that the
prefix ledger reserves, with and without sharing each request's last message.

    uv run python scripts/replay_prefix_charge.py runs/<run id>/gw-kv-sjf-shared
"""

import bisect
import json
import sys
from dataclasses import dataclass
from pathlib import Path
from statistics import mean

from benchmark.runners.loadgen import Pattern, plan
from benchmark.tokenizer import get_tokenizer
from benchmark.workloads.profiles import get_profile

KV_TOKENS = 44_544
BLOCK = 64
MESSAGE_OVERHEAD = 4
STEP_S = 0.5


@dataclass
class Request:
    admitted_s: float
    end_s: float
    token_times_s: list[float]
    session: int
    turn: int
    ends: list[int]  # prompt offset after each message
    output: int

    def segments(self, share_last: bool) -> dict[tuple, int]:
        """Whole blocks per message. Only the first message is the same in every session."""
        out, start = {}, 0
        for i, end in enumerate(self.ends if share_last else self.ends[:-1]):
            whole = end // BLOCK * BLOCK
            if whole > start:
                out["preamble" if i == 0 else (self.session, i)] = whole - start
                start = whole
        return out


def load(point: Path) -> list[Request]:
    spec = json.loads((point / "point.json").read_text())["point"]
    tok = get_tokenizer("hf")
    planned = plan(get_profile(spec["profile"]), Pattern(**spec["pattern"]), tok, spec["seed"])
    out = []
    for line in (point / "requests.jsonl").read_text().splitlines():
        r = json.loads(line)
        if r["outcome"] != "ok":
            continue
        p = planned[r["idx"]]
        assert (p.session, p.turn, p.input_tokens) == (r["session"], r["turn"], r["planned_input"])
        ends, offset = [], 0
        for m in p.messages:
            offset += tok.count(m["content"]) + MESSAGE_OVERHEAD
            ends.append(offset)
        admitted = r["send_s"] + (r["gateway_queue_ms"] or 0) / 1000
        out.append(
            Request(admitted, r["end_s"], r["token_times_s"], p.session, p.turn, ends, p.output_tokens)
        )
    return out


def reserved(active: list[Request], now: float, share_last: bool, full_output: bool) -> float:
    held: dict[tuple, int] = {}
    own = 0
    for r in active:
        segments = r.segments(share_last)
        output = r.output if full_output else bisect.bisect(r.token_times_s, now)
        own += -(-(r.ends[-1] + output) // BLOCK) * BLOCK - sum(segments.values())
        held |= segments
    return (own + sum(held.values())) / KV_TOKENS


def replay(point: Path) -> None:
    requests = load(point)
    steps = int(max(r.end_s for r in requests) / STEP_S)
    rows = []
    for now in (i * STEP_S for i in range(steps)):
        active = [r for r in requests if r.admitted_s <= now < r.end_s]
        rows.append(
            (
                reserved(active, now, share_last=False, full_output=True),
                reserved(active, now, share_last=True, full_output=True),
                reserved(active, now, share_last=True, full_output=False),
            )
        )
    history, last, used = (mean(col) for col in zip(*rows, strict=True))
    print(f"{point.name}: history shared {history:.1%}, last message too {last:.1%}, in use {used:.1%}")


if __name__ == "__main__":
    for path in sorted(Path(sys.argv[1]).glob("*/point.json")):
        replay(path.parent)
