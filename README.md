# InferenceLab

I work on JVM performance: tuning services and working out what happens to latency when traffic
climbs. I wanted to know if what I know about overload carries over to LLM serving, where one
request can be 200 tokens or 8,000 and every token holds GPU memory. So I served Mistral-7B with
vLLM on one L4, wrote a gateway in Kotlin to sit in front of it, and replayed the same traffic
through different admission rules.

The write-up with interactive figures: [What happens when you push an LLM server past its limit](https://huggingface.co/spaces/Loibe/llm-overload).

## What I found

Goodput is requests per second that got a first token within 5 s and kept up at 150 ms per token
after that. Mixed workload of chat, RAG, long generation and 8k-token contexts:

| Offered load (req/s) | 0.6 | 0.9 | 1.2 | 1.5 |
|---|---|---|---|---|
| vLLM alone | 0.48 | 0.56 | 0.36 | 0.20 |
| Gateway, concurrency cap 16 | 0.33 | 0.10 | 0.10 | 0.09 |
| Gateway, token budget, first come first served | 0.47 | 0.40 | 0.35 | 0.24 |
| Gateway, token budget, shortest first | 0.47 | 0.53 | 0.70 | 0.86 |

- Past about 0.9 req/s vLLM accepts everything and serves less on time. At 1.5 req/s a quarter
  of requests meet the target.
- A concurrency limit, the usual first tool, is the wrong one. It counts a chat reply and an
  8k-token document the same. The same limit inside vLLM (`--max-num-seqs`) does no better.
- Budgeting by tokens and admitting smallest first gives 4.4 times the goodput at 1.5 req/s.
  The price is that large-context requests get refused instead of served late.
- vLLM's own priority scheduler, ordering by the same key, gets 3 times. It fills the KV cache,
  so tokens come out slower, and it starves large requests rather than refusing them.

Agent sessions with prefix caching on, where every session opens with the same 2,000-token
preamble and each turn re-sends the history. Offered load as a multiple of capacity (1.17 req/s):

| Offered load | 1.0x | 1.5x | 2.0x |
|---|---|---|---|
| vLLM alone | 0.78 | 0.18 | 0.12 |
| Gateway, shortest first, every prompt charged in full | 0.36 | 0.41 | 0.45 |
| Gateway, shortest first, shared prefix charged once | 0.75 | 0.76 | 0.85 |

- Charging each request its whole prompt counts the shared preamble once per request, while
  vLLM holds one copy. The gateway reserved about 80% of the cache while vLLM used 35%, and
  lost to vLLM even at capacity.
- Charging the shared blocks once roughly doubles that. It is level with vLLM at capacity and
  gives 4 to 7 times what vLLM manages alone past it.
- Mistral's chat template moves the system prompt to the end of the conversation, so on this
  model a system prompt is never cached.

Agents that wait for each reply and give up when refused. A task is on time when every turn
met the target. Tasks on time per minute:

| Offered load | 1.0x | 1.5x | 2.0x |
|---|---|---|---|
| vLLM alone | 0.5 | 0 | 0 |
| Gateway, each turn admitted on its own | 0.75 | 0 | 0 |
| Gateway, a task admitted once at its first turn | 5.0 | 5.1 | 5.0 |

- Admitting each turn on its own refuses tasks halfway: 30 of 83 at 2.0x, and two thirds of the
  tokens generated went to tasks that never finished.
- Admitting the task once refuses only first turns and keeps its reservation between turns. That
  holds fewer requests in flight, so tokens come out at 90 ms instead of on the 150 ms line, and
  keeps the task's prefix cached.

Details, including what went wrong along the way, are in [docs/findings.md](docs/findings.md).

## Setup

- Engine: vLLM 0.34.0 serving `mistralai/Mistral-7B-Instruct-v0.3` at `c170c708`, bf16, on one L4.
- Gateway: Kotlin and Ktor, hexagonal, each request run as a saga. See [docs/architecture.md](docs/architecture.md).
- Harness: Python asyncio, open-loop load at fractions of measured capacity.
- Compute: Hugging Face Jobs. Spend is tracked in [experiments/BUDGET.md](experiments/BUDGET.md).

## How it works

![Run pipeline](docs/img/pipeline.svg)

A run starts from a clean commit. `hfjobs.py` stores the code at that commit in a private dataset and
submits the job. On the L4, `job_runner.py` starts vLLM, the gateway and `il-bench`, and uploads each
run's results as soon as it finishes. `il-bench` sends open-loop load to the gateway, or straight to
vLLM for the baseline, and scrapes both `/metrics` endpoints. `il-analyze` turns the runs into the
tables in the findings and the data behind the explainer.

![Gateway layout](docs/img/gateway.svg)

The gateway is hexagonal. Capacity policies, the admission queue and quotas are domain code with no
I/O. `CompletionService` runs each request as a saga: charge quota, take a lease, generate, settle,
and undo the finished steps in reverse when one fails. vLLM, the tokenizer and metrics sit behind
ports. `PressureMonitor` polls vLLM's metrics and `CapacityTuner` moves the KV budget with them.
More in [docs/architecture.md](docs/architecture.md).

## Layout

```
gateway/        Kotlin gateway: domain, application (ports, saga), adapters
benchmark/      workloads, load runners, analysis
mockengine/     vLLM stand-in for tests: paged KV, chunked prefill, preemption
experiments/    one directory per experiment: hypothesis, harness config, job spec
observability/  Prometheus config, Grafana provisioning, generated dashboards
scripts/        job_runner.py, hfjobs.py, backfill_prometheus.py, explainer and diagram builders
docs/           findings, architecture, admission control, methodology, failure model, decisions
                explainer/ is the write-up page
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
