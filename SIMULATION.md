# Economic simulation engine

The Go engine schedules synthetic activity against the [bank API](API.md). The bank owns financial state. Manual, autonomous and mixed participation are proposed modes. Deployment location is independent of participation mode.

## Run contract

A run manifest records engine and policy versions, seed, opening fixture digest, start date, calendar, time multiplier, actor counts, branch and book assignments, funding, command mix, scenario timeline, stop conditions and resource budget. Validate the manifest against [scale profiles](SCALE.md) before scheduling.

1. Generate stable actor IDs and deterministic random streams per actor and scenario. Seed funded opening transactions once through an authorized bootstrap operation. Reconcile the opening trial balance before starting.
2. Schedule events by business instant, priority, actor ID and per-actor sequence. Derive a stable command key from run, actor and event identity. Do not derive keys from retry count.
3. Workers submit permitted commands and record responses. Capture the order of conflicting commits, manual inputs, peer replies and clock changes. Advance simulated time only after all due work reaches a known state or a documented pending state.
4. At pause, stop new dispatch, drain in-flight work and save a checkpoint with offsets, random stream state, open obligations and bank snapshot reference. Resume only from a matching checkpoint.
5. For exact financial replay use a clean isolated run, recorded ordering and inputs. Normalize run IDs and timestamps in comparisons. For concurrent stress tests compare invariants and outcome counts. A seed alone cannot reproduce thread scheduling.

## Economic feedback

| Actor | Inputs | Decisions and observed outcomes |
| --- | --- | --- |
| Household | Salary, obligations, essential expenses and available funds | Spend, save, request financing or miss an installment |
| Employer | Sales, payroll calendar, credit and supplier terms | Submit payroll and supplier payments or record arrears |
| Merchant | Sales, inventory and prices | Restock, accept payments and request refunds |
| Peer bank | Independent cash and settlement queue | Accept, delay, reject or return a simulated payment |
| Treasury and supervisor | Maturity gaps, collateral and breach reports | Propose funding, escalate limits or enter recovery review |

Use configurable fictional parameters. Record the causal event for each decision. In controlled comparison runs change one shock at a time. A delayed salary should affect household cash flow. A rate change should affect eligible repricing while leaving fixed sale prices unchanged.

## Acceptance sequence

Start with the two-branch payroll fixture. Add a missed salary, duplicate approval delivery and a delayed settlement. Repeat through a checkpoint restart. Compare journal totals, outstanding obligations and actor outcomes. Then run the [institutional year and stress paths](INSTITUTION.md#reference-scenario). Measure live capacity separately using wall time. Expose pause, resume, replay, run comparison and outstanding exceptions in both control-center clients.
