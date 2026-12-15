# Findings

Numbers from the mock engine are never reported here.

## SLO

Frozen after 001, before any policy run:

- TTFT at most 5 s. An 8k-token prompt takes about 2.8 s to prefill on an idle L4, so a tighter
  target would fail `context_heavy` with no load at all.
- TPOT at most 150 ms, about twice the unloaded median of 63 to 70 ms.

Goodput is requests per second that meet both. SLO attainment divides them by offered requests.

## 010 task admission, 2026-12-15

Run `010_task_admission-20261215-030818-964c1cd`, about 2,750 s. `agent_tasks`: 009's sessions,
each turn sent 5 s after the previous reply, a refused session stops, and turns still running
90 s after the last session starts are cancelled. Capacity is 009's 1.17 req/s. Both gateways are
009's best, KV-block budget with SJF and shared prefixes; `gw-tasks` adds
`GATEWAY_ADMIT_TASKS=true` with no headroom. A session is on time when every turn succeeded and
met the SLO.

| | 1.0x | 1.5x | 2.0x |
|---|---|---|---|
| sessions started | 36 | 61 | 83 |
| on time: direct, per-turn, tasks | 2, 3, 20 | 0, 0, 20 | 0, 0, 20 |
| finished: direct, per-turn, tasks | 11, 19, 26 | 13, 17, 31 | 4, 13, 30 |
| refused after turn 0: per-turn, tasks | 10, 0 | 15, 0 | 30, 0 |
| tokens spent on unfinished sessions: direct, per-turn, tasks | 57%, 33%, 4% | 65%, 60%, 3% | 91%, 68%, 9% |
| goodput: direct, per-turn, tasks | 0.154, 0.296, 0.500 | 0.087, 0.192, 0.535 | 0.067, 0.092, 0.546 |

- Admitting a task once finishes about 5 tasks a minute on time at every load, where per-turn
  admission and vLLM alone finish almost none past capacity. No run preempted except `direct`,
  5 to 6 times a point.
- Per-turn admission breaks the sessions it lets in: 10, 15 and 30 sessions were refused after
  their first turn, and most of the tokens it generated went to sessions that never finished.
  Task admission refused only first turns. What it still wastes is sessions cut off at the run's
  deadline.
- Refusals are not the whole gap: TPOT is the rest. Per-turn admission ran 12 to 17 requests at once
  and sat at median TPOT of 142 to 163 ms, on the 150 ms line, so a finished session usually had
  one slow turn. Task admission holds an idle task's reservation, so it ran 7 to 9 at once and
  median TPOT stayed at 86 to 92 ms. Output tokens per second were within 4% of per-turn's.
- Held tasks keep their prefixes in vLLM's cache. Cache hit rate was 0.80 to 0.85 against 0.50
  to 0.58 for per-turn, and median TTFT 0.36 to 0.40 s against 1.6 to 2.3 s.
- The hold costs capacity. The gateway reserved 72% to 87% of the cache while vLLM used 47% to
  60%: the gap is idle tasks between turns. TTFT p99 of 15 to 17 s is first turns waiting in the
  queue for a task to finish, up to the 20 s limit.
- 1.0x is already overloaded for this workload. Capacity was measured on 009's request stream,
  and `direct` at 1.0x had 6 requests waiting on average and median TPOT of 148 ms.

## 009 shared-prefix admission, 2026-12-12

`agent_sessions` with prefix caching on: every session opens with the same 2,000-token preamble,
then its own document, then 3 to 6 turns 5 s apart, each re-sending the whole history. `direct`
is from `009_shared_prefix-20261212-022127-37e4272` (about 1,700 s billed, cancelled after
`direct` because its overload points took up to 5 minutes each to drain). Both gateway runs are
from `009_shared_prefix-20261212-025105-f753f9a` (1,556 s), with the same flags and the capacity
`direct` measured, 1.17 req/s. The two gateway runs are KV-block budget with SJF and differ only
in `GATEWAY_SHARE_PREFIXES`. The sharing run's 2.5x point hit the job deadline. Goodput in req/s:

