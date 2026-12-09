from __future__ import annotations

import argparse
import io
import json
import re
import subprocess
import sys
import tarfile
import time
from pathlib import Path

import yaml
from huggingface_hub import HfApi, Volume, get_token

ROOT = Path(__file__).resolve().parents[1]
VLLM_IMAGE = "vllm/vllm-openai:v0.34.0"
MODEL_ID = "mistralai/Mistral-7B-Instruct-v0.3"
MODEL_REVISION = "c170c708c41dac9275d15a8fff4eca08d52bab71"
UV_VERSION = "0.7.13"


def sh(*args: str, cwd: Path = ROOT) -> str:
    return subprocess.run(args, cwd=cwd, check=True, capture_output=True, text=True).stdout.strip()


def results_repo(api: HfApi) -> str:
    return f"{api.whoami()['name']}/inferencelab-runs"


def build_bundle(sha: str) -> bytes:
    sh("./gradlew", "installDist", "-q", "--console=plain", cwd=ROOT / "gateway")
    archive = subprocess.run(
        ["git", "archive", "--format=tar", sha], cwd=ROOT, check=True, capture_output=True
    ).stdout
    buf = io.BytesIO()
    with tarfile.open(fileobj=buf, mode="w:gz") as out:
        with tarfile.open(fileobj=io.BytesIO(archive)) as src:
            for m in src.getmembers():
                out.addfile(m, src.extractfile(m) if m.isfile() else None)
        out.add(ROOT / "gateway/build/install/inferencelab-gateway", arcname="gateway-dist")
    return buf.getvalue()


def ensure_bundle(api: HfApi, repo: str, sha: str) -> str:
    path = f"bundles/{sha}.tar.gz"
    api.create_repo(repo, repo_type="dataset", private=True, exist_ok=True)
    if api.file_exists(repo, path, repo_type="dataset"):
        return path
    data = build_bundle(sha)
    print(f"uploading bundle {path} ({len(data) / 1e6:.1f} MB)")
    api.upload_file(
        path_or_fileobj=data,
        path_in_repo=path,
        repo_id=repo,
        repo_type="dataset",
        commit_message=f"bundle {sha[:8]}",
    )
    return path


def seconds(timeout: str) -> int:
    units = {"s": 1, "m": 60, "h": 3600}
    parts = re.findall(r"(\d+(?:\.\d+)?)([smh])", timeout)
    if not parts or "".join(n + u for n, u in parts) != timeout:
        return int(timeout)
    return int(sum(float(n) * units[u] for n, u in parts))


def bootstrap(repo: str, bundle: str, spec: str, run_id: str, extra: list[str], timeout_s: int) -> str:
    extra_args = " ".join(f"--bench-set {e}" for e in extra)
    return f"""set -euo pipefail
DEADLINE=$(( $(date +%s) + {timeout_s} - 600 ))
echo "[bootstrap] $(date -u) host=$(hostname)"; nvidia-smi --query-gpu=name,driver_version,memory.total --format=csv
mkdir -p /work && cd /work
python3 - <<'PY'
import tarfile
from huggingface_hub import hf_hub_download
p = hf_hub_download("{repo}", "{bundle}", repo_type="dataset")
tarfile.open(p).extractall("/work")
PY
(apt-get update -qq && DEBIAN_FRONTEND=noninteractive apt-get install -y -qq openjdk-21-jre-headless >/dev/null) \
  || {{ echo "[bootstrap] apt failed"; exit 3; }}
pip install -q uv=={UV_VERSION}
UV_PROJECT_ENVIRONMENT=/work/.venv uv sync -q --frozen --no-dev --python 3.12
export IL_TOKENIZER_PATH=/model/tokenizer.json IL_GIT_SHA=$(cat /work/.il_sha)
/work/.venv/bin/python /work/scripts/job_runner.py --spec {spec} --engine vllm --model-path /model \\
  --out /work/results --upload-repo {repo} --run-id {run_id} --deadline $DEADLINE {extra_args}
"""


