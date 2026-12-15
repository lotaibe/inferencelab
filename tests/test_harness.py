import asyncio
import contextlib
import itertools
import random
import socket
import threading
import time

import httpx
import pandas as pd
import pytest
import uvicorn

from benchmark.analysis.summarize import session_stats, summarize_point
from benchmark.prompts import build_prompt
from benchmark.runners.cli import expand_points, run_config
from benchmark.runners.client import PlannedRequest, Record, build_body, priority_key
from benchmark.runners.loadgen import Pattern, arrival_times, plan, run_sessions
from benchmark.tokenizer import WordTokenizer
from benchmark.workloads.profiles import PROFILES
from mockengine.engine import POLICIES, MockEngine, SimConfig
from mockengine.server import create_app, prompt_prefix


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


@contextlib.contextmanager
def serve_mock(cfg: SimConfig):
    port = _free_port()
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


@pytest.fixture
def mock_url():
    with serve_mock(SimConfig(time_scale=0.05, num_gpu_blocks=1024)) as url:
        yield url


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


def test_mock_priority_policy_serves_lowest_priority_first():
    async def finish_order(url: str) -> list[str]:
        done: list[str] = []

        async def post(c: httpx.AsyncClient, name: str, max_tokens: int, priority: int) -> None:
            body = {
                "model": "m",
                "prompt": "x",
                "max_tokens": max_tokens,
                "ignore_eos": True,
                "priority": priority,
            }
            await c.post(url + "/v1/completions", json=body)
            done.append(name)

        async with httpx.AsyncClient(timeout=60) as c:
            running = asyncio.create_task(post(c, "running", 200, 1))
            await asyncio.sleep(0.05)
            large = asyncio.create_task(post(c, "large", 200, 1000))
            await asyncio.sleep(0.05)
            await asyncio.gather(running, large, post(c, "small", 5, 10))
        return done

    with serve_mock(SimConfig(time_scale=0.05, max_num_seqs=1, scheduling_policy="priority")) as url:
        assert asyncio.run(finish_order(url)) == ["running", "small", "large"]


def test_priority_policy_preempts_highest_priority():
    requests = [
        MockEngine().submit(name, 100, 10, True, priority)
        for name, priority in [("a", 5), ("b", 50), ("c", 20)]
    ]
    assert POLICIES["priority"].victim(requests).rid == "b"


def test_mock_rejects_unknown_scheduling_policy():
    with pytest.raises(ValueError, match="unknown scheduling policy"):
        MockEngine(SimConfig(scheduling_policy="priorty"))


def test_mock_rejects_priority_without_priority_policy(mock_url):
    body = {"model": "m", "prompt": "x", "max_tokens": 4, "priority": 5}
    assert httpx.post(mock_url + "/v1/completions", json=body).status_code == 400


def _sessions(duration_s: float = 120, rate: float = 0.2):
    pattern = Pattern("poisson", duration_s=duration_s, rate=rate)
    return plan(PROFILES["agent_sessions"], pattern, WordTokenizer(), 3)


def test_each_turn_extends_the_previous_one():
    reqs = _sessions()
    turns = sorted((r for r in reqs if r.session == 0), key=lambda r: r.turn)
    for prev, cur in itertools.pairwise(turns):
        assert cur.messages[: len(prev.messages)] == prev.messages
        assert cur.messages[len(prev.messages)]["role"] == "assistant"


def test_sessions_share_the_preamble_and_not_the_document():
    reqs = _sessions()
    first = {r.session: r.messages for r in reqs if r.turn == 0}
    a, b = first[0], first[1]
    assert a[:2] == b[:2] and a[2] != b[2]
    assert [m["role"] for m in a] == ["user", "assistant", "user"]


def test_session_rate_is_in_requests_per_second():
    reqs = _sessions(duration_s=2000, rate=0.9)
    assert 0.75 < len(reqs) / 2000 < 0.95


def test_turns_after_the_window_are_dropped():
    reqs = _sessions(duration_s=30)
    assert max(r.arrival_s for r in reqs) < 30
    assert [r.idx for r in reqs] == list(range(len(reqs)))
    assert all(r.arrival_s <= q.arrival_s for r, q in itertools.pairwise(reqs))


def test_history_is_sent_as_messages():
    reqs = _sessions()
    later = next(r for r in reqs if r.turn == 2)
    assert build_body(later, "m", True, "chat")["messages"] == later.messages
    with pytest.raises(ValueError, match="api: chat"):
        build_body(later, "m", True, "completions")


def _chat(*contents: str, max_tokens: int = 4) -> dict:
    roles = ["user", "assistant"]
    messages = [{"role": roles[i % 2], "content": c} for i, c in enumerate(contents)]
    return {"model": "m", "messages": messages, "max_tokens": max_tokens, "ignore_eos": True}


def _tasks(duration_s: float = 120, rate: float = 0.2):
    pattern = Pattern("poisson", duration_s=duration_s, rate=rate)
    return plan(PROFILES["agent_tasks"], pattern, WordTokenizer(), 3)


def test_a_waiting_session_sends_every_turn_once_it_starts():
    reqs = _tasks(duration_s=30)
    by_session = {}
    for r in reqs:
        by_session.setdefault(r.session, []).append(r)
    for turns in by_session.values():
        assert sorted(r.turn for r in turns) == list(range(turns[0].turns))
        assert len({r.task_id for r in turns}) == 1


