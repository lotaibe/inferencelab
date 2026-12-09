from __future__ import annotations

import argparse
import json
import os
import shlex
import signal
import subprocess
import sys
import threading
import time
from dataclasses import dataclass
from pathlib import Path

import httpx
import yaml

ROOT = Path(__file__).resolve().parents[1]
MODEL_ID = "mistralai/Mistral-7B-Instruct-v0.3"
ENGINE_PORT, GATEWAY_PORT = 8000, 9000
ENGINE_URL, GATEWAY_URL = f"http://127.0.0.1:{ENGINE_PORT}", f"http://127.0.0.1:{GATEWAY_PORT}"


def log(msg: str) -> None:
    print(f"[job {time.strftime('%H:%M:%S')}] {msg}", flush=True)


def wait_http(url: str, timeout_s: float, proc: subprocess.Popen | None = None) -> None:
    deadline = time.time() + timeout_s
    while time.time() < deadline:
        if proc is not None and proc.poll() is not None:
            raise RuntimeError(f"process exited with {proc.returncode} while waiting for {url}")
        try:
            if httpx.get(url, timeout=2).status_code == 200:
                return
        except httpx.HTTPError:
            pass
        time.sleep(2)
    raise TimeoutError(url)


def start(cmd: list[str], logfile: Path, env: dict | None = None) -> subprocess.Popen:
    log("start: " + " ".join(shlex.quote(c) for c in cmd))
    return subprocess.Popen(
        cmd,
        stdout=logfile.open("w"),
        stderr=subprocess.STDOUT,
        env={**os.environ, **(env or {})},
        start_new_session=True,
    )


def stop(p: subprocess.Popen | None, grace_s: float = 20) -> None:
    if p is None or p.poll() is not None:
        return
    os.killpg(p.pid, signal.SIGTERM)
    try:
        p.wait(grace_s)
    except subprocess.TimeoutExpired:
        os.killpg(p.pid, signal.SIGKILL)
        p.wait()


class GpuSampler(threading.Thread):
    def __init__(self, path: Path) -> None:
        super().__init__(daemon=True)
        self.path, self.stop_ev = path, threading.Event()

    def run(self) -> None:
        with self.path.open("w") as f:
            f.write("t,util,mem_used_mib,power_w,sm_clock_mhz\n")
            while not self.stop_ev.is_set():
                try:
                    out = (
                        subprocess.run(
                            [
                                "nvidia-smi",
                                "--query-gpu=utilization.gpu,memory.used,power.draw,clocks.sm",
                                "--format=csv,noheader,nounits",
                            ],
                            check=False,
                            capture_output=True,
                            text=True,
                            timeout=5,
                        )
                        .stdout.strip()
                        .splitlines()[0]
                    )
                    f.write(f"{time.time():.3f},{out.replace(' ', '')}\n")
                    f.flush()
                except (OSError, subprocess.SubprocessError, IndexError):
                    return
                self.stop_ev.wait(1.0)


def engine_cmd(kind: str, spec: dict, model_path: str, extra: str = "") -> list[str]:
    if kind == "vllm":
        return [
            "vllm",
            "serve",
            model_path,
            "--served-model-name",
            MODEL_ID,
            "--host",
            "127.0.0.1",
            "--port",
            str(ENGINE_PORT),
            *shlex.split(spec.get("vllm_args", "")),
            *shlex.split(extra),
        ]
    return [
        sys.executable,
        "-m",
        "mockengine.server",
        "--port",
        str(ENGINE_PORT),
        *shlex.split(spec.get("mock_args", "")),
        *shlex.split(extra),
    ]


def engine_kv_tokens(engine_url: str) -> int | None:
    sys.path.insert(0, str(ROOT))
    from benchmark import promtext

    try:
        for name, lbl, _ in promtext.parse(httpx.get(engine_url + "/metrics", timeout=5).text):
            if name == "vllm:cache_config_info" and "num_gpu_blocks" in lbl:
                return int(float(lbl["num_gpu_blocks"])) * int(float(lbl.get("block_size", 16)))
    except (httpx.HTTPError, ValueError):
        pass
    return None


def resolve_env(env: dict, kv_tokens: int | None) -> dict:
    # "kv*0.9" means 90% of the engine's KV capacity in tokens.
    out = {}
    for k, v in env.items():
        v = str(v)
        if v.startswith("kv*"):
            if kv_tokens is None:
                raise RuntimeError(f"{k}={v} needs vllm:cache_config_info, which the engine did not expose")
            v = str(int(kv_tokens * float(v[3:])))
        out[k] = v
    return out


