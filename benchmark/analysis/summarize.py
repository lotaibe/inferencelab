from __future__ import annotations

import json
import math
from pathlib import Path

import numpy as np
import pandas as pd

from .. import promtext
from ..runners.scrape import read_scrapes


def load_requests(point_dir: Path) -> pd.DataFrame:
    rows = [json.loads(line) for line in (point_dir / "requests.jsonl").open()]
    df = pd.DataFrame(rows)
    if df.empty:
        return df
    ct = df["completion_tokens"].astype(float)
    df["tpot"] = np.where(ct > 1, (df["e2e"] - df["ttft"]) / (ct - 1), np.nan)
    return df


def _pct(x, q) -> float:
    x = pd.Series(x, dtype=float).dropna()
    return float(np.percentile(x, q)) if len(x) else math.nan


def itls(df: pd.DataFrame) -> np.ndarray:
    gaps = [np.diff(t) for t in df["token_times_s"] if isinstance(t, list) and len(t) > 1]
    return np.concatenate(gaps) if gaps else np.array([])


def meets_slo(df: pd.DataFrame, ttft_s: float | None, tpot_s: float | None) -> pd.Series:
    ok = df["outcome"] == "ok"
    if ttft_s is not None:
        ok &= df["ttft"] <= ttft_s
    if tpot_s is not None:
        ok &= df["tpot"].fillna(0) <= tpot_s
    return ok


def engine_timeseries(point_dir: Path, target: str = "vllm") -> pd.DataFrame:
    path = point_dir / "scrapes.jsonl.gz"
    rows = []
    if not path.exists():
        return pd.DataFrame()
    for s in read_scrapes(str(path)):
        if s["target"] != target:
            continue
        smp = promtext.parse(s["text"])
        if target == "vllm":
            rows.append(
                {
                    "t": s["t"],
                    "kv": promtext.first_present(smp, *promtext.KV_USAGE),
                    "running": promtext.first_present(smp, *promtext.RUNNING),
                    "waiting": promtext.first_present(smp, *promtext.WAITING),
                    "preemptions": promtext.first_present(smp, *promtext.PREEMPTIONS),
                    "gen_tokens": promtext.first_present(
                        smp, "vllm:generation_tokens_total", "vllm:generation_tokens"
                    ),
                    "cache_hits": promtext.total(smp, "vllm:prefix_cache_hits_total"),
                    "cache_queries": promtext.total(smp, "vllm:prefix_cache_queries_total"),
                }
            )
        else:
            rows.append(
                {
                    "t": s["t"],
                    **{
                        n: promtext.total(smp, n)
                        for n in (
                            "gateway_active_requests",
                            "gateway_queue_depth",
                            "gateway_estimated_active_tokens",
                            "gateway_shared_prefix_tokens",
                            "gateway_saved_prefix_tokens",
                            "gateway_sessions",
                            "gateway_session_held_tokens",
                            "gateway_admission_budget_tokens",
                            "gateway_requests_rejected_total",
                        )
                    },
                }
            )
    return pd.DataFrame(rows)


def _hist_delta_quantile(point_dir: Path, name: str, q: float, target: str = "vllm") -> float:
    path = point_dir / "scrapes.jsonl.gz"
    if not path.exists():
        return math.nan
    first = last = None
    for s in read_scrapes(str(path)):
        if s["target"] == target:
            first = first or s["text"]
            last = s["text"]
    if not first:
        return math.nan
    a = {(n, tuple(sorted(lbl.items()))): v for n, lbl, v in promtext.parse(first)}
    delta = [
        (n, dict(k), v - a.get((n, k), 0.0))
        for n, lbl, v in promtext.parse(last)
        for k in [tuple(sorted(lbl.items()))]
    ]
    return promtext.histogram_quantile(delta, name, q)


