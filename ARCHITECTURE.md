# Banking architecture

One simulation represents a fictional Egyptian institution with conventional and Islamic books. Each [deployment](DEPLOYMENT.md) is independent. This is a design for synthetic funds and synthetic identities. No real network adapters are in scope.

## Runtime and trust boundaries

```text
Web · mobile · desktop · tablet · kiosk       Go scenario workers
                      |                            |
                      +------ authenticated API ---+
                                    |
                     Spring Boot modular banking core
                       |                         |
             PostgreSQL transaction        versioned queries
                       |                         |
                 committed outbox          scoped client views
                       |
                    Kafka ---- notifications · projections · analytics
```

Keycloak authenticates participants. The core resolves their current roles and mandates. The simulation controller has its own management endpoints. Workers receive only delegated actor permissions. Peer banks and simulated payment networks maintain separate records behind test adapters. An external settlement reply is a new command.

| Boundary | Owns | May request |
| --- | --- | --- |
| Organization and access | People, companies, branches, mandates, committees, review decisions | Current policy and role checks |
| Accounts and product contracts | Account lifecycle, pricing, schedules, asset ownership and approved templates | Ledger effects under a versioned posting rule |
| Payments and cash | Payment instructions, payroll, tills, card authorizations, ATM sessions and settlement states | Holds, capture, transfer and linked reversal |
| Accounting | Chart, posting validation, journal, positions, close snapshot | Period and book eligibility |
| Treasury and risk | Funding pools, exposure reservations, collateral, stress and breach cases | Authorized movements through accounting |
| Finance, audit and supervision | Statements, filing versions, evidence and exceptions | Read-only snapshots and separate correction requests |

## Transaction boundary

A command handler checks the actor and locks relevant domain state. The owning module decides the transition. Accounting checks and posts through one internal interface in the same database transaction. The command result, audit evidence and publication intent commit with the movement. No remote call is required while financial locks are held. See [persistence](DATABASE.md), [posting rules](LEDGER.md) and [interfaces](API.md).

Keep modules in one core release initially. Use module interfaces for writes and explicit views for cross-module reads. Extract a service only after measuring a bottleneck and documenting how ordering, retries, independent reconciliation and recovery will work.

## Degraded operation

- If PostgreSQL cannot establish an authoritative writer, pause mutations. Resolve ambiguous outcomes by request key after recovery.
- If Kafka or notifications lag, retain committed outbox rows, expose freshness and let clients query the authoritative state. Alert on backlog age and stop accepting additional work before storage exhaustion.
- Redis loss may reduce performance. Rebuild disposable data. Never authorize, settle or calculate spendable funds from cached values alone.
- If a peer times out, keep the obligation pending for reconciliation. A late reply must match the original instruction.
- Close uses a business-date cutoff. Advance new traffic to the next open period under a controlled barrier and finish the previous snapshot independently.

[Institutional packages](INSTITUTION.md) define responsibilities. The [roadmap](ROADMAP.md) defines delivery order.
