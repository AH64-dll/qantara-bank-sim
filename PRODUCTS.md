# Product catalog v1

This is the simulated EGP release catalog. Each row specifies a product family, accountable owner, book eligibility, activation [ticket](ROADMAP.md), [posting rules](CHART.md) and an acceptance condition. B permits separate conventional and Islamic versions. C and I restrict use to one book. Enabling a B product in I requires its own EG12 decision, including fees and funding. Never substitute terms from another book.

## Version and ownership

A published version fixes product ID, revision, book, applicable segments, eligible branches and channels, effective interval, currency, bilateral terms, minimum and maximum amount, fees, rate or sale formula, schedule, calendar, rounding, early exit, arrears, risk limits, disclosure keys in Arabic and English, GL rule version and approver references. An omitted decision prevents activation. Explicit zero rates and fees are valid.

Draft → independent risk and finance reviews → Islamic review when applicable → approval → effective → withdrawn for new contracts → retired after obligations end. Record refusals and return changes for fresh review. A contract retains the version accepted by the customer. Suspend new business separately from collections, dispute handling and payouts. Require recorded amendments for changes to existing terms.

## Retail, SME and corporate offering

| ID | Product and owner | Book | Ticket | Rules | Workflow and decisive test |
| --- | --- | --- | --- | --- | --- |
| AC01 | Individual current, Retail | B | D1 | J02–J04 | Verify applicant and account mandate. Deposit, transfer and close at zero only after open holds and claims resolve |
| AC02 | SME and corporate current, Business | B | D1 | J02–J04 | Verify beneficial owners and signing limits. Revoke a signer before approval and deny execution |
| PY01 | Payroll and supplier files, Business | B | D1 | J02–J03 | Approve immutable total and item list. Reject same-person approval and duplicate salary lines by source item ID |
| CS01 | Branch cash, Operations | B | D1 | J01–J02, J12 | Open till, accept deposit, withdraw and count. Prevent withdrawal beyond physical cash |
| PY02 | Instant, batch and gross transfers, Operations | B | P1 | J04 | Respect rail cutoffs and peer outcomes. A delayed answer remains pending and a later confirmation posts once |
| PY03 | Scheduled payments and bills, Operations | B | P1 | J02–J04 | Unique occurrence per schedule date. Cancel future occurrences without undoing a settled bill |
| CD01 | Virtual and physical debit cards, Cards | B | P1 | J05 | Issue, activate, authorize, capture, reverse, refund and expire. Freeze new spending while preserving valid previous obligations |
| CS02 | ATM service, Operations | B | P1 | J01–J02 | Check balance, reserve and confirm dispense. Ambiguous dispense creates a case pending independent terminal evidence |
| SV01 | Disputes and complaints, Customer rights | B | P1 | J04–J05 | Issue case reference and track EG10 review. A refund requires separate approval and original payment linkage |
| AC03 | Savings, Retail | C | P2 | J02, J06 | Accrue on eligible daily balance, credit on scheduled date. Replaying cutoff cannot double credit |
| AC04 | Fixed term, Deposits | C | P2 | J06 | Fund from current, accrue, mature or renew with consent. Reject unscheduled break without a quoted settlement |
| CR01 | Personal installment loan, Retail credit | C | P2 | J07, J09 | Assess affordability, approve, draw and service. Reconcile interest and principal after partial payment |
| CR02 | SME and corporate term loan, Business credit | C | P2 | J07, J09 | Aggregate related exposures before approval. Reject over-limit draw even when another facility is concurrently approved |
| CR03 | Overdraft, Credit | C | P2 | J07, J09 | Reserve facility headroom, advance shortfall and sweep repayment. Never count borrowed proceeds twice |
| CD02 | Revolving credit card, Cards | C | P2 | J05, J07, J09 | Reserve limit, capture, issue statement, collect and age arrears. Reopen headroom only for eligible payments or releases |
| IS01 | Murabaha for goods and equipment, Islamic finance | I | P2 | J08–J09 | Review supplier, acquire asset and record possession before sale. Reject duplicate sale or conventional interest on late payment |
| SV02 | Collections, Credit servicing | B | P2 | J07–J09 | Age overdue installments, review hardship, amend prospectively and approve write-off. Preserve original schedule and linked recovery |

## Institutional services

| ID | Product and owner | Book | Ticket | Rules | Workflow and decisive test |
| --- | --- | --- | --- | --- | --- |
| TR01 | Settlement liquidity, Treasury | B | I1 | J01, J03–J04 | Forecast cash, queue obligations and reconcile book-level funding. Deny unauthorized sweeps |
| TR02 | Secured funding, Treasury | C | I1 | J10 | Approve deal, pledge eligible lot, draw, accrue and repay. Reject reuse of pledged capacity |
| TR03 | Placements and securities, Treasury | C | I1 | J10 | Purchase or place at par, accrue and redeem. Block disposal of encumbered quantity |
| FN01 | Institutional administration, Finance | B | I1 | J11–J13 | Pay staff and suppliers, depreciate equipment, assess fictional tax and close. Trace every expense to source |

For I, model available cash, customer inflows, withdrawals and settlement obligations. A shortage can remain unresolved. Additional Islamic funding structures require separately reviewed contracts. Ijarah, Mudarabah, Musharakah, investment pools, mortgages, trade guarantees and foreign exchange are expansion candidates. Do not activate them with approximated GL mappings.

## Deterministic test terms

These examples isolate mechanics. They are fictional scenarios and do not set commercial pricing.

- **PY01** Use the [bank day](PLAN.md#milestone-2-acceptance-scenario) with fees and overdrafts disabled. Execute a separate 300 EGP cross-book payment and reconcile J03 before and after reversal.
- **CD01** Start with 1,000 EGP booked. Authorize 300 and capture 220 as final. Availability progresses from 1,000 to 700 to 780. A settled 20 refund leaves 800. A duplicate refund ID leaves 800.
- **AC04** Deposit 36,500 EGP at simple 5% actual/365 for 20 days. Accrue 100 EGP. Pay 36,600 at maturity with no renewal or withholding.
- **CR01** Use the [73-day fixture](INSTITUTION.md#acceptance-fixtures). A 700 EGP payment allocated to 200 interest then principal leaves 9,500 principal and zero unpaid interest.
- **IS01** On a 10,000 cost and 11,000 price, collect one 1,100 installment. With a separately approved illustrative 100 profit release at the cutoff, gross due is 9,900, deferred profit 900 and carrying value 9,000 before impairment. Retry both events independently.
- **TR02** A fictional 100 EGP eligible lot with 20% haircut supports at most 80 EGP borrowing. Concurrent requests for 60 and 40 cannot both succeed. Rejected requests leave no pledge.

Use [EG04, EG07, EG09, EG10, EG11 and EG12](EGYPT.md) for exposure, confidentiality, review, customer rights, funding and product controls. For each activated version, record a successful journey and a denial in both languages, expected journal lines, independent reviewer, policy snapshot and source-linked statement.
