# GPU budget

Limit: $15 of HF Jobs credit. `l4x1` costs $0.80/h, billed per second of running time. Waiting
for hardware is not billed. A job's `timeout` caps its cost. The runner stops 10 minutes before
the timeout and uploads what it has, so a capped job still returns its finished points. Stop and
re-plan if the projected total passes $12.

| Job | Timeout | Max cost | Estimate | Billed | Cost |
|---|---|---|---|---|---|
| 000_smoke | 45m | $0.60 | $0.10 | 457 s | $0.10 |
| 001_unrestricted_baseline | 3h | $2.40 | $1.90 | 10,027 s | $2.23 |
| 002_policy_comparison | 2h30m | $2.00 | $1.40 | 6,934 s | $1.54 |
| 005_adaptive_admission | 1h30m | $1.20 | $0.70 | | |
| 006 disconnect on vLLM | 45m | $0.60 | $0.20 | | |
| 007_engine_scheduler | 1h30m | $1.20 | $0.60 | 2,371 s | $0.53 |
| 002 rerun, real tokenizer | 2h | $1.60 | $1.00 | 3,957 s | $0.88 |
| 008_engine_priority | 45m | $0.60 | $0.30 | 1,088 s | $0.24 |
| 009 smoke | 25m | $0.33 | $0.15 | 675 s | $0.15 |
| 009_shared_prefix, cancelled after direct | 50m | $0.67 | $0.45 | ~1,700 s | $0.38 |
| 009 gateway runs | 35m | $0.47 | $0.30 | 1,556 s | $0.35 |
| 009 rerun, last message shared | 35m | $0.47 | $0.25 | 1,155 s | $0.26 |
| 010 smoke, idle wait stuck, tasks run skipped | 25m | $0.33 | $0.20 | ~900 s | $0.20 |
| 010 smoke again | 25m | $0.33 | $0.15 | ~760 s | $0.17 |
| 010_task_admission | 65m | $0.87 | $0.60 | ~2,750 s | $0.61 |

Planned worst case: $10.79. Spent: $7.64.
