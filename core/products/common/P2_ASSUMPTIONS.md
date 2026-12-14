# P2 Dual-Book Simulation Assumptions & Control Mapping

This document records the approved **ORG-1 simulation assumptions** for Milestone P2 (`AC03`, `AC04`, `CR01`–`CR03`, `CD02`, `IS01`, `SV02`) per [ROADMAP.md](../../../ROADMAP.md) and [EGYPT.md](../../../EGYPT.md). All amounts, accounts, credit reports, templates, and counterparties are synthetic simulation inputs in integer EGP piastres. No legal, regulatory, tax, or Sharia certification is claimed.

## 1. Applicable Control Metadata

| Control ID | Source Reference | Policy Version & Effective Scope | Owner | Configurable Parameters |
| --- | --- | --- | --- | --- |
| **EG04** | Law 194/2020 Arts. 115 & 123 (consolidated exposure checks & insider credit restrictions; see [EGYPT.md](../../../EGYPT.md)) | `ORG-1` · P2 baseline (`Africa/Cairo` business date) | Credit & Product Lead | `products.credit_report.valid_until`, `products.related_party` (`DIRECTOR`, `EXECUTIVE`, `MAJOR_SHAREHOLDER`, `BOARD_RELATIVE`), `controls.exposure_group_limit.cap`, `controls.exposure_reservation.expiry` |
| **EG12** | Banque Misr Islamic branches operating model reference (see [EGYPT.md](../../../EGYPT.md), [INSTITUTION.md](../../../INSTITUTION.md#dual-banking-contract)) | `ORG-1` · P2 baseline (strict `CONV` / `ISL` book boundary) | Product Lead & Product Owners | `products.template_version` (`status`, `valid_from`, `valid_to`, `terms.allBranchesEligible`, `terms.eligibleBranchIds`, `terms.disclosures.{en,ar}`, `terms.minAmountPiastres`, `terms.maxAmountPiastres`), `products.review` (`RISK`, `FINANCE`, `SHARIA` with independent `expires`) |

## 2. Recognition & Day-Count Simulation Assumptions

- **Monetary unit & rounding:** All ledger postings, schedules, limits, and accruals are stored and posted in integer EGP **piastres** (100 piastres = 1 EGP). Accrual rounding uses `BigDecimal` `HALF_UP` to the nearest whole piastre.
- **Conventional interest recognition (`AC03`, `AC04`, `CR01`, `CR02`, `CR03`, `CD02`):** Simple annual interest using an `ACTUAL_365` day-count basis (`principal * annualRate * days / 365`).
  - Deposit accruals (`AC03`, `AC04`) debit `5010` and credit `2040` (`J06`), settled to `2020`/`2010` on scheduled credit, maturity, consent-backed renewal, or quoted early break.
  - Loan/card interest accruals (`CR01`, `CR02`, `CD02`) debit `1240` and credit `4010` (`J07`), collected interest-first (`1240` then principal leaf `1200`/`1210`/`1230`).
- **Islamic Murabaha recognition (`IS01`):**
  - Bank acquisition from reviewed supplier (`1300 -> 1100`, `J08`) and independent possession evidence (`products.ownership_event`: `ACQUISITION` -> `POSSESSION` -> `SALE`) are mandatory preconditions before resale.
  - Resale (`1310 -> 1300 + 1320`, `J08`) fixes gross sale price and deferred profit (`rate` is strictly `NULL`; database triggers and service guards forbid conventional interest, rate-shock repricing, and duplicate sale across any cycle).
  - Scheduled profit release (`1320 -> 4030`, `J08`) runs on separately approved cutoffs strictly independent of cash installment collection (`2010 -> 1310`, `J08`).
- **Impairment & write-off (`SV02`):**
  - Credit loss allowance (`5030 <-> 1290`, `J09`) requires an explicit model run reference.
  - Full write-off requires an existing `controls.case_record` and an independent human approver distinct from immutable `products.contract.created_by` across all logins. Conventional write-off relieves principal + unpaid `1240`; `IS01` write-off reverses remaining `1320` alongside `1290` against gross `1310`. Post-write-off recovery (`1100 -> 4050`, `J09`) links to `products.writeoff_record`.

## 3. Tax & Withholding Simulation Assumptions

- **Deposit withholding tax:** Assumed **0% (no withholding)** in P2 retail/term deposit simulations (`AC03`, `AC04`), matching the `AC04` deterministic fixture in [PRODUCTS.md](../../../PRODUCTS.md) (`36,500 EGP @ 5% actual/365 for 20 days = 36,600 EGP at maturity with no renewal or withholding`).
- **Institutional simulated tax (`5070` / `2310`, rule `J11`):** Deferred to Milestone **I1** (`FN01` institutional administration) per [ROADMAP.md](../../../ROADMAP.md) and [PRODUCTS.md](../../../PRODUCTS.md).

## 4. Open Legal, Tax & Prudential Questions

All unresolved Egyptian legal, Sharia governance, tax withholding, accounting standard, and prudential calibration questions remain explicitly tracked in [EGYPT.md](../../../EGYPT.md#real-operator-and-unresolved-law) and must undergo specialist local review before any non-simulation use.
