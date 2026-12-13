# Engineering agent guide

Implementation is underway. See [README.md](README.md) for build instructions. Use [PLAN.md](PLAN.md) for confirmed scope and [ROADMAP.md](ROADMAP.md) for ticket order. The paths below are proposed implementation boundaries. Create them as their tickets begin. Do not assume build or test commands exist until bootstrap records them.

## Ownership

| Owner | Proposed write scope | Required interface |
| --- | --- | --- |
| Integration lead | contracts/, build manifests, root documentation | [Architecture](ARCHITECTURE.md), [stack](TECH_STACK.md), [API](API.md) |
| Accounting | core/accounting/, db/ledger/ | [Ledger](LEDGER.md), [database](DATABASE.md) |
| Identity | core/access/, db/organization/, identity/ | [Access controls](SECURITY.md) |
| Payments and operations | core/payments/, db/payments/ | Approval, cash, holds and settlement contracts |
| Products and accounts | core/products/, core/accounts/, db/products/, db/accounts/ | Dual-book rules in [institutional plan](INSTITUTION.md) |
| Treasury, risk and finance | core/treasury/, core/risk/, core/reporting/, db/controls/, db/reporting/ | Versioned policy, exposure and snapshot contracts |
| Simulation | simulation/, peers/ | [Run and replay](SIMULATION.md) |
| Channels and localization | clients/, design/ | [Channel matrix](CHANNELS.md), [design system](DESIGN_SYSTEM.md) |
| Platform | deploy/, observability/, db/integration/, core/integration/ | [Deployment profiles](DEPLOYMENT.md) |
| Independent verification | acceptance/, benchmarks/, evidence/ | [Scale tests](SCALE.md), [control register](EGYPT.md) |

## Working agreement

- Start each ticket with an owner, exact paths, dependencies, contract version, inputs, expected outcomes, failure cases, exclusions, verification commands, evidence location, reviewer and recovery plan. Split shared rows into disjoint paths before concurrent work.
- One editor owns each shared schema and migration sequence. Propose interface changes with examples and compatibility impact. The integration lead coordinates affected owners before merging.
- Use synthetic data and isolated simulation IDs. Keep payment adapters simulated. Route financial changes through accounting and preserve original entries. Cover Arabic and English for user-visible changes.
- Run applicable checks and report actual commands, outcomes, revision, skipped checks and risks. Keep financial expectations independent of production calculation code. A separate reviewer verifies the evidence.
- Distinguish proposed regulatory assumptions from verified requirements. Attach applicable EG control IDs and policy versions. Do not infer live banking authority from successful simulation tests.
