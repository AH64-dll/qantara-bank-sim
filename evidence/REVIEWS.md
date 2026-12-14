# Integration review register

Each decision covers only the indicated revision, ticket scope and synthetic ORG-1 fixtures. A green test run alone cannot close an independent review. Run directories are private, ignored and local. Reproduce a candidate with `acceptance/verify-export ID` from its commit. Keep the resulting run ID and revision together.

| Gate | Revision | Local run under evidence/ID | Integration decision and evidence |
|---|---|---|---|
| F0 · EG01 | `2e0f4f7` | `20261214T035923Z-919633` | Accepted after independent platform reproduction of v1.1.0 extension and signed close proof. All 191 v1.0 vectors and 32 close cases agreed across Java, Go and TypeScript. Two builds matched all 13 digests. Legacy v1.0 projection digest unchanged. Deployed signer, HTTP handlers and network worker transport remain open. |
| F1 · EG01 EG07 | `6e7d25a` | `20261213T173818Z-181791` | Accepted for local persistence after independent evidence review. Restart, isolated reset, staged restore, migration history checks and command replay passed. Hosted recovery and writer fencing remain open. |
| F2 · EG02 EG06 | `2e0f4f7` | `20261214T035911Z-917938` | Accepted after independent finance reproduction. 32 pre-restart and 2 post-restart cases passed with zero skips and matching build SHA-256 `e26154ec...`. Migrations 015–017 (dated close, stale-read 40001, single-use pairs, reversal binding) and concurrency regression verified. Full R1 capacity qualification remains open. |
| F3 · EG03 EG05 EG07 EG09 | `2e0f4f7` | `20261214T040430Z-937903` | Accepted after independent audit reproduction. 19 pre-restart and 1 post-restart cases passed with zero skips and matching build SHA-256 `e26154ec...`. Migration 023 authority invariants, concurrent quorum, revoker audit, case denials and shared cross-book Cairo-day grant caps verified. HTTP gateway and governance workflows remain for D2–R1. |
| F4 · EG02 EG08 | `2e0f4f7` | `20261214T035928Z-920861` | Accepted after independent platform reproduction of stricter validation, independent engine ceilings and `-day-plan` projection. Eight groups passed with 48 adversarial rejections. Golden payroll stream digest unchanged (`3097c8cd...`). Live execution and scale remain open. |
| F5 · EG01 EG10 | `eba8ff3` | `20261213T223457Z-556384` | Accepted after independent recheck. All five English and Arabic PDF pages carry the simulation label. PDF extraction now fails closed. Both terminal decisions lock editing, disconnect and revision controls. Eleven unit tests and twelve Chromium checks passed. Human language and assistive technology reviews remain open. |
| D1 · EG04 EG06 EG07 EG09 | `2e0f4f7` | `20261214T035922Z-919286` | Accepted after independent accounting audit and F2/F3 acceptance. 19 pre-restart and 3 post-restart cases passed with zero skips and matching build SHA-256 `e26154ec...`. Migrations 040–043 (hold capture IDs, closure races, recipient redaction, cash count cutoff/review) and F4-to-D1 day-plan replay verified. Deployed HTTP/web flows remain for D2. |
| D2 · EG01 EG06 EG07 | `510efeb` | `20261214T043349Z-1021446` | Accepted after independent audit reproduction. All 8 bank-day acceptance steps passed with zero skips, zero leaked secrets and unchanged build SHA-256 `f1b887ab...`. Two isolated runs verified F4 opening hash, OIDC PKCE `HttpOnly` sessions, narrow-viewport EN/AR parity, interrupted approval retry, SSE deduplication/gap resync, multi-recipient privacy, 50 EGP cash shortage blocking close across restart, and byte-identical uninterrupted vs `SIGKILL`-resumed Ed25519 close snapshots (`2f73c64b...`). Native packaging, ATM, peer settlement, financing and R1 scale remain for P1–R1. |
| P1 · EG07 EG09 EG10 | `4d55ec8` | `20261214T051348Z-1093450` | Accepted after independent Settlement Assurance recheck of clean archive `4d55ec8`. All 6 blockers from initial HOLD (`84aa0b3`) resolved. Passed 10 pre-restart JUnit cases, 1 post-restart replay case (matching build SHA-256 `5d08f725...`, zero skips), and 2 Go `peers` race tests. Verified CD01 debit cards (auth 100 / cap 70 / rel 30 / ref 20 = net 50 and CD01 1,000->700->780->800), CS02 ATM + ambiguous dispense case resolution, PY02 cutoffs / provisional 300 blocking / late confirmation across close / pre-final rejection / cumulative return cap / per-peer reconciliation, PY03 cadence-enforced scheduled bills, SV01 EG10 Egyptian calendar & shared-cap dispute refunds, F3 daily caps, and EG07/EG09 secrecy. |
| P2 · EG04 EG12 | `099b101` | `20261214T060445Z-1165311` | Accepted after independent Finance & Product Governance review and clean-archive reproduction at `099b101`. Passed 8 pre-restart JUnit cases and 1 post-restart replay case (matching build SHA-256 `1da5ce29...`, zero skips) plus clean-archive D1 and P1 regressions (`evidence/D1/20261214T060534Z-1168751`, `evidence/P1/20261214T060622Z-1172784`). Verified all three `dual-book.json` fixtures (10,000 @ 10% x 73d = 200 accrued / 700 pay -> 9,500; IS01 10,000 -> 11,000 -> 9,900 gross / 900 deferred / 9,000 carrying; 300 CONV->ISL J03 elimination & reversal), AC03/AC04 (36,500 @ 5% x 20d = 36,600, quoted break, consent renewal), CR03 (100 limit / 80 / reject 21 / 20 / sweep), CD02 full lifecycle (holds, partial capture, settlement, interest, statements, principal-only headroom, net-captured refund cap), EG04 indirect insider & concurrent exposure cap, EG12 reviews/branch/disclosures/`P2_ASSUMPTIONS.md`, and SV02 arrears/hardship/dual-book write-off/recovery. |
| P3 · EG01 EG07 EG10 | `8aa6486` | `20261214T065309Z-1227943` | Accepted after independent Accessibility QA re-audit of clean archive `8aa6486`. All 5 blockers from initial HOLD (`49b0ed5`) resolved. Passed `check_p3_channels.py` (`catalogKeys=275`, EN/AR parity), 4/4 isolated offline client builds (`web-apps`, `desktop`, `kiosk`, `mobile/web-preview`), 3/3 web unit tests, 3/3 Rust `qantara-desktop-shell` unit tests + release loopback proxy verification, 4 cross-channel Playwright scenarios (including reversed Scenario 3 EN/AR matrix, Kiosk exit/timeout wipe, dual-book `10,200` / `9,900` + Murabaha schedule, E01-E17/B01-B02/EG07/E17 read-only immutability, R02 ledger reconciliation), 19/19 WCAG accessibility checks (0 horizontal overflow at `320px` & `1.3x` scale), 7/7 multi-page PDFs verified for `EG01` & `EG10` on every page, and clean F5 regression (`evidence/F5/20261214T065240Z-1227265`, 11 unit + 12 Chromium checks). Native `tauri-webkit2gtk-linux`, `flutter-android`, and `flutter-ios` reported `UNPROVISIONED_ON_HOST`; live backend integration remains for I2. |
| I1 · EG02 EG03 EG04 EG05 EG06 EG08 EG11 | `3b0101f` | `20261214T073204Z-1288820` | Pending independent assurance. Clean export passed 6 tests before restart and 2 after. Paused and uninterrupted closes agreed on 90,000 piastres of equity. Quarter retained income of 10,000 and year transferred it in two journals. |
| I2 · EG05 EG06 EG07 | `79d05ab` | `20261214T081520Z-1359717` | In progress. The authenticated payroll day passed from a clean archive. A controller resumed the standalone worker after an interrupted approval and bank restart. Four journals reconciled to the signed close. The baseline and stressed year, ten connected application families and independent audit and channel review are open. |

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

