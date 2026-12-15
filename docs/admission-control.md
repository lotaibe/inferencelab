# Admission control

## Model

A request reserves `D = P + G`, its estimated prompt tokens plus its `max_tokens`. A budget
policy admits it when the active reservations plus `D` fit in the budget `B`.

An idle gateway always admits one request, even one larger than `B`. Otherwise a shrinking
budget could strand large requests. Requests longer than the model's context are rejected by
vLLM with a 400, which the gateway passes through.

## What a token costs

A token is not a fixed amount of memory or compute.

- KV memory per token is `2 · layers · kv_heads · head_dim · bytes`. For Mistral-7B in bf16 that
  is `2 · 32 · 8 · 128 · 2 = 128 KiB`.
- vLLM allocates KV in blocks. On v0.34.0 with this model the block size is 64 tokens. The smoke
  run measured 696 blocks, 44,544 tokens, on an L4 at 0.90 memory utilisation.
- A request's KV grows from `P` to `P + G` as it decodes. Reserving the peak over-protects by an
  amount that depends on how long requests sit near their peak.
- Prefill is compute-bound and decode is bandwidth-bound. A token budget weights them the same,
  which is wrong for both.
- vLLM already queues and preempts on its own. The gateway sees one global KV usage gauge, not
  per-request block ownership.

Each policy is a guess at which proxy tracks the engine best. The experiments test them.

## Policies

| Policy | Cost of a request | Budget | Question |
|---|---|---|---|
| unrestricted | none | none | how far does vLLM's scheduler get alone? |
| concurrency | 1 | N | is a request count enough? |
| token_budget | P + G | static B | does peak-token reservation track KV pressure? |
| kv_budget | P + G rounded up to the engine block size | fraction of the engine's KV size | is the engine's own KV size the right budget? |
| adaptive | P + G | B(t) from engine signals | does closing the loop beat any static budget? |

`kv_budget` reads `num_gpu_blocks` and `block_size` from `vllm:cache_config_info`.

## Shared prefixes

With prefix caching, vLLM keeps one copy of a cached block however many running requests read it.
With `GATEWAY_SHARE_PREFIXES`, a chat request marks a boundary after each message, keyed by a hash
of every message up to it. The whole blocks between boundaries are charged once, when the first
admitted request holds them, and freed when the last one leaves. A request with a system message
shares nothing: Mistral's template moves that message into the last user turn.

## Tasks

An agent task is a run of requests with the same `X-Task-Id`. With `GATEWAY_ADMIT_TASKS`, only a
task's first request can be queued or refused for capacity. Later requests skip the queue and the
budget check, because refusing one throws away the work the task has already done. They can go
over the budget; vLLM's own scheduler covers the overshoot.

When a request finishes, the task keeps its reservation until the next request replaces it, so a
new task cannot take the room an admitted one needs for its next step. A task with nothing running
for `GATEWAY_TASK_IDLE_MS` gives it up. A request that opens a task must also leave
`GATEWAY_TASK_HEADROOM` of the budget free, since admitted tasks grow as their history does.

## Adaptive controller

- EWMA (alpha 0.3) of KV usage and waiting count; preemption rate from counter deltas.
- Decrease: multiply by 0.7 when KV usage is above 0.90, preemptions exceed 0.2/s, or more than
  2 requests wait. At most one decrease per 2 s.
- Increase: add a fixed step when KV usage is below 0.70, nothing is preempted or waiting, and at
  least 80% of the budget is reserved. Without the last condition an idle system would raise the
  budget with no evidence it is safe.
- Between 0.70 and 0.90 the budget holds.
- When metrics go stale the budget drops to `safeModeBudget` or lower. Losing visibility never
  increases admission.

All thresholds are `GATEWAY_ADAPTIVE_*` variables. Experiment 005 decides whether this is worth
its complexity.

## Queue

The queue is bounded by length (`QUEUE_MAX_LENGTH`) and by wait (`QUEUE_MAX_WAIT_MS`). A request
that waits too long gets a 503 `queue_timeout`. A length of 0 disables queueing.

| Ordering | Picks | Risk |
|---|---|---|
| fifo | the head only | head-of-line blocking behind a large request |
| sjf | the smallest eligible request | large requests starve |
| backfill | the head if it fits, else the first later request that fits | the head can be passed at most `maxBypass` times |

A user at their concurrency cap is skipped and never blocks other users.

## Per-user limits

Each user has a token bucket refilled at `tokensPerMinute` with one minute of burst. A request is
charged its full reservation on arrival, and the unused part is refunded when it finishes. Users
can also be capped on concurrent requests. User IDs never appear in metric labels.
