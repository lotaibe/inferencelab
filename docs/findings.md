# Findings

Numbers from the mock engine are never reported here.

## SLO

Frozen after 001, before any policy run:

- TTFT at most 5 s. An 8k-token prompt takes about 2.8 s to prefill on an idle L4, so a tighter
  target would fail `context_heavy` with no load at all.
- TPOT at most 150 ms, about twice the unloaded median of 63 to 70 ms.

Goodput is requests per second that meet both. SLO attainment divides them by offered requests.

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

002 runs every static policy on the heterogeneous mix at 0.6, 0.9, 1.2 and 1.5 req/s.
