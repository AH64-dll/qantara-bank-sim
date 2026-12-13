# F5 Device Matrix, Control Notes & Translation Review Log

This record resolves the F5 milestone decision in [ROADMAP.md](../ROADMAP.md) and [CHANNELS.md](../CHANNELS.md) for desktop, tablet, mobile, kiosk, and print review targets, plus applicable `EG01` and `EG10` control documentation.

## Supported test devices & viewports (F5 baseline)

| Target class | Reference OS / runtime | Browser / client engine | Review viewport | Primary F5 journeys |
| --- | --- | --- | --- | --- |
| Dense desktop | Linux x86-64 (Fedora/Ubuntu), Windows 11, macOS 15 | Chromium / Playwright headless, Firefox ESR, Tauri WebView (P3) | `1440×900` & `1280×800` | S01, C02/S02, T01, E12, Design States |
| Tablet | iPadOS 18 / Android 15 Tablet | Chromium / WebKit viewport emulation (F5); native Flutter (P3) | `1024×768` (landscape) & `820×1180` (portrait) | E12 Liquidity Chart, S02 Approval |
| Narrow mobile | Android 15 / iOS 18 | Chromium mobile viewport emulation (F5); native Flutter (P3) | `390×844` (320px minimum reflow tested) | C02/S02 Narrow Mobile Approval |
| Interactive kiosk / ATM | Linux kiosk shell / locked Chromium | Chromium kiosk viewport | `1024×768` | S03 Shared-Device Kiosk Timeout |
| Print / PDF export | Headless Chromium print media | `@media print` A4 portrait | `A4 (210mm × 297mm)` | Receipt & E12 Cutoff Statement (EN + AR) |

> **Scope note:** F5 verifies responsive web journeys and print output in headless Playwright across desktop, tablet, narrow mobile, kiosk, and print profiles. Installable Tauri desktop packaging and native Android/iOS Flutter clients belong to `P3` and `I2` per [CHANNELS.md](../CHANNELS.md) and [TICKETS.md](../TICKETS.md).

## Control register mapping (EG01 & EG10)

| Control ID | Source provision (reference only) | Version / effective | Applicability in F5 | Owner | Configurable parameters | Positive & negative evidence |
| --- | --- | --- | --- | --- | --- | --- |
| `EG01` | CBE Law 194/2020 Art. 63 (non-licensed branding restriction; proposed assumption, no legal opinion) | `ORG-1` / `catalog.v1.json` (1.0.0) | Persistent bilingual simulation banner (`Simulation · No real funds` / `محاكاة · لا تُستخدم أموال حقيقية`), distinct fictional brand (*Qantara Ledger Lab* / *مختبر قنطرة للمحاكاة المصرفية*), test-only credentials, masked non-routable IDs, visible in screen and `@media print` | Design & Channels (`F5`) | `environment.simulated`, `environment.name`, `environment.printHeader` | Positive: banner present on every journey and printed receipt/statement in EN & AR. Negative: no real bank name, no live payment connector, no external font/CDN call. |
| `EG10` | CBE complaint procedure & May 2024 dispute rules (proposed simulation assumption; requires legal review before any non-simulation use) | `ORG-1` / `catalog.v1.json` (1.0.0) | Bilingual customer-rights disclosure on receipts and statements stating 2-working-day complaint reference, 15-working-day initial written response, and 15-working-day objection window for second review/escalation | Design & Channels (`F5`) | `receipt.eg10Title`, `receipt.eg10Body` (2 / 15 / 15 Egyptian working-day parameters) | Positive: disclosure rendered in EN & AR receipts and printed statements. Negative: missing key fails `check_design.py` parity gate. |

## Bilingual translation review status

- **Catalog version:** `1.0.0` ([catalog.v1.json](i18n/catalog.v1.json))
- **Rollback baseline:** `0.9.0` ([catalog.v0.json](i18n/catalog.v0.json))
- **Human review status:** `PENDING_HUMAN_REVIEW` — All sample Egyptian Arabic and English financial and contractual translations require native bilingual financial reviewer sign-off prior to release (`DESIGN_SYSTEM.md`, `CHANNELS.md`).
- **Direction & isolation policy:**
  - `<html dir="ltr" lang="en">` for English; `<html dir="rtl" lang="ar-EG">` for Arabic.
  - Logical CSS spacing (`margin-inline-*`, `padding-inline-*`, `border-inline-*`) used exclusively for directional layout.
  - Mixed-script references, account IDs, posting IDs, UTC instants, and signed EGP amounts are wrapped in `<bdi dir="ltr">` so digits and minus signs never invert in RTL contexts.
  - Directional navigation icons (`arrow-forward`, `arrow-back`, `undo-arrow`) mirror via `scaleX(-1)` in RTL; semantic status icons (`clock`, `check-circle`, `shield-check`, `x-octagon`, `wifi-alert`) never mirror.