| Setup | 1.0x | 1.5x | 2.0x | 2.5x |
|---|---|---|---|---|
| direct (vLLM, prefix caching on) | 0.783 | 0.182 | 0.115 | 0.031 |
| gateway, full charge | 0.357 | 0.412 | 0.454 | 0.385 |
| gateway, shared prefix charged once | 0.725 | 0.813 | 0.750 | |

- Charging every request its whole prompt over-reserves badly when prompts share a prefix. The
  full-charge gateway reserved about 80% of the KV cache while vLLM used about 35%, and refused
  50 of 134 requests at capacity, where vLLM alone served all of them. 002's best policy loses
  to vLLM on this workload.
- Charging a shared prefix once doubles goodput at 1.0x and 1.5x and is 1.65 times higher at
  2.0x. The tokens it avoided charging twice averaged 41,000 to 46,000, about the size of the
  whole cache.
- Past capacity the sharing gateway does what 002's SJF did: 4.5 times vLLM's goodput at 1.5x
  and 6.5 times at 2.0x, no preemptions, and median TTFT of 1.2 to 1.7 s against 47 to 100 s.
- At capacity vLLM alone still wins, 0.783 against 0.725. The gateway's estimate sat near 78% of
  the cache while vLLM used about 57%. Output reservation does not explain that: the load
  generator sets `max_tokens` to the exact output length, so almost nothing is over-reserved. The
  ledger did not share a request's last message. Turn 0 ends with the session's whole document,
  and turns overlap, so turn 1 was charged for that document again. Replaying the run's request
  timelines (`scripts/replay_prefix_charge.py`) with the last message shared reserves 64%, 67% and
  73% of the cache at 1.0x, 1.5x and 2.0x, against 80%, 80% and 88% without and 59%, 62% and 69%
  in use. The replay lands within 3 points of what the gateway and vLLM reported. The ledger now
  shares the last message; the rerun below measures it.
- The cache works as the ledger assumes. Every first turn found exactly 1,984 tokens cached, the
  preamble rounded down to 64-token blocks, which is what the gateway charges once. Later turns
  found 94% of their prompt cached and, at capacity, reached their first token in 0.5 s against
  1.6 s for first turns. That is prefill saved, not KV: a turn that reuses the previous turn's
  blocks holds them again while it runs.
- Both gateways refuse turns of sessions they already admitted. At 1.5x, 80 of the sharing
  run's 87 refusals hit turn 1 or later. An agent would lose a task halfway through, which
  per-request admission cannot see.
- Mistral's chat template moves a system message into the last user turn, so on this model a
  system prompt is never a cached prefix. The workload sends the preamble as a user message. The
  gateway shares nothing for a request that has a system message.

Rerun with the last message shared, 2026-12-13, from
`009_shared_prefix-20261213-214945-85e421b` (1,155 s). It repeats the sharing run on the same
seeds, with `direct` at 1.0x on the same GPU:

| | 1.0x | 1.5x | 2.0x |
|---|---|---|---|
| direct, goodput | 0.762 | | |
| gateway, last message shared, goodput | 0.748 | 0.760 | 0.845 |
| same, before the change | 0.725 | 0.813 | 0.750 |
| requests refused, before and after | 13, 0 | 87, 72 | 114, 94 |
| KV reserved, then used, after | 69%, 64% | 72%, 67% | 84%, 77% |

- The estimate now sits 5 to 7 points above what vLLM uses, against 18 to 21 before. The gateway
  admits more: at capacity it refused nothing, and there were still no preemptions at any load.
- At capacity the gateway and vLLM alone are level: 113 and 115 of 134 requests on time. `direct`
  moved from 0.783 to 0.762 between its own two runs, so a gap of 0.014 says nothing. The gateway
  has the longer tail, TTFT p95 of 9.6 s against 6.3 s, and vLLM preempted 8 times.
