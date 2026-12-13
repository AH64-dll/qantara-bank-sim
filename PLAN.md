# Egyptian bank simulation | Master plan

## Confirmed direction

Build a deployed, multi-user Egyptian bank simulation with real-time transactions in Egyptian pounds (EGP). Cover individuals, small and medium businesses, large companies, bank personnel and oversight teams. Model the institution and its daily operations as well as customer channels. See [developer setup](README.md) for the implementation and local verification commands.

Full institutional depth is confirmed. Double-entry accounting, liquidity, treasury, settlement, risk, daily closing, financial reporting and simulated economic activity are required for release.

Both conventional and Islamic banking are required for release. The proposed design uses one fictional institution with two divisions. Conventional products can be demonstrated first. Build division boundaries into the foundations and test both before release.

Configurable scale is confirmed. The simulation must verify financial correctness, responsiveness and recovery at different sizes. Use the [scale and simulation test plan](SCALE.md) for proposed workloads, agent responsibilities and evidence required for capacity claims.

The complete [application and language matrix](CHANNELS.md) is required for release. All ten application families must support Arabic with full right-to-left layouts and English across every listed platform, including staff, oversight and simulation tools.

Hybrid deployment is confirmed. Support local development, private servers and cloud infrastructure under the [deployment plan](DEPLOYMENT.md).

Read [Egyptian governance and control register](EGYPT.md) for reporting lines, legal references and control tests. Use [institutional integration plan](INSTITUTION.md) for work packages, dependencies and multi-period release criteria. These take priority over the introductory examples below. The organization table lists functions, not reporting lines.

## Engineering baseline

Use the selected [technology stack](TECH_STACK.md) and [system architecture](ARCHITECTURE.md). Start implementation with [delivery ticket F0](ROADMAP.md) under the [agent ownership guide](AGENTS.md).

- [Database](DATABASE.md), [ledger](LEDGER.md) and [API](API.md) define the shared financial contracts.
- [Security](SECURITY.md), [simulation engine](SIMULATION.md) and [bilingual design system](DESIGN_SYSTEM.md) define cross-team behavior.

## Detailed planning handoff

- [Reporting lines and permissions](ORGANIZATION.md) govern [application screens and workflows](SCREENS.md).
- The [product catalog](PRODUCTS.md) maps to [posting rules and chart of accounts](CHART.md) and the [relational dictionary](SCHEMA.md).
- Read the [independent review and resolution log](REVIEW.md) before assigning the [execution cards](TICKETS.md). The first implementation ticket is F0.

## Proposed defaults to review

- Support manual, autonomous and hybrid operation, with hybrid as the proposed default.
- One primary fictional bank, a head office, configurable branches and simulated peer institutions. Two branches suffice for the first test. Cairo business dates and UTC event timestamps.
- Synthetic people, businesses, documents and account identifiers only. Label every surface and receipt as simulated. No real deposits, external payment connections or messages to real customers. Use in-app notifications and a test inbox.
- Start with a bilingual web journey and shared interface contracts. Develop mobile, desktop, tablet and kiosk clients against the same contracts. Delivery order is flexible.
- Use a modular application and a single transactional relational database initially. One accounting module owns journal writes. Agents work on modules independently using agreed interfaces.
- Store EGP as integer piastres. Separate booked balances from funds available after holds. Commit each internal transfer and its notification record together. Deliver updates after commit. On reconnect, clients fetch authoritative balances and missed activity. Proposed target is visibility in both active sessions within two seconds for 95% of internal transfers under an agreed load.
- Use configurable fictional fees, limits and product terms. No claims of Egyptian regulatory compliance. No assumption about a license or partner.

## Institutional structure

