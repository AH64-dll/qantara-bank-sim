# Integration review register

Each decision covers only the indicated revision, ticket scope and synthetic ORG-1 fixtures. A green test run alone cannot close an independent review. Run directories are private, ignored and local. Reproduce a candidate with `acceptance/verify-export ID` from its commit. Keep the resulting run ID and revision together.

| Gate | Revision | Local run under evidence/ID | Integration decision and evidence |
|---|---|---|---|
| F0 · EG01 | `368584b` | `20261213T173306Z-155604` | Accepted after independent platform reproduction. All 191 API vectors agreed across Java, Go and TypeScript. Two builds matched. Restoration, generated worker bindings and in-memory RPC tests passed. Network worker transport remains open. |
| F1 · EG01 EG07 | `6e7d25a` | `20261213T173818Z-181791` | Accepted for local persistence after independent evidence review. Restart, isolated reset, staged restore, migration history checks and command replay passed. Hosted recovery and writer fencing remain open. |
| F2 · EG02 EG06 | `2b32394` | `20261213T222727Z-513744` | Hold pending independent finance recheck. Clean PostgreSQL suite and restart passed after changes to period cutoffs, hold rollback, reversal dimensions, overdraft and settlement replay. All 21 pre-restart tests and the recovery test passed. The suite rejects unsupported pair retirement, misdirected reversals and savings overdrafts, and retries a stale serializable transaction using the original effect. |
| F3 · EG03 EG05 EG07 EG09 | `2b32394` | `20261213T222727Z-513743` | Hold pending independent audit. Clean tests and restart passed after adding checks for stale signatories, concurrent quorum, exhausted budgets and revocation. The integration lead coordinated CI and the separately authored bilingual denial messages. |
| F4 · EG02 EG08 | `6177ed3` | `20261213T173644Z-170949` | Accepted after independent finance reproduction. Eight groups passed with 43 invalid cases rejected. Restarted streams matched uninterrupted runs. The offline planner materializes the full plan. Live execution and scale remain open. |
| F5 · EG01 EG10 | `79c8d72` | `20261213T212150Z-378830` | Accepted after independent clean archive reproduction. Bilingual tests passed including 12 Chromium checks covering PDF signs, narrow reflow, focus, draft isolation and catalog recovery. Human language and assistive technology reviews remain open. |
| D1 · EG04 EG07 EG09 | `0f886f8` | `20261213T222754Z-518215` | Hold pending independent Accounting review and predecessor approvals. Restart replay returned one payroll posting. All eight closing amounts matched. The expanded suite covers partial same-book reversal, full cross-book reversal, cash variance review, revoked authority, competing holds and a distinct business ID. |

D1 depends on F2 and F3 approval. No downstream ticket inherits acceptance from a component test. All amounts, identities, adapters and policy controls are for simulation. Legal review, public deployment and real banking activity are outside these decisions.

## Integrated local regression

Each suite below exited successfully on a separate clean archive of `4dfc181`. The D1 rerun at `4816432` changed only the test and evidence files. These runs do not expand the scope of earlier approvals.

- F0 · `20261213T213512Z-429963`
- F1 · `20261213T213523Z-431937`
- F2 · `20261213T213432Z-421231`
- F3 · `20261213T213446Z-423903`
- F4 · `20261213T213509Z-428750`
- F5 · `20261213T213443Z-423569`
- D1 · `20261213T213432Z-421232`


The F2, F3 and D1 runs in the table retain separate JUnit reports before and after restart. All three had zero skips and matching pre- and post-restart class hashes within each run. F2 ran 21 cases plus one recovery case. F3 and D1 each ran 12 cases plus one recovery case. The D1 build includes later payment changes.