- Past capacity there is no clear goodput gain: down at 1.5x, up at 2.0x, one run each. The extra
  requests finish, 162 against 147 and 172 against 152, but tokens come slower. Median TPOT at
  1.5x rose from 123 to 131 ms, and 12 requests missed the 150 ms target where none had.
- It still breaks sessions past capacity: 66 of 72 refusals at 1.5x hit turn 1 or later.

## 008 engine priority, 2026-12-11

Run `008_engine_priority-20261211-152623-6248934`, about 1,090 s. 002's traffic replayed on vLLM
with `--scheduling-policy priority`, no gateway. Each request's priority is its prompt plus max
output tokens, the key the gateway's SJF orders by. Goodput in req/s:

| Setup | 0.6 | 0.9 | 1.2 | 1.5 |
|---|---|---|---|---|
| direct (vLLM default) | 0.478 | 0.562 | 0.362 | 0.197 |
| vLLM priority | 0.478 | 0.556 | 0.564 | 0.588 |
| gateway token 1.0 SJF | 0.472 | 0.533 | 0.700 | 0.861 |

- Ordering inside vLLM gets most of the way: 3.0 times direct at 1.5 req/s, with no gateway.
  Below the knee it matches direct and is slightly ahead of the gateway.
- The rest of the gap is decode speed, not queueing. At 1.5 req/s no chat missed the 5 s TTFT
  target under either setup. Under vLLM priority, 39 of 125 chats missed the 150 ms TPOT target,
  with median TPOT at 143 ms; under the gateway 2 did, at 109 ms. vLLM keeps admitting until KV
  is full (peak 1.00 against 0.87), so every decode step is shared by more and larger requests.
- vLLM never refuses, so the largest requests are starved instead: 0 of 9 `context_heavy`
  requests met the SLO at 1.5 req/s and engine queue time p99 reached 127 s. The gateway refused
  6 of them after a bounded wait.
- Priority preempts the largest running request first. Preemptions fell from 39 to 9 at
  1.5 req/s.
- It serves the middle of the mix better than the gateway. At 1.5 req/s, `rag` met the SLO 22 of
  32 times against 19, and `generation` 22 of 22 against 21.

So the gateway's ordering can move into vLLM. What vLLM cannot do is hold the batch below the
point where every token slows down, or tell a client early that it will not be served.

## 007 engine scheduler, 2026-12-09

Run `007_engine_scheduler-20261209-222610-3fa1c2c`, 2,371 s billed. 002's traffic replayed on
vLLM with `--max-num-seqs` at 16 and 32, no gateway. Running sequences peaked at exactly 16 and
32. Goodput in req/s, with 002's runs for comparison:

| Setup | 0.6 | 0.9 | 1.2 | 1.5 |
|---|---|---|---|---|
| direct (vLLM default) | 0.478 | 0.562 | 0.362 | 0.197 |
| vLLM max-num-seqs 16 | 0.340 | 0.094 | 0.075 | 0.055 |
| gateway concurrency 16 | 0.333 | 0.104 | 0.097 | 0.087 |
| vLLM max-num-seqs 32 | 0.477 | 0.562 | 0.293 | 0.184 |
| gateway concurrency 32 | 0.477 | 0.561 | 0.299 | 0.228 |
| gateway token 1.0 SJF (002 rerun) | 0.472 | 0.533 | 0.700 | 0.861 |

- A count cap gives the same goodput inside the engine as in the gateway. Where it sits does
  not matter; what it measures does.
- The difference is in what late requests get. The engine queue has no bound: at 1.5 req/s with
  16 sequences, p99 TTFT is 136 s and 102 requests wait at once. The gateway refuses after 20 s.
