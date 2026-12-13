# Screen inventory and workflows

Use each row as an ordered journey. Arrows separate screens. The ID identifies a test suite across every applicable platform in [CHANNELS.md](CHANNELS.md). The [permission matrix](ORGANIZATION.md) governs entry and each transition. The ticket indicates the earliest domain integration, with packaging in P3 or I2 and final verification in R1.

## Shared entry and recovery

- **S01** — Environment and language → sign in → select authorized organization and role → workspace. Offer Arabic and English before sign-in. Keep the simulation label visible. Show only assigned tasks, with pending count, last update and context.
- **S02** — Review → authorize → outcome → history. Show masked parties, amount, fees, business date, division and revision. Preserve the original request key across language switches and transport retries. On uncertain outcome show status retrieval. Never present a second payment as recovery.
- **S03** — Inbox → notification → authorized object. On reconnect fetch missed activity and current positions. Recheck permission before opening a link. End the session and clear private content on shared-device timeout.

## Public, personal and corporate channels

| ID and ticket | Application and screens | Required result or exception |
| --- | --- | --- |
| W01 P2 | Public web · Home → division → compare products → terms → eligibility | Explain pricing and obligations by product. Mark expired offers unavailable |
| W02 D1 | Public web · Start synthetic application → ownership details → review → reference | Save incomplete draft, resume after authentication and hand off to E01 |
| R01 D1 | Personal · Dashboard → open account → terms → consent → application status | Show pending review without making funds available prematurely |
| R02 D2 | Personal · Accounts → position → entries → transaction detail → statement | Distinguish holds from posted amounts and preserve exact statement cutoff |
| R03 D2 | Personal · Beneficiaries → destination → amount → S02 → receipt | Deny insufficient funds and link authorized reversals to originals |
| R04 P1 | Personal · Pay bills → supplier → date or recurrence → confirmation → upcoming payments | Display failed occurrence separately and preserve earlier payments on cancellation |
| R05 P1 | Personal · Cards → limits or freeze → authorization history → dispute | Show reserved and captured amounts separately and track dispute status |
| R06 P2 | Personal · Financing → quotation → disclosures → contract → installments → settlement quote | Show principal and interest or asset cost and sale profit according to book |
| R07 P1 | Personal · Help → complaint → reference → response → objection → escalation | Display working-day deadlines and independent second response under EG10 |
| C01 D1 | Corporate · Company → mandate → owner and signatory details → independent verification | Pending changes convey no new approval rights |
| C02 D2 | Corporate · Payroll → enter items → validate → batch totals → submit → approvals inbox → S02 | Separate preparer and signatory. Show approved revision and per-item failures |
| C03 P1 | Corporate · Suppliers → payment file → duplicate review → authorize → settlement tracker | Separate queued, settled and returned items. Show reasons and reconciliation export |
| C04 P2 | Corporate · Facilities → utilization → draw request → authorized decision → repayment schedule | Block over-limit requests and show available facility after draw |

## Employee banking workspaces

| ID and ticket | Screens | Required result or exception |
| --- | --- | --- |
| E01 D1 | Intake → person or company → ownership tree → mandate → reviewer queue → account activation | Block unresolved beneficial owners. Keep investigations restricted |
| E02 P2 | Product versions → eligibility and pricing → posting mapping → reviews → publication | Require valid approvals for the book. Preserve prior versions |
| E03 P2 | Credit queue → linked exposures → credit report → decision → fulfillment | Block stale reports and require acquisition evidence before Islamic resale |
| E04 P2 | Arrears → contact log → restructuring proposal → decision → revised schedule | Original schedule stays available and reviewer differs from maker |
| E05 P1 | Payments → clearing batches → peer statement → mismatch → return or investigation | A timeout remains pending until a definitive reply |
| E06 P1 | Cards → authorization timeline → capture evidence → dispute → refund decision | Prevent duplicate refund and release only unused hold |
| E07 P1 | Support → complaint clock → response draft → second review → escalation | Show safe customer-facing history separate from confidential evidence |
| E08 I1 | Treasury → maturity ladder → funding quote → collateral → independent approval → position | Reject already pledged collateral. Show residual gap |
| E09 I1 | Risk → breach → exposure detail → committee submission → response → retest | Preserve unresolved breaches despite management disagreement |
| E10 I1 | Compliance → control evidence → exception → Audit Committee report | Preserve independent publication history |
| E11 I1 | Restricted AML queue → related parties → findings → officer review → simulated report receipt | Hide even case existence from ordinary staff and customer search |
| E12 D2 | Finance → trial balance → cash and subledger breaks → sign-off → close snapshot | Block material unresolved differences and resume interrupted close once |
| E13 I1 | Reporting → period → statement → source drill-down → release approval → filing | Tie figures to immutable cutoff and preserve revised versions |
| E14 I1 | Governance → appointments → committee agenda → conflicts → vote → minutes | Check terms, attendance and quorum. Preserve recusal |
| E15 I1 | Audit → sample → work papers → finding → independent retest | External reviewers receive only released evidence and separate identities |
| E16 F3 | Staff directory → transfer or role request → conflict review → grant → revocation history | Reject self-grants and invalidate previous assignment |
| E17 D2 | Technology → service health → incident → recovery status → reconciliation evidence | No manual balance or approval controls |
| E18 I1 | Privacy → disclosure request → legal grounds → authorized subset → release register | Reject expired authorization and restrict closed-account history |

## Branch, oversight and simulation

| ID and ticket | Application and screens | Required result or exception |
| --- | --- | --- |
| T01 D2 | Teller · Shift → till assignment → opening count → cash transaction → receipt → closing count | Deposits and withdrawals update correct till. Route variance to B02 |
| B01 D2 | Branch · Roster → shift handover → vault request → dual custody → release | Require distinct witnesses and eligible manager |
| B02 D2 | Branch · Cash differences → independent recount → findings → controller referral → resolution | Preserve original shortage and link approved adjustments |
| K01 P1 | ATM · Language → simulated card session → account → balance or withdrawal → dispense result → receipt → exit | Match cash inventory to posting. Route uncertain dispense to investigation and clear private state |
| X01 I1 | Executive · Overview → division → liquidity, earnings or risk → stress comparison → recovery action | Show freshness and unmet obligations. Limit drill-down to permitted aggregates |
| V01 I1 | Supervisor · Filing inbox → statement detail → request explanation → remediation → retest | Link every response to a released version and prevent payment access |
| M01 F4 | Simulation · Profile → population and seed → funding validation → preview → start → live clock | Display resource estimate and reject inconsistent opening totals |
| M02 I2 | Simulation · Timeline → schedule shock → pause → checkpoint → resume → replay comparison | Show cause, affected actors, journal differences and unresolved obligations |

## Acceptance evidence

F5 prepares bilingual mock screens for S01–S03, C02, T01 and E12. P3 and I2 extend to the full matrix. Run [cross-channel scenarios](CHANNELS.md#cross-channel-acceptance) including both language directions. For each journey, record actor, platform, locale, build, policy, initial state, request and result references, screen captures and relevant journal evidence. Verify empty, loading, denied, invalid, disconnected and completed states where applicable. Apply the [design system](DESIGN_SYSTEM.md) to accessibility, Arabic reading order, printed output and mixed-script references. Treat mismatched outcomes as release failures.
