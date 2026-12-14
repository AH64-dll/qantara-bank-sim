# Integration review register

Each decision covers only the indicated revision, ticket scope and synthetic ORG-1 fixtures. A green test run alone cannot close an independent review. Run directories are private, ignored and local. Reproduce a candidate with `acceptance/verify-export ID` from its commit. Keep the resulting run ID and revision together.

| Gate | Revision | Local run under evidence/ID | Integration decision and evidence |
|---|---|---|---|
| F0 · EG01 | `368584b` | `20261213T173306Z-155604` | Accepted after independent platform reproduction. All 191 API vectors agreed across Java, Go and TypeScript. Two builds matched. Restoration, generated worker bindings and in-memory RPC tests passed. Network worker transport remains open. |
| F1 · EG01 EG07 | `6e7d25a` | `20261213T173818Z-181791` | Accepted for local persistence after independent evidence review. Restart, isolated reset, staged restore, migration history checks and command replay passed. Hosted recovery and writer fencing remain open. |
| F2 · EG02 EG06 | `5423995` | `20261214T025352Z-834079` | Finance hold. Tests cover dated close, atomic rollback, single-use reciprocal pairs, direct clearing, reversal binding, concurrency and recovery. Independent review of migrations 016 and 017 remains open. |
| F3 · EG03 EG05 EG07 EG09 | `5423995` | `20261214T025353Z-834764` | Audit hold. Tests cover overlapping authorities, privileged roles, case denials, revoker audit, concurrent quorum and shared grant limits across books. Independent review of migration 023 and daily limits remains open. |
| F4 · EG02 EG08 | `6177ed3` | `20261213T173644Z-170949` | Accepted after independent finance reproduction. Eight groups passed with 43 invalid cases rejected. Restarted streams matched uninterrupted runs. The offline planner materializes the full plan. Live execution and scale remain open. |
| F5 · EG01 EG10 | `eba8ff3` | `20261213T223457Z-556384` | Accepted after independent recheck. All five English and Arabic PDF pages carry the simulation label. PDF extraction now fails closed. Both terminal decisions lock editing, disconnect and revision controls. Eleven unit tests and twelve Chromium checks passed. Human language and assistive technology reviews remain open. |
| D1 · EG04 EG06 EG07 EG09 | `5423995` | `20261214T025352Z-834295` | Accounting hold pending independent recheck and F2 and F3 acceptance. Tests cover hold ownership, stable capture IDs, closure races, recipient privacy and exhausted-limit replay across Cairo midnight. Product review migration 040 was independently accepted at 8b3e45b. Migrations 041–043 need review. |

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


## Integrated restart results at `cf79fa4`

Clean exports of F2, F3 and D1 passed 27, 19 and 17 cases respectively before restart, plus one recovery test each. All six JUnit reports contained zero skips and the same compiled core SHA-256 `6cedce1c19ae8dd11e9e0ea19ee9d7db0b8f672c4775d46f07ebcf434b910518`. The runner now rejects binary changes between phases. D1 produced one approval posting after restart and all eight closing amounts matched the independent payroll fixture.

The independent rechecks for these three tickets were interrupted by provider quota limits. The [D2 handoff](../D2.md) records the next acceptance sequence. Its web journeys remain unexecuted.

## Bank day contract extension and count boundary