Clean export `94f4e6a` at `evidence/F4/20261214T030136Z-862005` passed format, vet, race tests, eight acceptance groups and 48 invalid manifest or opening cases. The recovery group also rejected a case alias, duplicate ordinal and surplus random state word. Both generated payroll streams retain SHA-256 `3097c8cd50d965d7239fe418346d7fcda3922a7e6c0d9930668573fd627af064`.

## Independent gate acceptance at `2e0f4f7`

Independent Platform, Finance, Audit and Accounting reviews completed on clean Git archive exports of `2e0f4f7` with zero blockers, unblocking [D2](../D2.md). All compiled Java suites (F2, F3 and D1) matched identical pre- and post-restart build SHA-256 `e26154ec73e20ad0bb90865bb6c25cf8d17671d32822b6108ac2e95dc5e4fc4e` with zero skips. Non-blocking hardening items logged for future additive migrations and D2 integration: OpenAPI signature pad-bit regex (`[AQgw]`), TS `verifyClose` internal schema guards, Go `SetEscapeHTML(false)`, `016_pair_integrity.sql` multi-pair `1100` sum check, `OrganizationService.addMembership` correlation/audit wrapper, DB trigger blocking un-revocation of grants/mandates, and authorizing before `STALE_REVISION` lookup in `approvePayroll`/`approveTransfer`.

