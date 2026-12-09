# 005 Adaptive admission

Run only if 002 to 004 show that static policies cannot hold the latency target across loads and
mixes.

The controller and its thresholds are described in docs/admission-control.md.

## Hypotheses

The adaptive budget matches the best static budget at steady load, recovers faster from bursts
at a small rejection cost, and does not oscillate. Oscillation is counted as decrease and
increase reversals per minute in `gateway_admission_budget_tokens`.