| Ticket | Revision | Clean archive run | Result |
| --- | --- | --- | --- |
| F0 extension | `212909e` | `20261214T023925Z-781641` | Both builds matched. The legacy v1 projection and 191 vectors per language passed. Ten additional routes, 14 examples, 89 rejection checks and ephemeral Ed25519 interoperability passed. Independent platform review of the additions remains open. |
| F4 regression | `e1bc313` | `20261214T024131Z-797622` | Both streams reproduced the previously accepted digest. |
| F5 regression | `e1bc313` | `20261214T024131Z-797621` | All twelve Chromium checks passed on the shared components. |
| D1 extension | `e1bc313` | `20261214T024122Z-796398` | Seventeen cases before restart and one after passed. A stale repeatable-read closer received SQLSTATE 40001. An unresolved shortage prevented rollover. An independent review allowed rollover, preserved the original retry and rejected a new late count. |
| D1 cash review | `f6d616e` | `20261214T024535Z-810316` | Eighteen cases before restart and two after passed with the same build and zero skips. The original teller, reviewer and notes survived independently. A matching recount left a 5,000-piastre shortage pending until review. Both days produced distinct count events. The earlier regression run `20261214T024452Z-807164` found review version 2 without measurement version 1 on that count. |
| F0 signed close | `7e29639` | `20261214T024824Z-815967` | Both builds matched all 13 digests. Java, Go and TypeScript each passed 191 original vectors and 32 close cases. Checks cover trusted context, active books, individually balanced totals, tampering and canonical signatures. All four documented API examples matched. Independent Platform review remains open. |

The snapshot proof exercises the wire format using a temporary test key. The deployed signer, HTTP handlers and integrated browser flows still require implementation and independent review.

## Stale close and recovery at `5423995`

Before migration 017, run `F2/20261214T025125Z-823093` reproduced two failures. A stale transaction could roll a period with an invalid cutoff or seal without a committed fee. The four clean regression cases now require SQLSTATE `40001` under both repeatable read and serializable isolation. A fresh transaction includes the fee.

The F2 restart test resumed from one durable checkpoint. The uninterrupted, resumed and replayed seals produced the same digest across eight steps. A next-day deposit changed the live balance to 26 EGP while the sealed balance stayed at 20 EGP. See the F2 run above for `report.json`.

The clean exports passed 31 F2, 19 F3 and 18 D1 cases before restart and 1, 1 and 2 respectively after restart. All six phases used the same application classes with zero skips. Independent approval and measurements of journal write contention remain open.

## F2 ledger concurrency regression · EG06

Clean exports of `0fc6ea4` on PostgreSQL 17.7, JDK 21.0.12+8 and 12 logical processors passed 32 cases before restart and two after restart with zero skips. Each row covers a separate synthetic run. Rates count new transfers, including retry time. The [method](../SCALE.md#ledger-concurrency-regression) excludes the application and uses a short closed loop.

| F2 run | Writers | Sources | New transfers | Replays | Transfers/s | p50 / p95 / p99 ms |
|---|---:|---|---:|---:|---:|---|
| `20261214T025847Z-851412` | 10 | Independent | 200 | 20 | 1103 | 6.57 / 15.21 / 32.11 |
| `20261214T025847Z-851412` | 10 | Shared | 200 | 20 | 509 | 14.05 / 41.73 / 60.22 |
| `20261214T025920Z-854800` | 16 | Independent | 1600 | 160 | 1613 | 8.59 / 16.88 / 28.55 |
| `20261214T025920Z-854800` | 16 | Shared | 1600 | 160 | 677 | 21.21 / 39.90 / 85.58 |

Both books matched expected funding and gross totals. Every acknowledged journal mapping survived restart, with no position drift. Shared sources showed longer waits in these samples. Finance recheck and full R1 qualification remain open.

## F4 validation changes · EG02 EG08

Clean export `c4d37dd` at `evidence/F4/20261214T030013Z-858698` passed all eight groups. Regression probes had previously demonstrated that one configured ceiling could silently disable another or be ignored. Engine ceilings now apply independently, including direct library use.

Clean export `94f4e6a` at `evidence/F4/20261214T030136Z-862005` passed format, vet, race tests, eight acceptance groups and 48 invalid manifest or opening cases. The recovery group also rejected a case alias, duplicate ordinal and surplus random state word. Both generated payroll streams retain SHA-256 `3097c8cd50d965d7239fe418346d7fcda3922a7e6c0d9930668573fd627af064`. Independent review of the stricter input rules remains open.
