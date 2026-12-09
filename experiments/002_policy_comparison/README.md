# 002 Policy comparison

One job runs every static policy against the same heterogeneous traffic at the same offered
load: Poisson at 0.6, 0.9, 1.2 and 1.5 requests/s. 001 found no knee for this mix up to 0.8 requests/s,
so the levels start there and go well past it. The rate is fixed rather than probed, because two
probes of the same mix in 001 disagreed by 48%. Running them
together keeps the engine, GPU and capacity measurement identical, and pays for start-up once.

| Run | Policy | Experiment |
|---|---|---|
| direct | none, client to vLLM | baseline |
| gw-conc-16, gw-conc-32 | concurrency cap | 002 |
| gw-token-1.0-fifo, -backfill, -sjf | token reservation at the KV size, three orderings | 003 |
| gw-kv-0.95 | KV-block reservation at 95% of the engine's KV | 004 |

Runs are ordered by priority. If the job reaches its deadline, the last runs are skipped and
everything finished is kept.

## Static concurrency

Does capping in-flight requests at N help? A count cannot tell an 8k-token RAG request from a
200-token chat request, so expect no single good N.
