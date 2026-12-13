# Interface contract v1

Publish OpenAPI, event schemas and protobuf definitions during bootstrap. These examples define intended behavior. IDs are opaque within a simulation. Derive the active simulation and actor from authenticated context and verify access to every supplied reference.

## Payroll example

`POST /v1/payroll` requires an Idempotency-Key header. This fixture represents 3,000 EGP.

```json
{"clientInstructionId":"corp-payroll-007","debitAccountId":"company-a","items":[{"itemId":"salary-01","creditAccountId":"employee-b","amount":{"currency":"EGP","piastres":"300000"}}]}
```

```json
{"instructionId":"pay-42","revision":1,"state":"PENDING_APPROVAL","posted":false}
```

A different authorized person sends `POST /v1/payroll/pay-42/approvals` with a fresh key and body `{"revision":1,"decision":"APPROVE"}`. For the single-item fixture final approval commits the transfer and returns the posting reference. On edit increment the revision and invalidate prior approvals. For large batches freeze a manifest and approved total, process uniquely keyed items, and expose partial completion and per-item failures. Never imply batch atomicity across chunks.

| Interface | Behavior |
| --- | --- |
| POST /v1/transfers | Validate positive integer amount string, ownership and limits. Post immediately when permitted or request approval |
| GET /v1/instructions/{id} | Return current state, revision, allowed next actions and authorized references |
| POST /v1/instructions/{id}/reversals | Create a separately authorized linked request with amount and reason |
| GET /v1/accounts/{id}/position | Return booked, available, active holds, currency, version and as-of instant |
| GET /v1/accounts/{id}/entries | Cursor pagination with a fixed upper bound for repeatable statement reads |
| GET /v1/activity | Scoped server-sent events with resumable cursor. Refresh authoritative views after a gap |

## State, retries and errors

Internal payments proceed from pending approval to posted or rejected. Allow cancellation before posting under policy. External payments may reserve, submit, await confirmation and settle or fail. A timeout moves the instruction to reconciliation pending. Release reserved funds only on a definitive eligible outcome.

Every new payment, payroll or reversal requires a stable clientInstructionId. Generate it once per business intent and persist across reconnects. Enforce uniqueness by run, initiating party, operation and clientInstructionId even across login changes. Bind it to the canonical creation hash. A new request key for the same intent returns the existing instruction after authorization. Reject a changed creation payload with 409 INTENT_CONFLICT. Edits create revisions through a separate action. Equal payments deliberately created with distinct IDs are distinct instructions. Derive ledger effects from the persisted instruction, approved revision, item and action, including a unique child reference for partial actions.

Scope request keys by simulation, authenticated principal and operation. Hash normalized economic input including revision, excluding presentation language. A committed retry returns the same result and reference. Changed payload returns 409 KEY_REUSED. Keep deduplication evidence through the replay window and permanent effect uniqueness in the ledger. An ambiguous response requires retry with the same key.

Use 201 for creation, 200 for completed transitions and 202 for accepted asynchronous work. Errors carry code, correlation ID, retryability and safe field references. Examples include 403 SELF_APPROVAL, 409 STALE_REVISION, 422 INSUFFICIENT_FUNDS and 503 WRITER_UNAVAILABLE. Never include raw exceptions. Translate codes in clients.

## Events and worker control

```json
{"eventId":"evt-31","type":"payment.posted.v1","simulationId":"run-7","aggregateId":"pay-42","version":2,"correlationId":"req-8","postingId":"post-19","occurredAt":"2026-03-01T08:00:00Z","businessDate":"2026-03-01"}
```

Publish from the committed outbox keyed by simulation and aggregate. Consumers deduplicate event IDs transactionally with their local effects, detect version gaps and refetch before advancing. Send clients only authorized information. Test redelivery and disconnect between commit and reply.

Internal gRPC worker control exposes StartRun, PauseRun, ResumeRun and GetRunStatus with run ID, command ID and expected run version. Repeated commands are idempotent. Workers submit financial activity through the same authenticated business APIs as human users.
