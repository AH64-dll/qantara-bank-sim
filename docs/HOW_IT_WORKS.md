# How Qantara Institutional Bank Simulation Works

> **Simulation Notice (`EG01`):** Qantara Institutional Bank (`ORG-1` policy · `EGP-1` chart · `Africa/Cairo` calendar) is a **synthetic banking simulation**. It uses synthetic EGP balances, simulated identities, and simulated peer/payment adapters. **Zero real funds, real customer data, or live payment networks are connected.**

This guide explains the full design, architecture, accounting math, security controls, user interface system, disaster recovery, and verification framework of `qantara-bank-sim` from first principles.

---

## Table of Contents

1. [System Architecture & Runtime Boundaries](#1-system-architecture--runtime-boundaries)
2. [Core Banking Ledger & Dual-Book Accounting (`CONV` & `ISL`)](#2-core-banking-ledger--dual-book-accounting-conv--isl)
3. [Lifecycle of a Transfer & Maker-Checker Payroll](#3-lifecycle-of-a-transfer--maker-checker-payroll)
4. [Security, Zero-RSA Crypto-Agility & Hybrid Post-Quantum TLS 1.3](#4-security-zero-rsa-crypto-agility--hybrid-post-quantum-tls-13)
5. [Official Guided UI & Bilingual EN/AR Channels](#5-official-guided-ui--bilingual-enar-channels)
6. [Resilience, Single-Writer Fencing & WAL PITR Recovery](#6-resilience-single-writer-fencing--wal-pitr-recovery)
7. [Repository Layout & Module Map](#7-repository-layout--module-map)
8. [Verification & Acceptance Matrix](#8-verification--acceptance-matrix)
9. [Plain-English Banking & Cryptography Glossary](#9-plain-english-banking--cryptography-glossary)

---

## 1. System Architecture & Runtime Boundaries

The system combines a **modular Java 21 banking core**, a **Go Hybrid Post-Quantum TLS 1.3 gateway**, **PostgreSQL 17.7** with WAL archiving, **Keycloak 26.4.7** configured for `EdDSA` (`Ed25519`) OIDC signing, **Go simulation & peer workers**, and **10 bilingual React/Rust/HTML channels**.

```mermaid
flowchart LR
    U["10 Bilingual Channels + Portal + Observability\n(React 19 · Rust Desktop · HTML/JS)"] -->|HTTPS TLS 1.3\nX25519MLKEM768 + Ed25519| TLS["Go Hybrid PQC TLS Gateway\ndeploy/private/tlsgateway"]
    GO["Go Simulation Workers & Peer Rails\nsimulation/ · peers/"] -->|Bearer EdDSA JWT| TLS
    TLS -->|Loopback HTTP\nSanitized X-Forwarded-* · 4 MiB Cap| CORE["Java 21 Core Server\nInstitutionalServer / DayServer\nInstitutionalOpsHandler"]
    CORE <-->|OIDC Discovery · JWKS · PKCE\nEdDSA / ES256 / ES384| KC["Keycloak 26.4.7\nrealm: bank-sim"]
    CORE <-->|Bounded Pool + Single-Writer FOR SHARE\n34 Migrations 001..090| PG[("PostgreSQL 17.7\nDouble-Entry Ledger + WAL Archive")]
    CORE -->|Outbox Polling + 5s Re-Auth| SSE["Live Activity SSE Stream\n/v1/activity"]
```

### Trust & Execution Rules

1. **Simulated-Only Fail-Closed Guard:** `InstitutionalServer`, `DayServer`, `tlsgateway`, and `deploy/private/bank-ops` refuse to boot if `PAYMENT_ADAPTER != "simulated"`, `MESSAGE_ADAPTER != "simulated"`, or external `PAYMENT_URL` / `MESSAGE_URL` environment variables are set (`EG01`).
2. **Single-Process Modular Core (`core/`):** Every domain module participates in the caller's PostgreSQL JDBC transaction without external RPCs while ledger locks are held. Financial state changes go exclusively through `LedgerService.post(...)`.
3. **Zero Test Shortcuts:** `InstitutionalServer` binds loopback or isolated container networks (`BANK_CONTAINER_MODE=true`), exposes no balance-edit backdoors, and rejects test fault endpoints with HTTP `404`.

---

## 2. Core Banking Ledger & Dual-Book Accounting (`CONV` & `ISL`)

All accounting logic lives in `core/accounting/` and `db/ledger/`.

### Exact Integer Money (`Piastres`)

- Currency amounts are stored as **exact 64-bit integer piastres** (`100 piastres = 1.00 EGP`). Floating-point arithmetic is never used for monetary totals, accruals, or fees.
- Both Western digits (`1,234.50`) and Arabic-Indic digits (`١٬٢٣٤٫٥٠`) normalize to exact integer piastres (`123450`).

### Immutable Double-Entry Journals & Linked Reversals

- Every economic movement commits an atomic, balanced `ledger.journal` and `ledger.line` set where **total Debits equal total Credits per book**. PostgreSQL triggers and invariants (`db/ledger/011_ledger_invariants.sql`) reject unbalanced entries or updates/deletes on posted entries.
- Corrections never mutate or delete historical journals. Instead, `Reversal` creates a new linked compensating journal while preserving the original entry and servicing branch/instruction lineage.

### Conventional (`CONV`) vs. Islamic (`ISL`) Books & Consolidation

| Concept | Implementation | Why It Matters |
|---|---|---|
| **Separate Books** | Every account, product contract, and GL line belongs to either `CONV` or `ISL` (`EGP-1` chart). | Conventional interest-bearing products and Sharia-reviewed Islamic contracts (`EG12`) never co-mingle in trial balances. |
| **Murabaha Deferred Profit** | `MurabahaService` tracks cost price, agreed markup, deferred profit, and amortized profit recognition under `EG12`. | Gross receivable (`11,000`) minus deferred profit (`900`) equals carrying amount (`9,000`) without misstating earned revenue. |
| **Reciprocal Cross-Book Pairs** | Cross-book transfers post through reciprocal clearing GL accounts (`1990` / `2990`) tracked by `PairIntegrityTest` and `db/ledger/015_pair_lifecycle.sql`. | When `FinancialReportingService` builds consolidated bank statements, reciprocal pairs eliminate cleanly to zero net drift. |

---

## 3. Lifecycle of a Transfer & Maker-Checker Payroll

```mermaid
sequenceDiagram
    actor Maker as Customer / Corporate Maker
    actor Checker as Corporate Signatory (2nd Person)
    participant UI as Channel UI (P3 / Desktop)
    participant API as InstitutionalServer + OpsHandler
    participant Access as AccessService + LimitBucket
    participant Ledger as PaymentService + HoldService + LedgerService
    participant DB as PostgreSQL 17.7

    Maker->>UI: Submit instruction (with Idempotency-Key)
    UI->>API: POST /v1/transfers or /api/v1/p3/payroll
    API->>DB: BEGIN TX + assertActiveWriterInTx (FOR SHARE)
    API->>Access: Resolve actor, active grants, mandates & daily cap
    API->>Ledger: Place Hold on available funds / check balances
    Ledger->>DB: Persist instruction + outbox event + COMMIT
    API-->>UI: 201 CREATED / Awaiting Approval (idempotent on retry)

    alt Dual-Control Payroll Approval
        Checker->>UI: Review exact revision & amount
        UI->>API: POST /v1/p3/payroll/{id}/approve
        API->>Access: Verify Checker != Maker (across logins) + active mandate
        API->>Ledger: Capture Hold & post Debit/Credit via LedgerService.post
        Ledger->>DB: Write immutable journal + update position + outbox + COMMIT
        API-->>UI: 200 SETTLED + bilingual receipt
    end
```

Key protections in this flow:

- **Booked vs. Available vs. Reserved Funds:** Placing a `Hold` reserves funds immediately against `available` balance (`booked - holds`) before settlement, preventing concurrent double-spends (`ConcurrencyHoldsAndCloseAcceptanceTest`).
- **Idempotency Keys (`CommandStore`):** Retrying a dropped network request with the same `Idempotency-Key` returns the original result without double-paying; reusing the same key with altered payload/terms throws HTTP `409 KEY_REUSED` / `INTENT_CONFLICT`.
- **Dual-Control Maker-Checker:** Corporate payroll batches, vault releases (`B01`), cash variance reviews, and role grants require two distinct authenticated people (`person_id`, not just distinct login aliases) and enforce daily aggregate caps in Cairo time (`controls.limit_bucket`).
- **Live SSE Streaming:** `/v1/activity` streams outbox events in real time, supports `Last-Event-ID` / `cursor` replay after disconnects, and re-verifies token expiry and session validity every 5 seconds.

---

## 4. Security, Zero-RSA Crypto-Agility & Hybrid Post-Quantum TLS 1.3

### Why Zero-RSA + Hybrid Post-Quantum TLS 1.3

While production RSA-2048 has not been broken, modern cryptographic guidance recommends eliminating legacy RSA dependencies, enforcing **crypto-agility**, and protecting TLS 1.3 key exchange against future quantum ("harvest now, decrypt later") attacks using standardized hybrid post-quantum key encapsulation (`X25519MLKEM768`).

### Cryptographic & Transport Stack

- **Hybrid PQC TLS 1.3 Gateway (`deploy/private/tlsgateway/main.go`):**
  - Enforces **TLS 1.3 only** (`MinVersion = MaxVersion = VersionTLS13`); TLS 1.2 and older versions are rejected.
  - Prioritizes **`tls.X25519MLKEM768`** followed by `tls.X25519`.
  - Generates and serves **`Ed25519`** CA and leaf X.509 certificates (zero RSA keys or signatures), supporting extra Kubernetes DNS/IP SANs via `BANK_TLS_EXTRA_SANS`.
  - Enforces 30s `ReadTimeout`, 10s `ReadHeaderTimeout`, 120s `IdleTimeout`, 64 KiB `MaxHeaderBytes`, 4 MiB request body cap (`HTTP 413`), sanitized `X-Forwarded-For` / `X-Forwarded-Proto` / `X-Forwarded-Host`, and `Strict-Transport-Security`, `X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY`, `Referrer-Policy: no-referrer`, and `Permissions-Policy` headers on `2xx`, `413`, and `502` responses.
- **Zero-RSA OIDC & JWT Verification (`identity/configure_pqc_realm.py`, `core/access/OidcTokenVerifier.java`, `core/bootstrap/bank/bootstrap/KeycloakVerifier.java`):**
  - Keycloak `bank-sim` realm signs access tokens with **`EdDSA` (`OKP / Ed25519`)**.
  - Both Java verifiers accept **`EdDSA`**, **`ES256`**, and **`ES384`** with strict `alg` ↔ `kty`/`crv` and `use="sig"` pinning. Legacy `RS256` is rejected unless explicitly opted in via `BANK_ALLOW_LEGACY_RSA_JWT=true`.
  - Strict claim checks enforce `iss`, `exp`, `nbf`, `typ="Bearer"`, `azp` client allowlist, and **`aud` containing `"bank-api"`** (no `azp` fallback).
  - `OidcTokenVerifier` pins `jwks_uri` to the exact issuer origin and throttles unknown-`kid` JWKS refreshes with a 2-second cooldown.

### Application & Cloud Hardening

- **Browser-Bound OIDC PKCE & CSRF Defense (`InstitutionalServer.java`, `DayServer.java`):**
  - `/auth/login` validates `client` against `OIDC_LOGIN_CLIENTS`, enforces global (`2048`) and per-IP (`32`) state limits, and binds the handshake to a 192-bit `qantara_oidc_bind` `HttpOnly; SameSite=Lax` cookie (`; Secure` over HTTPS).
  - `/auth/callback` validates expiry and constant-time SHA-256 `browserNonce` *before* consuming `oidcStates` via `remove(state, pending)`, preventing unauthenticated state exhaustion.
  - Cookie-authenticated mutating endpoints enforce `Sec-Fetch-Site` (blocking `cross-site` and cross-port `same-site`) and exact `Origin` matching.
- **Scoped Login Throttling:** Loopback logins throttle per `(clientIp, lowercase_account)` (threshold 10/60s) so locking one test persona does not DoS other personas; remote callers additionally hit IP spray throttling (threshold 30/60s), with bounded map eviction.
- **Strict CSP (`script-src 'self'`):** All HTML/JS portals (`InstitutionalServer` `/portal.js`, `observability/dashboard/app.js`, and Vite-bundled React apps) avoid inline scripts, inline handlers, and `dangerouslySetInnerHTML`.
- **Kubernetes Security (`deploy/cloud/k8s/`):** `qantara-bank-server` Pod runs `bank-server` bound to `127.0.0.1:8080` paired with the `tls-gateway` sidecar listening on `8443` (`Service` exposes `443 -> 8443` only, zero plaintext port `80`). Both containers run non-root (`1000:1000`), `readOnlyRootFilesystem: true`, `allowPrivilegeEscalation: false`, `capabilities.drop: ["ALL"]`, `RuntimeDefault` seccomp, and namespace-isolated `NetworkPolicy`.
- **Egyptian Institutional Controls (`EG01`–`EG12`, `EGYPT.md`):**
  - `EG05`: Two independent external auditors separate from internal audit, with direct confidential reporting to the simulated supervisor.
  - `EG07`: Closed-account secrecy denies ordinary staff and executives; requires explicit `EXCEPTIONAL_DISCLOSURE` grant.
  - `EG09`: Restricted AML investigations invisible to ordinary staff, executives, and customers.

### Three-Round Security Audit Reports

- **Round 1 (Self-Automated):** [`evidence/security/round1-report.json`](../evidence/security/round1-report.json)
- **Round 2 (Independent DeepSeek V4.1 Flash):** [`evidence/security/round2-deepseek.md`](../evidence/security/round2-deepseek.md)
- **Round 3 (Independent Gemini Web Agent):** [`evidence/security/round3-web-agent.md`](../evidence/security/round3-web-agent.md)

---

## 5. Official Guided UI & Bilingual EN/AR Channels

### Visual System & Guided UX (`DESIGN_SYSTEM.md`, `GuideKit.tsx`)

- **Official Institutional Palette (`clients/shared/src/tokens.css`):** Navy (`#0B1F2E`), Gold (`#C5933A`), and Ivory (`#F6F4EE`) with persistent `EG01` amber simulation banners across screen and print views.
- **Guided Experience (`clients/web/apps/src/GuideKit.tsx`):**
  - `OfficialEmblem`: Consistent institutional crest across headers.
  - `ChannelGuideBanner`: Expandable "How to use this screen" numbered instructions + plain-language Banking Glossary on every channel.
  - `SectionJumpBar` & `SectionIntro`: In-page navigation pills (sanitized via `safeJumpHref`) and plain-language descriptions above every form/table without hiding any domain context.
- **Full Bilingual EN ↔ AR:** Instant `LTR`/`RTL` toggle (`Alt+L` or header button), `ar-EG` formatting, and focus/draft preservation during mid-workflow language switching.

### All 10 Channels + Portal + Observability

| Channel / Surface | Route | Primary Personas | Source |
|---|---|---|---|
| **Official Portal Directory** | `/` | All users | `InstitutionalServer.java` |
| **Public Bank Website (`W01/W02`)** | `/web/?app=public` | Prospective customers | `clients/web/apps/src/apps/PublicWebApp.tsx` |
| **Personal Banking (`R01–R07`)** | `/web/?app=personal` | `hh01`, `hh02` | `clients/web/apps/src/apps/PersonalBankingApp.tsx` |
| **Mobile Web Preview (`390×844`)** | `/mobile/` | Retail & corporate approvers | `clients/mobile/web-preview/` (+ Flutter `clients/mobile/lib/`) |
| **Corporate Banking (`C01–C05`)** | `/web/?app=corporate` | `corpPrep`, `corpSign` | `clients/web/apps/src/apps/CorporateBankingApp.tsx` |
| **ATM & Self-Service Kiosk (`K01/K02`)** | `/kiosk/` | Cardless `INDIVIDUAL_CUSTOMER` | `clients/kiosk/` |
| **Teller & Branch Desktop (`T01/B01`)** | `/desktop/` | `tellerA`, `tellerB`, `branchMgrB` | `clients/desktop/` (+ Rust shell `clients/desktop/native-shell/`) |
| **Back-Office Employees (`E01–E18`)** | `/web/?app=employee` | `staffOps`, AML, Risk, Finance | `clients/web/apps/src/apps/EmployeeAndBranchApp.tsx` |
| **Executive Dashboard (`X01`)** | `/oversight/?mode=executive` | `ceoExec`, `nedChair` | `clients/oversight/` |
| **Regulatory Supervision (`V01`)** | `/oversight/?mode=supervision` | `supervisor`, `extAud1`, `extAud2` | `clients/oversight/` |
| **Simulation Control Center (`M01/M02`)** | `/controller/` | `simController` | `clients/controller/` |
| **Live Operations & SLO Dashboard** | `/observability/` | Platform operators | `observability/dashboard/` |

---

## 6. Resilience, Single-Writer Fencing & WAL PITR Recovery

- **Single-Writer Lease Fencing (`core/integration/bank/integration/WriterFenceService.java`):**
  - Startup uses `acquireExclusive` (refusing to steal an active unexpired lease held by another writer unless explicitly draining/failing over).
  - Lease expiry (`expires_at > now()`) and renewals are evaluated strictly against **PostgreSQL `now()`** (eliminating app/DB clock skew).
  - Mutating requests assert lease ownership both pre-dispatch (`assertActiveWriter`) and inside active JDBC write/close transactions (`assertActiveWriterInTx` via `SELECT ... FROM integration.writer_lease FOR SHARE` in `CloseOrchestrator` and `InstitutionalOpsHandler`). Fenced writers fail closed with **HTTP `503 WRITER_FENCED`**.
- **Crash-Safe Dated Close (`CloseOrchestrator.java`, `CloseSigner.java`):**
  - Persists durable checkpoints (`CLOSING` -> cash-variance check -> trial balance & consolidated statement snapshot -> `Ed25519` digital signature -> `SEALED`).
  - Recovering after a mid-close `SIGKILL` resumes cleanly from the durable checkpoint without double-posting or losing close integrity (`verify D2`, `verify R1`).
  - Signing keys (`close-signer.pkcs8` at `0600` and `close-signer.pub.der` at `0644`) are written atomically via temp file + `FileChannel.force(true)` + `ATOMIC_MOVE` inside a `0700` key directory.
- **Physical Backup & WAL PITR (`deploy/private/bank-ops`):**
  - `bank-ops <name> backup` captures an operational manifest + `pg_basebackup` + archived WAL segments.
  - `bank-ops <name> restore-isolated ... --replay-latest-wal` restores into an isolated PostgreSQL container, replays WAL through post-backup committed transactions (**`RPO = 0`**), and reconciles every ledger bucket, position, cash unit, and acked effect (**zero drift**, measured ~3.5s isolated RTO in `R1`).

---

## 7. Repository Layout & Module Map

| Path | Responsibility |
|---|---|
| `core/accounting/` | `LedgerService`, chart catalog, double-entry & hold invariants |
| `core/access/` | `AccessService`, `OidcTokenVerifier`, mandates, delegation & denial audit |
| `core/accounts/` | Account lifecycle, master records, positions & `party_link` ownership |
| `core/payments/` | `PaymentService` (`day/`), cards/ATM/bills/peers (`rails/`), complaints (`cases/`) |
| `core/products/` | Product templates (`common/`), loans/overdrafts (`conventional/`), Murabaha (`islamic/`) |
| `core/treasury/`, `core/risk/`, `core/reporting/` | Maturity ladder & collateral (`treasury/`), LCR/NSFR/escalations (`risk/`), statements & close (`reporting/`) |
| `core/integration/` | `PooledDataSource`, `WriterFenceService`, `CommandStore` |
| `core/bootstrap/` | `InstitutionalServer`, `DayServer`, `InstitutionalOpsHandler`, `CloseOrchestrator`, `CloseSigner`, `KeycloakVerifier`, `ScalePopulationSeeder`, `MetricsRegistry` |
| `db/` | 34 versioned PostgreSQL migrations (`001`–`090`) + SQL triggers & invariants |
| `contracts/` | OpenAPI 3.1 spec, gRPC/protobuf definitions, code generator & JSON fixtures |
| `identity/` | Keycloak `bank-sim` provisioning scripts & `configure_pqc_realm.py` (`EdDSA`) |
| `clients/` | Shared UI kit (`shared/`), React channels (`web/apps/`, `web/day/`, `desktop/`, `kiosk/`, `oversight/`, `controller/`, `mobile/web-preview/`), Flutter (`mobile/lib/`), Rust shell (`desktop/native-shell/`) |
| `simulation/`, `peers/` | Go deterministic scenario generator, runtime workers & simulated peer bank ledger |
| `benchmarks/` | Go concurrent `bankload` load generator, fault proxy & national scale estimator |
| `observability/` | Live `/observability/` HTML/JS dashboard, `slos.json`, Prometheus & Grafana configs |
| `deploy/` | Local compose, `deploy/private/bank-ops`, `deploy/private/tlsgateway` (Go PQC TLS 1.3), `Containerfile`, profile validator & K8s/Terraform cloud blueprints |
| `acceptance/`, `evidence/` | Independent verification suites (`F0`–`R1`, `security`) and audit evidence |

---

## 8. Verification & Acceptance Matrix

| Command | Scope Verified |
|---|---|
| `./acceptance/security/run` | Go `tlsgateway` race tests, live OpenSSL 3.5 `X25519MLKEM768` + `Ed25519` handshake (TLS 1.2 rejected), cloud blueprint validator, non-echo profile secret negative tests, `SecurityHardeningTest` |
| `./verify F0` | Gradle wrapper, OpenAPI 3.1, protobuf round-trip, deterministic Java/Go/TS codegen |
| `./verify F1` – `./verify F5` | Chart/ledger invariants, cross-book clearing pairs, Keycloak `EdDSA` OIDC & delegation/revocation (`F3`), deterministic Go bankgen (`F4`), bilingual design tokens, EGP math & Playwright UI states (`F5`) |
| `./verify D1` – `./verify D2` | Banking day Java services + restart (`D1`); browser OIDC, SIGKILL mid-close resume & backup parity (`D2`) |
| `./verify P1` – `./verify P3` | Cards/ATM/bills/peers/complaints (`P1`), conv/Islamic products & rate shock (`P2`), multi-channel BFF + accessibility + PDF exports (`P3`) |
| `./verify I1` – `./verify I2` | Treasury/Risk/Reporting/Governance (`I1`), accelerated year + all 10 live channels EN/AR Playwright (`I2`) |
| `./verify R1` | Immutable container image (`user=1000`), `R1RuntimeTest`, 10,007-account seed, multi-user load + SSE SLOs, fencing `503` drill, mid-close crash recovery, physical backup & WAL PITR (`RPO=0`, zero drift) |
| `acceptance/verify-export <TICKET>` | Replays verification against a clean `git archive` export with zero uncommitted workspace contamination |

---

## 9. Plain-English Banking & Cryptography Glossary

- **Piastre (`EGP 0.01`):** The smallest currency unit (1 EGP = 100 piastres). Storing integers avoids rounding bugs like `0.1 + 0.2 != 0.3`.
- **Double-Entry Bookkeeping:** Every movement of funds creates equal Debits and Credits so money is never created or destroyed out of thin air.
- **Dual-Book (`CONV` & `ISL`):** Two separate accounting ledgers inside one bank—one for conventional interest-based products and one for Islamic Sharia-reviewed contracts like **Murabaha** (cost-plus financing with deferred profit).
- **Hold vs. Available Balance:** When you start a transfer or ATM withdrawal, the bank places a **hold** on your `available` balance immediately, even before final settlement updates your `booked` balance.
- **Idempotency Key:** A unique tag attached to a payment request so if your connection drops and the app retries, the bank returns the first receipt instead of charging you twice.
- **Maker-Checker (Dual Control):** High-risk operations (corporate payroll, vault cash release, role changes) require one person to prepare (**Maker**) and a different person to approve (**Checker**).
- **LCR & NSFR:** Liquidity ratios measuring whether the bank holds enough high-quality cash/liquid assets to survive a 30-day stress outflow (`LCR`) and stable long-term funding (`NSFR`).
- **Single-Writer Fencing:** A database lease lock guaranteeing only one server instance can commit writes at a time; stale instances are fenced with HTTP `503`.
- **WAL PITR / `RPO = 0` / `RTO`:** PostgreSQL Write-Ahead Log Point-in-Time Recovery replays every committed transaction after a physical backup (`RPO = 0` means zero committed transactions lost; `RTO` is recovery time).
- **OIDC PKCE & `EdDSA` (`Ed25519`):** Secure login handshake using one-time cryptographic challenges (`PKCE`) and modern elliptic-curve signatures (`Ed25519`) instead of legacy RSA tokens.
- **Hybrid Post-Quantum TLS 1.3 (`X25519MLKEM768`):** Combines classical `X25519` and NIST-standardized post-quantum `ML-KEM-768` key exchange so encrypted HTTPS traffic stays safe even against future quantum computers.