- Cap 16 removes preemption and still loses, because it leaves KV idle while small requests
  queue. Preemption is not what limits goodput here.
- Neither setting comes near SJF, because vLLM's default scheduler is first come, first served.
  Its gain is from ordering, which the engine flags tested here do not provide. 008 tests
  vLLM's own priority scheduling.

## 002 policy comparison, 2026-12-09

Heterogeneous mix, same seed for every policy, at 0.6, 0.9, 1.2 and 1.5 req/s (capacity fixed
at 0.6). Direct and the concurrency caps are from `002_policy_comparison-20261209-182404-2c0f47e`
(6,934 s billed). The token and KV policies are from `002_policy_comparison-20261209-233015-e8839e8`
(3,957 s billed), rerun because the first run's gateway estimated prompts with a 4 characters per
token fallback, 1.9 times too high. With the real tokenizer the estimate is within 1%. Goodput in
req/s:

| Policy | 0.6 | 0.9 | 1.2 | 1.5 |
|---|---|---|---|---|
| direct | 0.478 | 0.562 | 0.362 | 0.197 |
| token 1.0 FIFO | 0.471 | 0.402 | 0.354 | 0.242 |
| token 1.0 backfill | 0.471 | 0.504 | 0.708 | 0.796 |
| token 1.0 SJF | 0.472 | 0.533 | 0.700 | 0.861 |
| KV blocks 0.95 | 0.420 | 0.358 | 0.322 | 0.232 |
| concurrency 16 | 0.333 | 0.104 | 0.097 | 0.087 |
| concurrency 32 | 0.477 | 0.561 | 0.299 | 0.228 |

- Ordering decides the result. Past the knee SJF gives 4.4 times the goodput of direct (0.861
  against 0.197 at 1.5 req/s), with p50 TTFT at 0.5 s against 21.6 s. Backfill gets most of
  the way, 0.796.
- FIFO barely helps. It costs goodput at 0.9 req/s, ties at 1.2 and gains a little at 1.5. One
  large request waiting for room holds back the small ones behind it that would fit.
- Below the knee the gateway costs nothing: every token policy is within one request of direct
  at 0.6 req/s. The low-load penalty in the first run came from the inflated estimate.
- SJF wins by refusing large prompts. At 1.5 req/s it refused 6 of 9 `context_heavy` requests
  and met the SLO for 123 of 125 chats; direct met it for 25 chats and 2 `context_heavy`. At
  0.9 req/s it met the SLO for 16 of 19 `rag` requests against 19 for direct.
- Reserving peak KV keeps the engine out of preemption: KV usage peaked at 0.87 to 0.90 under
  the token policies against 1.00 for direct, and nothing was preempted.
- Rounding to 64-token blocks at 95% of the cache admits less than token 1.0 and loses at every
  load. The rounding is real cost; the 5% margin is not needed.
- A concurrency cap that is safe for large requests starves small ones: cap 16 refused 47% at
  1.5 req/s and lost goodput from 0.9 req/s up. Cap 32 behaves like direct, with two connection
  resets at 1.5 req/s that are not explained yet.

001's gateway overhead was measured with the fallback tokenizer, which is cheaper than real
tokenization, so that number is a lower bound.

## 001 baseline, 2026-12-09

Run `001_unrestricted_baseline-20261209-144111-62f1397`, L4, 10,027 s billed, $2.23. vLLM alone,
open-loop Poisson, 90 s per point. Load is given as a fraction of a closed-loop probe at 64
concurrent requests.

