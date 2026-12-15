from __future__ import annotations

import argparse
import asyncio
import copy
import itertools
import json
import math
import os
import time
from pathlib import Path

import httpx
import yaml

from .. import promtext
from ..tokenizer import get_tokenizer
from ..workloads.profiles import SessionProfile, get_profile
from . import manifest
from .client import PlannedRequest, Record, priority_key, send
from .loadgen import Pattern, plan, plan_iter, run_closed, run_open, run_sessions
from .scrape import Scraper


def expand_points(cfg: dict) -> list[dict]:
    if "points" in cfg:
        return [_merge(cfg.get("base", {}), p) for p in cfg["points"]]
    base = cfg.get("base", {})
    sweep = cfg.get("sweep") or {}
    keys = list(sweep)
    points = []
    for combo in itertools.product(*(v if isinstance(v, list) else [v] for v in sweep.values())):
        p = copy.deepcopy(base)
        for k, v in zip(keys, combo):
            _set_dotted(p, k, v)
        points.append(p)
    return points or [base]


def _merge(a: dict, b: dict) -> dict:
    out = copy.deepcopy(a)
    for k, v in b.items():
        out[k] = _merge(out[k], v) if isinstance(v, dict) and isinstance(out.get(k), dict) else v
    return out


def _set_dotted(d: dict, key: str, value) -> None:
    *path, last = key.split(".")
    for k in path:
        d = d.setdefault(k, {})
    d[last] = value


def point_id(i: int, p: dict) -> str:
    pat = p["pattern"]
    load = f"c{pat.get('concurrency')}" if pat["kind"] == "closed" else f"r{pat.get('rate')}"
    extra = f"-{p['tag']}" if p.get("tag") else ""
    return f"{i:02d}-{p['profile']}-{pat['kind']}-{load}{extra}"


async def wait_idle(cfg: dict, max_wait_s: float) -> bool:
    urls = cfg.get("scrape", {}).get("targets", {})
    deadline = time.time() + max_wait_s
    async with httpx.AsyncClient(timeout=5) as c:
        while time.time() < deadline:
            busy = 0.0
            for url in urls.values():
                try:
                    s = promtext.parse((await c.get(url)).text)
                except httpx.HTTPError:
                    continue
                for metric in (
                    *promtext.RUNNING,
                    *promtext.WAITING,
                    "gateway_active_requests",
                    "gateway_queue_depth",
                    "gateway_sessions",
                ):
                    v = promtext.total(s, metric)
                    busy += 0 if math.isnan(v) else v
            if busy == 0:
                return True
            await asyncio.sleep(1)
    return False


async def run_point(cfg: dict, p: dict, out: Path, limits: httpx.Limits) -> dict:
    tok = get_tokenizer(cfg.get("tokenizer"))
    profile = get_profile(p["profile"])
    pattern = Pattern(**p["pattern"])
    seed = int(p.get("seed", cfg.get("seed", 42)))
    closed = pattern.kind == "closed"
    out.mkdir(parents=True, exist_ok=True)
    t_plan = time.time()
    planner = plan_iter if closed else plan
    reqs = planner(profile, pattern, tok, seed, cfg.get("num_users", 8))
    plan_s = time.time() - t_plan

    records: list[Record] = []
    scrape = cfg.get("scrape", {})
    scraper = Scraper(scrape.get("targets", {}), str(out / "scrapes.jsonl.gz"), scrape.get("interval_s", 1.0))
    with (out / "requests.jsonl").open("w") as rec_file:

        def on_record(r: Record) -> None:
            records.append(r)
            rec_file.write(r.to_json() + "\n")

        async with httpx.AsyncClient(limits=limits, timeout=None) as client:
            sender = _sender(client, cfg)
            await _warm_up(cfg, profile, tok, seed, sender)
            start_unix = time.time()
            scraper.start()
            try:
                if isinstance(profile, SessionProfile) and profile.wait_for_reply and not closed:
                    grace = cfg.get("session_grace_s", 90)
                    stats = await run_sessions(
                        reqs, sender, on_record, profile.think_s, pattern.duration_s + grace
                    )
                elif closed:
                    window = 0 if pattern.num_requests else pattern.duration_s
                    stats = await run_closed(reqs, sender, on_record, pattern.concurrency, window)
                else:
                    stats = await run_open(reqs, sender, on_record, cfg.get("max_outstanding", 4096))
            finally:
                await asyncio.sleep(scrape.get("interval_s", 1.0) * 2)
                await scraper.stop()
    meta = {
        "point": p,
        "seed": seed,
        "tokenizer": tok.name,
        "plan_s": plan_s,
        "start_unix": start_unix,
        "end_unix": time.time(),
        "duration_s": pattern.duration_s,
        "planned_requests": len(records) if closed else len(reqs),
        "scrape_failures": scraper.failures,
        **stats,
    }
    (out / "point.json").write_text(json.dumps(meta, indent=2))
    return meta


