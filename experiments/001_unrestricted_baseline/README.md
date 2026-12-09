# 001 Unrestricted baseline

How does vLLM behave as offered load rises, per profile, and which engine signals explain the
degradation?

## Hypotheses

1. Below saturation, prefill dominates TTFT and batch size dominates ITL.
2. Near saturation, p99 TTFT grows faster than linearly, driven by engine queue time rather than
   prefill.
3. For KV-heavy profiles, KV usage reaches 100% and preemptions start before compute saturates.
4. Open loop shows overload that closed loop hides.
5. The gateway in unrestricted mode adds a few milliseconds at most.

## Method

A closed-loop capacity probe per profile, then open-loop Poisson at 0.25, 0.5, 0.75, 1.0 and 1.3
times that capacity for 90 s each. Then a gateway overhead pair at equal load, and last a
closed-loop sweep (concurrency 1, 8, 32, 64) on three profiles. Runs are in priority order so a
job that hits its deadline loses the least useful data.

If no degradation shows up and can be explained by engine metrics, stop: the gateway has nothing
to fix.
