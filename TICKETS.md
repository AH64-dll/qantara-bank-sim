# Agent execution cards v1

Each card combines its row in both tables with the shared contract below. [ROADMAP.md](ROADMAP.md) defines milestones. [AGENTS.md](AGENTS.md) assigns editors. All paths are relative to the workspace and are future write boundaries. No implementation is present.

**Shared contract.** Use API v1, schema v1, ORG-1 and the pinned chart and scenario revisions. Inputs are synthetic. Exclude real adapters, edits outside assigned paths and later milestones. Record the build digest, environment, fixture version, expected versus actual results, failures, skipped checks and recovery proof under `evidence/<ID>/<run>/`. Reviewers independently reproduce outcomes. A failed check holds the dependent ticket. Never delete journal history during rollback.

**Planned command.** F0 creates `./verify`. Run `./verify <ID>` from the root for each row, for example `./verify F2`. QA owns `acceptance/<ID>/` separately from implementation. Each command must fail on missing suites or failed assertions, describe missing prerequisites and distinguish unprovisioned environments from passes. Shared CI registration belongs to the integration lead. These commands cannot run before bootstrap.

## Assignments

| ID | Dependencies | Owner and paths | Independent reviewer | Controls |
| --- | --- | --- | --- | --- |
| F0 | Planning | Lead owns contracts/, verify, gradlew, gradle/, settings.gradle.kts, build.gradle.kts, .github/workflows/ | Platform | EG01 |
| F1 | F0 | Platform owns deploy/local/, db/integration/, core/integration/ | Accounting | EG01 EG07 |
| F2 | F0 F1 | Accounting owns core/accounting/, db/ledger/, db/accounts/positions/ | Finance | EG02 EG06 |
| F3 | F0 F1 | Identity owns core/access/, db/organization/, identity/, db/controls/access/ | Audit | EG03 EG05 EG07 EG09 |
| F4 | F0 | Simulation owns simulation/generator/ and QA separately owns acceptance/fixtures/ | Finance | EG02 EG08 |
| F5 | F0 | Design owns design/, clients/shared/ | Bilingual QA | EG01 EG10 |
| D1 | F2 F3 | Accounts owns core/accounts/, db/accounts/master/, db/products/templates/. Payments owns core/payments/day/, db/payments/day/ | Accounting | EG04 EG07 EG09 |
| D2 | D1 F4 F5 | Lead owns core/bootstrap/, channels owns clients/web/day/, platform owns deploy/integration/ | Audit | EG01 EG06 EG07 |
| P1 | D2 | Operations owns core/payments/rails/, db/payments/rails/, peers/, core/payments/cases/, db/controls/cases/ | Settlement assurance | EG07 EG09 EG10 |
| P2 | D2 | Product owners split core/products/conventional/ and core/products/islamic/. Product lead owns db/products/contracts/ and core/products/common/ | Finance and product governance | EG04 EG12 |
| P3 | D2 | Client owners split clients/web/apps/, clients/mobile/, clients/desktop/, clients/kiosk/ | Accessibility QA | EG01 EG07 EG10 |
| I1 | P1 P2 | Treasury owns core/treasury/. Risk owns core/risk/ and db/controls/risk/. Finance owns core/reporting/ and db/reporting/ | Independent assurance | EG02 EG03 EG04 EG05 EG06 EG08 EG11 |
| I2 | I1 P3 | Simulation owns simulation/runtime/. Channels owns clients/oversight/ and clients/controller/ | Audit and channel QA | EG03 EG05 EG06 EG08 EG11 |
| R1 | I2 | Platform owns deploy/private/, deploy/cloud/, observability/. QA owns benchmarks/ | Release assurance | EG01–EG12 |

F2 and F3 use isolated account and instruction test doubles for references owned by D1. Only create foreign keys to already available relations. D1 integrates the real targets and validates all deferred links before accepting writes. F1 provides a migration runner. Each schema editor supplies their own migrations in dependency order. P3 can use approved fixtures while P1 and P2 develop. I2 must exercise integrated services.

