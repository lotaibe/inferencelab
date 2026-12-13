# 009 Shared-prefix admission

With prefix caching on, vLLM keeps one copy of a cached block however many running requests read
it. The gateway charges every request its whole prompt, so requests that open the same way are
charged for the same blocks many times over. Does charging a shared prefix once let the gateway
admit more without running vLLM out of KV?

The workload is `agent_sessions`. Every session opens with the same 2,000-token preamble and a
fixed reply, then its own document, then 3 to 6 turns 5 s apart. Each turn re-sends the whole
history. The preamble is a user message because Mistral's chat template moves a system message
into the last user turn, which would put it at the end of every prompt.

Three runs, prefix caching on in all of them, at 1.0, 1.5, 2.0 and 2.5 times the capacity the
`direct` run measures:

- `direct`: vLLM alone.
- `gw-kv-sjf-full`: KV-block budget, shortest first, each request charged in full.
- `gw-kv-sjf-shared`: the same, with `GATEWAY_SHARE_PREFIXES=true`.

The two gateway runs differ only in that flag. Each point has its own seed, so a point never
finds the previous point's documents in the cache.

Turns only overlap when a turn arrives before the previous one finishes, so most of the saving
should come from the preamble. The gateway only tracks blocks held by admitted requests, not what
vLLM keeps cached after they finish, so its estimate is checked against vLLM's KV usage and
prefix-cache hit counters.

`smoke_job.yaml` runs one point of `direct` and of the sharing run first, to check the flags and
the workload on real vLLM.

Result in [docs/findings.md](../../docs/findings.md#009-shared-prefix-admission-2026-12-12). `job.yaml` was
cancelled once `direct` had uploaded, because `direct`'s overloaded points ran for up to 5
minutes each and left no time for the gateway runs. `gateway_job.yaml` ran those on their own.

`rerun_job.yaml` repeats the sharing run after the ledger began sharing a request's last message,
with `direct` at 1.0x on the same GPU to compare against.
