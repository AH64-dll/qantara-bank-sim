# D1 Payments Integration Notes (QA & D2 Handoff)

**Owner:** Payments (`core/payments/day/`, `db/payments/day/`, `acceptance/D1/payments/`)
**Policy & Controls:** `ORG-1` · `EG04`, `EG07`, `EG09`
**Status:** Integrated candidate pending independent review of F2, F3 and D1.

## 1. Agreed Accounts SQL Contract (030/031)

`core/payments/day` has **zero Java dependency** on `core/accounts` and queries only these agreed columns via JDBC:

- `accounts.account(run, id, branch uuid, reference unique per run, status text, book CONV/ISL, currency EGP, opened date, closed date nullable, template uuid)`
  - Active check: `status = 'ACTIVE' AND closed IS NULL AND currency = 'EGP'`
  - Closed check (EG07 post-closure secrecy): `status = 'CLOSED' OR closed IS NOT NULL`
- `accounts.party_link(run, account, person, company, capacity='OWNER', effective timestamptz, until nullable)`
  - Active owner lookup at `ctx.asOf()`: `capacity = 'OWNER' AND effective <= asOf AND (until IS NULL OR until > asOf)`

## 2. Deferred Upstream FK Links Owned by `039`

`032_payments.sql` creates composite run-scoped FKs into `integration.run`, `organization.*`, `accounts.account`, `ledger.journal`, and `controls.case_record`.
All payment rows are inserted **before** calling `LedgerService`, `HoldService`, or `AccessService.recordApproval`, so the following `039` deferred FKs will validate cleanly:

- `ledger.journal(run, revision) -> payments.instruction_revision(run, id)`
- `ledger.line(run, cash_unit) -> payments.cash_unit(run, id)`
- `ledger.reciprocal_pair(run, instruction) -> payments.instruction(run, id)`
- `ledger.line_detail(run, instruction) -> payments.instruction(run, id)`
- `accounts.hold(run, instruction) -> payments.instruction(run, id)`
- `organization.approval(run, instruction) -> payments.instruction(run, id)`
- `organization.approval(run, revision) -> payments.instruction_revision(run, id)`

## 3. Exact Grant Actions, Purposes & Scopes (`ORG-1`)

All grants use `policy = "ORG-1"` (or `ctx.policy()`). `AccessPolicy.grantMatchesScope` evaluates `ACCOUNT`, `BRANCH`, `BOOK`, `BRANCH_BOOK`, or `INSTITUTION` scopes against the `(resourceType, resourceId, branchId, book)` passed below:

| Operation (`PaymentService` method) | Grant Action | Purpose | Resource Type / Scope Target | Book | Amount Checked | Notes |
| --- | --- | --- | --- | --- | --- | --- |
| `openCashUnit` | `OPEN_CASH_UNIT` | `BRANCH_CASH_OPERATIONS` | `BRANCH` (`branchId`) | unit book | — | `BRANCH`, `BRANCH_BOOK`, `BOOK`, or `INSTITUTION` |
| `getCashUnit`, `getCashUnitByCode` | `VIEW_CASH_UNIT` | `BRANCH_CASH_OPERATIONS` | `BRANCH` (`unit.branchId`) | unit book | — | Scoped read |
| `fundOpeningCash` (J01) | `OPENING_CASH` | `BRANCH_CASH_OPERATIONS` | `BRANCH` (`unit.branchId`) | unit book | `amount` | Locks `cash_unit`; posts `1010/1020/1030 -> 3010` + `OPENING_ALLOCATION` evidence; enforces grant `daily_cap` |
| `depositCash` (J02) | `CASH_DEPOSIT` | `BRANCH_CASH_OPERATIONS` | `BRANCH` (`unit.branchId`) | account book | `amount` | Locks `cash_unit`; custodian person check if `custodian != null`; posts `1010/1020/1030 -> 2010`; enforces grant `daily_cap` |
| `withdrawCash` (J02) | `CASH_WITHDRAWAL` | `BRANCH_CASH_OPERATIONS` | `BRANCH` (`unit.branchId`) | account book | `amount` | Locks `cash_unit`; checks physical cash (`INSUFFICIENT_CASH`) & account funds (`INSUFFICIENT_FUNDS`); enforces grant `daily_cap` |
| `recordCashCount` | `RECORD_CASH_COUNT` | `BRANCH_CASH_OPERATIONS` | `BRANCH` (`unit.branchId`) | unit book | — | Posts nothing (J12); opens `CASH_VARIANCE` case in `controls.case_record` if `counted != expected` |
| `reviewCashCount` | `REVIEW_CASH_COUNT` | `BRANCH_CASH_OPERATIONS` | `BRANCH` (`unit.branchId`) | unit book | — | Enforces `reviewerPersonId != counterPersonId` across logins (`SELF_APPROVAL`) |
| `submitPayroll` | `SUBMIT_PAYROLL` | `CORPORATE_PAYMENTS` | `ACCOUNT` (`debitAccountId`) | debit book | `total` | Debit account must have `COMPANY` active `OWNER`; posts nothing; `state = PENDING_APPROVAL` |
| `editPayroll` | `EDIT_PAYROLL` | `CORPORATE_PAYMENTS` | `ACCOUNT` (`debitAccountId`) | debit book | `newTotal` | Requires `PENDING_APPROVAL` and matching `expectedRevision`; creates immutable `rev + 1` invalidating prior approvals |
| `approvePayroll` | Account grant and mandate `APPROVE_PAYROLL` | `CORPORATE_PAYMENTS` | `organization.mandate` | debit book | `rev.total` | Uses F3 `AccessService.recordApproval`; live mandate pre-check on `CommandStore` replay; daily cap in Cairo business day |
| `submitTransfer` | `SUBMIT_TRANSFER` | `CUSTOMER_PAYMENTS` | `ACCOUNT` (`debitAccountId`) | debit book | `amount` | Same-book J02 or cross-book J03 (`1120/2120` + `reciprocal_pair`); auto-gates on `PENDING_APPROVAL` if company has active `APPROVE_TRANSFER` mandate or `requireApproval=true` |
| `approveTransfer` | Account grant and mandate `APPROVE_TRANSFER` | `CORPORATE_PAYMENTS` | `organization.mandate` | debit book | `rev.total` | Uses F3 `AccessService.recordApproval` with live mandate replay pre-check |
| `requestReversal` | `REQUEST_REVERSAL` | `PAYMENT_OPERATIONS` | `ACCOUNT` (or `BRANCH`) | primary book | `amount` | Links `parent` & `original_journal`; checks remaining eligible amount and rejects partial cross-book reversals; posts nothing |
| `decideReversal` | `APPROVE_REVERSAL` | `PAYMENT_OPERATIONS` | `ACCOUNT` (or `BRANCH`) | primary book | `rev.total` | Strict maker != checker across logins; writes `organization.approval(role_grant=...)`; posts `JournalKind.REVERSAL` (incl. cash lock / full retirement of the original open `reciprocal_pair`) |
| `cancelInstruction` | `CANCEL_INSTRUCTION` | `CORPORATE_PAYMENTS` / `PAYMENT_OPERATIONS` / `BRANCH_CASH_OPERATIONS` | `ACCOUNT` (or `BRANCH`) | primary book | — | Allowed only in `DRAFT` or `PENDING_APPROVAL` at current revision |
| `placeHold` | `PLACE_HOLD` | `PAYMENT_OPERATIONS` | `ACCOUNT` (`accountId`) | account book | `amount` | Wraps `HoldService.placeHold`; `expiresAt > ctx.asOf()` |
| `captureHold` | `CAPTURE_HOLD` | `PAYMENT_OPERATIONS` | `ACCOUNT` (`debitAccountId`) | debit book | `captureAmount` | Wraps `HoldService.captureHold`; same-book J02 or cross-book J03; partial captures require a stable `captureId` |
| `releaseHold` | `RELEASE_HOLD` | `PAYMENT_OPERATIONS` | `ACCOUNT` (`accountId`) | account book | `releaseAmount` | Wraps `HoldService.releaseHold` |
| `getInstruction`, `getInstructionDetail`, `listInstructionOutboxEvents` | `VIEW_INSTRUCTION` | `PAYMENT_READ` (`EXCEPTIONAL_DISCLOSURE` if closed) | `ACCOUNT` (or `BRANCH`) | account book | — | EG07: customer recipients see only `POSTED`/`PARTIAL` incoming payments and only their own posted payroll items and subtotal. Recipient access excludes transition history and raw outbox events |
| `getAccountPosition`, `getAccountEntries` | `VIEW_ACCOUNT` | `ACCOUNT_READ` (`EXCEPTIONAL_DISCLOSURE` if closed) | `ACCOUNT` (`accountId`) | account book | — | EG07: closed account denied without `EXCEPTIONAL_DISCLOSURE` grant; statement uses fixed `upperBound` cursor |

