# Application and language matrix

Every platform in each row must support the full assigned journey in Arabic (RTL) and English (LTR). The checks below are minimum release demonstrations. The broader product and operational scope in [PLAN.md](PLAN.md) and [INSTITUTION.md](INSTITUTION.md) still applies.

| Application | Required platforms | Proposed owner | Minimum demonstration on each platform |
| --- | --- | --- | --- |
| Public bank website | Web | Public experience | Compare both product families, read terms and start a synthetic application |
| Personal banking | Web, Android, iOS | Retail | Open an account, transfer funds, manage a card, view financing, download a statement and dispute a payment |
| Corporate banking | Web, mobile | Corporate | Manage mandates, prepare payroll, approve as a separate signatory and inspect rejected items |
| Employee banking | Desktop, web | Staff | Process onboarding and service cases, review financing and deny access to restricted investigations |
| Teller workstation | Desktop | Branch operations | Open a till, deposit, withdraw, issue a receipt and reconcile the count |
| Branch management | Desktop, web | Branch operations | Assign staff, approve vault movements and investigate a till difference |
| ATM simulator | Interactive kiosk | Self-service | Select language, check balance, withdraw, issue a receipt and clear the session on timeout |
| Executive dashboard | Web, tablet | Management reporting | Inspect liquidity, profitability and risk by division and drill into permitted detail |
| Regulatory supervision | Web | Oversight | Inspect a simulated filing, request an explanation and track remediation |
| Simulation control center | Web, desktop | Simulation | Configure scale, seed a run, adjust time, inject a shock and compare replay results |

Proposed coverage for corporate mobile is Android and iOS. Desktop operating systems, supported tablet devices, browser versions and client frameworks remain open. Record these in the test matrix before implementation. Give desktop users an installable client. A desktop browser walkthrough alone cannot qualify that client.

## Shared rules

- Package 01 defines permissions by role, organization, branch and book. Package 04 routes every financial action through the shared services. Client language and platform never grant privileges. Simulation operators submit scenario events through package 02 and cannot edit balances.
- Give treasury, settlement, finance, credit, cards, risk, compliance, support, internal audit, technology and governance their own permission-scoped workspaces in employee banking. Keep oversight access separate. Cover both conventional and Islamic products wherever relevant.
- Offer language selection before sign-in, remember each user's preference and allow switching during a task without resubmission or loss of entered data. Reset shared kiosk state after every session. Keep the simulation label visible in both languages.
- Localize navigation, forms, validation, errors, approvals, notifications, disclosures, receipts, statements, contracts, reports, charts and exported documents. Use reviewed Egyptian Arabic banking terminology and consistent English equivalents. Preserve customer-entered names and source documents. Require human review of financial and contractual translations.
- Mirror layout, navigation and reading order for Arabic. Isolate mixed-direction names, account identifiers, signed amounts and references so digits and signs remain in order. Embed Arabic-capable fonts in PDFs. Test keyboard focus, screen readers, zoom, narrow displays, touch targets and printed output.
- Send stable codes, currency, integer piastres and unambiguous dates through APIs. Render localized text at the edge. Test that ١٬٢٣٤٫٥٠ and 1,234.50 both resolve to 123450 piastres in the appropriate input formats. Reject ambiguous amounts before confirmation. Preserve the same business date, approvals, policy version and transaction reference across languages.

## Cross-channel acceptance

1. Repeat the [payroll fixture](PLAN.md#milestone-2-acceptance-scenario) with an Arabic desktop teller, English corporate web preparer, Arabic mobile approver and English employee mobile banking session. Switch languages during review. Deny self-approval and retry after a lost response. Require one payroll posting and identical references in both languages.
2. Complete the original branch withdrawal and verify the original closing totals. In a fresh run substitute a funded ATM at branch B for its till, using the same 5,000 EGP opening cash once. Withdraw 500 EGP. Verify 4,500 EGP remains in the ATM, the employee holds 2,500 EGP and the next kiosk user sees no prior data.
3. Reverse language assignments and rotate mobile platforms. Repeat the conventional loan and Murabaha fixtures in [INSTITUTION.md](INSTITUTION.md). Compare schedules, payment amounts and outstanding obligations across screens, printed receipts and downloaded statements.
4. Inject a liquidity shock from the desktop control center. Verify the web controller sees the same run, executives see the same figures on tablet and web, and the simulated supervisor can trace the filing without acquiring transaction permissions.

Package 09 records build, application, platform, device or OS, language, role, scenario, result and evidence. Run each matrix row in both languages on every listed platform. Attach screen captures, accessible reading-order checks, sample documents and journal comparisons where applicable. Missing translations, reversed identifiers, different financial outcomes or untested required combinations block release. Use [SCALE.md](SCALE.md) for simultaneous-session tests.

See [Screen inventory](SCREENS.md) for the detailed specification.