| Area | Roles and responsibilities | Example control to demonstrate |
| --- | --- | --- |
| Governance | Board, executive management, policy administrators | Approve a versioned policy and trace which transactions it governed |
| Retail | Personal customer, relationship officer | Open current and savings accounts, manage beneficiaries and inspect statements |
| Business and corporate | Company administrator, payment preparer, authorized signatory, relationship manager | Enforce company mandates and approval thresholds for payroll and supplier payments |
| Branches | Teller, head teller, vault custodian, branch manager | Open tills, process deposits and withdrawals, count cash and escalate differences |
| Operations | Payments operator, settlement reviewer, dispute handler | Resolve pending items, returns and reversals with recorded reasons |
| Credit | Loan officer, underwriter, collections officer | Separate application, decision, disbursement, repayment and arrears handling |
| Treasury | Liquidity manager, treasury reviewer | Monitor branch funding and simulated settlement positions |
| Finance | Accountant, financial controller | Reconcile customer liabilities and cash to the general ledger and close the business day |
| Risk and compliance | Risk analyst, identity reviewer, investigation officer | Review synthetic cases, record decisions and manage restrictions |
| Customer service | Support agent, complaints supervisor | Trace a payment by reference with limited data access and escalate a dispute |
| Technology | Access administrator, service operator | Grant scoped roles and restore service without direct balance edits |
| Internal audit | Independent auditor | Reconstruct actions and approvals with read-only access |

## Delivery milestones

Each milestone extends the same bank. The first demonstration is one checkpoint within the broader scope.