### Daily Cap Windowing
- Mandate daily caps (`AccessService.recordApproval`) and role-grant daily caps (`PaymentAuthorization.reserveRoleGrantDailyCapIfPresent`) both key `controls.limit_bucket.window_start` to `ctx.asOf().atZone(cairo).toLocalDate().atStartOfDay(cairo).toInstant()`.
- For role grants with `daily_cap` (or inherited from a parent delegation), capacity is reserved under `FOR UPDATE` in `controls.limit_bucket` using `scope = "GRANT:" + personId + ":" + grantBook` (use `ALL` for grants spanning both books), `rule = "GRANT_DAILY_CAP:" + action`.

## 4. Minimal QA Setup & Usage Example

```java
AccessService access = new AccessService(dataSource::getConnection);
PaymentService payments = new PaymentService(dataSource, access);

// 1. Open Branch A & B tills (tellers have OPEN_CASH_UNIT, OPENING_CASH, CASH_DEPOSIT, CASH_WITHDRAWAL grants)
CashUnitView tillA = payments.openCashUnit(
    PaymentContext.of(runId, tellerA, t0, "open-till-a"),
    new OpenCashUnitRequest(branchA, CashUnitKind.TILL, "TILL-A1", Book.CONV, tellerA));
CashUnitView tillB = payments.openCashUnit(
    PaymentContext.of(runId, tellerB, t0, "open-till-b"),
    new OpenCashUnitRequest(branchB, CashUnitKind.TILL, "TILL-B1", Book.CONV, tellerB));

// 2. J01 Opening cash 5,000 EGP (500,000 piastres) at Branch B
payments.fundOpeningCash(
    PaymentContext.of(runId, tellerB, t0, "opening-b"),
    new OpeningCashRequest("open-b-001", tillB.id(), new Money("EGP", "500000"), "opening-v1"));

// 3. J02 Deposit 10,000 EGP (1,000,000 piastres) into "company-a" at Branch A
payments.depositCash(
    PaymentContext.of(runId, tellerA, t0.plusSeconds(10), "dep-1"),
    new CashDepositRequest("dep-co-001", tillA.id(), "company-a", new Money("EGP", "1000000")));

// 4. Submit payroll 3,000 EGP ("company-a" -> "employee-b") -> PENDING_APPROVAL, posted=false
PayrollResponse sub = payments.submitPayroll(
    PaymentContext.of(runId, preparerLogin1, t0.plusSeconds(20), "pay-sub-1"),
    new PayrollRequest("corp-payroll-007", "company-a",
        List.of(new PayrollItem("salary-01", "employee-b", new Money("EGP", "300000")))));
UUID payrollId = UUID.fromString(sub.instructionId());

// 5. Independent signatory approves rev 1 -> POSTED, company=700,000, employee=300,000
ApprovalResponse app = payments.approvePayroll(
    PaymentContext.of(runId, signatoryLogin1, t0.plusSeconds(30), "pay-app-1"),
    payrollId, new ApprovalRequest(1L, "APPROVE"));

// 6. Employee withdraws 500 EGP (50,000 piastres) at Branch B -> employee=250,000, tillB=450,000
payments.withdrawCash(
    PaymentContext.of(runId, tellerB, t0.plusSeconds(40), "wd-1"),
    new CashWithdrawalRequest("wd-emp-001", tillB.id(), "employee-b", new Money("EGP", "50000")));
```

