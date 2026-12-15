# 010 Task admission

An agent refused halfway through a task loses the work of the turns before. In 009, at 1.5 times
capacity, 25 of 54 sessions lost a turn, and a third of the tokens generated went to sessions that
broke. Does admitting a whole task at its first turn finish more tasks on time than admitting each
turn on its own?

009's load generator did not behave like an agent. Turns went out 5 s apart while a turn took
about 20 s, so 98% of turns started before the previous one finished, and a refused session kept
sending. The workload here, `agent_tasks`, is the same sessions sent the way an agent sends them:
each turn goes out 5 s after the previous reply, and a session that is refused stops. Sessions
start for 150 s, and turns still running 90 s after that are cancelled, so an overloaded point
cannot run for minutes.

Runs, prefix caching on in all of them, at 1.0, 1.5 and 2.0 times capacity:

- `direct`: vLLM alone.
- `gw-per-turn`: KV-block budget, shortest first, shared prefixes charged once. 009's best gateway.
- `gw-tasks`: the same with `GATEWAY_ADMIT_TASKS=true`. A task keeps its reservation between turns
  and gives it up after 10 s idle. New tasks leave headroom for admitted ones to grow.

The headroom was picked on the mock engine (`mock_sweep.yaml`), sized like the L4's KV cache,
before any GPU time. Sessions on time per minute at 1.0, 1.5 and 2.0 times the mock's capacity:

| Run | 1.0x | 1.5x | 2.0x | Tokens wasted at 2.0x |
|---|---|---|---|---|
| direct | 6.50 | 1.00 | 0.25 | 80% |
| gw-per-turn | 4.25 | 4.14 | 2.85 | 33% |
| gw-tasks, headroom 0.0 | 2.98 | 4.29 | 4.89 | 0% |
| gw-tasks, headroom 0.1 | 2.46 | 4.86 | 4.17 | 0% |
| gw-tasks, headroom 0.2 | 3.12 | 4.29 | 3.40 | 0% |
| gw-tasks, headroom 0.3 | 3.53 | 3.18 | 3.36 | 0% |

No gateway run preempted and KV use stayed under 66%, so headroom only turned away tasks the cache
had room for. The GPU runs use 0.0.

The headline is tasks finished with every turn on time, per minute. Also reported: tasks finished,
the share of generated tokens wasted on tasks that did not finish, task duration, and preemptions.
`gw-tasks` works if it finishes more tasks on time at 1.5x and 2.0x without vLLM preempting. It
fails if tasks holding reservations while idle shut out more work than they save.

Capacity is 009's measured 1.17 req/s. Turns cost the same here; only when they are sent changes.