def summarize_point(
    point_dir: Path, slo_ttft_s: float | None = None, slo_tpot_s: float | None = None
) -> dict:
    point_dir = Path(point_dir)
    meta = json.loads((point_dir / "point.json").read_text())
    df = load_requests(point_dir)
    ok = df[df["outcome"] == "ok"] if not df.empty else df
    wall = meta.get("wall_s") or math.nan
    s = _counts(point_dir, meta, df, wall)
    s |= _latencies(df, ok)
    s["output_tok_s"] = float(ok["completion_tokens"].fillna(0).sum()) / wall if not ok.empty else 0.0
    s["input_tok_s"] = float(ok["prompt_tokens"].fillna(0).sum()) / wall if not ok.empty else 0.0
    if slo_ttft_s is not None or slo_tpot_s is not None:
        s |= _slo(df, s["n"], wall, slo_ttft_s, slo_tpot_s)
    if "turns" in df and df["turns"].notna().any():
        s |= session_stats(df, wall, meets_slo(df, slo_ttft_s, slo_tpot_s))
    if not df.empty:
        s["per_class"] = {k: _class_stats(g) for k, g in df.groupby("klass")}
        if "cached_tokens" in ok and ok["cached_tokens"].notna().any():
            s["cached_frac"] = float(ok["cached_tokens"].sum() / ok["prompt_tokens"].sum())
        if ok["prompt_tokens"].notna().any():
            s["prompt_tokens_vs_planned_mean"] = float((ok["prompt_tokens"] - ok["planned_input"]).mean())
    s |= _engine_stats(point_dir) | _gateway_stats(point_dir) | _kv_estimate(point_dir)
    (point_dir / "summary.json").write_text(json.dumps(s, indent=2, default=float))
    return s


def _counts(point_dir: Path, meta: dict, df: pd.DataFrame, wall: float) -> dict:
    pat = meta["point"]["pattern"]
    window = pat.get("duration_s") if pat["kind"] != "closed" else wall
    count = lambda outcome: int((df["outcome"] == outcome).sum()) if not df.empty else 0
    s = {
        "point": point_dir.name,
        "profile": meta["point"]["profile"],
        "pattern": pat["kind"],
        "rate": pat.get("rate"),
        "rate_frac": meta["point"].get("rate_frac"),
        "concurrency": pat.get("concurrency"),
        "tag": meta["point"].get("tag"),
        "n": len(df),
        "wall_s": wall,
        "offered_rps": len(df) / window if window else math.nan,
        "n_ok": count("ok"),
        "n_rejected": count("rejected"),
        "n_error": count("error"),
        "n_timeout": count("timeout"),
        "n_client_error": count("client_error"),
        "client_cap_hits": meta.get("client_cap_hits", 0),
    }
    s["completed_rps"] = s["n_ok"] / wall if wall else math.nan
    s["reject_rate"] = s["n_rejected"] / s["n"] if s["n"] else math.nan
    return s


def _latencies(df: pd.DataFrame, ok: pd.DataFrame) -> dict:
    il = itls(ok) if not ok.empty else np.array([])
    s = {}
    for q in (50, 90, 95, 99):
        s[f"ttft_p{q}"] = _pct(ok.get("ttft", []), q)
        s[f"e2e_p{q}"] = _pct(ok.get("e2e", []), q)
        s[f"tpot_p{q}"] = _pct(ok.get("tpot", []), q)
        s[f"itl_p{q}"] = _pct(il, q)
        s[f"gw_queue_ms_p{q}"] = _pct(df.get("gateway_queue_ms", []), q) if not df.empty else math.nan
    return s


def _slo(df: pd.DataFrame, n: int, wall: float, ttft_s: float | None, tpot_s: float | None) -> dict:
    good = meets_slo(df, ttft_s, tpot_s) if not df.empty else pd.Series(dtype=bool)
    return {
        "slo": {"ttft_s": ttft_s, "tpot_s": tpot_s},
        "goodput_rps": float(good.sum()) / wall if wall else math.nan,
        "slo_attainment": float(good.sum()) / n if n else math.nan,
    }


def session_stats(df: pd.DataFrame, wall: float, on_time: pd.Series) -> dict:
    """A session is done when every planned turn succeeded, and on time when every turn also met the
    SLO. Tokens generated for sessions that were not done are wasted."""
    df = df.assign(on_time=on_time, ok=df["outcome"] == "ok")
    g = df.groupby("session")
    done = (g["ok"].sum() == g["turns"].first()) & g["ok"].all()
    on_time = done & g["on_time"].all()
    took = (g["end_s"].max() - g["send_s"].min())[done]
    ok = df[df["ok"]]
    tokens = ok["completion_tokens"].fillna(0)
    wasted = tokens[~ok["session"].map(done)].sum()
    refused = df[df["outcome"] == "rejected"]
    return {
        "sessions": int(g.ngroups),
        "sessions_done": int(done.sum()),
        "sessions_on_time": int(on_time.sum()),
        "sessions_on_time_per_min": float(on_time.sum()) / wall * 60 if wall else math.nan,
        "sessions_refused_midway": int(refused["session"][refused["turn"] > 0].nunique()),
        "wasted_token_frac": float(wasted / tokens.sum()) if tokens.sum() else math.nan,
        "session_s_p50": _pct(took, 50),
        "session_s_p95": _pct(took, 95),
    }