def submit(a: argparse.Namespace) -> None:
    if sh("git", "status", "--porcelain"):
        sys.exit("refusing to submit: working tree has uncommitted changes (jobs run the committed tree)")
    sha = sh("git", "rev-parse", "HEAD")
    spec = yaml.safe_load((ROOT / a.spec).read_text())
    flavor = a.flavor or spec.get("flavor", "l4x1")
    run_id = f"{Path(a.spec).parent.name}-{time.strftime('%Y%m%d-%H%M%S')}-{sha[:7]}"
    api = HfApi()
    repo = results_repo(api)
    if a.dry_run:
        print(f"[dry-run] flavor={flavor} timeout={spec.get('timeout', '2h')} run_id={run_id} repo={repo}")
        print(
            bootstrap(
                repo, f"bundles/{sha}.tar.gz", a.spec, run_id, a.set or [], seconds(spec.get("timeout", "2h"))
            )
        )
        return
    bundle = ensure_bundle(api, repo, sha)
    job = api.run_job(
        image=VLLM_IMAGE,
        command=[
            "bash",
            "-c",
            f"echo {sha} > /tmp/sha; "
            + bootstrap(
                repo, bundle, a.spec, run_id, a.set or [], seconds(spec.get("timeout", "2h"))
            ).replace("export IL_TOKENIZER_PATH", "cp /tmp/sha /work/.il_sha; export IL_TOKENIZER_PATH"),
        ],
        secrets={"HF_TOKEN": get_token()},
        flavor=flavor,
        timeout=seconds(spec.get("timeout", "2h")),
        volumes=[Volume(type="model", source=MODEL_ID, mount_path="/model", revision=MODEL_REVISION)],
        labels={"project": "inferencelab", "experiment": Path(a.spec).parent.name},
    )
    rec = {
        "job_id": job.id,
        "run_id": run_id,
        "flavor": flavor,
        "sha": sha,
        "spec": a.spec,
        "submitted": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
        "url": getattr(job, "url", None),
    }
    with (ROOT / "experiments/jobs.jsonl").open("a") as f:
        f.write(json.dumps(rec) + "\n")
    print(json.dumps(rec, indent=2))


def main() -> None:
    ap = argparse.ArgumentParser()
    sub = ap.add_subparsers(dest="cmd", required=True)
    s = sub.add_parser("submit")
    s.add_argument("spec")
    s.add_argument("--flavor")
    s.add_argument("--dry-run", action="store_true")
    s.add_argument("--set", action="append", help="il-bench --set override applied to every run")
    for name in ("status", "logs"):
        sub.add_parser(name).add_argument("job_id")
    sub.add_parser("fetch").add_argument("run_id")
    sub.add_parser("list")
    a = ap.parse_args()
    api = HfApi()
    if a.cmd == "submit":
        submit(a)
    elif a.cmd == "status":
        j = api.inspect_job(job_id=a.job_id)
        print(j.status)
    elif a.cmd == "logs":
        for line in api.fetch_job_logs(job_id=a.job_id):
            print(line)
    elif a.cmd == "fetch":
        repo = results_repo(api)
        from huggingface_hub import snapshot_download

        p = snapshot_download(
            repo, repo_type="dataset", allow_patterns=[f"runs/{a.run_id}/*"], local_dir=ROOT / "runs/_hub"
        )
        src, dst = Path(p) / "runs" / a.run_id, ROOT / "runs" / a.run_id
        dst.parent.mkdir(exist_ok=True)
        if dst.exists() or dst.is_symlink():
            dst.unlink() if dst.is_symlink() else None
        if not dst.exists():
            dst.symlink_to(src)
        print(dst)
    elif a.cmd == "list":
        for j in api.list_jobs():
            if (getattr(j, "labels", None) or {}).get("project") == "inferencelab":
                print(j.id, j.status, getattr(j, "created_at", ""))


if __name__ == "__main__":
    main()
