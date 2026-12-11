# 008 Engine priority scheduling

002's best result was the gateway ordering its queue shortest first: 4.4 times the goodput of
vLLM alone at 1.5 req/s. vLLM can order its own queue: with `--scheduling-policy priority` it
serves the lowest priority value first and, when KV runs out, preempts the highest. Can that
replace the gateway?

One run replays 002's traffic: the same seed, mix and rates (0.6, 0.9, 1.2 and 1.5 req/s). Each
request's priority is its prompt plus max output tokens, the key the gateway's SJF orders by.
Compare with 002's `direct` and `gw-token-1.0-sjf`.

What differs from the gateway: vLLM still accepts every request and never refuses, so large
requests wait or get preempted instead of being turned away. And it orders by priority inside
a scheduler that admits until KV is full, where the gateway reserves each request's peak.