def test_a_refused_turn_ends_its_session():
    reqs = [r for r in _tasks() if r.session in (0, 1)]
    for r in reqs:
        r.arrival_s = 0.0
    sent = []

    async def send(p, t0):
        sent.append((p.session, p.turn))
        outcome = "rejected" if (p.session, p.turn) == (0, 1) else "ok"
        return Record(p.idx, p.klass, p.user, 0, 0, 0.0, outcome=outcome, session=p.session, turn=p.turn)

    asyncio.run(run_sessions(reqs, send, lambda r: None, think_s=0.0, deadline_s=30))
    assert [t for s, t in sent if s == 0] == [0, 1]
    assert [t for s, t in sent if s == 1] == list(range(next(r.turns for r in reqs if r.session == 1)))


def test_turns_still_running_at_the_deadline_are_cancelled():
    reqs = [r for r in _tasks() if r.session == 0]
    reqs[0].arrival_s = 0.0
    records = []

    async def slow(p, t0):
        await asyncio.sleep(5)

    asyncio.run(run_sessions(reqs, slow, records.append, think_s=0.0, deadline_s=0.2))
    assert [(r.turn, r.outcome) for r in records] == [(0, "cancelled")]


def test_session_metrics_count_whole_sessions(tmp_path):
    rows = [
        {
            "session": 0,
            "turn": 0,
            "turns": 2,
            "outcome": "ok",
            "ttft": 1.0,
            "e2e": 2.0,
            "completion_tokens": 10,
            "send_s": 0.0,
            "end_s": 2.0,
        },
        {
            "session": 0,
            "turn": 1,
            "turns": 2,
            "outcome": "ok",
            "ttft": 9.0,
            "e2e": 10.0,
            "completion_tokens": 10,
            "send_s": 7.0,
            "end_s": 17.0,
        },
        {
            "session": 1,
            "turn": 0,
            "turns": 2,
            "outcome": "ok",
            "ttft": 1.0,
            "e2e": 2.0,
            "completion_tokens": 30,
            "send_s": 0.0,
            "end_s": 2.0,
        },
        {
            "session": 1,
            "turn": 1,
            "turns": 2,
            "outcome": "rejected",
            "ttft": None,
            "e2e": 0.1,
            "completion_tokens": None,
            "send_s": 7.0,
            "end_s": 7.1,
        },
    ]
    s = session_stats(pd.DataFrame(rows), 60.0, pd.Series([True, False, True, False]))
    assert (s["sessions_done"], s["sessions_on_time"], s["sessions_refused_midway"]) == (1, 0, 1)
    assert s["wasted_token_frac"] == 30 / 50
    assert s["session_s_p50"] == 17.0


def test_mock_reuses_a_cached_prefix():
    preamble = "w " * 300
    cfg = SimConfig(time_scale=0.05, block_size=16, enable_prefix_caching=True)
    with serve_mock(cfg) as url:
        first = httpx.post(url + "/v1/chat/completions", json=_chat(preamble, "ok", "first")).json()
        second = httpx.post(url + "/v1/chat/completions", json=_chat(preamble, "ok", "second")).json()
        metrics = httpx.get(url + "/metrics").text
    assert first["usage"]["prompt_tokens_details"]["cached_tokens"] == 0
    assert second["usage"]["prompt_tokens_details"]["cached_tokens"] == 304
    hits = next(ln for ln in metrics.splitlines() if ln.startswith("vllm:prefix_cache_hits_total"))
    assert float(hits.split()[-1]) == 304


def test_mock_reuses_the_last_message_on_the_next_turn():
    cfg = SimConfig(time_scale=0.05, block_size=16, enable_prefix_caching=True)
    document = "w " * 300
    with serve_mock(cfg) as url:
        httpx.post(url + "/v1/chat/completions", json=_chat(document))
        following = httpx.post(url + "/v1/chat/completions", json=_chat(document, "ok", "next")).json()
    assert following["usage"]["prompt_tokens_details"]["cached_tokens"] == 304


def test_mock_shares_nothing_behind_a_system_message():
    system = {"role": "system", "content": "w " * 300}
    assert prompt_prefix({"messages": [system, {"role": "user", "content": "hi"}]}) == []


def test_mock_recomputes_the_end_of_a_fully_cached_prompt():
    engine = MockEngine(SimConfig(block_size=16, num_gpu_blocks=64, enable_prefix_caching=True))
    a = engine.submit("a", 320, 1, True, prefix=[("p", 320)])
    engine._schedule()
    for c in a.shared:
        c.ready = True
    engine._finish(a, "length")
    b = engine.submit("b", 320, 1, True, prefix=[("p", 320)])
    assert engine._schedule() == [(b, 16)]
    assert b.cached_tokens == 304


def test_mock_holds_one_copy_of_a_prefix_read_by_running_requests():
    engine = MockEngine(SimConfig(block_size=16, num_gpu_blocks=64, enable_prefix_caching=True))
    a = engine.submit("a", 330, 10, True, prefix=[("p", 320)])
    b = engine.submit("b", 330, 10, True, prefix=[("p", 320)])
    engine._schedule()
    assert a in engine.running and b in engine.running
    assert engine.used_blocks() == 20 + 2 * 1


def test_mock_evicts_an_idle_prefix_when_it_needs_room():
    engine = MockEngine(SimConfig(block_size=16, num_gpu_blocks=32, enable_prefix_caching=True))
    a = engine.submit("a", 330, 1, True, prefix=[("p", 320)])
    engine._schedule()
    for c in a.shared:
        c.ready = True
    engine._finish(a, "length")
    assert engine.state()["cached_blocks"] == 20 and engine.used_blocks() == 0
    engine.submit("big", 400, 1, True)
    engine._schedule()
    assert engine.state()["cached_blocks"] == 0
