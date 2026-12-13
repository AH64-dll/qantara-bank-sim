# Qantara Ledger Lab — Bilingual Design System (`design/`)

Platform-agnostic design tokens, versioned English/Arabic translation catalogs, and F5 review fixtures for the synthetic Egyptian bank simulation (`ORG-1`, `EGP-1`, API `v1`).

## Assets

- [tokens.json](tokens.json) — Semantic colors (light & print), spacing, radii, typography scales, breakpoints, touch target minimum (`44px`), and icon semantic meanings with RTL mirroring rules. Consumable by React/CSS (`clients/shared`) and future Flutter/Tauri clients (`P3`).
- [i18n/catalog.v1.json](i18n/catalog.v1.json) — Primary bilingual catalog (`en` LTR / `ar` RTL) with 100% key parity, exact required sample copy from [DESIGN_SYSTEM.md](../DESIGN_SYSTEM.md), API error translations, and `EG01` / `EG10` disclosures.
- [i18n/catalog.v0.json](i18n/catalog.v0.json) — Prior verified baseline catalog for rollback and recovery verification.
- [fixtures/f5-fixtures.json](fixtures/f5-fixtures.json) — Synthetic fixtures aligned with F0 contracts (`300000` piastres payroll, `123450` normalization cases, Milestone 2 balances, negative equity `-200000`, shortage `-5000`, long Arabic names, mixed-script references, tablet chart series, statement cutoff).
- [DEVICE_MATRIX.md](DEVICE_MATRIX.md) — Target desktop, tablet, mobile, kiosk, and print review profiles, plus `EG01`/`EG10` control documentation.

## Non-negotiable rules

1. **Persistent simulation identity (`EG01`)**: Every screen, modal, receipt, statement, and `@media print` view displays the bilingual simulation banner (`Simulation · No real funds` / `محاكاة · لا تُستخدم أموال حقيقية`).
2. **Exact integer piastres**: UI money normalization uses exact `BigInt` integer math (never IEEE-754 floats), resolves `1,234.50` and `١٬٢٣٤٫٥٠` identically to `"123450"`, and rejects ambiguous separators before confirmation.
3. **Focus and intent preservation**: Switching locale mid-review changes `<html dir>` and copy without remounting inputs, clearing values, dropping keyboard focus, or resending API requests.
4. **Never rely solely on color**: Every status badge, timeline step, validation error, and chart series pairs color with a distinct geometric icon or pattern and explicit text label.
5. **No externally hosted services**: All fonts fall back cleanly to local system Arabic/Latin/Monospace families with zero external CDN requests.
