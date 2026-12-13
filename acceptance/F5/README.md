# F5 Acceptance Suite — Bilingual Design System & Mock Journeys

Run from repository root:

```sh
./verify F5
```

## Scope & Ownership

- **Ticket:** `F5` (candidate pending independent F0 approval)
- **Owned paths:** `design/`, `clients/shared/`, `acceptance/F5/`
- **Controls covered:** `EG01` (clear simulation identity, test-only credentials, non-confusing brand, persistent print/screen banner), `EG10` (bilingual customer-rights complaint & dispute timing notice on receipts/statements)
- **Dependencies:** F0 contracts (`contracts/openapi.json`, `contracts/generated/ts/index.ts`, `contracts/examples/manifest.json`)

## Prerequisites

- Node `>=24.18.0 <25`, npm `11.16.0`, Python `3.12+`, `sha256sum`, Poppler `pdftotext`
- Provisioned Playwright Chromium binary (`(cd clients/shared && npx playwright install chromium)`). If Chromium is absent, `./verify F5` exits with status `2` and reports `UNAVAILABLE` rather than skipping silently.

## Verification stages

1. **Independent asset & arithmetic audit (`acceptance/F5/check_design.py`):** Validates `design/tokens.json`, EN/AR translation parity, exact required sample copy from `DESIGN_SYSTEM.md`, `EG01`/`EG10` markers, independent Milestone 2 balance math, and F0 `Money` regex conformance.
2. **Isolated locked install & static checks:** Runs `npm ci --ignore-scripts` in `clients/shared/`, `tsc --noEmit`, `npm run test:unit`, and `npm run build` (`vite build`).
3. **Headless Playwright E2E, visual, print & accessibility suite (`clients/shared/e2e/verify-f5.mjs`):**
   - Renders every design state (`empty`, `loading`, `denied`, `invalid`, `disconnected`, `completed`) and all 6 payment lifecycle states in both LTR (EN) and RTL (AR) plus large text scale.
   - Verifies exact normalization of `1,234.50` and `١٬٢٣٤٫٥٠` to `"123450"` piastres and rejects ambiguous inputs before confirmation.
   - Switches locale mid-review (`Alt+L`) while preserving active input focus, `clientInstructionId`, `Idempotency-Key`, amount, and zero duplicate submission.
   - Verifies `403 SELF_APPROVAL` denial, second-signatory approval (`POSTED` / `post-19`), uncertain-outcome status retrieval without resending, catalog rollback recovery without resending, E12 numeric BigInt sort + keyboard row navigation, and S03 kiosk timeout private-state wipe.
   - Captures screenshots (`photos/`), print samples (`print/*.png`, `print/*.pdf` verifying the EG01 banner remains visible under `@media print`), accessible names (`accessible-names.json`), and structured results (`playwright-results.json`) under `$EVIDENCE`.

## Recovery procedure

If a catalog update fails validation or introduces missing keys, restore `design/i18n/catalog.v0.json` (or the prior verified `catalog.v1.json` revision), keep `clients/shared/package-lock.json` pinned, and re-run `./verify F5`. The client automatically falls back to the previous verified catalog in memory and rerenders without resending pending payment instructions.
