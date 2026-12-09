# Decisions

| Date | Decision | Reason |
|---|---|---|
| 2026-12-09 | HF Jobs `l4x1` for GPU work | An L4 leaves about 6 GB for KV after weights, so KV pressure shows up at realistic concurrency. At $0.80/h the plan fits a $15 budget. |
| 2026-12-09 | vLLM pinned to 0.34.0 | 0.35.0 came out the day work started. 0.34.0 had been out for weeks. |
| 2026-12-09 | Model pinned to `c170c708` | Reproducibility. Not gated at this revision. |
| 2026-12-09 | Kotlin 2.2.20, Ktor 3.3.0, Gradle 8.14.3 | Stable releases. A newer major adds risk and nothing the study needs. |
| 2026-12-09 | Ktor and coroutines, not Spring | Streaming and cancellation are native to coroutines. |
| 2026-12-09 | Hexagonal gateway | Admission logic is tested without HTTP or vLLM. The engine, tokenizer and metrics backends are adapters behind ports. |
| 2026-12-09 | Each request runs as a saga | Quota charge and capacity lease each register a compensation, so every failure path, including adapter bugs and cancellation, undoes exactly what was done. |
| 2026-12-09 | Config from `GATEWAY_*` variables | The job runner sets thresholds per run. The effective config is saved with each run. |
| 2026-12-09 | Python mock engine as a test double | Lets the gateway and harness be built and fault-tested without a GPU. It models paged KV, chunked prefill and recompute preemption. Its numbers are never reported. |
| 2026-12-09 | Every request goes through the queue | The ordering is the only thing that decides who runs next, so arrivals cannot jump a FIFO queue. |
| 2026-12-09 | An idle gateway always admits one request | A shrinking budget cannot strand a large request. vLLM enforces the context limit. |
| 2026-12-09 | Cancel the handler when the Netty channel closes | Without it a client that leaves while queued keeps its place and is later admitted, wasting a prefill. |
| 2026-12-09 | Force `include_usage` upstream, strip it if the client did not ask | Quota settles on real usage and the client sees an unchanged response. |
| 2026-12-09 | Reject `n > 1`, `best_of > 1` and batched prompts | Keeps one reservation per engine sequence. |
| 2026-12-09 | `ignore_eos` in workloads | Exact decode load. The optimism this adds is listed as a threat to validity. |
| 2026-12-09 | Seeded word prompts and prefix caching off | Two separate guards against prefix-cache effects. |
| 2026-12-09 | Rates as fractions of measured capacity, shared across compared policies | One config works on any GPU, and policies see equal offered load. |
| 2026-12-09 | Budgets written as `kv*f` | Budgets follow the engine's real KV size, not a number tuned for one machine. |
| 2026-12-09 | Raw `/metrics` text scraped every second and backfilled into Prometheus later | HF Jobs has no live Prometheus. Raw text keeps every metric. |
| 2026-12-09 | Results in a private HF dataset, not git | Raw data is large. The repo keeps configs, analysis and conclusions. |
| 2026-12-09 | KV block size read from the engine | The smoke run showed 64-token blocks on vLLM 0.34.0, not the 16 assumed. |
| 2026-12-09 | Hard $15 GPU budget, tracked in experiments/BUDGET.md | Personal budget. Job timeouts cap each job's cost. |
