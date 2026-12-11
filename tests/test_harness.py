import asyncio
import random
import socket
import threading
import time

import httpx
import pytest
import uvicorn

from benchmark.analysis.summarize import summarize_point
from benchmark.prompts import build_prompt
from benchmark.runners.cli import expand_points, run_config
from benchmark.runners.client import PlannedRequest, build_body, priority_key
from benchmark.runners.loadgen import Pattern, arrival_times
from benchmark.tokenizer import WordTokenizer
from benchmark.workloads.profiles import PROFILES
from mockengine.engine import SimConfig
from mockengine.server import create_app


def test_word_prompt_exact_length():
    tok = WordTokenizer()
    for n in (1, 7, 128, 4096):
        assert tok.count(build_prompt(tok, n, seed=n)) == n


def test_prompts_do_not_share_prefix():
    tok = WordTokenizer()
    a, b = build_prompt(tok, 64, 1), build_prompt(tok, 64, 2)
    assert a.split()[:2] != b.split()[:2]


@pytest.mark.network
def test_hf_prompt_exact_length():
    from benchmark.tokenizer import HFTokenizer

    tok = HFTokenizer()
    for n in (128, 1024, 8192):
        assert tok.count(build_prompt(tok, n, seed=n)) == n


def test_poisson_rate_close_to_target():
    ts = arrival_times(Pattern("poisson", duration_s=2000, rate=5), random.Random(0))
    assert abs(len(ts) / 2000 - 5) < 0.15


def test_burst_has_higher_rate_in_burst():
    p = Pattern("burst", duration_s=600, rate=1, burst_rate=20, burst_start_s=100, burst_len_s=50)
    ts = arrival_times(p, random.Random(0))
    inside = sum(100 <= t < 150 for t in ts) / 50
    outside = sum(t < 100 for t in ts) / 100
    assert inside > 10 * outside


def test_heterogeneous_mixture_classes():
    rng = random.Random(0)
    classes = {PROFILES["heterogeneous"].sample(rng).klass for _ in range(2000)}
    assert classes == {"chat", "rag", "generation", "context_heavy"}


def test_sweep_expansion():
    pts = expand_points(
        {
            "base": {"profile": "short_chat", "pattern": {"kind": "poisson"}},
            "sweep": {"profile": ["a", "b"], "pattern.rate": [1, 2, 3]},
        }
    )
    assert len(pts) == 6 and pts[-1]["pattern"] == {"kind": "poisson", "rate": 3}


def _free_port() -> int:
    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    port = s.getsockname()[1]
    s.close()
    return port


@pytest.fixture
def mock_url():
    port = _free_port()
    cfg = SimConfig(time_scale=0.05, num_gpu_blocks=1024)
    server = uvicorn.Server(uvicorn.Config(create_app(cfg), host="127.0.0.1", port=port, log_level="error"))
    th = threading.Thread(target=server.run, daemon=True)
    th.start()
    for _ in range(100):
        try:
            httpx.get(f"http://127.0.0.1:{port}/health")
            break
        except httpx.HTTPError:
            time.sleep(0.05)
    yield f"http://127.0.0.1:{port}"
    server.should_exit = True
    th.join(5)


def test_end_to_end_against_mock(tmp_path, mock_url):
    cfg = {
        "name": "t",
        "target": mock_url,
        "engine": mock_url,
        "model": "mock",
        "tokenizer": "word",
        "seed": 1,
        "warmup_requests": 2,
        "scrape": {"interval_s": 0.2, "targets": {"vllm": mock_url + "/metrics"}},
        "points": [
            {"profile": "heterogeneous", "pattern": {"kind": "poisson", "rate": 20, "duration_s": 3}},
            {"profile": "short_chat", "pattern": {"kind": "closed", "concurrency": 4, "num_requests": 12}},
        ],
    }
    asyncio.run(run_config(cfg, tmp_path, None))
    dirs = sorted(d for d in tmp_path.iterdir() if d.is_dir())
    assert len(dirs) == 2
    s = summarize_point(dirs[0], slo_ttft_s=10)
    assert s["n"] > 20 and s["n_ok"] == s["n"]
    assert s["ttft_p99"] > 0 and s["output_tok_s"] > 0
    assert s["kv_max"] > 0 and "per_class" in s
    s2 = summarize_point(dirs[1])
    assert s2["n_ok"] == 12
    import json

    rec = json.loads((dirs[1] / "requests.jsonl").read_text().splitlines()[0])
    assert rec["completion_tokens"] == rec["planned_output"] == 128


def test_mock_preempts_under_kv_pressure(mock_url):
    async def go():
        async with httpx.AsyncClient(timeout=60) as c:
            body = {"model": "m", "prompt": "x " * 1500, "max_tokens": 1500, "ignore_eos": True}
            await asyncio.gather(*(c.post(mock_url + "/v1/completions", json=body) for _ in range(6)))
            return (await c.get(mock_url + "/metrics")).text

    text = asyncio.run(go())
    line = next(ln for ln in text.splitlines() if ln.startswith("vllm:num_preemptions_total"))
    assert float(line.split()[-1]) > 0


def test_mock_rejects_overlong_and_injects_faults(mock_url):
    r = httpx.post(mock_url + "/v1/completions", json={"prompt": "a " * 17000, "max_tokens": 10})
    assert r.status_code == 400
    httpx.post(mock_url + "/admin/faults", json={"unavailable": True})
    assert httpx.post(mock_url + "/v1/completions", json={"prompt": "a", "max_tokens": 1}).status_code == 503
    httpx.post(mock_url + "/admin/faults", json={"unavailable": False})


def test_demand_priority_is_prompt_plus_max_output():
    p = PlannedRequest(0, 0.0, "chat", 300, 128, "u0", "hi")
    assert build_body(p, "m", True, "chat", priority_key("demand"))["priority"] == 428
    assert "priority" not in build_body(p, "m", True, "chat", priority_key(None))


def test_unknown_priority_fails_before_sending():
    with pytest.raises(ValueError, match="unknown priority"):
        priority_key("demands")
