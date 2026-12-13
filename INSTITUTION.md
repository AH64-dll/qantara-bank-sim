# Full institutional simulation | Integration contract

The complete release must sustain an operating institution over time. The two-branch exercise in PLAN.md is a small regression fixture only. The proposed reference run spans one accelerated calendar year, multiple branches, peer institutions and a second run under stress. Configurable scale is mandatory. Use [the scale test plan](SCALE.md) to distinguish proposed targets from measured capacity.

## Work packages and prerequisites

| Package | Depends on | Deliverable and independent check |
| --- | --- | --- |
| 01 Governance and identity | EGYPT.md | Organization, delegated limits, committee workflows, role conflicts, approvals and supervisor. Prove blocked self-approval across multiple logins for the same person. |
| 02 Clock and economy | Shared event schema | Cairo calendar, real-time and accelerated modes, seeded households, employers, merchants, peer institutions, wages, spending, unemployment, delinquency and rate shocks. Generate configurable populations and workloads. Replay a fixed seed and recorded human inputs. |
| 03 Accounting | Currency and clock contracts | Journal, customer subledgers, chart of accounts, accruals, holds, corrections and immutable close snapshots. Rebuild totals independently from postings. |
| 04 Business channels | 01–03 | Retail, corporate, teller, ATM, cards, lending, collections, customer rights and restricted AML cases. Apply the [channel contract](CHANNELS.md) across packages 01–09. Human and synthetic users invoke the same business operations. |
| 05 Settlement | 02–04 | Independent peer ledger, instant transfers, batch clearing, gross settlement, cutoffs, queued obligations, returns and independent statements. Reconcile after duplicate and delayed deliveries. |
| 06 Treasury | 03, 05 | Vault inventories, settlement balances, collateral, securities, interbank borrowing, maturity ladders, funding costs and asset/liability committee decisions. Prohibit double use of pledged assets. |
| 07 Independent risk | 03–06 | Credit exposures, concentration, impairment, interest-rate shocks, operational incidents, risk-weighted assets, capital and liquidity metrics. Demonstrate separate liquidity and solvency failures. |
| 08 Finance and assurance | 01–07 | Trial balance, statement of financial position, income, cash flows, changes in equity, disclosures and regulatory simulation. Trace a report cell back to source entries and policy version. |
| 09 Platform and independent QA | Begin alongside 01–03 | [Local, private server and cloud deployment](DEPLOYMENT.md), backups, failover, observability, reconciliation harness, fault injection, load and replay tests. Measure capacity independently of the generator. Validate ledger integrity after restart during close. |

## Dual banking contract

Both divisions are required. The following structure and first products are proposed simulation choices under EG12.

- **01 and 03** share customer identity, calendar and posting engine. Each account, contract, journal line and treasury position belongs to a book. Resolve the book from authorized records, enforce branch and staff permissions, and pin the contract and posting policy versions. One customer may hold accounts in both divisions. Reject changes that silently reclassify an existing account.
- **04** assigns separate product owners. Start with a conventional current account and interest-bearing loan, plus an Islamic current account and Murabaha sale. Use distinct schedules, disclosures, arrears, cancellation and early settlement rules. Require reviewed policies for each enabled path. Consider Ijarah, Mudarabah and Musharakah as subsequent contract families.
- **05 and 06** keep separate funding and eligible asset inventories. A customer transfer between divisions needs explicit clearing entries. Block unauthorized treasury sweeps. A shortfall in one book must remain visible even when the other has excess liquidity.
- **07 through 09** reconcile exposures, earnings and cash by book before combining reports. Allocate opening capital once across books. Eliminate matched internal balances in institution totals and block close on unmatched items. Run both books through baseline, stress and restart tests.

### Acceptance fixtures

1. In a separate funded fixture, issue a conventional 10,000 EGP loan at 10% simple annual interest on an actual/365 basis. After 73 days without repayment, accrued interest is 200 EGP. Repeating close leaves the amount unchanged.
2. The Islamic division buys an asset for 10,000 EGP. Record supplier payment and evidence of ownership and possession before resale for 11,000 EGP in ten equal installments. Reject sale before acquisition and duplicate sale of the same asset. After one payment, gross contractual installments outstanding total 9,900 EGP. Keep profit recognition separate from cash collection. A rate shock cannot change the agreed sale price or trigger conventional interest.
3. Transfer 300 EGP from a conventional deposit to an Islamic deposit. Debit the sending deposit and credit an internal payable. Debit the receiving book’s internal receivable and credit the receiving deposit. Commit both sides atomically. After elimination, total customer deposits are unchanged. Retry after a lost reply and reverse once. Verify both books return to opening balances with the audit trail intact.

## Accounting and operational rules

- Every posted transaction balances by currency and legal entity. Ordinary repayable deposits are liabilities. Classify investment products under their own reviewed terms. A conventional loan drawdown debits loans and credits the borrower's deposit. A cash withdrawal debits deposits and credits cash. Interest, provisions, fees and write-offs have separate posting rules. A scenario generator cannot directly edit balances.
- Separate instruction, authorization, reservation, clearing, final settlement and reconciliation. Internal transfers need no interbank settlement. External payments use explicit clearing accounts and independently maintained peer records. A timeout cannot silently release a settled obligation or create a second debit.
- Keep event time, posting time, business date, value date and settlement date distinct. Pin policy versions and close cutoffs. Keep instant channels available through rollover. Route later entries into the proper open period and link corrections to originals.
- Each day reconcile tills, vaults, ATMs, payment positions and subledgers. Apply book-specific accruals and profit recognition, age loans and sale receivables, calculate exposures, review discrepancies and produce a signed close. Restart each step without double booking. Record unresolved exceptions with owners and severity. Block unapproved material breaks.
- At month and quarter end reconcile impairment, capital, funding, income and cash flows. At year end roll earnings into equity under approved rules. Preserve original and revised statements independently.

## Reference scenario

1. Seed 5 billion simulated EGP as a debit to settlement assets and credit to paid-in capital. Allocate cash to branches by reducing settlement assets. Record reciprocal movements in the peer environment. Create deposits through funded activity and loans through authorized origination.
2. Run payroll, purchases, bills, cash withdrawals, loan servicing and interbank transfers. A payroll delay changes household cash flows and missed payments. A rate shock changes repricing and funding costs. Each change must be explainable from recorded inputs.
3. Inject a settlement delay and a withdrawal surge. Show a bank with positive equity and inadequate immediately available funds. Treasury can raise secured funding only against eligible available collateral. Record costs and unresolved obligations.
4. Separately increase credit losses. Show provisions reducing earnings and equity. Borrowing raises cash and debt equally at inception and cannot cure the equity loss. Risk reports breaches independently to its committee.
5. Replay the baseline and stressed paths. Compare liquidity, arrears, profit, capital, settlement failures, customer cases and recovery actions. Require all journal checks to pass even when the simulated institution fails.

## Release evidence

Include the bilingual platform test matrix and linked cross-channel transaction evidence. Provide reproducible scenario inputs, policy versions, role matrix, ledger reconciliation, financial statements, daily close logs, quarterly committee records, independent auditor findings, incident timeline, recovery results and measured capacity. Tag every report as simulated. Demonstrate that identical inputs give identical financial totals, each committed event has one economic effect and unbalanced or unexplained differences are detected by an independent checker.