def gateway_cmd() -> list[str]:
    for c in (
        ROOT / "gateway-dist/bin/inferencelab-gateway",
        ROOT / "gateway/build/install/inferencelab-gateway/bin/inferencelab-gateway",
    ):
        if c.exists():
            return [str(c)]
    raise FileNotFoundError("gateway distribution not found (run ./gradlew installDist)")


def upload(a: argparse.Namespace, out: Path) -> None:
    if not a.upload_repo:
        return
    from huggingface_hub import HfApi

    log(f"uploading {out} -> {a.upload_repo}:runs/{a.run_id}")
    try:
        HfApi().upload_folder(
            repo_id=a.upload_repo,
            repo_type="dataset",
            folder_path=str(out),
            path_in_repo=f"runs/{a.run_id}",
            commit_message=f"results {a.run_id}",
        )
    except Exception as e:  # noqa: BLE001
        log(f"upload failed: {e!r}")


def remaining(a: argparse.Namespace) -> float | None:
    return None if a.deadline is None else a.deadline - time.time()


def start_engine(a: argparse.Namespace, spec: dict, logfile: Path, extra: str) -> subprocess.Popen:
    proc = start(engine_cmd(a.engine, spec, a.model_path, extra), logfile, {"VLLM_LOGGING_LEVEL": "INFO"})
    wait_http(f"{ENGINE_URL}/health", spec.get("engine_start_timeout_s", 1800), proc)
    log(f"engine healthy ({extra or 'default args'})")
    return proc


