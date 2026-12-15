from __future__ import annotations

import argparse
from pathlib import Path

import pandas as pd

from .plots import load_curves, point_timeline
from .summarize import summarize_run

COLS = [
    "point",
    "offered_rps",
    "completed_rps",
    "n_ok",
    "n_rejected",
    "n_error",
    "n_timeout",
    "ttft_p50",
    "ttft_p99",
    "itl_p99",
    "tpot_p50",
    "e2e_p99",
    "output_tok_s",
    "kv_mean",
    "kv_max",
    "preemptions",
    "waiting_max",
    "engine_queue_p99",
    "goodput_rps",
    "slo_attainment",
    "cache_hit_rate",
    "gw_kv_est_mean",
    "sessions_on_time_per_min",
    "sessions_done",
    "wasted_token_frac",
]


def main() -> None:
    ap = argparse.ArgumentParser(prog="il-analyze")
    sub = ap.add_subparsers(dest="cmd", required=True)
    for name in ("summarize", "compare"):
        p = sub.add_parser(name)
        p.add_argument("--slo-ttft", type=float)
        p.add_argument("--slo-tpot", type=float)
        if name == "summarize":
            p.add_argument("run_dir")
        else:
            p.add_argument("out_dir")
            p.add_argument("runs", nargs="+", help="LABEL=RUN_DIR")
    t = sub.add_parser("timeline")
    t.add_argument("point_dir")
    a = ap.parse_args()
    pd.set_option("display.width", 250)
    pd.set_option("display.max_columns", 40)
    if a.cmd == "timeline":
        print(point_timeline(Path(a.point_dir), Path(a.point_dir) / "timeline.png"))
        return
    slo = {"slo_ttft_s": a.slo_ttft, "slo_tpot_s": a.slo_tpot}
    if a.cmd == "summarize":
        df = summarize_run(Path(a.run_dir), **slo)
        df["series"] = df["profile"]
        df.to_csv(Path(a.run_dir) / "summary.csv", index=False)
        print(df[[c for c in COLS if c in df]].round(3).to_string(index=False))
        print(load_curves(df, Path(a.run_dir) / "load_curves.png", title=Path(a.run_dir).name))
        return
    frames = []
    for spec in a.runs:
        label, run = spec.split("=", 1)
        d = summarize_run(Path(run), **slo)
        d["series"] = label
        frames.append(d)
    df = pd.concat(frames, ignore_index=True)
    out = Path(a.out_dir)
    out.mkdir(parents=True, exist_ok=True)
    df.to_csv(out / "comparison.csv", index=False)
    print(df[["series"] + [c for c in COLS if c in df]].round(3).to_string(index=False))
    print(load_curves(df, out / "comparison.png", title="policy comparison at equal offered load"))


if __name__ == "__main__":
    main()
