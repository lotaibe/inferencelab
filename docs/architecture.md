# Architecture

## Components

![Run pipeline](img/pipeline.svg)

The harness generates load and records client timings. The gateway decides when a request may
reach vLLM. vLLM serves Mistral-7B. On a GPU job the harness scrapes both `/metrics` endpoints
itself; the local stack adds Prometheus and Grafana over the same metrics.

## Gateway layout

The gateway is hexagonal. The domain and application layers have no Ktor, Netty or HTTP client
imports; adapters implement the ports.

![Gateway layout](img/gateway.svg)

```
domain/                 pure logic, no I/O
  capacity/             CapacityPolicy, Unrestricted, ConcurrencyLimit, TokenBudget, AdaptiveBudget
  queue/                AdmissionQueue with FIFO, SJF and backfill ordering
  quota/                TokenQuota, a per-user token bucket
application/
  port/                 CompletionUseCase, ResponseSink, InferenceEngine, EngineTelemetry,
                        TokenCounter, GatewayMetrics
  service/              CompletionService (the saga), DemandEstimator, AdmissionController,
                        CapacityTuner, PressureMonitor, Saga
adapter/
  inbound/http/         Ktor routes, request parsing, KtorResponseSink, disconnect handling
  outbound/vllm/        VllmEngine (streaming proxy), VllmTelemetry (/metrics)
  outbound/tokenizer/   HuggingFace tokenizer.json via DJL, chars-per-token heuristic
  outbound/metrics/     Micrometer Prometheus registry
config/                 GatewayConfig from GATEWAY_* environment variables
Gateway.kt              composition root
```

## Request saga

`CompletionService.complete` runs each request as a saga. Each step registers a compensation, and
any failure or cancellation runs the registered compensations in reverse.

| Step | Action | Compensation |
|---|---|---|
| 1 | charge the user's token quota | refund the unused part |
| 2 | acquire a capacity lease (may queue) | release the lease |
| 3 | stream the response from vLLM | none; closing the connection makes vLLM abort |
| 4 | settle | refund unused quota, release the lease, commit |

The quota refund is computed from what was actually produced: the usage vLLM reported, or the
prompt estimate plus streamed chunks when the request was cut short. Every request ends with
one `Outcome`, which is counted and logged once.

## Admission

`AdmissionController.acquire` puts every request through the queue so the ordering alone decides
who runs next. State sits behind one monitor and no critical section suspends. The result is a
`Lease` or a rejection. Overload gets a 503 with `Retry-After`, and per-user limits get a 429.
`Lease.release` is idempotent; a second call is counted in
`gateway_reservation_double_release_total` and otherwise ignored.

## Cancellation

Netty does not cancel a handler that is not writing, and a queued request writes nothing.
`cancelOnDisconnect` listens on the channel's close future and cancels the handler's job. A
queued request then leaves the queue and its quota is refunded. A request in flight drops its
upstream connection, which makes vLLM abort it and free its KV blocks. The integration tests
check both against the mock engine. The second is not yet checked on real vLLM.

## Engine telemetry

`PressureMonitor` polls vLLM `/metrics` every 500 ms through the `EngineTelemetry` port. It reads
KV usage, running and waiting counts, preemptions, and `cache_config_info` for the KV size and
block size. Signals older than `staleAfterMs` are stale. `CapacityTuner` turns each reading into
budget changes: `kv_budget` follows the engine's KV size, and the adaptive budget moves with
pressure. vLLM's scheduler stays the authority on capacity; the gateway only observes it.

## Single instance

Admission state is in memory. A restart starts empty, and the old process's upstream
connections close with it, so vLLM aborts its requests and there is nothing to recover. Running
several replicas would need a shared or partitioned budget. That is out of scope.