1. **Foundations.** Establish organization hierarchy, branch assignments, permission matrix, identity, product configuration, chart of accounts, journal, business calendar and resettable test data. Define bilingual terminology, layout direction, message catalogs and channel contracts. Validate scenario configuration and reproducible seeding. Test isolation across customers, companies, branches and division books.
2. **A working bank day.** Onboard a business and individual, deposit simulated cash, approve payroll, update both sessions, withdraw at another branch and reconcile. Run the failure tests below.
3. **Payments and servicing.** Add scheduled transfers, bills, payment returns, complaints, card authorization holds, capture, expiry, refunds and ATM simulation. Model a fictional second bank with separate settlement records.
4. **Products and credit.** Add term deposits, configurable interest and fees, consumer and business loans, repayment schedules, arrears and credit limits. Test period boundaries and early closures. Deliver a separate Islamic financing lifecycle and test both divisions through close under the [dual banking contract](INSTITUTION.md#dual-banking-contract).
5. **Institution-wide operations.** Add treasury forecasts, liquidity scenarios, risk reporting, case queues, audit sampling, financial statements and management dashboards. Test month-end close and late entries.
6. **Deployment acceptance.** Demonstrate concurrent users, accessibility, all application and platform combinations in both languages, recovery, reconciliation, monitoring and isolated demo reset. Verify the common suite on all three deployment targets. Run the scale matrix against agreed load and recovery targets. Publish the largest verified profile and any untested targets.

### Milestone 2 acceptance scenario

Use a separate miniature ledger fixture, outside the institutional capital profile. Start with recorded opening cash of 5,000 EGP at branch B against opening capital. All other balances start at zero. Ignore fees for this scenario.

| Action | Expected outcome |
| --- | --- |
| Branch A accepts 10,000 EGP from a company | Branch A cash and the company deposit balance both increase by 10,000 |
| A company preparer submits payroll of 3,000 EGP | Pending approval, no posted movement. Reject self-approval |
| A different authorized signatory approves | Company has 7,000 and employee has 3,000. Both clients see one matching reference without refreshing |
| Employee withdraws 500 at branch B | Employee has 2,500 and branch B has 4,500 cash |
| Finance closes the day | Total cash 14,500 equals deposits 9,500 plus opening capital 5,000. Match each till to an independent count and both statements to the journal |

Repeat with a cash count short by 50 EGP. Require a recorded discrepancy and supervisor review before normal close. Never silently change a balance to make the totals match.

### Egyptian payment simulations

Use separate test adapters for instant transfers, batch clearing and gross settlement. Distinguish a real-time screen update from final settlement. Display pending, accepted, rejected and returned states where applicable. No real network access. Reference the Central Bank of Egypt descriptions of [IPN](https://www.cbe.org.eg/en/payment-systems-and-services/instant-payment-network), [ACH](https://www.cbe.org.eg/en/payment-systems-and-services/payment-systems/ach) and [RTGS](https://www.cbe.org.eg/en/payment-systems-and-services/payment-systems/real-time-gross-settlement-system-rtgs). Use [Banque Misr payroll accounts](https://www.banquemisr.com/SMEs/Corporate-Banking/Payroll-Accounts-for-business) as a local business product reference.

## Separate ledger and failure tests

Use two synthetic customers and a test funding account in an isolated environment. Use one currency with two decimal places for this example. Use integer EGP piastres throughout.

1. A staff member opens two test accounts under the agreed onboarding rules. Record who approved each action.
2. Credit A with 100.00 against the test funding account. B starts at zero.
3. A sends 25.00 to B. Simulate losing the response after the transfer commits. Retry with the same request key. Both attempts must refer to the same transfer.
4. A sees 75.00 and B sees 25.00. Both statements and the staff audit history agree. A different customer cannot read either statement.
5. An authorized operator reverses the transfer under the agreed approval rules. Keep the original entries and link the compensating entries. Verify A has 100.00 and B has zero.
6. Reconcile against an independent test statement. Inject a missing entry and verify that operations can see and investigate the difference without editing history.

In a separate test, submit two simultaneous transfers of 80.00 from A with 100.00 available and overdrafts disabled. Exactly one should succeed. Verify the result again after a restart.

## Proposed agent assignments

| Owner | Deliverable | Dependency | Evidence for acceptance |
| --- | --- | --- | --- |
| Lead and product | Scope, exclusions, source of truth, lifecycle diagrams, interfaces and decision log | Confirmed scope and open decisions | Walkthrough of success, rejection, timeout and reversal with named owners |
| Conventional products | Deposit and loan terms, accruals, repayment and arrears | Accounting and identity contracts | Recalculate principal and interest independently |
| Islamic products | Contract templates, asset custody, sale, collections and simulated Sharia review | Accounting and identity contracts, EG12 | Prove acquisition before sale and reject unapproved terms |
| Accounting | Journal, postings, balance calculations and reconciliation rules | Agreed accounting model | Entries balance per currency, balances rebuild from history, concurrent debits respect limits |
| Identity and access | Customer and staff roles, account access, approvals and audit events | Ownership and permissions matrix | Tests reject cross-customer access and unauthorized staff actions |
| Transfers | Transfer states, duplicate handling, retries and simulated payment adapter | Posting and identity contracts | Lost replies, duplicate events and unknown outcomes do not cause duplicate transfers |
| Channel teams | All customer, employee, oversight and simulation clients in CHANNELS.md | Role matrix, localized examples and API contracts | Demonstrate each assigned platform in both languages and reconcile cross-device actions |
| Localization and accessibility | Shared terminology, message catalogs, directional layouts and document templates | Product terms and design components | Arabic and English review, keyboard and screen reader checks, exported document comparison |
| Operations | Staff console, review queue, reconciliation and exception handling | Audit and transfer event contracts | Operator can explain and resolve a discrepancy with a recorded history |
| Simulation | Scenario configuration, population generator, activity schedules and replay | Clock, identity and product contracts | Reproducible workloads at multiple sizes, including uneven branch demand |
| Platform | Isolated environments, deployment, monitoring, backups and recovery | Environment and service targets | Per-target setup, isolation, upgrade and reconciled restore evidence |
| Independent verification | Acceptance suite, failure scenarios and review report | Can start from agreed examples | Repeatable evidence for every acceptance case and unresolved risks |

## Execution order

1. Agree on the operating model and first customer journey. Record open questions and excluded features.
2. The lead publishes versioned contracts for money, account ownership, balances, transfer states, errors, request keys and audit events. Each contract has one editor. Review changes with affected owners.
3. Accounting, identity, platform and verification work in parallel. Customer and staff interfaces can use agreed examples. Integrate transfers against the real test ledger before accepting the first milestone.
4. Run the complete journey in a deployed test environment. Record test results, build revision, recovery evidence and remaining defects. Assign an owner to each gap.
5. Repeat for each milestone. Assign a product owner and independent reviewer per module. Foreign exchange remains a future decision outside the EGP release.

## Separate real-money decision

Before a real-money pilot, identify the accountable institution, verify jurisdiction-specific obligations from official sources and qualified local advice, and document who owns customer funds, screening, disputes, settlement, reporting and incident response. Obtain applicable approvals and independent security and financial controls reviews. Agree pilot limits, escalation contacts, stop conditions and reconciliation procedures with the operator. A successful simulation alone cannot authorize a pilot.

## Required fields for each future agent ticket

Owner, allowed files, dependencies, contract version, expected behavior, failure cases, out-of-scope work, test commands, evidence, reviewer and rollback or recovery procedure. The integration lead resolves cross-team changes before merging.
