# Institutional worker control

Simulation owns `simulation/runtime/`. The local worker uses F4 run plans, the v1 worker control contract and ORG-1 synthetic inputs. Financial outcomes must come from authenticated banking services. A durable receipt identifies the bank snapshot, actual outcome and outstanding obligations. An interrupted submission must retry the recorded command using its original key before advancing the clock.

Run `go test -race ./simulation/runtime/...` on Linux. Exercise command replay before version checks, overlapping pauses, process restart, pending submissions, wrong-run receipts, stale versions and mismatched plan recovery. Preserve the journal on failure. Restore only alongside the matching bank snapshot and manifest. Audit and channel QA review the integrated I2 evidence under `evidence/I2/` including EG03, EG05, EG06, EG08 and EG11. Worker unit tests exclude RPC transport, annual economic scenarios, channel integration and distributed failover.
