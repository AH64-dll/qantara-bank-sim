# Bilingual design system

Use [CHANNELS.md](CHANNELS.md) as the platform acceptance matrix. Proposed shared assets include semantic colors, spacing, type scales, icon meanings, translation keys and examples of every interaction state. React and Flutter consume the same definitions through platform-specific components.

## Interaction patterns

| Component | Required behavior |
| --- | --- |
| Environment banner | Persistent simulation label and named environment, including print and exported reports |
| Amount field | Locale-aware entry, explicit EGP currency, validation before review and exact normalized piastres |
| Account summary | Distinguish booked, available and reserved amounts with freshness time |
| Approval panel | Source, destination, amount, fees, effective date, revision, required approvals and current decision |
| Status timeline | Distinguish awaiting approval, posted, pending settlement, settled, rejected and reversed |
| Receipt | Stable reference, timestamp, business date, amount, status and masked parties |
| Operations table | Keyboard navigation, scoped search, clear units, sortable numeric values and visible totals |
| Error and reconnect panel | Explain pending outcomes and offer status retrieval without creating another payment |

## Sample copy for review

| Key | English | Arabic |
| --- | --- | --- |
| environment.simulated | Simulation · No real funds | محاكاة · لا تُستخدم أموال حقيقية |
| account.available | Available balance | الرصيد المتاح |
| payment.pending | Awaiting approval | بانتظار الموافقة |
| payment.review | Review transfer | مراجعة التحويل |
| payment.unknown | Checking transfer status | جارٍ التحقق من حالة التحويل |
| payment.selfApproval | Another authorized person must approve this payment. | يجب أن يعتمد هذه الدفعة شخص آخر مخوّل بذلك. |

Set page direction per locale and use logical start and end spacing. Preserve identifier order, currency signs and mixed-script names with directional isolation. Mirror directional navigation. Keep time axes and numeric meaning explicit. Never rely solely on color. Preserve focus, input and request identity across language changes.

## Review fixtures

Render a narrow mobile approval, dense desktop reconciliation, tablet chart, kiosk timeout and printed statement in both languages. Test long Arabic names, negative amounts, ١٬٢٣٤٫٥٠, mixed-script references, large text, keyboard-only operation and screen reader announcements. Verify normalized data against the API. Archive accessible names, screenshots, print samples and language-review decisions with the build. The sample translations require human review before release.

## Official Institutional Theme & Guided UX

All customer, corporate, branch, oversight, simulation-control, portal, and observability interfaces share a unified institutional presentation and guided workflow layer while preserving complete regulatory and operational context:

- **Color & Surface Tokens (`clients/shared/src/tokens.css`):** Deep Navy mastheads (`#0B1F2E`), Brass Gold institutional accents (`#C5933A` / `#FBF4E4`), warm Ivory canvas (`#F6F4EE`), high-contrast ink (`#102125`), and persistent high-visibility amber simulation banners (`#FEF3C7` / `#B45309`).
- **Guided Navigation & Context (`clients/web/apps/src/GuideKit.tsx`):**
  - `OfficialEmblem` crest in channel mastheads.
  - `ChannelGuideBanner` with expandable numbered step-by-step instructions and a plain-language banking glossary at the top of each channel.
  - `SectionJumpBar` (using `safeJumpHref` restricted to `#anchor` and non-`//` `/` targets) for quick in-page navigation, plus `SectionIntro` summaries ahead of each operational panel.
- **Strict CSP (`script-src 'self'`):** Every web portal, React bundle, and the live operations dashboard (`observability/dashboard/index.html` + `observability/dashboard/app.js`, `/portal.js`) executes external scripts only—no inline `<script>` blocks, no `javascript:` URLs, and no `dangerouslySetInnerHTML`.
