import assert from "node:assert/strict";
import fs from "node:fs";
import http from "node:http";
import path from "node:path";
import { chromium } from "playwright";

const SHARED_ROOT = path.resolve(import.meta.dirname, "..");
const DIST_DIR = path.join(SHARED_ROOT, "build", "dist");
const EVIDENCE_DIR = process.env.EVIDENCE
  ? path.resolve(process.env.EVIDENCE)
  : path.join(SHARED_ROOT, "build", "e2e-evidence");

const PHOTOS_DIR = path.join(EVIDENCE_DIR, "photos");
const PRINT_DIR = path.join(EVIDENCE_DIR, "print");
fs.mkdirSync(PHOTOS_DIR, { recursive: true });
fs.mkdirSync(PRINT_DIR, { recursive: true });

if (!fs.existsSync(path.join(DIST_DIR, "index.html"))) {
  console.error(`Missing built client at ${DIST_DIR}. Run npm run build first.`);
  process.exit(2);
}

const MIME_TYPES = {
  ".html": "text/html; charset=utf-8",
  ".js": "text/javascript; charset=utf-8",
  ".css": "text/css; charset=utf-8",
  ".json": "application/json; charset=utf-8",
  ".svg": "image/svg+xml",
  ".png": "image/png"
};

function startStaticServer() {
  return new Promise((resolvePromise, reject) => {
    const server = http.createServer((req, res) => {
      const reqUrl = new URL(req.url ?? "/", "http://127.0.0.1");
      let filePath = path.join(DIST_DIR, reqUrl.pathname === "/" ? "index.html" : reqUrl.pathname);
      if (!filePath.startsWith(DIST_DIR) || !fs.existsSync(filePath) || fs.statSync(filePath).isDirectory()) {
        filePath = path.join(DIST_DIR, "index.html");
      }
      const ext = path.extname(filePath);
      res.writeHead(200, { "Content-Type": MIME_TYPES[ext] ?? "application/octet-stream" });
      fs.createReadStream(filePath).pipe(res);
    });
    server.on("error", reject);
    server.listen(0, "127.0.0.1", () => {
      const address = server.address();
      if (!address || typeof address === "string") {
        reject(new Error("Failed to resolve ephemeral HTTP port"));
        return;
      }
      resolvePromise({ server, baseUrl: `http://127.0.0.1:${address.port}` });
    });
  });
}

async function collectAccessibleNames(page) {
  return page.evaluate(() => {
    const pickName = (el) =>
      el.getAttribute("aria-label") ||
      el.textContent?.replace(/\s+/g, " ").trim().slice(0, 120) ||
      "";
    const landmarks = [...document.querySelectorAll("header, nav, main, aside, section[aria-label], article[aria-label]")].map((el) => ({
      tag: el.tagName.toLowerCase(),
      label: pickName(el)
    }));
    const headings = [...document.querySelectorAll("h1, h2, h3")].map((el) => ({
      level: el.tagName.toLowerCase(),
      text: el.textContent?.replace(/\s+/g, " ").trim() || ""
    }));
    const controls = [...document.querySelectorAll("button, input, select")].map((el) => {
      const id = el.getAttribute("id");
      const labelEl = id ? document.querySelector(`label[for="${id}"]`) : null;
      return {
        tag: el.tagName.toLowerCase(),
        testId: el.getAttribute("data-testid") || null,
        accessibleName:
          el.getAttribute("aria-label") ||
          labelEl?.textContent?.replace(/\s+/g, " ").trim() ||
          el.textContent?.replace(/\s+/g, " ").trim() ||
          ""
      };
    });
    return {
      lang: document.documentElement.lang,
      dir: document.documentElement.dir,
      landmarks,
      headings,
      controlsCount: controls.length,
      controls: controls.slice(0, 40)
    };
  });
}

