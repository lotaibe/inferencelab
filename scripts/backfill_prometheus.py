from __future__ import annotations

import argparse
import csv
import shutil
import subprocess
import sys
from collections import defaultdict
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from benchmark import promtext
from benchmark.runners.scrape import read_scrapes

PROM_IMAGE = "prom/prometheus:v3.15.1"


def _lbl(d: dict[str, str]) -> str:
    if not d:
        return ""
    inner = ",".join(f'{k}="{v}"' for k, v in sorted(d.items()))
    return "{" + inner + "}"


def collect(run_dirs: list[Path]) -> dict[str, list[tuple[str, float, float]]]:
    fams: dict[str, list[tuple[str, float, float]]] = defaultdict(list)
    for run in run_dirs:
        for sc in sorted(run.rglob("scrapes.jsonl.gz")):
            point = sc.parent
            extra = {"point": point.name, "run": str(point.parent.relative_to(run.parent))}
            for s in read_scrapes(str(sc)):
                for name, labels, v in promtext.parse(s["text"]):
                    if name.endswith("_created"):
                        continue
                    fams[name].append((_lbl({**labels, **extra, "job": s["target"]}), s["t"], v))
        for gpu in run.rglob("gpu.csv"):
            lbl = _lbl({"run": str(gpu.parent.relative_to(run.parent)), "job": "gpu"})
            for row in csv.DictReader(gpu.open()):
                try:
                    t = float(row["t"])
                    fams["il_gpu_utilization_percent"].append((lbl, t, float(row["util"])))
                    fams["il_gpu_memory_used_bytes"].append(
                        (lbl, t, float(row["mem_used_mib"]) * 1024 * 1024)
                    )
                except (KeyError, ValueError):
                    continue
    return fams


def write_openmetrics(fams, path: Path) -> int:
    n = 0
    with path.open("w") as f:
        for name in sorted(fams):
            f.write(f"# TYPE {name} unknown\n")
            for lbl, t, v in sorted(fams[name], key=lambda x: (x[0], x[1])):
                f.write(f"{name}{lbl} {v} {t:.3f}\n")
                n += 1
        f.write("# EOF\n")
    return n


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("runs", nargs="+")
    ap.add_argument("--tsdb", default="runs/_tsdb")
    a = ap.parse_args()
    tsdb = Path(a.tsdb).resolve()
    tsdb.mkdir(parents=True, exist_ok=True)
    om = tsdb.parent / "_backfill.om"
    n = write_openmetrics(collect([Path(r) for r in a.runs]), om)
    print(f"wrote {n} samples to {om}")
    if not shutil.which("docker"):
        print(
            "docker not found; run promtool yourself:\n"
            f"  promtool tsdb create-blocks-from openmetrics {om} {tsdb}"
        )
        return
    subprocess.run(
        [
            "docker",
            "run",
            "--rm",
            "-v",
            f"{om.parent}:/data",
            "--entrypoint",
            "promtool",
            PROM_IMAGE,
            "tsdb",
            "create-blocks-from",
            "openmetrics",
            f"/data/{om.name}",
            f"/data/{tsdb.name}",
        ],
        check=True,
    )
    print(f"blocks written to {tsdb}; start: docker compose --profile replay up")


if __name__ == "__main__":
    main()
