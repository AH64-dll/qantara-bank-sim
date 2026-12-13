# Configurable scale and simulation tests

Configurable scale and testing are release requirements. All numbers below are proposed engineering targets for a fictional institution. No capacity has been measured. Freeze the target profile and thresholds before a qualifying run.

## Workload profiles

| Profile | Branches | Customers | Employees | Concurrent sessions | New commands per wall-clock second |
| --- | ---: | ---: | ---: | ---: | ---: |
| Smoke | 1 | 100 | 10 | 10 | 2 |
| Small | 5 | 10,000 | 200 | 100 | 25 |
| Medium | 50 | 500,000 | 2,000 | 2,000 | 250 |
| National | 500 | 10,000,000 | 20,000 | 50,000 | 2,000 |

Allow arbitrary positive counts within the environment budget. Test intermediate sizes and a 1,000-branch layout with national totals to isolate branch overhead. Keep the two-branch payroll fixture unchanged. Test a large idle population separately from a small population with heavy activity.

Package 02 owns a versioned run manifest. Record population by customer type, branch, accounts per customer, book allocation, staff roles, opening funding, history depth, seed, calendar, clock speed, activity mode, concurrency, command mix, arrival schedule and faults. Reject invalid totals, unfunded opening entries and impossible role assignments before seeding. Estimate storage and runtime before large runs. Seed synthetic data in restartable batches with stable IDs and verify counts and opening balances. Never multiply institutional capital by branch count.

## What the simulator does

1. **Financial replay.** Run an accelerated year with wages, supplier payments, spending, financing, defaults, rate changes and every close. Preserve the ordered inputs, external responses, policy versions and human actions. Replay from the same initial snapshot and compare journal effects and report totals. Run a second path with a liquidity shock and credit losses. Financial distress is an expected scenario outcome. Accounting errors always fail.
2. **Live load.** Use real elapsed time. As a starting mix, schedule 40% internal transfers, 20% card authorizations, 15% captures, 5% releases, 10% branch cash operations and 10% external payments. Match captures and releases to existing holds. Add two balance or statement reads per command and maintain subscribed sessions. Track retries separately. Exercise both books, cross-book transfers, corporate approvals and both customer and employee screens. Use the same application interfaces and permissions as human users.
3. **Hot spots.** Concentrate half the traffic in 10% of branches rounded up. Run payroll from one employer, simultaneous withdrawals against one balance, a delayed peer settlement and a reconnect surge during close. Include a human-operated teller and customer session for the proposed hybrid mode. Record each journey independently of fleet averages.
4. **Failure and recovery.** Interrupt a worker after commit before acknowledgment, redeliver events, restart during close and restore a backup with transaction log replay in isolation. Reconcile accepted requests against durable outcomes. Record time to recover, lost acknowledgments, missing commits and remaining queue depth. Run faults separately before combining them.

## Capacity protocol

- Package 09 runs the generator separately from the application. Schedule arrivals independently of response speed. Count late and skipped submissions and invalidate runs where the generator cannot supply the target. Record build, hardware, topology, database size, resource usage and clock synchronization.
- Warm up for 10 minutes, sustain the target for 60 minutes, double arrivals for 5 minutes, then return to baseline for 15 minutes. Repeat three times from equivalent snapshots. Include a 24-hour endurance run at the candidate release load across Cairo business-day rollover. Keep accelerated replay results separate.
- In a separate saturation test raise demand by 25% per step until a threshold fails or the environment budget is reached. Record the last passing and first failing rates. If no threshold fails, report a lower bound. Reduce demand and verify recovery without manual balance edits.

## Pass criteria and evidence

| Owner | Required check |
| --- | --- |
| Independent QA and Finance | Rebuild balances from journal lines independently. Require zero unbalanced postings, duplicate economic effects, missing acknowledged commits, unauthorized movements or unexplained differences. Reconcile by book, branch, customer subledger, peer and consolidated institution. Verify every request ends in one documented outcome or a tracked pending obligation. |
| Channels | During steady load at least 95% of committed internal transfers appear in both connected sessions within two seconds of commit. Use the slower session for each pair. Count missing updates as failures. Report p50, p95 and p99 by channel, language and book. Record client and language proportions. Include concurrent Arabic and English sessions and measure actual client rendering separately from API latency. |
| Platform | Proposed steady-state technical failure rate below 0.1% of scheduled commands. Include timeouts and unexpected rejections. Report expected business declines separately and verify their reasons. Require no sustained backlog growth and return to pre-burst queue depth within 15 minutes. |
| Risk and Operations | Verify expected breaches, blocked actions, escalation and signed close. Require one close per business date after recovery. Set recovery time and backup loss targets before qualification. |

Record the [deployment profile](DEPLOYMENT.md) for every result. Qualify capacity separately per infrastructure configuration. Run smoke and ledger regression checks on each change, small nightly, medium before integration milestones and national before claiming national capacity. A failed correctness check invalidates the run at any load. For each profile publish all attempts, input manifest, measured rates, latency distributions, bottlenecks, reconciliation differences, recovery timeline and reviewer decision. Mark skipped or resource-limited profiles unverified. A smaller passing run cannot establish national capacity.
