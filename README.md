# Qantara Institutional Bank Simulation (`qantara-bank-sim`)

> **Synthetic EGP Simulation Only (`EG01`):** `ORG-1` policy · `EGP-1` chart of accounts · `Africa/Cairo` business calendar. This repository models a full dual-book (Conventional + Islamic) institutional bank with simulated identities and adapters. **No real customer data, live money, or external payment networks are supported.**

Qantara is an end-to-end **bilingual (English / Arabic RTL)** banking core, multi-channel UI platform, security-hardened runtime, and independent verification harness.

**New here?** Read **[How Qantara Institutional Bank Simulation Works (`docs/HOW_IT_WORKS.md`)](docs/HOW_IT_WORKS.md)** for a complete visual, architectural, accounting, security, and terminology walkthrough of the entire program.

---

## Key Capabilities

- **Dual-Book Double-Entry Core (Java 21 + PostgreSQL 17.7):** Exact integer piastres (`100 piastres = 1.00 EGP`), immutable double-entry ledger triggers, linked reversals, separate Conventional (`CONV`) and Islamic (`ISL` / Murabaha `EG12`) books, reciprocal clearing (`1990`/`2990`), and zero-drift consolidated statements.
- **10 Official Guided Bilingual Channels + Portal + Live Observability:** Unified Navy/Gold/Ivory institutional UI ([DESIGN_SYSTEM.md](DESIGN_SYSTEM.md), [GuideKit.tsx](clients/web/apps/src/GuideKit.tsx)) with step-by-step screen guides, a built-in banking glossary, `Alt+L` EN ↔ AR RTL switching, and 44px touch targets across Public Web (`W01/W02`), Personal (`R01–R07`), Mobile (`390×844` + Flutter), Corporate (`C01–C05`), ATM Kiosk (`K01/K02`), Teller/Branch Desktop (`T01/B01` + Rust native shell), Back-Office (`E01–E18`), Executive (`X01`), Supervision (`V01`), Simulation Controller (`M01/M02`), Portal (`/`), and Observability (`/observability/`).
- **Zero-RSA `EdDSA` + Hybrid Post-Quantum TLS 1.3:**
  - **Transport (`deploy/private/tlsgateway`):** Go TLS 1.3-only gateway negotiating **`X25519MLKEM768`** + `X25519` key exchange and **`Ed25519`** certificates (TLS 1.2 rejected), 4 MiB body bounds, sanitized proxy headers, and `Strict-Transport-Security` / `script-src 'self'` CSP headers.
  - **Identity (`identity/configure_pqc_realm.py`):** Keycloak 26.4.7 configured for **`EdDSA` (`Ed25519`)** JWTs with strict `aud: "bank-api"`, `jwks_uri` origin pinning, 2s unknown-`kid` refresh cooldown, browser-bound PKCE (`qantara_oidc_bind`), strict `Sec-Fetch-Site`/origin CSRF checks, and scoped login throttling. Legacy RSA (`RS256`) is disabled by default.
- **Crash-Safe Close & `RPO = 0` WAL PITR:** Single-writer fencing (`WriterFenceService`, PostgreSQL DB-clock `expires_at > now()`, in-transaction `FOR SHARE`, HTTP `503 WRITER_FENCED`), SIGKILL-resumable `Ed25519`-signed period closes (`CloseOrchestrator`, `CloseSigner`), and isolated `pg_basebackup` + WAL replay recovery (`R1`).

---

## High-Level Architecture

```mermaid
flowchart LR
    Channels["10 Guided Channels + Portal + Observability\n(EN / AR · React 19 · Rust Desktop · HTML/JS)"] -->|HTTPS TLS 1.3\nX25519MLKEM768 + Ed25519| TLS["Go PQC TLS Gateway\ndeploy/private/tlsgateway"]
    Workers["Go Scenario & Peer Workers\nsimulation/ · peers/"] -->|EdDSA Bearer JWT| TLS
    TLS -->|Loopback HTTP\n4 MiB Cap · Strict Headers| Core["Java 21 Modular Core\nInstitutionalServer · DayServer\nAccounting · Access · Payments · Products · Risk"]
    Core <-->|OIDC PKCE · EdDSA / ES256 / ES384| Keycloak["Keycloak 26.4.7\nbank-sim"]
    Core <-->|FOR SHARE Lease · 34 Migrations 001..090| Postgres[("PostgreSQL 17.7\nLedger + WAL Archive")]
```

---

## Quick Start: Run the Live Multi-User Bank + PQC TLS 1.3

Prerequisites on Linux x86-64: **JDK 21**, **Go 1.26.4**, **Node 24.18.0 / npm 11.16.0**, **Python 3.12+**, **OpenSSL 3.5+**, and **Docker** or rootless **Podman + compose** (plus `poppler-utils` and Playwright Chromium for full UI acceptance tests).