## Inputs, assertions and recovery

| ID | Fixture and success condition | Adversarial check | Recovery |
| --- | --- | --- | --- |
| F0 | Clean checkout builds twice with pinned dependencies. Decode [API examples](API.md) in Java, Go and TypeScript with 300000 piastres | Reject fractional money and incompatible event schema | Restore last compatible contract bundle and regenerate clients |
| F1 | Start isolated A and B with the same local IDs. Persist A through restart and reset B | Reject production adapter config and foreign run references | Restore A from snapshot and compare fixture digest |
| F2 | Post [payroll entries](LEDGER.md) and independently sum 18,500 per side. Rebuild balances | Race two 80 debits against 100 with no overdraft. Exactly one commits. Fail one unbalanced book despite balanced global totals | Restart after commit and retry original effect. Balance remains 20 |
| F3 | Assign a preparer and eligible second signatory. Verify mandates and time boundaries | Verify revoked parent delegation invalidates child grants. Deny second login of preparer, expired authority, unrelated case access and conflicted auditor | Revoke grant and confirm cached session loses access |
| F4 | Generate identical ordered inputs twice from one seed. Verify capital is allocated once | Reject impossible role counts and unbalanced opening data | Resume from saved ordinal and compare stream digest |
| F5 | Render every [design state](DESIGN_SYSTEM.md) in both directions and normalize both sample amounts to 123450 | Switch locale mid-review. Preserve reference, amount and focus. Reject ambiguous input | Restore previous catalog and rerender without resending |
| D1 | Open company and employee accounts. Deposit 10,000, approve 3,000, withdraw 500. Expect 7,000 and 2,500 | Reject stale revision, insufficient cash and repeated capture. Test reversal separately. Repeat the same business ID under a fresh key and expect no new effect. A new ID with equal terms creates a distinct payment | Lose approval response, retry and verify one payment |
| D2 | Run [cross-channel scenario](CHANNELS.md) on first web clients with 14,500 closing cash. Full device matrix follows in I2 | Count B at 4,450. Block clean close pending review. Disconnect event stream | Restart close, reconnect and compare statement, positions and signed snapshot |
| P1 | Authorize 100, capture 70, release 30 and refund 20. Net debit 50. Reconcile peer and complaint deadlines | Duplicate capture, provisional credit spending, late peer confirmation across close, expired hold and unauthorized case disclosure | Replay delayed messages with one economic effect and one complaint reference |
| P2 | Run [dual banking fixtures](INSTITUTION.md#dual-banking-contract). Expect 200 accrued and 9,900 gross outstanding in separate cases | Reject 21 beyond remaining 20 of overdraft headroom. Reject sale before possession, duplicate sale, expired template and related-party breach | Replay accrual and collection after interruption with unchanged terms and balances |
| P3 | Walk each [screen flow](SCREENS.md) on assigned devices in both languages | Deny out-of-scope staff action, clear prior kiosk session and test offline retry | Reconnect against authoritative instruction and regenerate receipt |
| I1 | Rebuild [loss fixture](CHART.md) with 60 remaining equity and independent insolvency case with −20 equity. Reconcile trial balance, peer statements and reporting cells | Reject reuse of collateral and self-approved adjustments. Distinguish illiquidity from negative equity | Resume interrupted quarter and year close. Preserve previous statement versions |
| I2 | Replay [institutional year](SIMULATION.md), verify ten application families, two distinct external auditors and direct reporting | Compare deposit flight with credit losses. Reject executive suppression of findings | Resume recorded checkpoint and compare financial totals and open cases |
| R1 | Execute [deployment](DEPLOYMENT.md) and [capacity](SCALE.md) matrices. Publish per-target measurements and full bilingual evidence | Inject commit timeout, queue lag and writer loss. Fail on missing acknowledged effect or duplicate | Fence old writer, restore snapshot and replay logs. Reconcile before reopening |

No ticket can self-certify its financial outcomes. The independent reviewer records evidence and residual risks separately from the author. Use [planning review](REVIEW.md) for design findings and outstanding gates.
