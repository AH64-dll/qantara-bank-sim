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

## Bank day additions in v1.1.0

The [OpenAPI bundle](contracts/openapi.json) adds ten operations under the existing v1 prefix. The original eight operations, their models, authentication and worker protocol remain unchanged. The [compatibility test](acceptance/F0/day.mjs) reconstructs the original document and verifies its digest. Regenerate all three client model sets together using `python3 contracts/generate.py`. Keep the previous bundle and generated tree together for rollback. Newer clients require v1.1.0 before enabling the following actions.

| Operation | Input | Successful result |
| --- | --- | --- |
| POST /v1/tills | Branch, code, book, custodian | 201 with the opened till |
| GET /v1/tills/{id} | Till ID | 200 with state and balance |
| POST /v1/tills/{id}/funding | Business instruction ID, allocation key, amount | 201 with the opening journal reference |
| POST /v1/tills/{id}/deposits | Business instruction ID, account reference, amount | 201 with receipt |
| POST /v1/tills/{id}/withdrawals | Business instruction ID, account reference, amount | 201 with receipt |
| POST /v1/tills/{id}/counts | Open business date, attempt, counted piastres | 201 with the measured variance |
| POST /v1/cash-counts/{id}/reviews | Independent reviewer’s note | 200 with the review state |
| POST /v1/periods/{id}/close | Business instruction ID and matching period date | 202 with close status |
| GET /v1/periods/{id} | Period ID | 200 with status and unresolved count total |
| GET /v1/periods/{id}/snapshot | Period ID | 200 with the signed, sealed revision |

All writes require the v1 idempotency header. Derive the actor, run and simulation clock on the server. The custodian is an assignment subject to authorization. A count accepts zero while a movement requires a positive amount. Preserve each attempt and compute variance as counted minus expected. A Branch B count request is shown below.

```json
{"businessDate":"2026-03-01","attempt":1,"countedPiastres":"445000"}
```

The fixture has 450000 piastres booked. Expect `variancePiastres` of `"-5000"` and `VARIANCE_OPEN`. Reject closing until independent review. A review preserves the measurement, journal and case reference. It cannot create a balancing entry. Require a new request key for a distinct attempt.

### Snapshot verification

The proposed v1.1 proof uses an Ed25519 signature over UTF-8 JSON for every snapshot field except `signature`. Sort object keys recursively, retain array order and omit whitespace. The model restricts signed strings to ASCII and numeric revisions to positive int32. Encode signatures as unpadded base64url. Check the run, period, revision, trusted signer and key binding, and verify the source digest against the frozen journal set. Require one balanced total per active book in ascending book order. Totals use decimal strings because a sum can exceed the limit on a single posting.

F0 generates a disposable signing key in Node. Java, Go and TypeScript compare each candidate with a separately supplied fixture header and ordered list of active books. The cases include valid signatures on wrong-run documents, offsetting book imbalances, a total above unsigned 64-bit range and altered payloads. Each client rejects noncanonical encodings of the signature. The fixture supplies a synthetic digest and a trusted public key. Key custody, authorized signing, source reconciliation, HTTP handlers and publication after seal remain integration work. Never trust a key supplied by a statement recipient.
