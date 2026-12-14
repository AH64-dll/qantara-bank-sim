# I1 Institutional Simulation Assumptions & Control Mapping

This document records the proposed **ORG-1 simulation assumptions** for Milestone I1 (`core/treasury/`, `core/risk/`, `db/controls/risk/`, `core/reporting/`, `db/reporting/`) per [ROADMAP.md](../../ROADMAP.md), [EGYPT.md](../../EGYPT.md), [CHART.md](../../CHART.md), and [DATABASE.md](../../DATABASE.md). All figures, synthetic capital structures, peer statements, board limits, and supervisory inspection records use synthetic data in integer EGP **piastres**. No legal, regulatory, tax, or real prudential licensing authority is claimed.

## 1. Applicable Control Metadata

| Control ID | Source Reference | Policy Version & Scope | Owner | Configurable Parameters |
| --- | --- | --- | --- | --- |
| **EG02** | EGYPT.md EG02 (synthetic paid-up capital benchmark of 5B EGP, ownership & capital transparency) | `ORG-1` · I1 baseline (`Africa/Cairo` business date) | Finance & Treasury | `EGYPT_SYNTHETIC_MIN_PAID_UP_CAPITAL_PIASTRES = 500_000_000_000L` (`5B EGP`), `controls.capital_contribution`, `organization.ownership` |
| **EG03** | Governance committees, Audit Committee >= 3 NEDs, <= 3-year terms, no executive suppression | `ORG-1` · I1 baseline | Governance & Risk | `controls.committee_charter` (`AUDIT`, `RISK`, `NOMINATION_REMUNERATION`, `COMPLIANCE_ETHICS`), `organization.membership` (`<= 3 years`), `controls.board_limit` |
| **EG04** | Related-party & consolidated group credit concentration caps | `ORG-1` · I1 baseline | Credit & Risk | `controls.board_limit` (`CONCENTRATION_CAP_BPS`), `controls.exposure_reservation` |
| **EG05** | Two distinct external auditors, <= 3-year terms, zero internal-auditor or shareholding conflict | `ORG-1` · I1 baseline | Audit & Governance | `controls.auditor_appointment`, `organization.ownership`, `AccessService.verifyAuditCommitteeAndExternalAuditors` |
| **EG06** | Calendar-year statements from dated entries & dual-control close adjustments to frozen cutoff; independent retest & inspection | `ORG-1` · I1 baseline | Financial Reporting | `reporting.snapshot`, `reporting.statement_version`, `reporting.report_source`, `reporting.close_adjustment`, `reporting.supervisory_inspection` |
| **EG08** | Crisis escalation, recovery action & independent retest (illiquidity vs negative-equity insolvency even with positive cash) | `ORG-1` · I1 baseline | Risk & Supervision | `controls.recovery_escalation`, `controls.recovery_action`, `INSOLVENCY_EQUITY_FLOOR` |
| **EG11** | Dual-book liquidity maturity ladder, encumbered collateral subtraction, LCR & NSFR components | `ORG-1` · I1 baseline | Treasury & Risk | `controls.board_limit` (`MIN_LCR_BPS`, `MIN_NSFR_BPS`, `MIN_CAPITAL_RATIO_BPS`), `controls.risk_snapshot`, `controls.maturity_bucket` |

## 2. Simulation Accounting & Prudential Assumptions

- **Single-book and consolidated boundaries:** `1130`, `1140`, `1150`, `2200`, `2210`, `4020`, `5020` remain strictly confined to `CONV` per [CHART.md](../../CHART.md). `CONSOLIDATED` financial statements and consolidated risk snapshots eliminate matched reciprocal `1120` vs `2120` balances so inter-book clearing never inflates consolidated assets or liabilities.
- **Collateral & secured borrowing (`J10`):** `SECURED_BORROWING` locks `AVAILABLE` eligible collateral (`face_value * (10000 - haircut_bps) / 10000`) equal to or exceeding borrowed principal; locked collateral is excluded from unencumbered HQLA in LCR and cannot be released until the funding is `REPAID`.
- **Day-count & accruals:** Treasury funding cost (`5020 -> 2210`) and placement yield (`1150 -> 4020`) use simple `ACTUAL/365` with `BigDecimal HALF_UP` to nearest integer piastre.
- **Quarter & year-end close (`J13`):** Resumable `reporting.close_cycle_job` orchestrates `PRE_YEAR_CLOSE` snapshot -> `J13` `YEAR_CLOSE` per book preserving required subsidiary keys (`contract`, `asset`, `case_id`, `instruction`, `evidence`) into retained earnings `3020` -> `PeriodService.closeAndSealPeriod` -> `POST_YEAR_CLOSE` snapshot, maintaining identical total equity before and after `J13`.
- **Close adjustments (`J11`/`J12`):** Dual control (`maker_person <> checker_person` across all logins) is enforced in both Java and PostgreSQL; close adjustments cannot modify customer deposit liabilities (`2010`, `2020`).
- **Simulated synthetic tax (`5070`/`2310`, `J11`):** Executed strictly through dual-control close adjustment or ordinary approved `J11` journal using synthetic institutional provisions; no statutory Egyptian corporate tax rate advice is implied.