## D2 independent audit acceptance at `510efeb`

Independent Audit review reproduced `./acceptance/verify-export D2` on clean Git archive `510efeb` (`evidence/D2/20261214T043349Z-1021446`) with zero blockers and zero leaked secrets, alongside clean D1 regression at `510efeb` (`evidence/D1/20261214T043132Z-1005970`, 19 pre-restart and 3 post-restart cases, zero skips). Non-blocking hardening items logged for P1–P3 follow-up: fail closed when `Origin` is absent on cookie-authenticated writes, align `cash_count.*` SSE event kind names, recheck session revocation/expiry inside long-lived SSE loops, enforce JWT `typ=Bearer` and prune retired JWKS/OIDC states, refresh `review-state` before showing post-approval postings, localize remaining table headers in `clients/web/day`, and create `close-signer.pkcs8` atomically with `0600` permissions.

## P1 independent settlement assurance acceptance at `4d55ec8`

Initial Settlement Assurance review of `84aa0b3` (`evidence/P1/20261214T045958Z-1073663`) placed P1 on HOLD for 6 blocking findings (SV01 shared net-captured cap & J04 return flow, cumulative return cap + lock, F3 daily-cap reservation, cross-branch vault authorization, per-peer/cutoff reconciliation + tamper rejection, and PY03 cadence/key uniqueness). All 6 blockers were remediated and committed at `4d55ec8`, and independent Settlement Assurance recheck reproduced `./acceptance/verify-export P1` (`evidence/P1/20261214T051348Z-1093450`, 10 pre-restart JUnit cases + 1 post-restart case + 2 Go `peers` race tests, zero skips, matching build SHA-256 `5d08f7250abc013ad7a0fda9342991e91c5e87bbe4e8be6017eeb5ec5537a1e3`) with verdict **ACCEPT**. Non-blocking hardening items logged for follow-up: authorize & verify parent/direction/account before early replay return in `PeerRailService.initiateSettledReturn`, move `reserveDailyCapIfPresent` after pre-flight checks on shared-connection callers, align null-decision guard in `ComplaintService.reserveDailyCapIfPresent`, filter `missingFromPeerStatementRefs` by `pi.cutoff_date <= cutoffDate`, verify active `accounts.party_link` on `submitComplaint`, and add cross-process `flock` in `peers/store.go`.