## 5. Control Mapping & Error Semantics

- **EG04 (Credit & Limits):** Enforces spendable balance checks through `LedgerService`/`HoldService`, per-tx grant/mandate ceilings, and atomic `controls.limit_bucket` daily caps.
- **EG07 (Privacy):** Live default-deny authorization on every read and write including `CommandStore` retries; customer isolation; recipient redaction on multi-item payroll; post-closure denial without `EXCEPTIONAL_DISCLOSURE`; safe `PaymentException.toApiError()` with zero raw SQL traces.
- **EG09 (AML / Ownership vs Signatories):** Corporate `accounts.party_link(company)` ownership never bypasses `organization.mandate` verification; maker != approver enforced across all logins mapped to the same `organization.person` for payroll, corporate transfers, reversals, and cash count reviews; conflicting roles (`ACCESS_ADMIN`, `INTERNAL_AUDITOR`, `EXTERNAL_AUDITOR`, `SIMULATION_CONTROLLER`, `SUPERVISOR`) rejected.
- **Retry / Conflict Mapping:**
  - Same `requestKey` + same payload + live authority valid -> exact cached result (no duplicate effect)
  - Same `requestKey` + same payload + revoked/expired authority -> `403 FORBIDDEN` (no disclosure; denial audited)
  - Same `requestKey` + different payload -> `409 KEY_REUSED`
  - Fresh `requestKey` + same `(initiating_party, kind, clientInstructionId)` + same payload -> existing instruction (no duplicate effect)
  - Fresh `requestKey` + same `(initiating_party, kind, clientInstructionId)` + different payload -> `409 INTENT_CONFLICT`
  - Stale revision -> `409 STALE_REVISION`; Self-approval -> `403 SELF_APPROVAL`; Insufficient till cash -> `422 INSUFFICIENT_CASH`; Repeated full capture without a capture ID under a fresh key -> `409 HOLD_NOT_ACTIVE`.


### Capture retries and recovery

Use a unique `captureId` for each partial capture, including the last capture of a series. Keep that ID when retrying with a new request key. A matching request returns the original result. Changed terms under the same ID return `409 INTENT_CONFLICT`. Migration 041 stores each journal link in `payments.hold_capture`. A single full capture may omit the ID and uses the hold ID for effect identity.

The server supplies the simulated instant. Daily capacity resets at Cairo midnight even while the ledger period remains open. Replays still require current authority and consume no further capacity. For runs created before shared grant budgets, finish the simulated day before upgrading. Existing per-book counters cannot identify which historical charges used a shared grant. Keep the original snapshot for recovery.

## Cash counts and reviews

Under ORG-1, migration 043 retains the counter's actor and correlation. A single transition adds independent review evidence with a nonblank note of at most 500 Unicode code points, simulated decision time, reviewer actor and correlation. The note stays in the count record. Events and command responses omit it. An independent review releases the rollover block for that measurement. It leaves the discrepancy case and original ledger entries intact. A matching recount cannot resolve another attempt.

Both events now identify the count as the aggregate. Version 1 records the measurement and version 2 records review. A till may restart attempt numbering on each business date. Older measurement events used the till and an attempt-derived version. Preserve existing event IDs on upgrade and refresh the authoritative count by cashCountId when a consumer sees a gap. Do not infer historical decisions from missing notes.
