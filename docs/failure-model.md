# Failure model

| Scenario | Gateway behaviour | Test |
|---|---|---|
| vLLM refuses connections | 503 `upstream_unavailable`, lease released | IntegrationTest: engine unavailable |
| vLLM returns an error | status and body passed through, outcome `upstream_error` | IntegrationTest: upstream errors |
| vLLM goes silent | 504 after `idleTimeoutMs`, outcome `timeout`, lease released | IntegrationTest: idle upstream |
| vLLM under pressure | adaptive budget shrinks; kv_budget follows the KV size | AdaptiveBudgetTest, experiments 004 and 005 |
| Queue full | 503 `queue_full` with `Retry-After`, sent at once | AdmissionControllerTest, IntegrationTest: overload |
| Queue wait exceeded | 503 `queue_timeout`, entry removed | AdmissionControllerTest |
| Client leaves while queued | handler cancelled, entry removed, quota refunded | IntegrationTest: client disconnects |
| Client leaves in flight | upstream connection closed, vLLM aborts, lease released | same test; not yet checked on real vLLM |
| Stream breaks mid-way | outcome `stream_broken`, partial usage charged, lease released | IntegrationTest: broken stream |
| Adapter throws | saga rolls back quota and lease, 500 | CompletionServiceTest: engine crash |
| Engine metrics unavailable | adaptive budget clamped to the safe budget; static policies unaffected | IntegrationTest: metrics outage |
| Gateway restart | starts empty; vLLM aborts the old process's requests | IntegrationTest: gateway restart |

## Invariants

1. Each request ends with one outcome. `gateway_open_requests` returns to 0.
2. Each lease is released once. `gateway_reservation_double_release_total` stays at 0 and every
   integration test checks it. Negative accounting throws.
3. Cancellation never loses capacity. A property test runs random sizes, budgets, orderings,
   cancellations and timeouts and requires active, reserved and queued counts to return to 0.
4. Nothing bypasses admission. Only the two generation routes reach vLLM; `/health`, `/metrics`
   and `/admin/*` are read-only.
5. A metrics outage never raises admission.
6. A restart assumes no state.

## Limitations

- vLLM reports no usage for aborted requests, so a cancelled request's quota is settled on the
  prompt estimate plus streamed chunks.
- Several replicas would each enforce the full budget.
- Whether an abort frees KV immediately on real vLLM is not yet measured.
