# Findings

Numbers from the mock engine are never reported here.

## SLO

Frozen after 001, before any policy run:

- TTFT at most 5 s. An 8k-token prompt takes about 2.8 s to prefill on an idle L4, so a tighter
  target would fail `context_heavy` with no load at all.
- TPOT at most 150 ms, about twice the unloaded median of 63 to 70 ms.

Goodput is requests per second that meet both. SLO attainment divides them by offered requests.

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
| gateway token 1.0 SJF (002) | 0.437 | 0.532 | 0.682 | 0.850 |

- A count cap gives the same goodput inside the engine as in the gateway. Where it sits does
  not matter; what it measures does.
- The difference is in what late requests get. The engine queue has no bound: at 1.5 req/s with
  16 sequences, p99 TTFT is 136 s and 102 requests wait at once. The gateway refuses after 20 s.
- Cap 16 removes preemption and still loses, because it leaves KV idle while small requests
  queue. Preemption is not what limits goodput here.
- Neither setting comes near SJF, because vLLM's default scheduler is first come, first served.
  Its gain is from ordering, which the engine flags tested here do not provide. vLLM's
  `--scheduling-policy priority` with a per-request priority could; that is untested.

## 002 policy comparison, 2026-12-09

Run `002_policy_comparison-20261209-182404-2c0f47e`, 6,934 s billed. Heterogeneous mix, same
seed for every policy, at 0.6, 0.9, 1.2 and 1.5 req/s (capacity fixed at 0.6). Goodput in req/s:

| Policy | 0.6 | 0.9 | 1.2 | 1.5 |
|---|---|---|---|---|
| direct | 0.478 | 0.562 | 0.362 | 0.197 |
| token 1.0 FIFO | 0.381 | 0.312 | 0.186 | 0.112 |
| token 1.0 backfill | 0.440 | 0.526 | 0.621 | 0.680 |
| token 1.0 SJF | 0.437 | 0.532 | 0.682 | 0.850 |
| KV blocks 0.95 | 0.370 | 0.338 | 0.139 | 0.109 |
| concurrency 16 | 0.333 | 0.104 | 0.097 | 0.087 |
| concurrency 32 | 0.477 | 0.561 | 0.299 | 0.228 |

The gateway's tokenizer failed to load in every run (the DJL native library picked its CUDA
build, and the image has no `libcudart.so.12`), and it fell back to 4 characters per token. That
estimate was 1.9 times the real prompt size, so token 1.0 and KV 0.95 reserved roughly half the
cache they were meant to. Peak KV usage under those policies was 0.60 to 0.68, against 1.00 for
direct. Concurrency policies and direct do not use the estimate and stand as measured. The
gateway now fails at startup if the tokenizer does not load, and the runner sets
`RUST_FLAVOR=cpu`.

What holds despite that:

- Ordering decides the result more than the capacity measure. With the same estimator, FIFO is
  worse than no gateway at every load and SJF beats it at every load. Past the knee SJF gives
  4.3 times the goodput of direct (0.850 against 0.197 at 1.5 req/s), with p50 TTFT at 0.8 s
  against 21.6 s.
- FIFO fails from head-of-line blocking: one large request waiting for room holds back the small
  ones behind it that would fit. Backfill removes most of it, SJF the rest.
- SJF wins by refusing large prompts. At 1.5 req/s it refused 7 of 9 `context_heavy` requests
  and met the SLO for 122 of 125 chats; direct met it for 25 chats and 2 `context_heavy`. At
  0.9 req/s, where direct is still fine, SJF met the SLO for 12 of 19 `rag` requests against 19.
- A concurrency cap that is safe for large requests starves small ones: cap 16 refused 47% at
  1.5 req/s and lost goodput from 0.9 req/s up. Cap 32 behaves like direct, with two connection
  resets at 1.5 req/s that are not explained yet.

What does not hold: that token reservation over-protects at low load. Every reservation policy
cost goodput at 0.6 req/s, but with a halved budget that is expected. The token and KV runs need
repeating with the real tokenizer.

001's gateway overhead was also measured with the heuristic, which is cheaper than real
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

The 002 token and KV runs again with the real tokenizer (`experiments/002_policy_comparison/rerun.yaml`),
SJF first. Then 005.