async function assertNoHorizontalOverflow(page, label) {
  const dims = await page.evaluate(() => ({
    scrollWidth: document.documentElement.scrollWidth,
    clientWidth: document.documentElement.clientWidth
  }));
  assert.ok(
    dims.scrollWidth <= dims.clientWidth + 2,
    `Horizontal overflow in ${label}: scrollWidth=${dims.scrollWidth} > clientWidth=${dims.clientWidth}`
  );
}

const results = {
  suite: "F5-playwright-e2e",
  timestampUtc: new Date().toISOString(),
  externalRequestsBlocked: 0,
  checks: [],
  artifacts: {
    photos: [],
    print: []
  }
};

function recordCheck(name, details) {
  results.checks.push({ name, passed: true, details });
  console.log(`PASS: ${name}`);
}

async function run() {
  const { server, baseUrl } = await startStaticServer();
  let browser;
  const externalRequests = [];

  try {
    try {
      browser = await chromium.launch({ headless: true });
    } catch (err) {
      console.error(
        `UNAVAILABLE: Playwright Chromium binary is not provisioned or cannot launch: ${err instanceof Error ? err.message : String(err)}`
      );
      process.exit(2);
    }

    const context = await browser.newContext({ viewport: { width: 1440, height: 900 } });
    const page = await context.newPage();

    page.on("request", (req) => {
      const url = req.url();
      if (!url.startsWith(baseUrl) && !url.startsWith("data:") && !url.startsWith("blob:")) {
        externalRequests.push(url);
      }
    });

    const pageErrors = [];
    page.on("pageerror", (err) => pageErrors.push(err.message));

    const accessibleSnapshot = {};

    // 1. Design System Gallery in EN (LTR) & AR (RTL) + Large Text
    await page.goto(`${baseUrl}/?view=gallery&lang=en`, { waitUntil: "networkidle" });
    assert.equal(await page.evaluate(() => document.documentElement.dir), "ltr");
    assert.equal(await page.evaluate(() => document.documentElement.lang), "en");
    assert.equal(
      (await page.getByTestId("simulation-label").textContent())?.trim(),
      "Simulation · No real funds"
    );
    for (const state of ["empty", "loading", "denied", "invalid", "disconnected", "completed"]) {
      await page.getByTestId(`state-${state}`).waitFor({ state: "visible" });
    }
    for (const step of ["PENDING_APPROVAL", "POSTED", "PENDING_SETTLEMENT", "SETTLED", "REJECTED", "REVERSED"]) {
      const count = await page.locator(`[data-timeline-state="${step}"]`).count();
      assert.ok(count >= 1, `Missing timeline state ${step}`);
    }
    const bdiTag = await page.locator('[data-testid="stress-mixed-ref"] bdi').getAttribute("dir");
    assert.equal(bdiTag, "ltr");
    await assertNoHorizontalOverflow(page, "gallery-desktop-en");
    await page.screenshot({ path: path.join(PHOTOS_DIR, "gallery-desktop-en.png"), fullPage: true });
    results.artifacts.photos.push("photos/gallery-desktop-en.png");
    accessibleSnapshot.galleryEn = await collectAccessibleNames(page);

    // Switch to Arabic RTL + test Large text scale
    await page.getByTestId("locale-toggle").click();
    assert.equal(await page.evaluate(() => document.documentElement.dir), "rtl");
    assert.equal(await page.evaluate(() => document.documentElement.lang), "ar-EG");
    assert.equal(
      (await page.getByTestId("simulation-label").textContent())?.trim(),
      "محاكاة · لا تُستخدم أموال حقيقية"
    );
    await assertNoHorizontalOverflow(page, "gallery-desktop-ar");
    await page.screenshot({ path: path.join(PHOTOS_DIR, "gallery-desktop-ar.png"), fullPage: true });
    results.artifacts.photos.push("photos/gallery-desktop-ar.png");
    accessibleSnapshot.galleryAr = await collectAccessibleNames(page);

    await page.getByTestId("text-scale-toggle").click();
    assert.equal(await page.evaluate(() => document.documentElement.dataset.textScale), "large");
    await assertNoHorizontalOverflow(page, "gallery-large-text-ar");
    await page.getByTestId("text-scale-toggle").click();
    recordCheck("design-states-ltr-rtl-and-large-text", {
      statesVerified: 6,
      timelineStatesVerified: 6,
      bdiIsolationDir: bdiTag
    });

    // 2. C02 / S02: Money normalization, mid-review locale switch + focus preservation, self-approval, reconnect, catalog rollback
    await page.goto(`${baseUrl}/?view=c02&lang=en`, { waitUntil: "networkidle" });

    // Normalize 1,234.50 and ١٬٢٣٤٫٥٠ to 123450
    await page.getByTestId("load-sample-en").click();
    assert.equal(
      await page.getByTestId("c02-amount-normalized").getAttribute("data-piastres"),
      "123450"
    );
    await page.getByTestId("load-sample-ar").click();
    assert.equal(
      await page.getByTestId("c02-amount-normalized").getAttribute("data-piastres"),
      "123450"
    );

    // Reject ambiguous input before confirmation
    await page.getByTestId("load-sample-ambiguous").click();
    assert.equal(await page.getByTestId("c02-amount").getAttribute("aria-invalid"), "true");
    assert.equal(
      await page.getByTestId("c02-amount-error").getAttribute("data-error-code"),
      "ambiguousSeparator"
    );
    assert.equal(await page.getByTestId("c02-submit-btn").isDisabled(), true);

    // Restore 1,234.50 for mid-review focus & reference preservation test
    await page.getByTestId("load-sample-en").click();
    const noteInput = page.getByTestId("review-note-input");
    await noteInput.focus();
    await noteInput.fill("Checked mandate ORG-1");
    assert.equal(await page.evaluate(() => document.activeElement?.id), "reviewer-decision-note");

    // Switch locale mid-review using Alt+L while focus stays inside reviewer note input
    await page.keyboard.press("Alt+l");
    assert.equal(await page.evaluate(() => document.documentElement.dir), "rtl");
    assert.equal(
      await page.evaluate(() => document.activeElement?.id),
      "reviewer-decision-note",
      "Keyboard focus MUST remain on reviewer note input across mid-review locale switch"
    );
    assert.equal(await noteInput.inputValue(), "Checked mandate ORG-1");
    assert.equal(
      (await page.getByTestId("review-client-instruction-id").textContent())?.trim(),
      "corp-payroll-007"
    );
    assert.equal(
      (await page.getByTestId("review-idempotency-key").textContent())?.trim(),
      "idem-f5-payroll-007"
    );
    assert.equal(
      await page.getByTestId("review-amount").getAttribute("data-piastres"),
      "123450"
    );
    assert.equal((await page.getByTestId("submissions-count").textContent())?.trim(), "1");
    const liveAnnouncement = (await page.getByTestId("live-announcer").textContent())?.trim() ?? "";
    assert.ok(liveAnnouncement.length > 0, "Expected screen reader live announcement on locale switch");
    recordCheck("mid-review-locale-switch-preserves-focus-reference-amount", {
      activeElementId: "reviewer-decision-note",
      clientInstructionId: "corp-payroll-007",
      normalizedPiastres: "123450",
      submissionsSent: 1
    });

    // Self-approval denial in AR and EN
    await page.getByTestId("approve-btn").click();
    assert.equal(
      await page.getByTestId("approval-error-alert").getAttribute("data-error-code"),
      "SELF_APPROVAL"
    );
    assert.ok(
      (await page.getByTestId("approval-error-alert").textContent())?.includes(
        "يجب أن يعتمد هذه الدفعة شخص آخر مخوّل بذلك."
      )
    );
    await page.getByTestId("locale-toggle").click();
    assert.equal(
      await page.evaluate(() => document.activeElement?.getAttribute("data-testid")),
      "locale-toggle"
    );
    assert.ok(
      (await page.getByTestId("approval-error-alert").textContent())?.includes(
        "Another authorized person must approve this payment."
      )
    );
    recordCheck("self-approval-denied-bilingual", { code: "SELF_APPROVAL" });

    // Uncertain outcome / reconnect without resending
    await page.getByTestId("c02-disconnect-btn").click();
    await page.getByTestId("error-reconnect-panel").waitFor({ state: "visible" });
    assert.ok(
      (await page.getByTestId("error-reconnect-panel-badge").textContent())?.includes(
        "Checking transfer status"
      )
    );
    await page.getByTestId("error-reconnect-panel-check-btn").click();
    assert.equal((await page.getByTestId("submissions-count").textContent())?.trim(), "1");
    recordCheck("uncertain-outcome-retrieves-status-without-resend", { submissionsSent: 1 });

    // Catalog rollback recovery drill without resending
    await page.getByTestId("inject-corrupt-catalog").click();
    assert.ok(
      (await page.getByTestId("catalog-recovery-box").textContent())?.includes("v0.9.0")
    );
    assert.equal(
      (await page.getByTestId("review-client-instruction-id").textContent())?.trim(),
      "corp-payroll-007"
    );
    assert.equal((await page.getByTestId("submissions-count").textContent())?.trim(), "1");
    recordCheck("catalog-rollback-recovery-without-resend", {
      restoredVersion: "0.9.0",
      submissionsSent: 1
    });

    // Narrow mobile approval screenshots (390x844) in EN & AR + second signatory approval
    await page.setViewportSize({ width: 390, height: 844 });
    await page.getByTestId("load-sample-3000").click();
    await page.getByTestId("switch-to-signatory").click();
    await page.evaluate(() => window.scrollTo(0, 0));
    await assertNoHorizontalOverflow(page, "mobile-approval-en");
    await page.screenshot({ path: path.join(PHOTOS_DIR, "mobile-approval-en.png"), fullPage: true });
    results.artifacts.photos.push("photos/mobile-approval-en.png");

    await page.getByTestId("locale-toggle").click();
    await page.evaluate(() => window.scrollTo(0, 0));
    await assertNoHorizontalOverflow(page, "mobile-approval-ar");
    await page.screenshot({ path: path.join(PHOTOS_DIR, "mobile-approval-ar.png"), fullPage: true });
    results.artifacts.photos.push("photos/mobile-approval-ar.png");

    await page.getByTestId("approve-btn").click();
    assert.equal(
      await page.getByTestId("approval-status-badge").getAttribute("data-status"),
      "POSTED"
    );
    assert.equal(
      (await page.getByTestId("c02-receipt-posting-ref").textContent())?.trim(),
      "post-19"
    );
    recordCheck("narrow-mobile-approval-and-dual-signatory-post", {
      viewport: "390x844",
      postingRef: "post-19"
    });

    // 3. E12 Dense Desktop Reconciliation (1440x900) + Keyboard Nav + Numeric Sort + Tablet Chart + Print Statement
    await page.setViewportSize({ width: 1440, height: 900 });
    await page.goto(`${baseUrl}/?view=e12&lang=en`, { waitUntil: "networkidle" });
    assert.ok((await page.getByTestId("e12-total-cash").textContent())?.includes("14,500.00"));

    // Numeric sort check (toggle desc -> asc)
    await page.getByTestId("e12-ops-table-sort-amount").click();
    const sortedPiastres = await page
      .locator('[data-testid="e12-ops-table-row"]')
      .evaluateAll((rows) => rows.map((r) => r.getAttribute("data-piastres")));
    assert.equal(sortedPiastres[0], "-200000", "Smallest numeric value should sort first");
    assert.equal(sortedPiastres[sortedPiastres.length - 1], "1000000", "Largest numeric value should sort last");

    // Keyboard navigation on table rows
    const firstRow = page.locator('[data-testid="e12-ops-table-row"]').first();
    await firstRow.focus();
    await page.keyboard.press("ArrowDown");
    const secondRowSelected = await page
      .locator('[data-testid="e12-ops-table-row"]')
      .nth(1)
      .getAttribute("aria-selected");
    assert.equal(secondRowSelected, "true");

    // Scoped search updates visible totals
    await page.getByTestId("e12-ops-table-division").selectOption("ISL");
    assert.equal(
      await page.getByTestId("e12-ops-table-total").getAttribute("data-total-piastres"),
      "123450"
    );
    await page.getByTestId("e12-ops-table-division").selectOption("ALL");

    await assertNoHorizontalOverflow(page, "desktop-reconciliation-en");
    await page.screenshot({ path: path.join(PHOTOS_DIR, "desktop-reconciliation-en.png"), fullPage: true });
    results.artifacts.photos.push("photos/desktop-reconciliation-en.png");

    await page.getByTestId("locale-toggle").click();
    await assertNoHorizontalOverflow(page, "desktop-reconciliation-ar");
    await page.screenshot({ path: path.join(PHOTOS_DIR, "desktop-reconciliation-ar.png"), fullPage: true });
    results.artifacts.photos.push("photos/desktop-reconciliation-ar.png");
    recordCheck("desktop-reconciliation-numeric-sort-and-keyboard-nav", {
      sortedFirst: sortedPiastres[0],
      sortedLast: sortedPiastres[sortedPiastres.length - 1]
    });

    // Tablet chart fixture (1024x768) in AR and EN
    await page.setViewportSize({ width: 1024, height: 768 });
    await page.getByTestId("e12-tablet-chart").scrollIntoViewIfNeeded();
    await page.getByTestId("e12-tablet-chart").screenshot({
      path: path.join(PHOTOS_DIR, "tablet-chart-ar.png")
    });
    results.artifacts.photos.push("photos/tablet-chart-ar.png");

    await page.getByTestId("locale-toggle").click();
    await page.getByTestId("e12-tablet-chart").scrollIntoViewIfNeeded();
    await page.getByTestId("e12-tablet-chart").screenshot({
      path: path.join(PHOTOS_DIR, "tablet-chart-en.png")
    });
    results.artifacts.photos.push("photos/tablet-chart-en.png");
    recordCheck("tablet-chart-bilingual", { viewport: "1024x768" });

    // Printed statement & EG01 simulation banner visibility under @media print
    await page.emulateMedia({ media: "print" });
    const envBannerVisibleInPrintEn = await page.getByTestId("environment-banner").isVisible();
    const navHiddenInPrintEn = await page.locator(".shell-nav").isHidden();
    assert.equal(envBannerVisibleInPrintEn, true, "EG01 environment banner MUST stay visible in print media");
    assert.equal(navHiddenInPrintEn, true, "Navigation shell should be hidden in print media");
    await page.screenshot({ path: path.join(PRINT_DIR, "statement-en.png"), fullPage: true });
    await page.pdf({ path: path.join(PRINT_DIR, "statement-en.pdf"), format: "A4", printBackground: true });
    results.artifacts.print.push("print/statement-en.png", "print/statement-en.pdf");

    await page.emulateMedia({ media: "screen" });
    await page.getByTestId("locale-toggle").click();
    await page.emulateMedia({ media: "print" });
    assert.equal(await page.getByTestId("environment-banner").isVisible(), true);
    await page.screenshot({ path: path.join(PRINT_DIR, "statement-ar.png"), fullPage: true });
    await page.pdf({ path: path.join(PRINT_DIR, "statement-ar.pdf"), format: "A4", printBackground: true });
    results.artifacts.print.push("print/statement-ar.png", "print/statement-ar.pdf");
    await page.emulateMedia({ media: "screen" });
    recordCheck("print-statement-preserves-eg01-banner-bilingual", {
      pdfGenerated: true
    });

    // 4. S03 Shared-Device Kiosk Timeout (EN & AR)
    await page.setViewportSize({ width: 1024, height: 768 });
    await page.goto(`${baseUrl}/?view=s03&lang=en`, { waitUntil: "networkidle" });
    await page.getByTestId("kiosk-withdraw-btn").click();
    assert.ok((await page.getByTestId("kiosk-balance").textContent())?.includes("2,500.00"));
    await page.screenshot({ path: path.join(PHOTOS_DIR, "kiosk-active-en.png"), fullPage: true });
    results.artifacts.photos.push("photos/kiosk-active-en.png");

    await page.getByTestId("kiosk-timeout-btn").click();
    await page.getByTestId("kiosk-cleared-state").waitFor({ state: "visible" });
    const bodyAfterTimeoutEn = (await page.locator("body").textContent()) ?? "";
    assert.ok(!bodyAfterTimeoutEn.includes("Employee B"), "Private customer name leaked after kiosk timeout");
    assert.ok(!bodyAfterTimeoutEn.includes("EMP-••••-812"), "Private account ID leaked after kiosk timeout");
    assert.ok(!bodyAfterTimeoutEn.includes("ATM-B-2026-0301-0500"), "Private receipt leaked after kiosk timeout");
    await page.screenshot({ path: path.join(PHOTOS_DIR, "kiosk-timeout-en.png"), fullPage: true });
    results.artifacts.photos.push("photos/kiosk-timeout-en.png");

    await page.getByTestId("locale-toggle").click();
    await page.screenshot({ path: path.join(PHOTOS_DIR, "kiosk-timeout-ar.png"), fullPage: true });
    results.artifacts.photos.push("photos/kiosk-timeout-ar.png");

    // Restricted E11 link denial
    await page.getByTestId("s03-restricted-btn").click();
    await page.getByTestId("s03-restricted-denied").waitFor({ state: "visible" });
    recordCheck("kiosk-timeout-clears-private-state-and-denies-restricted-link", {
      leakedStrings: 0
    });

    // 5. S01 Entry & T01 Teller Workstation
    await page.setViewportSize({ width: 1280, height: 800 });
    await page.goto(`${baseUrl}/?view=s01&lang=en`, { waitUntil: "networkidle" });
    await page.getByTestId("s01-continue-signin").click();
    await page.getByTestId("s01-confirm-identity").click();
    await page.getByTestId("s01-enter-workspace").click();
    await page.screenshot({ path: path.join(PHOTOS_DIR, "s01-workspace-en.png"), fullPage: true });
    results.artifacts.photos.push("photos/s01-workspace-en.png");

    await page.goto(`${baseUrl}/?view=t01&lang=ar`, { waitUntil: "networkidle" });
    await page.getByTestId("t01-shortage-btn").click();
    assert.equal(
      await page.getByTestId("t01-variance-result").getAttribute("data-delta-piastres"),
      "-5000"
    );
    await page.screenshot({ path: path.join(PHOTOS_DIR, "t01-teller-shortage-ar.png"), fullPage: true });
    results.artifacts.photos.push("photos/t01-teller-shortage-ar.png");
    recordCheck("s01-entry-and-t01-teller-shortage", { deltaPiastres: "-5000" });

    // Final invariant checks
    assert.deepEqual(externalRequests, [], `Unexpected external network requests: ${externalRequests.join(", ")}`);
    assert.deepEqual(pageErrors, [], `Unhandled page errors: ${pageErrors.join("; ")}`);

    fs.writeFileSync(
      path.join(EVIDENCE_DIR, "accessible-names.json"),
      JSON.stringify(accessibleSnapshot, null, 2)
    );
    fs.writeFileSync(
      path.join(EVIDENCE_DIR, "playwright-results.json"),
      JSON.stringify(results, null, 2)
    );
    console.log(`All ${results.checks.length} Playwright F5 checks passed. Evidence written to ${EVIDENCE_DIR}`);
  } finally {
    await browser?.close();
    server.close();
  }
}

run().catch((err) => {
  console.error(err);
  process.exit(1);
});
