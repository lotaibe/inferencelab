from __future__ import annotations

from pathlib import Path

import matplotlib

matplotlib.use("Agg")
import matplotlib.pyplot as plt
import pandas as pd

from .summarize import engine_timeseries, load_requests

PALETTE = ["#2563eb", "#dc2626", "#059669", "#d97706", "#7c3aed", "#0891b2"]


def load_curves(
    df: pd.DataFrame, out: Path, x: str = "offered_rps", group: str = "series", title: str = ""
) -> Path:
    fig, axes = plt.subplots(2, 2, figsize=(11, 7.5), constrained_layout=True)
    panels = [
        ("ttft_p99", "p99 TTFT (s)", True),
        ("itl_p99", "p99 ITL (s)", True),
        ("output_tok_s", "output tokens/s", False),
        ("reject_rate", "rejected fraction", False),
    ]
    groups = df[group].unique() if group in df else [None]
    for ax, (col, label, logy) in zip(axes.flat, panels):
        for i, g in enumerate(groups):
            d = df if g is None else df[df[group] == g]
            d = d.sort_values(x)
            ax.plot(d[x], d[col], marker="o", ms=4, lw=1.8, color=PALETTE[i % len(PALETTE)], label=g)
        ax.set_xlabel(x.replace("_", " "))
        ax.set_ylabel(label)
        if logy:
            ax.set_yscale("log")
        ax.grid(alpha=0.3)
    if groups[0] is not None:
        axes[0, 0].legend(frameon=False, fontsize=8)
    fig.suptitle(title)
    fig.savefig(out, dpi=140)
    plt.close(fig)
    return out


def point_timeline(point_dir: Path, out: Path) -> Path:
    ts = engine_timeseries(point_dir)
    df = load_requests(point_dir)
    fig, axes = plt.subplots(3, 1, figsize=(11, 8), sharex=True, constrained_layout=True)
    t0 = ts["t"].min() if not ts.empty else 0
    if not ts.empty:
        axes[0].plot(ts["t"] - t0, ts["kv"] * 100, color=PALETTE[0])
        axes[0].set_ylabel("KV cache used (%)")
        axes[1].plot(ts["t"] - t0, ts["running"], color=PALETTE[2], label="running")
        axes[1].plot(ts["t"] - t0, ts["waiting"], color=PALETTE[1], label="waiting")
        ax2 = axes[1].twinx()
        ax2.plot(
            ts["t"] - t0,
            ts["preemptions"] - ts["preemptions"].iloc[0],
            color=PALETTE[3],
            ls="--",
            label="preemptions (cum.)",
        )
        ax2.set_ylabel("preemptions")
        axes[1].legend(loc="upper left", frameon=False)
        axes[1].set_ylabel("requests")
    ok = df[df["outcome"] == "ok"]
    axes[2].scatter(ok["send_s"], ok["ttft"], s=6, color=PALETTE[4], alpha=0.6, label="ok")
    rej = df[df["outcome"] != "ok"]
    if not rej.empty:
        axes[2].scatter(rej["send_s"], [0] * len(rej), s=6, marker="x", color=PALETTE[1], label="not ok")
    axes[2].set_ylabel("TTFT (s)")
    axes[2].set_xlabel("seconds since point start")
    axes[2].legend(frameon=False)
    for ax in axes:
        ax.grid(alpha=0.3)
    fig.suptitle(point_dir.name)
    fig.savefig(out, dpi=140)
    plt.close(fig)
    return out
