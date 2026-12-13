# Institutional hierarchy and permissions

This is the proposed operating model for one fictional bank, policy ORG-1. The [Egyptian control register](EGYPT.md) describes the reference rules and open questions. Roles, thresholds and internal routing below are simulation choices. Apply [security rules](SECURITY.md) in every client and service.

## Authority and reporting

| Governing body | Responsible units | Decision and evidence |
| --- | --- | --- |
| Shareholders in general assembly | Assembly chair and registrar | Record ownership, ultimate owners, source of funds, votes and board elections. Keep governance voting separate from customer privileges |
| Board of directors | Chair, directors, board secretary and chief executive | Approve strategy, limits, recovery plan and delegations. Record agenda, conflicts, recusals, minutes and director terms |
| Board Audit Committee | Internal Audit and separately headed Compliance including restricted AML team | Receive independent findings directly. Record three non-executive members, quarterly meetings and attendance by two distinct eligible external auditors |
| Board Risk Committee | Independent credit, market, liquidity and operational risk teams | Receive breaches and challenge management responses. Preserve dissent and unresolved findings |
| Board Governance and Nominations Committee | Appointment and succession reviewers | Evaluate fitness, conflicts, term expiry and simulated appointment clearance |
| Board Remuneration Committee | Compensation reviewers | Review incentives and related conflicts, exclude affected members from votes |
| Islamic product review panel | Independent simulated Sharia reviewers | Review specific contract versions. Record validity dates, conditions and rejection reasons |
| Chief executive | Business, operations, finance, treasury, technology and corporate services heads | Execute board decisions. Cannot withdraw independent reports or override board limits |
| Executive asset and liability committee | Treasury, finance, business and risk representatives | Set funding actions within authority, record gaps and escalate limit changes to the board |

Business heads manage retail, SME, corporate, product and origination teams by division. Operations manages the branch network, central payments, cards, servicing and collections. Regional managers supervise branch managers. Each branch has a head teller, tellers, vault custodians and service officers. Customer rights has a separate escalation route from the original service team. Corporate services coordinates HR, legal and facilities. Finance owns control and reporting. Technology operates platforms and identity provisioning.

The supervisor, external auditors, simulated financial intelligence unit, peer institutions and settlement operators remain outside the executive hierarchy. Simulation operators manage scenario state outside the bank. A reporting line grants no implicit access to subordinate records.

## Grant and decision model

A grant binds one person to an action, run, institution, unit, branch set, book set, object scope, purpose, effective interval and policy version. Add amount, daily aggregate and delegation ceilings where relevant. A required but missing limit denies execution. Explicit denials take precedence. A login maps to one stable person. Evaluate the entire approval history against that person across all logins.

1. HR records assignment or transfer. The responsible unit requests grants and the role owner approves. Identity provisioning applies only the approved scope. Revoke old grants, sessions and pending authority on departure or transfer.
2. Require conflict checks before granting and again before executing. Audit cannot operate its audited process. Platform administrators cannot grant themselves business rights. Time-limited cover cannot expand the delegator's authority or bypass a conflict.
3. Resolve active authority and object ownership, then check the instruction version, applicable limits and independent approvals in the write transaction. Edits invalidate approval. An expired or revoked signatory requires replacement before execution.
4. Record subject, person, run, action, object, purpose, policy, decision, timestamp and correlation ID. Deny unspecified actions. Enforce identical restrictions for exports, search, subscriptions, notifications and direct API access.

## Permission matrix

Each row names the permitted work and the independent decision or restriction. Approval never grants the ability to write directly to the journal. Management approvals apply only within recorded delegation.