def _class_stats(g: pd.DataFrame) -> dict:
    ok = g.loc[g["outcome"] == "ok"]
    return {
        "n": len(g),
        "ok": len(ok),
        "rejected": int((g["outcome"] == "rejected").sum()),
        "ttft_p50": _pct(ok["ttft"], 50),
        "ttft_p99": _pct(ok["ttft"], 99),
        "e2e_p99": _pct(ok["e2e"], 99),
    }


def _engine_stats(point_dir: Path) -> dict:
    ts = engine_timeseries(point_dir)
    if ts.empty:
        return {}
    return {
        "kv_mean": float(ts["kv"].mean()),
        "kv_max": float(ts["kv"].max()),
        "kv_p95": _pct(ts["kv"], 95),
        "running_mean": float(ts["running"].mean()),
        "running_max": float(ts["running"].max()),
        "waiting_mean": float(ts["waiting"].mean()),
        "waiting_max": float(ts["waiting"].max()),
        "preemptions": float(ts["preemptions"].iloc[-1] - ts["preemptions"].iloc[0]),
        "engine_queue_p99": _hist_delta_quantile(point_dir, "vllm:request_queue_time_seconds", 0.99),
        "engine_ttft_p99": _hist_delta_quantile(point_dir, "vllm:time_to_first_token_seconds", 0.99),
        "cache_hit_rate": _delta_ratio(ts["cache_hits"], ts["cache_queries"]),
    }


def _delta_ratio(num: pd.Series, den: pd.Series) -> float:
    num, den = num.dropna(), den.dropna()
    if len(den) < 2 or den.iloc[-1] <= den.iloc[0]:
        return math.nan
    return float((num.iloc[-1] - num.iloc[0]) / (den.iloc[-1] - den.iloc[0]))


def _kv_tokens(point_dir: Path) -> float:
    for s in read_scrapes(str(point_dir / "scrapes.jsonl.gz")):
        if s["target"] != "vllm":
            continue
        for name, lbl, _ in promtext.parse(s["text"]):
            if name == "vllm:cache_config_info" and "num_gpu_blocks" in lbl:
                return float(lbl["num_gpu_blocks"]) * float(lbl.get("block_size", 16))
    return math.nan


def _kv_estimate(point_dir: Path) -> dict:
    """The gateway's reserved tokens as a share of the KV cache, beside what vLLM reports, sampled
    at the same moments."""
    gts, vts = engine_timeseries(point_dir, "gateway"), engine_timeseries(point_dir)
    if gts.empty or vts.empty:
        return {}
    joined = pd.merge_asof(
        gts.sort_values("t"), vts[["t", "kv"]].sort_values("t"), on="t", direction="nearest", tolerance=1.0
    ).dropna(subset=["kv"])
    est = joined["gateway_estimated_active_tokens"] / _kv_tokens(point_dir)
    return {
        "gw_kv_est_mean": float(est.mean()),
        "gw_kv_est_max": float(est.max()),
        "kv_mean_joined": float(joined["kv"].mean()),
    }


def _gateway_stats(point_dir: Path) -> dict:
    gts = engine_timeseries(point_dir, "gateway")
    if gts.empty:
        return {}
    return {
        "gw_queue_depth_max": float(gts["gateway_queue_depth"].max()),
        "gw_active_mean": float(gts["gateway_active_requests"].mean()),
        "gw_shared_tokens_mean": float(gts["gateway_shared_prefix_tokens"].clip(lower=0).mean()),
        "gw_saved_tokens_mean": float(gts["gateway_saved_prefix_tokens"].clip(lower=0).mean()),
    }


def summarize_run(run_dir: Path, include_probes: bool = False, **slo) -> pd.DataFrame:
    rows = [
        summarize_point(d, **slo)
        for d in sorted(Path(run_dir).iterdir())
        if d.is_dir() and (d / "point.json").exists() and (include_probes or not d.name.startswith("probe-"))
    ]
    return pd.DataFrame(rows)
