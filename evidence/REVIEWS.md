# Integration review register

Each decision covers only the indicated revision, ticket scope and synthetic ORG-1 fixtures. A green test run alone cannot close an independent review. Run directories are private, ignored and local. Reproduce a candidate with `acceptance/verify-export ID` from its commit. Keep the resulting run ID and revision together.

| Gate | Revision | Local run under evidence/ID | Integration decision and evidence |
|---|---|---|---|
| F0 · EG01 | `368584b` | `20261213T173306Z-155604` | Accepted after independent platform reproduction. All 191 API vectors agreed across Java, Go and TypeScript. Two builds matched. Restoration, generated worker bindings and in-memory RPC tests passed. Network worker transport remains open. |
| F1 · EG01 EG07 | `6e7d25a` | `20261213T173818Z-181791` | Accepted for local persistence after independent evidence review. Restart, isolated reset, staged restore, migration history checks and command replay passed. Hosted recovery and writer fencing remain open. |
| F2 · EG02 EG06 | `9ed3076` | `20261213T212435Z-387669` | Hold pending independent finance recheck. Clean PostgreSQL suite and restart passed after changes to period cutoffs, hold rollback, reversal dimensions, overdraft and settlement replay. |
| F3 · EG03 EG05 EG07 EG09 | `c934f88` | `20261213T212813Z-399864` | Hold pending independent audit. Clean tests and restart passed after adding checks for stale signatories, concurrent quorum, exhausted budgets and revocation. The integration lead coordinated CI and the separately authored bilingual denial messages. |
| F4 · EG02 EG08 | `6177ed3` | `20261213T173644Z-170949` | Accepted after independent finance reproduction. Eight groups passed with 43 invalid cases rejected. Restarted streams matched uninterrupted runs. The offline planner materializes the full plan. Live execution and scale remain open. |
| F5 · EG01 EG10 | `79c8d72` | `20261213T212150Z-378830` | Hold pending independent recheck. Clean bilingual tests passed including 12 Chromium checks covering PDF signs, narrow reflow, focus, draft isolation and catalog recovery. Human language and assistive technology reviews remain open. |

D1 depends on F2 and F3 approval. No downstream ticket inherits acceptance from a component test. All amounts, identities, adapters and policy controls are for simulation. Legal review, public deployment and real banking activity are outside these decisions.
