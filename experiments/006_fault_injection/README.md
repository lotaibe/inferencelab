# 006 Fault injection

The failure scenarios are covered by tests against the mock engine; see docs/failure-model.md.
Every integration test ends by checking that nothing is reserved, queued or open, and that no
lease was released twice.

What the mock cannot prove is how real vLLM handles an abort. On vLLM 0.34.0, repeat the client
disconnect and gateway kill scenarios and check that `num_requests_running` and
`kv_cache_usage_perc` return to idle.
