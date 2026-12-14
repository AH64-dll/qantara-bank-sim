# PostgreSQL design

Use one primary financial database per deployment. Scope every business key by simulation ID and use composite foreign keys to reject cross-run references. The proposed logical schema below guides the first migrations. Separate the simulator's control store and the independent peer ledger from the bank.

| Schema | Main relations | Constraints and access paths |
| --- | --- | --- |
| organization | person, actor, role_grant, branch, company, mandate, approval | Map multiple logins to one person. Index active grants by actor and scope. Unique approval per instruction, revision and person |
| products | template_version, contract, asset, ownership_event, installment | Pin approved version and book. Unique schedule number per contract and asset sale per ownership cycle |
| accounts | account, party_link, hold, position | Immutable book and currency. One current position per account. Index open holds by account and expiry |
| payments | instruction, instruction_revision, payroll_item, settlement_attempt | Unique external reference per adapter and run. Preserve source revision and transition history |
| ledger | gl_account, journal, line, period, close_step | Unique economic operation and effect type per run. Unique journal and line number. Index account history by account, business date and sequence |
| controls | exposure_reservation, collateral_pledge, case_record, audit_event | Enforce eligible capacity under lock. Scope case access separately. Append evidence with actor and policy IDs |
| integration | request_result, outbox, consumer_inbox | Unique request scope and key, event ID, and consumer plus event ID. Index unpublished rows by age |
| reporting | snapshot, statement_version, report_source | Preserve cutoff, source references and superseded versions |

## Write protocol

1. Authenticate and authorize the scoped operation. Claim the [request key](API.md) with its canonical payload hash. Concurrent retries wait for the winner or return a retryable status. Recheck access before disclosing a prior result.
2. Acquire the shared period gate, then lock instruction, applicable mandate and limit rows, accounts and positions in a documented stable order within each class. All writers, including hold expiry, follow the same order. For aggregate limits use a shared reservation row or serializable transaction with bounded retries.
3. Recheck permissions, instruction revision, holds, period and spendable balance. Use checked signed 64-bit piastres for individual amounts and wider exact decimal totals for aggregation. Reject overflow and fractional piastres.
4. Apply [accounting checks](LEDGER.md) through the sole posting interface. Persist updated versions, audit, result and outbox atomically. Roll back the whole attempt on failure. Retry serialization errors with the original request key.
5. To roll the date, take the exclusive period gate, drain in-flight writers, freeze ordinary postings to the old date and open the next. Allow only uniquely keyed close adjustments to the closing date until sealed. Compute reports from dated entries and close adjustments, never from later live positions.

### Period visibility under ORG-1

For EG06, take the exclusive period lock before reading the dated journals. A repeatable-read transaction can still hold a snapshot from before a writer committed. Migration 017 tracks journal writes in the posting transaction by run and period. Each database connection updates one of 64 slots per period. During rollover or seal under repeatable read or serializable isolation, the transition touches all slots, including previously empty ones. A concurrent commit invisible to the closer forces SQLSTATE `40001`. Restart the entire transaction with its original command key. At read committed, the service performs fresh reconciliation queries after obtaining the gate.

These slots coordinate writers. Never use their transaction IDs to calculate balances, sort journal entries or sign a report. The slot count is an initial engineering choice. Measure contention with the scale workload before qualifying capacity. Apply migration 017 before starting concurrent closers and writers. Existing journal entries and historical seals are unchanged.

## Growth and recovery

Start with ordinary indexed tables. Measure plans for statements, open holds, reconciliation and outbox retrieval under [scale tests](SCALE.md). Trial monthly partitions for large append-only histories when measurements justify them. Keep global operation uniqueness in an unpartitioned registry and test duplicates across month boundaries. Avoid splitting a posting across independent writers.

Use additive migrations, resumable backfills, validation and delayed removal after old readers retire. Rehearse upgrades on a restored snapshot. Verify row counts, referential isolation, per-book trial balances, open holds, request deduplication and unpublished events after log replay. Rebuild positions independently and compare before resuming writes.

See [Field dictionary and constraints](SCHEMA.md) for the detailed specification.