| Role and scope | Permitted work | Independent decision or prohibition |
| --- | --- | --- |
| Registrar and board secretary | Prepare registers, meeting packs and appointment records | Eligible members vote, secretary cannot invent votes |
| Director or committee member | Read assigned materials and vote on eligible items | Require configured quorum after recusals and the proper mandate |
| CEO and business heads | Propose plans and view authorized aggregates | Board approves reserved matters, no blanket customer access |
| HR officer and regional manager | Record assignments and propose branch coverage | Unit owner approves access separately |
| Relationship or service officer | Collect synthetic onboarding evidence and propose accounts | Independent identity reviewer confirms owners and eligibility |
| Identity reviewer | Resolve beneficial owners, verify mandates and review onboarding | Escalate unresolved risk, no approval of own submissions |
| Product manager | Draft terms, schedules and eligibility by book | Finance approves mappings and independent Islamic review applies under EG12 |
| Loan officer | Prepare exposure, collateral and credit file | Underwriter and delegated credit authority decide separately |
| Underwriter and credit authority | Assess related parties, record recommendation and decision | Different people recommend and approve. Stop restricted insider cases under EG04 |
| Collections officer | Record arrears contact and propose restructuring | Credit authority approves changes, controller approves write-offs |
| Teller | Operate assigned open till and process authorized cash requests | Head teller checks exceptions. No own discrepancy clearance |
| Head teller and vault custodian | Count cash, propose replenishment and witness movements | Two distinct custodians attest and branch manager authorizes vault release |
| Branch manager | Assign shifts and review cash variances | Controller separately approves financial adjustments |
| Payment operator and settlement reviewer | Trace instructions, compare statements and propose returns | Independent reviewer authorizes eligible returns, never clear an unknown outcome manually |
| Card and dispute officer | Apply permitted restrictions and investigate captures | Separate operations approver authorizes refunds |
| Support and customer rights officers | Log complaints, issue references and deliver responses | Different reviewer handles objections. No AML case access |
| Treasury dealer | Propose funding, securities and collateral allocations | Treasury reviewer checks available assets, book and limits before execution |
| Finance accountant | Prepare reconciliations, close steps, filings and corrections | Controller approves independent evidence, adjustments and release versions |
| Risk analyst and head of risk | Monitor exposures and escalate breaches to Risk Committee | Cannot originate the exposures under review or alter board limits |
| Compliance officer and head | Assess assigned controls and report to Audit Committee | No suppression by executive management |
| AML investigator and reporting officer | Investigate assigned cases and prepare restricted reports | Separate officer releases only to simulated intelligence queue |
| Legal or privacy reviewer | Review exceptional disclosure grounds, scope and expiry | Separate authorized custodian releases approved subset only |
| Internal auditor | Inspect assigned evidence and record independent retests | Cannot repair or close own operational exception |
| External auditor | Inspect released work papers and report findings independently | Reject shareholder conflicts and duplicate auditor identities |
| Access administrator and service operator | Apply approved grants or manage deployment health respectively | No transaction decisions or unrestricted case data |
| Individual customer | Manage own authorized accounts and instructions | No other customer's data |
| Company administrator, preparer and signatory | Propose mandates, prepare batches and authorize under verified mandates respectively | Independent mandate verification and no self-approval |
| Supervisor | Inspect released filings, request explanations and retest actions | No customer payments or unrestricted banking console |
| Simulated peers, settlement and intelligence actors | Respond to assigned messages within their own institution | No bank book access or authority to approve customer instructions |
| Simulation controller | Seed approved fixtures, schedule shocks and compare outcomes | Cannot directly change balances or approve actor requests |

## Test the delegation model

Use a fictional mandate with one independent signature through 300,000 piastres and two above it, plus a daily cap of 1,000,000 piastres. Scope it to one corporate account and one book. These values apply to this test only.

- **F3 and D1** — Accept the 300,000 payroll with one other person. Require two different approvers at 300,001. Reject a duplicate identity, stale revision, revoked role and wrong book. Race two 600,000 instructions with sufficient funds in a fresh day. At most one may consume the cap.
- **D2 and P1** — Test a branch transfer during an open shift. Preserve the original till owner's history and require a supervised handover. Verify a complaint export excludes restricted cases.
- **P2** — Refuse a new Islamic contract under expired review and preserve existing contract versions. Block approval of a related-party credit file without review.
- **I1 and I2** — Attempt executive suppression of committee findings, a duplicate auditor appointment, a conflicted vote and an unauthorized filing release. Preserve denials and route eligible proceedings to the correct recipients.
- **R1** — Independent QA compares grants, decisions and denied access across [all workspaces](SCREENS.md) in both languages. Record policy versions and the relevant EG01–EG12 controls.