## P2 independent finance and product governance acceptance at `099b101`

Independent Finance and Product Governance review audited all P2 schema invariants (`060_contracts.sql`, `061_contracts_invariants.sql`), `core/products/`, `P2_ASSUMPTIONS.md`, and `acceptance/P2/`, and reproduced `./acceptance/verify-export P2` on clean Git archive `099b101` (`evidence/P2/20261214T060445Z-1165311`, 8 pre-restart JUnit cases and 1 post-restart replay case, zero skips, matching build SHA-256 `1da5ce296332394711330cd4723efb6a8a591fe8465d47b98bb6e90b04f3863c`) alongside clean-archive D1 (`evidence/D1/20261214T060534Z-1168751`, 19 pre-restart and 3 post-restart cases, zero skips) and P1 (`evidence/P1/20261214T060622Z-1172784`, 10 pre-restart, 1 post-restart, and 2 Go `peers` race tests, zero skips) regressions with verdict **ACCEPT** and zero blockers. Non-blocking hardening items logged for I1 follow-up: cross-period idempotency lookup prior to `LedgerService.post` in `spendUsingOverdraft`/`sweepOverdraftRepayment`/`captureRevolvingCard`/`settleRevolvingCardCapture`/`adjustAllowance`/`recordRecovery`, `CD02` multi-statement payment cascade & `2110` settlement cap, excluding obligors/related beneficial owners from `APPROVE_INSIDER_EXCEPTION` & verifying open `subject_ref` on exception cases, full `termsDigest` verification on `renewTermDeposit` replay, preserving `PARTIAL` status & `shiftDays` match on hardship amendments + rejecting allowance adjustments on terminal contracts, and tightening `validate_contract_write` plus branch-status/numeric template bound checks.

## P3 independent accessibility QA acceptance at `8aa6486`

Initial Accessibility & Channel QA audit of `49b0ed5` (`evidence/P3/20261214T063903Z-1210247`) placed P3 on HOLD for 5 blocking findings: partial Arabic UI/enum localization across desktop/web/mobile/Flutter screens, RTL bidi parenthesis/quote wrapping defects, missing R02 ledger entries after teller/ATM/bill debits, incomplete interactive coverage for `E02`–`E07`/`E16`/`B01`/`R06` schedule/`S01`/`S03`/Scenario 3 reversed languages, and overly permissive fixture-server state/endpoint scoping under `EG07`/`E17`. All 5 blockers were remediated and committed at `4e03605` / `8aa6486`, and independent Accessibility QA re-audit reproduced `./acceptance/verify-export P3` (`evidence/P3/20261214T065309Z-1227943`, `artifacts.sha256` 13/13 OK, 0 skips) and `./acceptance/verify-export F5` (`evidence/F5/20261214T065240Z-1227265`, 11 unit + 12 Chromium checks, `artifacts.sha256` 17/17 OK, 0 skips) with verdict **ACCEPT**. Verified targets: `web-apps`, `desktop-web-bundle`, `desktop-native-rust-shell-linux-x86_64`, `kiosk-atm`, and `mobile-web-preview`. Explicitly reported `UNPROVISIONED_ON_HOST` in `PACKAGING_STATUS.md` and `p3-report.json`: `tauri-webkit2gtk-linux`, `flutter-android`, and `flutter-ios`. Non-blocking polish & residual risks logged for I2/R1 follow-up: replace whole-banner `<Bidi>` wrappers around localized alert text in `EmployeeAndBranchApp.tsx`/`TellerWorkstation.tsx`/`PersonalBankingApp.tsx`, keep `#1`/`#2` labels inside witness `<Bidi>` spans, wire `clients/mobile/lib/` to live I2 endpoints on Flutter/Tauri-provisioned CI runners, remove P3 harness test routes (`/api/v1/test/*`) from production I2 servers, and obtain human bilingual/assistive-technology sign-off before external release.