| Profile | Probe capacity (req/s) | Knee | p99 TTFT before and after | Goodput before and after (req/s) |
|---|---|---|---|---|
| short_chat 128/128 | 5.61 | 1.0 to 1.3 | 0.52 s to 2.9 s | 5.59 to 2.28 |
| long_prompt 4096/128 | 0.43 | 0.75 to 1.0 | 4.8 s to 15.8 s | 0.32 to 0.06 |
| long_generation 128/1024 | 0.50 | none up to 1.3 | 0.31 s at 1.3 | 0.42 at 1.3, all within SLO |
| balanced 1024/512 | 0.50 | 1.0 to 1.3 | 0.81 s to 30.6 s | 0.41 to 0.23 |
| context_heavy 8192/256 | 0.15 | 0.75 to 1.0 | 4.3 s to 22.8 s | 0.10 to 0.05 |
| heterogeneous | 0.62 | none up to 1.3 | 3.9 s at 1.3 | 0.54 at 1.3, 99% attainment |

### Past the knee, goodput falls

Offering more load lowers the work done within the SLO. For short_chat, 30% more load cut goodput
by 59% and attainment from 100% to 33%. Every request still completed: vLLM never rejects, it
makes everyone late. This is the case for admission control. Holding load at the knee and
rejecting the excess would have kept goodput near its peak. 002 tests that.

### What causes each cliff

The engine metrics separate two mechanisms.

- KV exhaustion with preemption: short_chat and balanced. At their knees KV usage reached 100%,
  vLLM preempted 42 and 22 requests, and engine queue time p99 rose to 2.3 s and 32.9 s.
- Queueing behind a full KV cache, with no preemption: long_prompt and context_heavy. KV usage
  stopped at 95%, where vLLM stops admitting new sequences. Preemptions stayed at 0 while the
  waiting queue grew to 19 and 8, and engine queue time p99 tracked TTFT p99 (47 s and 58 s).

Prefill sets the floor, not the cliff. Unloaded TTFT is 1.4 s for 4k prompts and 2.8 s for 8k.
The growth on top of that is time spent waiting for KV space.

### Probe artefacts

- The capacity probe under-counts long requests. It counts completions in a 60 s window, and
  long_generation requests take 60 to 80 s, so few finish inside it. The probe's output rate
  was 509 tokens/s, higher than any open-loop point. The engine was not thrashing; the measure
  was wrong. An earlier note in this project that overcommit lowered throughput is withdrawn.
- Probes of the same mix disagree. The two heterogeneous probes in this job measured 0.62 and
  0.91 req/s. 002 and 005 therefore use a fixed rate instead of probing.

### Gateway overhead

At identical offered load on short_chat, the gateway in unrestricted mode changed TTFT p50 by
-2 to +1 ms and p99 by -9 to +11 ms, within run-to-run noise. Its admission decision took
0.02 to 0.04 ms at the median. The heterogeneous pair is not comparable because the two runs
probed different capacities.

### Closed loop hides overload

Closed loop at 64 concurrent short_chat requests gave 705 tokens/s and p99 TTFT 2.7 s, but it
cannot queue more than 64, so it never shows the cliff that open loop hits at 1.3.

### Limits of this run

- Low-load points of heavy profiles have 3 to 25 requests. Their p99 is the slowest request.
- `request_queue_time_seconds` p99 bottoms out at 0.297 s, a histogram bucket edge.
- One GPU type, one model, `ignore_eos`, no prefix caching.

## 000 smoke, 2026-12-09

Run `000_smoke-20261209-140004-b0f71c4`, 457 s billed. vLLM 0.34.0 starts with the pinned flags,
all metric names the code reads exist, and the KV cache is 696 blocks of 64 tokens, 44,544
tokens. The block size was 16 in the code; `kv_budget` now reads it from the engine.

## Next

Task admission holds a reservation through each think time, and 010 shows that slack: about a
quarter of the cache reserved and unused. Letting new tasks borrow held reservations, and taking
them back when the task's next turn comes, would admit more tasks if vLLM can absorb the overlap.
Capacity for `agent_tasks` should be measured on its own stream. Reserving less than the full max
output cannot be tested until outputs stop short of `max_tokens`. 005 tests whether an adaptive
budget beats a static one. 006 checks that a client disconnect frees KV on real vLLM.
