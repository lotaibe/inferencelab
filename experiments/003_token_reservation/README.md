# 003 Token reservation and queue ordering

Runs in the 002_policy_comparison job.

Does reserving `input + max_output` against a budget track capacity better than a request count?
Which ordering keeps the tail low without starving large requests?

## Hypotheses

1. With B near KV capacity, token reservation stays out of the preemption regime and admits more
   light requests than a concurrency cap, so goodput beats 002's best N.
2. B well below KV capacity over-protects.
3. SJF lowers median TTFT but starves `context_heavy`. Backfill with a bypass limit keeps most of
   the gain without starvation.
