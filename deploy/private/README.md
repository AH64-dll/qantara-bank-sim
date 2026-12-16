# Private & Production-Parity Local Operations (`deploy/private`)

This profile runs the complete **Qantara Simulated Institutional Bank** in containerized production-parity mode (non-root `qantara-bank-server`, PostgreSQL 17.7 with `wal_level=replica` + WAL archiving enabled, Keycloak 26.4.7, bounded JDBC pool, single-writer fencing, and Prometheus `/metrics` + `/observability/`) while keeping every port bound strictly to `127.0.0.1` and refusing any real payment/message adapter.

## Quickstart (Real Local Multi-User Bank)

```sh
# 1. Initialize & seed 5 branches, 10,000 customers, 200 employees, 100 real Keycloak logins:
deploy/private/bank-ops mainbank init --scale small

# 2. Open http://127.0.0.1:<printed_port>/ in your browser for all 10 channels + /observability/

# 3. Run live mixed multi-user load + hotspots + EN/AR SSE pair check against this stack:
deploy/private/bank-ops mainbank load --rate 25 --duration 30s --hotspots

# 4. Physical PITR backup & isolated WAL replay restore:
deploy/private/bank-ops mainbank backup snap-01
deploy/private/bank-ops mainbank restore-isolated snap-01 recovery-check

# 5. Teardown (preserves volumes) or destroy permanently:
deploy/private/bank-ops mainbank down
deploy/private/bank-ops mainbank destroy egsim_r1_mainbank
```

Note: Remote private servers and live cloud clusters remain unprovisioned unless supplied explicitly; running `bank-ops` on a developer host qualifies only single-host containerized operation.
