# D1 simulated banking day

Accounts owns the current account and product lifecycle. Payments owns cash and payroll. Integration owns the cross-schema links in `db/integration/039_day_links.sql`. Accounting reviews the D1 evidence after F2 and F3 approval. Controls EG04, EG07 and EG09 are synthetic assumptions under ORG-1 and API v1.

Run `acceptance/verify-export D1` from the project root. The test creates an isolated simulation with a PostgreSQL database and synthetic identities. The test process invokes the Java services directly. D2 adds browser sessions, HTTP, outbox delivery and live status updates.

## Independent checks

The tests under `accounts/` exercise template approval, book restrictions, ownership, grant revocation, account freezes, closure and cross-run isolation. The restart test `payments/PayrollDayTest.java` uses the account test package to share the synthetic setup. It compares results with `acceptance/fixtures/payroll.json`.

1. Open conventional current accounts for a company and employee and create one till in each of two branches. Allocate 5,000 EGP to B and deposit 10,000 EGP into the company account through A.
2. Submit 3,000 EGP payroll. A fresh request key with the original business ID must resolve to the same instruction. Reject maker self-approval and a nonexistent revision. Discard the valid approval response.
3. Restart the stack. Retry the original approval. Require one posting ID. Reject a 5,000.01 EGP withdrawal from B while the company has sufficient funds, then withdraw 500 EGP from the employee account.
4. Check 7,000 EGP company, 2,500 EGP employee and till balances of 10,000 and 4,500 EGP. Require four journals and 18,500 EGP gross on each side.
5. After those assertions, request a 100 EGP reversal with an Arabic reason and approve it independently. Hold and capture 100 EGP, replay with the original key, and reject another capture with a new key. A second 3,000 EGP payroll with a new business ID must post independently.

Separate payment tests use independent synthetic runs. They exercise a two-person approval after a revision change, a revoked signatory retry, a 50 EGP cash shortage and competing holds. A 100 EGP same-book transfer permits a 60 EGP reversal and rejects a further 40.01 EGP. A 500 EGP cross-book transfer rejects partial reversal at submission and requires full reversal of the open reciprocal pair.

The private folder `evidence/D1/<run>/` contains the revision, payroll fixture digest, test output, synthetic restart identifiers, expected and actual balances, a class digest, separate JUnit outcomes before and after restart and process exit status. On interruption rerun the suite in a fresh isolated project. The saved identifiers have no meaning outside the original run. Do not restore them into another simulation.
