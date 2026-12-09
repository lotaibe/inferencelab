# 007 Engine scheduler settings

Can vLLM's own settings do what the gateway does? If capping running sequences inside the engine
matches the gateway's goodput, the gateway adds nothing for capacity and should only handle
quotas and fairness.

Each run restarts vLLM with `--max-num-seqs` at 16 or 32 and replays 002's traffic: the same
seed, mix and rates (0.6, 0.9, 1.2 and 1.5 req/s). Compare with 002's `gw-conc-16`, `gw-conc-32`
and token-budget runs.

The difference to look for: the engine cap holds excess requests in vLLM's unbounded queue,
while the gateway rejects them after a bounded wait. Past the knee, that is the difference
between everyone being late and some being refused.

The engine's other scheduler default, `max_num_batched_tokens`, is not printed in the 0.34
log, so it is left unchanged and not compared.
