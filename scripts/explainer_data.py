import json
import re
from pathlib import Path

import pandas as pd

ROOT = Path(__file__).resolve().parents[1]
PAGE = ROOT / "docs/explainer/index.html"

RUN_002 = "runs/002_policy_comparison-20261209-182404-2c0f47e"
RUN_007 = "runs/007_engine_scheduler-20261209-222610-3fa1c2c"
RUN_008 = "runs/008_engine_priority-20261211-152623-6248934"
RUN_002_RERUN = "runs/002_policy_comparison-20261209-233015-e8839e8"

SERIES = {
    "direct": ("analysis/002", "direct", "vLLM default"),
    "fifo": ("analysis/002", "gw-token-1.0-fifo", "Gateway token FIFO"),
    "backfill": ("analysis/002", "gw-token-1.0-backfill", "Gateway token backfill"),
    "sjf": ("analysis/002", "gw-token-1.0-sjf", "Gateway token SJF"),
    "kv": ("analysis/002", "gw-kv-0.95", "Gateway KV blocks 95%"),
    "gw16": ("analysis/002", "gw-conc-16", "Gateway cap 16"),
    "gw32": ("analysis/002", "gw-conc-32", "Gateway cap 32"),
    "vllm16": ("analysis/007", "engine-seqs-16", "vLLM max-num-seqs 16"),
    "vprio": ("analysis/008", "engine-priority", "vLLM priority scheduling"),
    "vllm32": ("analysis/007", "engine-seqs-32", "vLLM max-num-seqs 32"),
}

STRIP = {
    "direct": (RUN_002, "direct"),
    "vllm16": (RUN_007, "engine-seqs-16"),
    "gw16": (RUN_002, "gw-conc-16"),
}
STRIP_POINT = "03-heterogeneous-poisson-r1.5"

DECODE = {
    "vprio": (RUN_008, "engine-priority"),
    "sjf": (RUN_002_RERUN, "gw-token-1.0-sjf"),
}


def goodput() -> dict:
    out = {}
    frames = {d: pd.read_csv(ROOT / d / "comparison.csv") for d in {v[0] for v in SERIES.values()}}
    for key, (d, series, label) in SERIES.items():
        df = frames[d][frames[d]["series"] == series].sort_values("rate")
        out[key] = {
            "label": label,
            "points": [
                {
                    "rate": float(r.rate),
                    "goodput": round(float(r.goodput_rps), 3),
                    "attainment": round(float(r.slo_attainment), 3),
                    "ok": int(r.n_ok),
                    "refused": int(r.n_rejected),
                    "ttft_p50": round(float(r.ttft_p50), 2),
                    "ttft_p99": round(float(r.ttft_p99), 2),
                }
                for r in df.itertuples()
            ],
        }
    return out


def strip() -> dict:
    out = {}
    for key, (run, name) in STRIP.items():
        rows = []
        for line in (ROOT / run / name / STRIP_POINT / "requests.jsonl").open():
            r = json.loads(line)
            ok = r["outcome"] == "ok"
            rows.append(
                {
                    "klass": r["klass"],
                    "prompt": r["prompt_tokens"] or r["planned_input"],
                    "ttft": round(r["first_token_s"] - r["scheduled_s"], 2) if ok else None,
                    "wait": round(r["end_s"] - r["scheduled_s"], 2),
                }
            )
        out[key] = rows
    return out


def decode() -> dict:
    out = {}
    for key, (run, name) in DECODE.items():
        rows = []
        for line in (ROOT / run / name / STRIP_POINT / "requests.jsonl").open():
            r = json.loads(line)
            if r["klass"] != "chat" or r["outcome"] != "ok":
                continue
            tokens = max(r["completion_tokens"] - 1, 1)
            rows.append(
                {
                    "prompt": r["prompt_tokens"],
                    "ttft": round(r["first_token_s"] - r["scheduled_s"], 2),
                    "tpot_ms": round((r["end_s"] - r["first_token_s"]) / tokens * 1000),
                }
            )
        out[key] = rows
    return out


def main() -> None:
    data = {"goodput": goodput(), "strip": strip(), "decode": decode(), "slo": {"ttft_s": 5, "tpot_s": 0.15}}
    block = '<script id="lab-data">window.LAB = ' + json.dumps(data, separators=(",", ":")) + ";</script>"
    page, n = re.subn(
        r'<script id="lab-data">.*?</script>', lambda _: block, PAGE.read_text(), flags=re.DOTALL
    )
    if n != 1:
        raise SystemExit("lab-data block not found in the page")
    PAGE.write_text(page)
    print(f"embedded {len(block) // 1024} KiB of data in {PAGE.relative_to(ROOT)}")


if __name__ == "__main__":
    main()