```sh
# 1. Build immutable container image, boot PostgreSQL 17.7 + Keycloak 26.4.7 + Bank Server,
#    apply migrations 001..090, and seed 5 branches, 10,000 customers, 200 employees & 100 logins
deploy/private/bank-ops mybank init --scale small

# 2. Configure Keycloak bank-sim realm for Zero-RSA EdDSA (Ed25519) + bank-api audience
#    (read BANK_ID_PORT from .local/private/mybank/private.env)
python3 identity/configure_pqc_realm.py \
  --issuer "http://127.0.0.1:<BANK_ID_PORT>/realms/bank-sim" \
  --env-file .local/private/mybank/private.env

# 3. Start the Hybrid Post-Quantum TLS 1.3 gateway (X25519MLKEM768 + Ed25519)
deploy/private/bank-ops mybank tls-up

# 4. Check health, writer lease, and run live multi-user load + SSE checks
deploy/private/bank-ops mybank status
deploy/private/bank-ops mybank load --rate 25 --duration 20s --hotspots --sse-pairs 4

# 5. Physical PITR backup & isolated WAL replay recovery drill (RPO = 0)
deploy/private/bank-ops mybank backup snap-01
deploy/private/bank-ops mybank restore-isolated snap-01 restore-drill --replay-latest-wal

# 6. Stop or permanently destroy disposable workspace
deploy/private/bank-ops mybank down
deploy/private/bank-ops mybank destroy egsim_r1_mybank
```

Once started, open the printed HTTPS PQC gateway URL (importing `.local/private/mybank/runtime/tls/ca.crt` or using `--cacert`) or loopback HTTP URL for the **Main Portal (`/`)**, all **10 Banking Channels**, and **Live Observability (`/observability/`)**. Synthetic test credentials are stored under `.local/private/mybank/runtime/users.json` (mode `0600`, git-ignored).

---

## Verification & Security Gates

```sh
# Hybrid PQC TLS 1.3 (X25519MLKEM768 + Ed25519), K8s/profile checks & Java SecurityHardeningTest
./acceptance/security/run

# Milestone acceptance suites (isolated PostgreSQL + Keycloak + Playwright + WAL PITR)
./verify F0    # Contracts, OpenAPI 3.1, protobuf & deterministic codegen
./verify F3    # Authority, delegation/revocation, Keycloak EdDSA OIDC & audit
./verify F5    # Bilingual EN/AR design tokens, EGP piastres math & Playwright UI
./verify D2    # Integrated bank day, OIDC browser flows, SIGKILL close resume & backup parity
./verify P3    # Multi-channel retail/corporate/kiosk/teller E2E, a11y & bilingual PDFs
./verify I2    # Accelerated year simulation + all 10 institutional channels EN/AR
./verify R1    # Container image, 10k scale, load SLOs, 503 fencing drill & WAL PITR (RPO=0)

# Verify from a clean git-archive export without uncommitted workspace edits
acceptance/verify-export R1
```

See [BOOTSTRAP.md](BOOTSTRAP.md) for developer toolchain setup and [clients/shared/README.md](clients/shared/README.md) / `simulation/generator/README.md` for standalone mock and generator commands.

---

## Documentation & Security Audit Index

| Category | Documents |
|---|---|
| **Complete Walkthrough** | **[How It Works (`docs/HOW_IT_WORKS.md`)](docs/HOW_IT_WORKS.md)** |
| **Architecture & Stack** | [ARCHITECTURE.md](ARCHITECTURE.md) · [TECH_STACK.md](TECH_STACK.md) · [INSTITUTION.md](INSTITUTION.md) · [API.md](API.md) · [SIMULATION.md](SIMULATION.md) |
| **Ledger, Data & Products** | [LEDGER.md](LEDGER.md) · [CHART.md](CHART.md) · [DATABASE.md](DATABASE.md) · [SCHEMA.md](SCHEMA.md) · [PRODUCTS.md](PRODUCTS.md) |
| **UI, Channels & Controls** | [DESIGN_SYSTEM.md](DESIGN_SYSTEM.md) · [CHANNELS.md](CHANNELS.md) · [SCREENS.md](SCREENS.md) · [ORGANIZATION.md](ORGANIZATION.md) · [EGYPT.md](EGYPT.md) |
| **Deployment & Scale** | [DEPLOYMENT.md](DEPLOYMENT.md) · [SCALE.md](SCALE.md) · [BOOTSTRAP.md](BOOTSTRAP.md) · [deploy/cloud/terraform/README.md](deploy/cloud/terraform/README.md) |
| **Security & 3-Round Audits** | [SECURITY.md](SECURITY.md) · [Round 1 Report (`round1-report.json`)](evidence/security/round1-report.json) · [Round 2 DeepSeek V4.1 Flash (`round2-deepseek.md`)](evidence/security/round2-deepseek.md) · [Round 3 Web Agent (`round3-web-agent.md`)](evidence/security/round3-web-agent.md) |
| **Governance & Planning** | [PLAN.md](PLAN.md) · [ROADMAP.md](ROADMAP.md) · [TICKETS.md](TICKETS.md) · [REVIEW.md](REVIEW.md) · [evidence/REVIEWS.md](evidence/REVIEWS.md) |
