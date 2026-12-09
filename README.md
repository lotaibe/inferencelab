# InferenceLab

I work on JVM performance: tuning services and working out what happens to latency when traffic
climbs. I wanted to know if what I know about overload carries over to LLM serving, where one
request can be 200 tokens or 8,000 and every token holds GPU memory. So I served Mistral-7B with
vLLM on one L4, wrote a gateway in Kotlin to sit in front of it, and replayed the same traffic
through different admission rules.


## Setup

- Engine: vLLM 0.34.0 serving `mistralai/Mistral-7B-Instruct-v0.3` at `c170c708`, bf16, on one L4.
- Gateway: Kotlin and Ktor, hexagonal, each request run as a saga. See [docs/architecture.md](docs/architecture.md).
- Harness: Python asyncio, open-loop load at fractions of measured capacity.
- Compute: Hugging Face Jobs. Spend is tracked in [experiments/BUDGET.md](experiments/BUDGET.md).

## Layout

```
gateway/        Kotlin gateway: domain, application (ports, saga), adapters
benchmark/      workloads, load runners, analysis
mockengine/     vLLM stand-in for tests: paged KV, chunked prefill, preemption
experiments/    one directory per experiment: hypothesis, harness config, job spec
observability/  Prometheus config, Grafana provisioning, generated dashboards
scripts/        job_runner.py, hfjobs.py, backfill_prometheus.py
docs/           findings, architecture, admission control, methodology, failure model, decisions
```

## Without a GPU

```bash
make setup
make test
make stack-mock
make rehearse
```

`make stack-mock` starts the mock engine, gateway, Prometheus and Grafana on
http://localhost:3000. `make rehearse` runs a whole job locally against the mock.

## On HF Jobs

```bash
uvx --from huggingface_hub hf auth login
uv run python scripts/hfjobs.py submit experiments/000_smoke/job.yaml
uv run python scripts/hfjobs.py logs <job_id>
uv run python scripts/hfjobs.py fetch <run_id>
uv run il-analyze summarize runs/<run_id>/direct
uv run python scripts/backfill_prometheus.py runs/<run_id> && docker compose --profile replay up
```

A job runs the committed tree: `git archive HEAD` plus the gateway build. Submitting with
uncommitted changes is refused. Every run writes a manifest with the git SHA, GPU, driver, vLLM
version and flags, model revision, harness config and seeds, and keeps raw per-request records
and raw `/metrics` scrapes.

## Policies

| Policy | `GATEWAY_POLICY` | Admits when |
|---|---|---|
| Unrestricted | `unrestricted` | always |
| Static concurrency | `concurrency` | fewer than N in flight |
| Token reservation | `token_budget` | reserved input + max output fits in B |
| KV blocks | `kv_budget` | same, rounded to engine blocks, B from the engine's KV size |
| Adaptive | `adaptive` | same, B adjusted from KV usage, preemptions and waiting |

Queue orderings are `fifo`, `sjf` and `backfill`. Users can be limited by a token bucket and a
concurrency cap. Everything is set through `GATEWAY_*` variables; see
[GatewayConfig.kt](gateway/src/main/kotlin/lab/inference/gateway/config/GatewayConfig.kt).
