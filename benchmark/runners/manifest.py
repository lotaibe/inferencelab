from __future__ import annotations

import os
import platform
import shutil
import socket
import subprocess
import sys
import time

import httpx


def _cmd(*args: str) -> str | None:
    if not shutil.which(args[0]):
        return None
    try:
        return subprocess.run(args, check=False, capture_output=True, text=True, timeout=20).stdout.strip()
    except (subprocess.SubprocessError, OSError):
        return None


def capture(engine_url: str | None, gateway_url: str | None, config: dict) -> dict:
    m: dict = {
        "created_unix": time.time(),
        "host": socket.gethostname(),
        "platform": platform.platform(),
        "python": sys.version.split()[0],
        "cpu_count": os.cpu_count(),
        "git_sha": _cmd("git", "rev-parse", "HEAD") or os.environ.get("IL_GIT_SHA"),
        "git_dirty": bool(_cmd("git", "status", "--porcelain")),
        "config": config,
        "env": {
            k: v
            for k, v in os.environ.items()
            if k.startswith(("VLLM_", "IL_", "CUDA_", "GATEWAY_")) and "TOKEN" not in k and "KEY" not in k
        },
        "nvidia_smi": _cmd(
            "nvidia-smi",
            "--query-gpu=name,memory.total,driver_version,pstate,clocks.max.sm",
            "--format=csv,noheader",
        ),
        "nvidia_smi_full": _cmd("nvidia-smi"),
        "meminfo_total_kb": _meminfo(),
    }
    if engine_url:
        m["engine"] = _get_json(engine_url + "/version") or {}
        m["engine_models"] = _get_json(engine_url + "/v1/models")
    if gateway_url:
        m["gateway_admin"] = _get_json(gateway_url + "/admin/queue")
    return m


def _get_json(url: str):
    try:
        r = httpx.get(url, timeout=5)
        return r.json() if r.status_code == 200 else None
    except (httpx.HTTPError, ValueError):
        return None


def _meminfo() -> int | None:
    try:
        with open("/proc/meminfo") as f:
            return int(f.readline().split()[1])
    except OSError:
        return None
