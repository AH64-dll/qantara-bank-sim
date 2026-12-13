# Independent architecture and financial review

An independent agent inspected the planning documents and recalculated the examples before implementation. The integration lead applied the corrections below. The reviewer did not retest the revised documents. This review covers internal design consistency only. It provides no external audit opinion, regulatory clearance or product certification.

| Priority | Finding | Design correction | Implementation proof still required |
| --- | --- | --- | --- |
| High | A provisional credit could enter spendable deposits | [J04](CHART.md) routes it to 2130 until final receipt and beneficiary match | P1 timeout, rejection, duplicate confirmation and rollover |
| High | Two transport keys could create the same payment twice | [API v1](API.md) and [instruction uniqueness](SCHEMA.md) bind the business ID to the initiating party and creation hash | D1 same intent with new key, conflicting payload and intentional second payment |
| High | Lines lacked the detail needed to reconcile inter-book and contract balances | Typed line references and matching reciprocal pairs in [schema](SCHEMA.md) | F2 reject missing subsidiary evidence. P2 reverse before and after settlement |
| High | Overdraft ceiling could be reused after a draw | [Availability rule](LEDGER.md) deducts utilized 1220 principal under lock | P2 draw 80 of 100, reject 21 and race two further draws of 20 |
| High | A login-level role could bypass person-level conflicts or revocation | [Person grants](SCHEMA.md) include action, purpose, policy, parent, expiry and revocation | F3 test conflicts across logins and revoked parent authority |
| Medium | Settlement and value date could be conflated | Store separate dates, peer reference and confirmation instant | P1 late confirmation spanning a sealed period |
| Medium | Recovery required an undefined global sequence | [Deployment](DEPLOYMENT.md) freezes a journal digest, log position and pending IDs | R1 compare restored state and replay effects under one writer |
| Medium | The original loss test retained positive equity | Added a distinct [insolvency run](CHART.md) with negative equity | I1 demonstrate that drawing funds cannot restore net worth |

## Independent arithmetic and next gates

The reviewer confirmed the original payroll totals, 73-day accrual, sale balance and equity after allowance. The additional insolvency example is a proposed regression case. Keep expected values outside production code. Reject aggregate-only reconciliation when individual books disagree.

The planning baseline supports F0. Before financial acceptance, require independent implementation evidence for every row. Before representing the simulator as faithful to Egyptian practice, resolve [open review items](EGYPT.md) including prudential calibration, legal applicability, accounting policy and Islamic product governance. Before deployment qualification, pin environment budgets, performance targets and recovery objectives.
