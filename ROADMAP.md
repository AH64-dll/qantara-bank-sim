# Delivery roadmap

This sequence expands the six milestones in [PLAN.md](PLAN.md). Ticket IDs below are delivery units. Package numbers in [INSTITUTION.md](INSTITUTION.md) group responsibilities across milestones. The directory ownership map is in [AGENTS.md](AGENTS.md).

| Ticket | Owner | Depends on | Deliverable and acceptance |
| --- | --- | --- | --- |
| F0 | Integration lead | Planning baseline | Version-pinned workspace, wrappers, contract schemas, sample clients and CI. Parse examples and reproduce a clean build |
| F1 | Platform | F0 | Isolated local database, identity service and migrations. Reset one workspace without affecting another |
| F2 | Accounting | F0, F1 | Journal, positions, holds and dated close. Balance payroll entries, race two debits and rebuild positions |
| F3 | Identity | F0, F1 | Scoped synthetic roles and mandates. Deny cross-run access and second-login self-approval |
| F4 | Simulation and independent QA | F0 | Separate generator and expected-result fixtures. Reproduce the same ordered commands and reject invalid funding |
| F5 | Channels | F0 | Shared design tokens and bilingual mock journeys. Preserve request identity across language changes |
| D1 | Products and payments | F2, F3 | Open accounts, deposit, approve payroll, withdraw, reverse and reconcile. Prove retries survive restart |
| D2 | Integration and QA | D1, F4, F5 | [Complete deployed bilingual bank day](D2.md), outbox delivery, live updates, discrepancy review and close restart |
| P1 | Operations | D2 | Cards, ATM, bills, scheduled payments, complaints, peer settlement and returns. Reconcile duplicate and late messages |
| P2 | Product teams | D2 | Both financing lifecycles, arrears, asset evidence, profit and interest schedules. Run dual-book fixtures |
| P3 | Channel teams | D2 | Package customer, branch and employee clients. Run device journeys as P1 and P2 become available |
| I1 | Treasury, risk and finance | P1, P2 | Funding, exposures, reporting, committee evidence and crisis paths. Reconcile monthly and annual snapshots |
| I2 | Simulation and channels | I1, P3 | Complete all ten application families, oversight and control center. Replay the baseline and stressed year |
| R1 | Platform and QA | I2 | Verify local, private and cloud profiles, restore drills, bilingual matrix and measured capacity. Publish remaining deficiencies |

## First integration checkpoint

F0 publishes schemas for money, identity scope, business dates, payroll, errors, events and worker control, plus one versioned fixture manifest. The first runnable target is a local PostgreSQL-backed Java test using synthetic accounts. Go and client teams can validate examples independently. Defer cluster provisioning and large runs until local correctness is demonstrated.

For D2 require company and employee closing balances of 7,000 and 2,500 EGP, 14,500 EGP cash, a single payroll effect after retry and a detected 50 EGP cash shortage in a separate run. Reject a release candidate with a ledger difference, untested required client, unverified recovery or incomplete target evidence.

## Decisions to resolve by milestone

- F0 records tool versions, migration tooling and supported build hosts. F5 defines desktop and tablet test devices.
- P2 records approved simulation assumptions for recognition, taxes and product governance. Use [EGYPT.md](EGYPT.md) to track open legal questions.
- Before R1 select private infrastructure, cloud provider and region, cost ceiling, recovery objectives and qualifying load. Publish measured results separately for each environment.

See [Execution cards](TICKETS.md) for the detailed specification.