@dataclass
class Job:
    args: argparse.Namespace
    spec: dict
    out: Path
    status: dict
    engine: subprocess.Popen | None = None
    engine_args: str = ""
    kv_tokens: int | None = None
    shared_capacity: dict | None = None

    @classmethod
    def create(cls, a: argparse.Namespace) -> Job:
        out = Path(a.out)
        out.mkdir(parents=True, exist_ok=True)
        (out / "job_spec.yaml").write_text(Path(a.spec).read_text())
        spec = yaml.safe_load(Path(a.spec).read_text())
        return cls(a, spec, out, {"spec": a.spec, "engine": a.engine, "started": time.time(), "runs": {}})

    @property
    def args_key(self) -> str:
        return "engine_args" if self.args.engine == "vllm" else "mock_engine_args"

    def start_engine(self) -> None:
        self.engine_args = self.spec["runs"][0].get(self.args_key, "")
        self.engine = start_engine(self.args, self.spec, self.out / "engine.log", self.engine_args)

    def describe_engine(self) -> None:
        for key, path in (("version", "/version"), ("models", "/v1/models")):
            try:
                self.status[f"engine_{key}"] = httpx.get(ENGINE_URL + path, timeout=5).json()
            except (httpx.HTTPError, ValueError):
                pass
        self.kv_tokens = engine_kv_tokens(ENGINE_URL)
        self.status["engine_kv_tokens"] = self.kv_tokens
        log(f"engine KV capacity: {self.kv_tokens} tokens")

    def execute(self, run: dict) -> None:
        name = run["name"]
        left = remaining(self.args)
        if left is not None and left < 300:
            log(f"skipping run {name}: {left:.0f}s left before the job deadline")
            self.status["runs"][name] = {"rc": "skipped_deadline", "seconds": 0}
            return
        t0 = time.time()
        self.restart_engine_for(run, name)
        target, scrape = ENGINE_URL, [f"vllm={ENGINE_URL}/metrics"]
        gateway = None
        try:
            if "gateway_env" in run:
                gateway = self.start_gateway(run, name)
                target = GATEWAY_URL
                scrape.append(f"gateway={GATEWAY_URL}/metrics")
            rc = self.bench(run, name, target, scrape)
            if gateway:
                self.save_gateway_state(name)
        finally:
            stop(gateway)
        self.adopt_capacity(name)
        self.status["runs"][name] = {"rc": rc, "seconds": round(time.time() - t0, 1)}
        self.save_status()
        log(f"run {name} finished rc={rc} in {time.time() - t0:.0f}s")
        upload(self.args, self.out)

    def restart_engine_for(self, run: dict, name: str) -> None:
        wanted = run.get(self.args_key, "")
        if wanted == self.engine_args:
            return
        stop(self.engine, 60)
        self.engine_args = wanted
        self.engine = start_engine(self.args, self.spec, self.out / f"engine-{name}.log", wanted)

    def start_gateway(self, run: dict, name: str) -> subprocess.Popen:
        env = {
            "GATEWAY_PORT": str(GATEWAY_PORT),
            "GATEWAY_UPSTREAM_URL": ENGINE_URL,
            **resolve_env(run["gateway_env"], self.kv_tokens),
        }
        tokenizer = Path(self.args.model_path or "") / "tokenizer.json"
        if self.args.engine == "vllm" and self.args.model_path and tokenizer.exists():
            env.setdefault("GATEWAY_TOKENIZER", "hf")
            env.setdefault("GATEWAY_TOKENIZER_PATH", str(tokenizer))
            env.setdefault("RUST_FLAVOR", "cpu")
        proc = start(gateway_cmd(), self.out / f"gateway-{name}.log", env)
        wait_http(f"{GATEWAY_URL}/health", 120, proc)
        (self.out / f"gateway-{name}.config.json").write_text(
            httpx.get(GATEWAY_URL + "/admin/config", timeout=5).text
        )
        return proc

    def bench(self, run: dict, name: str, target: str, scrape: list[str]) -> int | str:
        cmd = [
            sys.executable,
            "-m",
            "benchmark.runners.cli",
            "run",
            run["bench"],
            "--out",
            str(self.out / name),
        ]
        cmd += ["--target", target, "--engine", ENGINE_URL, *[arg for s in scrape for arg in ("--scrape", s)]]
        if self.args.engine == "mock":
            cmd += ["--set", "tokenizer=word", "--set", "model=mock"]
        for s in run.get("bench_set", []) + (self.args.bench_set or []):
            cmd += ["--set", s]
        if self.spec.get("share_capacity") and self.shared_capacity:
            cmd += ["--set", "capacity=" + json.dumps(self.shared_capacity)]
        log(f"run {name}: " + " ".join(shlex.quote(c) for c in cmd))
        try:
            return subprocess.run(cmd, check=False, cwd=ROOT, timeout=remaining(self.args)).returncode
        except subprocess.TimeoutExpired:
            log(f"run {name} stopped at the job deadline; finished points are kept")
            return "deadline"

    def save_gateway_state(self, name: str) -> None:
        try:
            state = httpx.get(GATEWAY_URL + "/admin/queue", timeout=5).text
        except httpx.HTTPError:
            return
        (self.out / f"gateway-{name}.final_state.json").write_text(state)

    def adopt_capacity(self, name: str) -> None:
        cap_file = self.out / name / "capacity.json"
        if self.spec.get("share_capacity") and self.shared_capacity is None and cap_file.exists():
            self.shared_capacity = json.loads(cap_file.read_text())
            self.status["shared_capacity"] = self.shared_capacity

    def save_status(self) -> None:
        (self.out / "job_status.json").write_text(json.dumps(self.status, indent=2, default=str))

    def failed(self) -> bool:
        return "error" in self.status or any(r["rc"] != 0 for r in self.status["runs"].values())


def run_job(a: argparse.Namespace) -> int:
    job = Job.create(a)
    sampler = GpuSampler(job.out / "gpu.csv") if a.engine == "vllm" else None
    try:
        job.start_engine()
        if sampler:
            sampler.start()
        job.describe_engine()
        for run in job.spec["runs"]:
            if not a.only or a.only == run["name"]:
                job.execute(run)
    except Exception as e:  # noqa: BLE001
        job.status["error"] = repr(e)
        log(f"ERROR {e!r}")
    finally:
        stop(job.engine, 60)
        if sampler:
            sampler.stop_ev.set()
        job.status["finished"] = time.time()
        job.save_status()
        upload(a, job.out)
    return 1 if job.failed() else 0


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--spec", required=True)
    ap.add_argument("--engine", choices=["vllm", "mock"], default="vllm")
    ap.add_argument("--model-path", default="/model")
    ap.add_argument("--out", required=True)
    ap.add_argument("--only", help="run only this named run")
    ap.add_argument("--bench-set", action="append", help="extra il-bench --set for every run")
    ap.add_argument("--upload-repo")
    ap.add_argument("--run-id", default=time.strftime("%Y%m%d-%H%M%S"))
    ap.add_argument("--deadline", type=float, help="unix time by which all runs must stop")
    sys.exit(run_job(ap.parse_args()))


if __name__ == "__main__":
    main()