def _sender(client: httpx.AsyncClient, cfg: dict):
    priority = priority_key(cfg.get("priority"))

    async def send_one(pr: PlannedRequest, t0: float) -> Record:
        return await send(
            client,
            cfg["target"],
            pr,
            model=cfg["model"],
            t0=t0,
            stream=cfg.get("stream", True),
            api=cfg.get("api", "chat"),
            timeout_s=cfg.get("timeout_s", 600),
            priority=priority,
        )

    return send_one


async def _warm_up(cfg: dict, profile, tok, seed: int, sender) -> None:
    n = cfg.get("warmup_requests", 0)
    if not n:
        return
    warm = itertools.islice(plan_iter(profile, Pattern("closed", num_requests=n), tok, seed + 7919, 1), n)
    await asyncio.gather(*(sender(w, time.perf_counter()) for w in warm))
    await wait_idle(cfg, 60)


async def probe_capacity(cfg: dict, profile: str, out_dir: Path, limits: httpx.Limits) -> float:
    # Saturation throughput; open-loop rates are given as fractions of it.
    probe = cfg["capacity_probe"]
    p = {
        "profile": profile,
        "tag": "probe",
        "pattern": {
            "kind": "closed",
            "concurrency": probe.get("concurrency", 64),
            "duration_s": probe.get("duration_s", 60),
        },
    }
    pid = f"probe-{profile}"
    print(f"[il-bench] {pid} ...", flush=True)
    await wait_idle(cfg, cfg.get("cooldown_max_s", 300))
    await run_point(cfg, p, out_dir / pid, limits)
    from ..analysis.summarize import summarize_point

    s = summarize_point(out_dir / pid)
    cap = s["completed_rps"]
    print(f"[il-bench] capacity[{profile}] ~ {cap:.3f} req/s (ttft_p99={s['ttft_p99']:.2f}s)", flush=True)
    return cap


async def run_config(cfg: dict, out_dir: Path, only: str | None) -> None:
    out_dir.mkdir(parents=True, exist_ok=True)
    engine = cfg.get("engine")
    gw = cfg["target"] if cfg.get("via_gateway") else None
    (out_dir / "manifest.json").write_text(
        json.dumps(manifest.capture(engine, gw, cfg), indent=2, default=str)
    )
    limits = httpx.Limits(max_connections=cfg.get("max_outstanding", 4096), max_keepalive_connections=256)
    points = expand_points(cfg)
    capacity: dict[str, float] = dict(cfg.get("capacity") or {})
    for i, p in enumerate(points):
        pid = point_id(i, p)
        if only and only not in pid:
            continue
        frac = p["pattern"].pop("rate_frac", None)
        bfrac = p["pattern"].pop("burst_rate_frac", None)
        if frac is not None or bfrac is not None:
            if p["profile"] not in capacity:
                capacity[p["profile"]] = await probe_capacity(cfg, p["profile"], out_dir, limits)
                (out_dir / "capacity.json").write_text(json.dumps(capacity, indent=2))
            if frac is not None:
                p["pattern"]["rate"] = round(frac * capacity[p["profile"]], 4)
                p["rate_frac"] = frac
            if bfrac is not None:
                p["pattern"]["burst_rate"] = round(bfrac * capacity[p["profile"]], 4)
            pid = point_id(i, p)
        print(f"[il-bench] {pid} ...", flush=True)
        await wait_idle(cfg, cfg.get("cooldown_max_s", 300))
        meta = await run_point(cfg, p, out_dir / pid, limits)
        from ..analysis.summarize import summarize_point

        s = summarize_point(out_dir / pid)
        print(
            f"[il-bench] {pid}: ok={s['n_ok']}/{s['n']} rej={s['n_rejected']} "
            f"ttft_p99={s['ttft_p99']:.3f}s out_tok/s={s['output_tok_s']:.1f} wall={meta['wall_s']:.0f}s",
            flush=True,
        )


def main() -> None:
    ap = argparse.ArgumentParser(prog="il-bench")
    sub = ap.add_subparsers(dest="cmd", required=True)
    r = sub.add_parser("run", help="run an experiment config")
    r.add_argument("config")
    r.add_argument("--out", required=True)
    r.add_argument("--target", help="override config target URL")
    r.add_argument("--engine", help="override engine URL")
    r.add_argument("--scrape", action="append", default=[], help="name=url (repeatable, replaces config)")
    r.add_argument("--set", action="append", default=[], help="dotted.key=yaml-value override")
    r.add_argument("--only", help="run only points whose id contains this")
    a = ap.parse_args()
    cfg = yaml.safe_load(Path(a.config).read_text())
    if a.target:
        cfg["target"] = a.target
    if a.engine:
        cfg["engine"] = a.engine
    if a.scrape:
        cfg.setdefault("scrape", {})["targets"] = dict(s.split("=", 1) for s in a.scrape)
    for s in a.set:
        k, v = s.split("=", 1)
        _set_dotted(cfg, k, yaml.safe_load(v))
    cfg = {k: (os.path.expandvars(v) if isinstance(v, str) else v) for k, v in cfg.items()}
    asyncio.run(run_config(cfg, Path(a.out), a.only))


if __name__ == "__main__":
    main()
