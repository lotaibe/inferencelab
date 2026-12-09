# 004 KV-cache pressure

Runs in the 002_policy_comparison job at 95% of the engine's KV. Over-commit at 120% was dropped to
fit the budget.

1. Does the analytic KV footprint match vLLM? Mistral-7B in bf16 needs 128 KiB per token, 8 MiB
   per 64-token block. Compare that with the KV size in `engine.log`, and compare
   `kv_cache_usage_perc × num_gpu_blocks` with the in-flight block count during a run.
2. Does reserving whole blocks against the engine's own capacity beat a plain token budget?

The KV gauge is global and cannot attribute blocks to requests. A reservation is an upper bound,
not a measurement.
