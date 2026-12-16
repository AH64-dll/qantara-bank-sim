import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { spawn, spawnSync } from "node:child_process";
import { createRequire } from "node:module";
import { fileURLToPath } from "node:url";
import { startAuthoritativeServer } from "./authoritative_server.mjs";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const ROOT = path.resolve(__dirname, "../..");
const require = createRequire(path.join(ROOT, "clients/web/apps/package.json"));
const { chromium } = require("playwright");

const EVIDENCE_DIR = path.resolve(ROOT, process.env.EVIDENCE_DIR || "evidence/P3/dev-run");
const PHOTOS_DIR = path.join(EVIDENCE_DIR, "photos");
const PRINT_DIR = path.join(EVIDENCE_DIR, "print");
fs.mkdirSync(PHOTOS_DIR, { recursive: true });
fs.mkdirSync(PRINT_DIR, { recursive: true });

const report = {
  milestone: "P3",
  timestampUtc: new Date().toISOString(),
  policy: "ORG-1",
  chart: "EGP-1",
  packagingTargets: {
    "web-apps": { status: "VERIFIED", platform: "Chromium Linux x86-64" },
    "desktop-web-bundle": { status: "VERIFIED", platform: "Chromium 1440x900 & 1280x800" },
    "desktop-native-rust-shell-linux-x86_64": {
      status: "VERIFIED",
      binary: "clients/desktop/build/bundle/qantara-desktop-linux-x86_64/bin/qantara-desktop"
    },
    "kiosk-atm": { status: "VERIFIED", platform: "Chromium 1024x768" },
    "mobile-web-preview": { status: "VERIFIED", platform: "Chromium 390x844 / 320x568 / 820x1180 / 1024x768" },
    "tauri-webkit2gtk-linux": { status: "UNPROVISIONED_ON_HOST", reason: "webkit2gtk-4.1 and gtk+-3.0 headers absent on host" },
    "flutter-android": { status: "UNPROVISIONED_ON_HOST", reason: "flutter/dart SDK and Android SDK absent on host" },
    "flutter-ios": { status: "UNPROVISIONED_ON_HOST", reason: "Xcode and iOS toolchain absent on Linux host" }
  },
  scenarios: [],
  accessibilityChecks: [],
  pdfChecks: [],
  passed: false
};

async function newCheckedPage(ctx) {
  const page = await ctx.newPage();
  page.on("pageerror", (err) => {
    throw err;
  });
  return page;
}

async function assertAccessibleAndBilingual(page, label, expectedLocale, opts = {}) {
  const minTouch = opts.minTouchPx ?? 44;
  const allowNoNav = opts.noNav ?? false;

  const audit = await page.evaluate(
    ({ minTouch, allowNoNav }) => {
      const html = document.documentElement;
      const h1Count = document.querySelectorAll("h1").length;
      const hasHeader = Boolean(document.querySelector("header"));
      const hasMain = Boolean(document.querySelector("main#main-content"));
      const hasFooter = Boolean(document.querySelector("footer"));
      const hasNav = Boolean(document.querySelector("nav"));
      const envBannerVisible = Boolean(document.querySelector('[data-testid="environment-banner"]'));
      const bdiCount = document.querySelectorAll("bdi[dir='ltr']").length;
      const scrollOverflowPx = document.documentElement.scrollWidth - document.documentElement.clientWidth;
      const localStorageKeys = window.localStorage.length;
      const sessionStorageKeys = window.sessionStorage.length;

      const smallControls = [];
      const unlabeledControls = [];
      for (const el of document.querySelectorAll("button, a.btn, input, select")) {
        const rect = el.getBoundingClientRect();
        if (rect.width === 0 || rect.height === 0) continue;
        if (rect.height < minTouch - 0.5 || rect.width < minTouch - 0.5) {
          smallControls.push({ tag: el.tagName, testid: el.getAttribute("data-testid"), w: rect.width, h: rect.height });
        }
        const text = (el.textContent || "").trim();
        const aria = (el.getAttribute("aria-label") || "").trim();
        const id = el.getAttribute("id");
        const hasLabel = id ? Boolean(document.querySelector(`label[for="${CSS.escape(id)}"]`)) : false;
        if (el.tagName === "BUTTON" && !text && !aria) {
          unlabeledControls.push(el.getAttribute("data-testid") || el.outerHTML.slice(0, 60));
        } else if ((el.tagName === "INPUT" || el.tagName === "SELECT") && !hasLabel && !aria && el.getAttribute("type") !== "checkbox") {
          unlabeledControls.push(el.getAttribute("data-testid") || el.getAttribute("id"));
        }
      }

      return {
        dir: html.dir,
        lang: html.lang,
        h1Count,
        hasHeader,
        hasMain,
        hasFooter,
        hasNav: allowNoNav ? true : hasNav,
        envBannerVisible,
        bdiCount,
        scrollOverflowPx,
        localStorageKeys,
        sessionStorageKeys,
        smallControls,
        unlabeledControls
      };
    },
    { minTouch, allowNoNav }
  );

  assert.equal(audit.dir, expectedLocale === "ar" ? "rtl" : "ltr", `${label}: bad dir`);
  assert.equal(audit.lang, expectedLocale === "ar" ? "ar-EG" : "en", `${label}: bad lang`);
  assert.equal(audit.h1Count, 1, `${label}: expected exactly 1 h1`);
  assert.ok(audit.hasHeader && audit.hasMain && audit.hasFooter && audit.hasNav, `${label}: missing semantic landmarks`);
  assert.equal(audit.envBannerVisible, true, `${label}: EG01 banner missing`);
  assert.ok(audit.bdiCount >= 1, `${label}: expected <bdi dir='ltr'> directional isolation elements`);
  assert.ok(audit.scrollOverflowPx <= 1, `${label}: horizontal overflow detected (${audit.scrollOverflowPx}px)`);
  assert.equal(audit.localStorageKeys, 0, `${label}: forbidden localStorage entries`);
  assert.equal(audit.sessionStorageKeys, 0, `${label}: forbidden sessionStorage entries`);
  assert.equal(audit.smallControls.length, 0, `${label}: touch target < ${minTouch}px: ${JSON.stringify(audit.smallControls)}`);
  assert.equal(audit.unlabeledControls.length, 0, `${label}: unlabeled controls: ${JSON.stringify(audit.unlabeledControls)}`);

  report.accessibilityChecks.push({ label, expectedLocale, ...audit });
}

function verifyPdfFile(pdfPath, locale, requiredTokens = []) {
  const buf = fs.readFileSync(pdfPath);
  assert.equal(buf.subarray(0, 5).toString("ascii"), "%PDF-", `Invalid PDF ${pdfPath}`);
  assert.ok(buf.length > 5000, `Unexpectedly small PDF ${pdfPath}: ${buf.length}`);
  const bboxRes = spawnSync("pdftotext", ["-bbox", pdfPath, "-"], { encoding: "utf8" });
  assert.equal(bboxRes.status, 0, bboxRes.stderr || "pdftotext failed");
  const pages = [...bboxRes.stdout.matchAll(/<page width="([0-9.]+)" height="([0-9.]+)">([\s\S]*?)<\/page>/g)].map((m) => ({
    text: m[3].replace(/<[^>]+>/g, " ").replace(/\s+/g, " ").trim()
  }));
  assert.ok(pages.length >= 1, `No pages found in ${pdfPath}`);
  const allText = pages.map((p) => p.text).join(" ");
  const normalizedAllNoSpace = allText.replace(/\s+/g, "");
  for (const [idx, p] of pages.entries()) {
    assert.ok(p.text.includes("SIM-CAIRO-01") && p.text.includes("EG01"), `${pdfPath} page ${idx + 1} missing EG01/SIM-CAIRO-01`);
    assert.ok(p.text.includes("EG10"), `${pdfPath} page ${idx + 1} missing EG10 disclosure`);
  }
  for (const tok of requiredTokens) {
    const compact = tok.replace(/\s+/g, "");
    assert.ok(allText.includes(tok) || normalizedAllNoSpace.includes(compact), `${pdfPath} missing token "${tok}"`);
  }
  report.pdfChecks.push({ file: path.basename(pdfPath), locale, pageCount: pages.length, bytes: buf.length });
}

async function exportPdf(page, filename, locale, requiredTokens = []) {
  const outPath = path.join(PRINT_DIR, filename);
  await page.emulateMedia({ media: "print" });
  assert.equal(await page.getByTestId("environment-banner").isVisible(), true, `EG01 banner must stay visible in print for ${filename}`);
  await page.pdf({ path: outPath, format: "A4", printBackground: true });
  await page.emulateMedia({ media: "screen" });
  verifyPdfFile(outPath, locale, requiredTokens);
}

async function resetServer(baseUrl, mode) {
  const resp = await fetch(`${baseUrl}/api/v1/test/reset`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ mode })
  });
  assert.equal(resp.status, 200);
}

async function main() {
  const { server: apiServer, port: apiPort } = await startAuthoritativeServer(0);
  const baseUrl = `http://127.0.0.1:${apiPort}`;

  const desktopBin = path.join(ROOT, "clients/desktop/build/bundle/qantara-desktop-linux-x86_64/bin/qantara-desktop");
  const desktopWww = path.join(ROOT, "clients/desktop/build/bundle/qantara-desktop-linux-x86_64/share/www");
  const selfCheck = spawnSync(desktopBin, ["--bundle-dir", desktopWww, "--self-check"], { encoding: "utf8" });
  assert.equal(selfCheck.status, 0, selfCheck.stderr);
  assert.equal(JSON.parse(selfCheck.stdout.trim()).loopbackOnly, true);

  const desktopProc = spawn(
    desktopBin,
    ["--bundle-dir", desktopWww, "--listen", "127.0.0.1:0", "--api-upstream", `127.0.0.1:${apiPort}`],
    { stdio: ["ignore", "pipe", "pipe"] }
  );

  const desktopUrl = await new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error("Timed out waiting for qantara-desktop")), 8000);
    desktopProc.stdout.on("data", (chunk) => {
      const m = chunk.toString("utf8").match(/QANTARA_DESKTOP_LISTENING (http:\/\/127\.0\.0\.1:\d+)/);
      if (m) {
        clearTimeout(timer);
        resolve(m[1]);
      }
    });
  });

  const desktopHeadRes = await fetch(desktopUrl);
  assert.equal(desktopHeadRes.status, 200);
  assert.equal(desktopHeadRes.headers.get("x-content-type-options"), "nosniff");
  assert.equal(desktopHeadRes.headers.get("x-frame-options"), "DENY");
  report.scenarios.push({ id: "DESKTOP-RUST-SHELL", url: desktopUrl, securityHeaders: true });

  const browser = await chromium.launch({ headless: true });

  try {
    // =========================================================================
    // SCENARIO 1: CHANNELS.md #1 (AR Desktop Teller -> EN Corp Web -> AR Mobile Approver + Fault -> EN Emp Mobile -> Branch B Shortage)
    // =========================================================================
    await resetServer(baseUrl, "branch-payroll");

    // 1A. Arabic Desktop Teller (T01 via Rust native desktop shell) deposits 10,000 EGP
    const desktopCtx = await browser.newContext({ viewport: { width: 1440, height: 900 } });
    const desktopPage = await newCheckedPage(desktopCtx);
    await desktopPage.goto(`${desktopUrl}/?workspace=teller&lang=ar&qa=1`);
    await desktopPage.keyboard.press("Tab");
    assert.equal(await desktopPage.evaluate(() => document.activeElement?.getAttribute("data-testid") ?? ""), "skip-link");
    await desktopPage.getByTestId("teller-signin-a").click();
    await desktopPage.getByTestId("teller-open-shift-btn").click();
    await desktopPage.getByTestId("teller-amount-input").fill("١٠٬٠٠٠٫٠٠");
    await desktopPage.waitForFunction(
      () => document.querySelector('[data-testid="teller-amount-input-normalized"]')?.getAttribute("data-piastres") === "1000000"
    );
    await desktopPage.getByTestId("teller-deposit-btn").click();
    await desktopPage.getByTestId("teller-receipt").waitFor();
    await assertAccessibleAndBilingual(desktopPage, "desktop-teller-a-ar", "ar");
    await desktopPage.screenshot({ path: path.join(PHOTOS_DIR, "desktop-teller-ar.png"), fullPage: true });
    await exportPdf(desktopPage, "teller-deposit-ar.pdf", "ar", ["POST-TDEP-", "١٠٬٠٠٠٫٠٠"]);
    await desktopCtx.close();

    // 1B. English Corporate Web Preparer prepares 3,000 EGP batch and tests self-approval denial
    const prepCtx = await browser.newContext({ viewport: { width: 1280, height: 800 } });
    const prepPage = await newCheckedPage(prepCtx);
    await prepPage.goto(`${baseUrl}/web/?app=corporate&lang=en&qa=1`);
    await prepPage.getByTestId("corp-signin-prep").click();
    await prepPage.getByTestId("c02-prepare-btn").click();
    await prepPage.getByTestId("c02-batch-id").waitFor();
    await prepPage.getByTestId("c02-self-approve-btn").click();
    await prepPage.getByTestId("c02-error-alert").waitFor();
    assert.ok((await prepPage.getByTestId("c02-error-alert").textContent()).includes("Another authorized person must approve this payment."));
    await assertAccessibleAndBilingual(prepPage, "web-corporate-prep-en", "en");
    await prepCtx.close();

    // 1C. Arabic Mobile Corporate Approver: mid-review Alt+L toggle + 320px/1.3x + 504 fault & authoritative reconnect (zero duplicate resend btn)
    const mobileApproveCtx = await browser.newContext({ viewport: { width: 390, height: 844 } });
    const mobApprovePage = await newCheckedPage(mobileApproveCtx);
    await mobApprovePage.goto(`${baseUrl}/mobile/?mode=corporate&platform=android&lang=ar&qa=1`);
    await mobApprovePage.getByTestId("login-corp-sign").click();
    await mobApprovePage.getByTestId("c02-batch-id").waitFor();
    const beforeIdem = (await mobApprovePage.getByTestId("c02-idempotency-key").textContent()).trim();
    const beforeClientInst = (await mobApprovePage.getByTestId("c02-client-inst-id").textContent()).trim();

    await mobApprovePage.getByTestId("c02-note-input").focus();
    await mobApprovePage.getByTestId("c02-note-input").fill("Reviewed batch 3000 - ARABIC-CHECK");
    await mobApprovePage.keyboard.press("Alt+L");
    await mobApprovePage.waitForFunction(() => document.documentElement.dir === "ltr");
    assert.equal(await mobApprovePage.evaluate(() => document.activeElement?.getAttribute("data-testid")), "c02-note-input");
    assert.equal(await mobApprovePage.getByTestId("c02-note-input").inputValue(), "Reviewed batch 3000 - ARABIC-CHECK");
    assert.equal((await mobApprovePage.getByTestId("c02-idempotency-key").textContent()).trim(), beforeIdem);
    assert.equal((await mobApprovePage.getByTestId("c02-client-inst-id").textContent()).trim(), beforeClientInst);
    await mobApprovePage.keyboard.press("Alt+L");
    await mobApprovePage.waitForFunction(() => document.documentElement.dir === "rtl");

    await mobApprovePage.screenshot({ path: path.join(PHOTOS_DIR, "mobile-corporate-approval-ar.png"), fullPage: true });
    await assertAccessibleAndBilingual(mobApprovePage, "mobile-corp-approve-ar-390", "ar");

    await mobApprovePage.setViewportSize({ width: 320, height: 568 });
    await mobApprovePage.getByTestId("scale-toggle").click();
    await mobApprovePage.waitForFunction(() => document.documentElement.dataset.textScale === "large");
    await assertAccessibleAndBilingual(mobApprovePage, "mobile-corp-approve-ar-320-large", "ar");
    await mobApprovePage.getByTestId("scale-toggle").click();
    await mobApprovePage.setViewportSize({ width: 390, height: 844 });

    await mobApprovePage.getByTestId("c02-fault-arm-btn").click();
    await mobApprovePage.getByTestId("c02-fault-armed-status").waitFor();
    await mobApprovePage.getByTestId("c02-approve-btn").click();
    await mobApprovePage.getByTestId("c02-reconnect-panel").waitFor();
    assert.equal(await mobApprovePage.getByTestId("c02-reconnect-panel-retry-btn").count(), 0, "Never render duplicate payment button during UNKNOWN");
    assert.equal(await mobApprovePage.getByTestId("c02-approve-btn").isDisabled(), true);
    await mobApprovePage.getByTestId("c02-reconnect-panel-check-btn").click();
    await mobApprovePage.getByTestId("c02-receipt").waitFor();
    const arReceiptRef = (await mobApprovePage.getByTestId("c02-receipt-posting-ref").textContent()).trim();
    assert.ok(arReceiptRef.startsWith("POST-PAYROLL-"));
    await exportPdf(mobApprovePage, "payroll-receipt-ar.pdf", "ar", [arReceiptRef, "٣٬٠٠٠٫٠٠", "ORG-1"]);
    await mobApprovePage.getByTestId("locale-toggle").click();
    await exportPdf(mobApprovePage, "payroll-receipt-en.pdf", "en", [arReceiptRef, "3,000.00", "ORG-1"]);

    await mobApprovePage.getByTestId("c01-propose-btn").click();
    await mobApprovePage.getByTestId("c03-submit-btn").click();
    await mobApprovePage.getByTestId("c03-export-btn").click();
    await mobApprovePage.getByTestId("c03-reconcile-json").waitFor();
    await mobApprovePage.getByTestId("c04-draw-input").fill("9,000.00");
    await mobApprovePage.getByTestId("c04-draw-btn").click();
    await mobApprovePage.getByTestId("c02-error-alert").waitFor();
    assert.ok((await mobApprovePage.getByTestId("c02-error-alert").textContent()).includes("OVER_LIMIT"));

    // Assert corporate session EG07 isolation + exact 7,000.00 EGP balance
    const corpState = await (await mobApprovePage.request.get(`${baseUrl}/api/v1/p3/state`)).json();
    assert.equal(corpState.positions["acct-corp-01"].availablePiastres, "700000");
    assert.equal(corpState.positions["acct-emp-01"], undefined, "EG07: corp session must not receive customer retail account");
    await mobileApproveCtx.close();

    // 1D. English Employee Mobile (R01-R07) verifies 3,000.00 balance & R02 net ledger reconciliation + EG07 data isolation
    const empMobCtx = await browser.newContext({ viewport: { width: 390, height: 844 } });
    const empMobPage = await newCheckedPage(empMobCtx);
    await empMobPage.goto(`${baseUrl}/mobile/?mode=personal&platform=ios&lang=en&qa=1`);
    await empMobPage.getByTestId("login-emp-01").click();
    await empMobPage.getByTestId("r02-available-balance").waitFor();
    assert.ok((await empMobPage.getByTestId("r02-available-balance").textContent()).includes("3,000.00"));
    assert.equal(await empMobPage.getByTestId("r02-entries-net-total").getAttribute("data-piastres"), "300000");

    // Verify customer session cannot see acct-corp-01, tills, or foreign instructions
    const empRawState = await (await empMobPage.request.get(`${baseUrl}/api/v1/p3/state`)).json();
    assert.equal(empRawState.positions["acct-corp-01"], undefined, "EG07: customer cannot view corporate balance");
    assert.equal(Object.keys(empRawState.tills).length, 0, "EG07: customer cannot view tills");
    const foreignLookup = await empMobPage.request.get(`${baseUrl}/api/v1/instructions/by-client/${beforeClientInst}`);
    assert.equal(foreignLookup.status(), 403, "EG07: customer cannot query corporate instruction");

    await assertAccessibleAndBilingual(empMobPage, "mobile-personal-emp-en", "en");
    await empMobPage.screenshot({ path: path.join(PHOTOS_DIR, "mobile-personal-en.png"), fullPage: true });
    await exportPdf(empMobPage, "personal-statement-en.pdf", "en", ["3,000.00", "2026-05-10"]);

    await empMobPage.getByTestId("r03-submit-btn").click();
    await empMobPage.getByTestId("r03-receipt").waitFor();
    await empMobPage.getByTestId("r03-reverse-btn").click();
    await empMobPage.waitForFunction(() => document.querySelector('[data-testid="r03-receipt-status"]')?.textContent?.includes("Reversed"));
    await empMobPage.getByTestId("r03-amount-input").fill("99,000.00");
    await empMobPage.getByTestId("r03-submit-btn").click();
    await empMobPage.waitForFunction(() => document.querySelector('[data-testid="personal-action-alert"]')?.textContent?.includes("INSUFFICIENT_FUNDS"));
    await empMobPage.getByTestId("r04-cancel-BILL-TELECOM-03").click();
    await empMobPage.getByTestId("r05-freeze-btn").click();
    await empMobPage.getByTestId("r05-dispute-btn").click();
    assert.equal(await empMobPage.getByTestId("r05-frozen-state").getAttribute("data-frozen"), "true");
    await empMobPage.getByTestId("r07-submit-btn").click();
    await empMobPage.locator('[data-testid^="r07-escalate-"]').first().click();
    await empMobPage.getByTestId("r01-submit-btn").click();
    await empMobCtx.close();

    // 1E. Branch B Teller withdrawal (500 -> 4,500 till & 2,500 emp) + 4,450 shortage + B01/B02 recount + E12 close block
    const branchDeskCtx = await browser.newContext({ viewport: { width: 1440, height: 900 } });
    const branchPage = await newCheckedPage(branchDeskCtx);
    await branchPage.goto(`${desktopUrl}/?workspace=teller&lang=en&qa=1`);
    await branchPage.getByTestId("teller-signin-b").click();
    await branchPage.getByTestId("teller-open-shift-btn").click();
    await branchPage.getByTestId("teller-withdraw-btn").click();
    await branchPage.waitForFunction(() => document.querySelector('[data-testid="teller-till-balance"]')?.textContent?.includes("4,500.00"));
    await branchPage.getByTestId("teller-close-count-btn").click();
    await branchPage.waitForFunction(() => document.querySelector('[data-testid="teller-shortage-val"]')?.textContent?.includes("50.00"));
    const tellerBState = await (await branchPage.request.get(`${desktopUrl}/api/v1/p3/state`)).json();
    assert.equal(tellerBState.positions["acct-emp-01"].availablePiastres, "250000");

    // Branch Manager B -> B01 dual custody & B02 recount (also check AR layout!)
    await branchPage.getByTestId("nav-branch").click();
    await branchPage.getByTestId("login-branch-mgr-b").click();
    await branchPage.getByTestId("b01-w1-input").fill("witness-same");
    await branchPage.getByTestId("b01-w2-input").fill("witness-same");
    await branchPage.getByTestId("b01-release-btn").click();
    await branchPage.waitForFunction(() => document.querySelector('[data-testid="staff-action-result"]')?.textContent?.includes("INVALID_WITNESS"));
    await branchPage.getByTestId("b01-w2-input").fill("witness-B-02");
    await branchPage.getByTestId("b01-release-btn").click();
    await branchPage.waitForFunction(() => document.querySelector('[data-testid="staff-action-result"]')?.textContent?.includes("VAULT-REL"));
    await branchPage.getByTestId("b02-recount-btn").click();
    await branchPage.waitForFunction(
      () => document.querySelector('[data-testid="b02-recount-status"]')?.getAttribute("data-status-code") === "CONFIRMED_SHORTAGE"
    );
    await branchPage.getByTestId("locale-toggle").click();
    await assertAccessibleAndBilingual(branchPage, "desktop-branch-mgr-b-ar", "ar");
    await branchPage.getByTestId("locale-toggle").click();

    await branchPage.getByTestId("nav-employee").click();
    await branchPage.getByTestId("login-staff-ops").click();
    await branchPage.getByTestId("e12-close-btn").click();
    await branchPage.waitForFunction(() => document.querySelector('[data-testid="staff-action-result"]')?.textContent?.includes("CLOSE_BLOCKED"));
    await branchDeskCtx.close();

    // Verify customer sees reconciled 2,500.00 after payroll (+3,000), R03 (+250-250), and teller (-500)
    const verifyCustCtx = await browser.newContext({ viewport: { width: 1280, height: 800 } });
    const verifyCustPage = await newCheckedPage(verifyCustCtx);
    await verifyCustPage.goto(`${baseUrl}/web/?app=personal&lang=en&qa=1`);
    await verifyCustPage.getByTestId("login-emp-01").click();
    await verifyCustPage.getByTestId("r02-entries-net-total").waitFor();
    assert.equal(await verifyCustPage.getByTestId("r02-entries-net-total").getAttribute("data-piastres"), "250000");
    await assertAccessibleAndBilingual(verifyCustPage, "web-personal-r02-en", "en");
    await verifyCustCtx.close();

    report.scenarios.push({ id: "SCENARIO-1-CROSS-CHANNEL-PAYROLL-AND-SHORTAGE", corpRemaining: "700000", empAfterBranchWd: "250000", tillBShortage: "5000", arReceiptRef });

    // =========================================================================
    // SCENARIO 2: CHANNELS.md #2 (ATM Branch B Kiosk + Hard Session Wipe)
    // =========================================================================
    await resetServer(baseUrl, "atm-branch-b");
    const kioskCtx = await browser.newContext({ viewport: { width: 1024, height: 768 } });
    const kioskPage = await newCheckedPage(kioskCtx);
    await kioskPage.goto(`${baseUrl}/kiosk/?timeoutMs=1200`);
    await assertAccessibleAndBilingual(kioskPage, "kiosk-idle-en", "en", { minTouchPx: 48, noNav: true });
    await kioskPage.getByTestId("kiosk-lang-ar").click();
    await assertAccessibleAndBilingual(kioskPage, "kiosk-idle-ar", "ar", { minTouchPx: 48, noNav: true });
    await kioskPage.getByTestId("kiosk-lang-en").click();
    await kioskPage.getByTestId("kiosk-insert-card-btn").click();
    await kioskPage.getByTestId("kiosk-check-balance-btn").click();
    assert.ok((await kioskPage.getByTestId("kiosk-account-balance").textContent()).includes("3,000.00"));
    await kioskPage.getByTestId("kiosk-withdraw-btn").click();
    await kioskPage.waitForFunction(() => document.querySelector('[data-testid="kiosk-cassette-balance"]')?.textContent?.includes("4,500.00"));
    assert.ok((await kioskPage.getByTestId("kiosk-account-balance").textContent()).includes("2,500.00"));
    await assertAccessibleAndBilingual(kioskPage, "kiosk-active-session-en", "en", { minTouchPx: 48, noNav: true });
    await kioskPage.screenshot({ path: path.join(PHOTOS_DIR, "kiosk-atm-receipt-en.png"), fullPage: true });
    await exportPdf(kioskPage, "kiosk-receipt-en.pdf", "en", ["POST-ATM-", "500.00"]);
    await kioskPage.getByTestId("locale-toggle").click();
    await assertAccessibleAndBilingual(kioskPage, "kiosk-active-session-ar", "ar", { minTouchPx: 48, noNav: true });
    await exportPdf(kioskPage, "kiosk-receipt-ar.pdf", "ar", ["POST-ATM-", "٥٠٠٫٠٠"]);
    await kioskPage.getByTestId("locale-toggle").click();

    await kioskPage.getByTestId("kiosk-uncertain-btn").click();
    await kioskPage.getByTestId("kiosk-investigation-alert").waitFor();
    assert.ok((await kioskPage.getByTestId("kiosk-account-balance").textContent()).includes("2,500.00"));

    await kioskPage.getByTestId("kiosk-exit-btn").click();
    await kioskPage.getByTestId("kiosk-cleared-banner").waitFor();
    const afterExitText = await kioskPage.locator("body").textContent();
    for (const leaked of ["2,500", "4,500", "POST-ATM", "Karim", "EMP01"]) {
      assert.equal(afterExitText.includes(leaked), false, `Kiosk leaked prior session token "${leaked}" after Exit`);
    }

    await kioskPage.getByTestId("kiosk-insert-card-btn").click();
    await kioskPage.getByTestId("kiosk-check-balance-btn").click();
    await kioskPage.waitForSelector('[data-testid="kiosk-cleared-banner"]', { timeout: 6000 });
    assert.ok((await kioskPage.getByTestId("kiosk-cleared-banner").textContent()).includes("TIMEOUT"));
    assert.equal((await kioskPage.locator("body").textContent()).includes("2,500"), false);
    await kioskCtx.close();

    // Check R02 reconciled entries after ATM withdrawal: 3,000.00 - 500.00 = 2,500.00 (both entries present!)
    const tabletCtx = await browser.newContext({ viewport: { width: 820, height: 1180 } });
    const tabletPage = await newCheckedPage(tabletCtx);
    await tabletPage.goto(`${baseUrl}/mobile/?mode=personal&platform=tablet&lang=ar&qa=1`);
    await tabletPage.getByTestId("login-emp-01").click();
    await tabletPage.getByTestId("r02-entries-net-total").waitFor();
    assert.equal(await tabletPage.getByTestId("r02-entries-net-total").getAttribute("data-piastres"), "250000");
    await tabletPage.getByTestId("r06-conv-quote-btn").click();
    await tabletPage.getByTestId("r06-isl-quote-btn").click();
    await tabletPage.getByTestId("r06-conv-quote").waitFor();
    await tabletPage.getByTestId("r06-isl-quote").waitFor();
    await tabletPage.getByTestId("r06-isl-schedule").waitFor();
    assert.ok((await tabletPage.getByTestId("r06-conv-total").textContent()).includes("١٠٬٢٠٠٫٠٠"));
    assert.ok((await tabletPage.getByTestId("r06-isl-gross").textContent()).includes("٩٬٩٠٠٫٠٠"));
    await assertAccessibleAndBilingual(tabletPage, "tablet-portrait-820-ar", "ar");
    await tabletPage.setViewportSize({ width: 1024, height: 768 });
    await assertAccessibleAndBilingual(tabletPage, "tablet-landscape-1024-ar", "ar");
    await tabletPage.screenshot({ path: path.join(PHOTOS_DIR, "tablet-financing-ar.png"), fullPage: true });
    await exportPdf(tabletPage, "financing-statement-ar.pdf", "ar", ["١٠٬٢٠٠٫٠٠", "٩٬٩٠٠٫٠٠", "POST-ATM-", "SIM-CAIRO-01"]);
    await tabletPage.getByTestId("locale-toggle").click();
    assert.ok((await tabletPage.getByTestId("r06-conv-total").textContent()).includes("10,200.00"));
    assert.ok((await tabletPage.getByTestId("r06-isl-gross").textContent()).includes("9,900.00"));
    await tabletCtx.close();

    // =========================================================================
    // SCENARIO 3: CHANNELS.md #3 Reversed Language Assignments + Mobile Platform Rotation
    // EN Desktop Teller -> AR Corp Web Preparer -> EN iOS Mobile Approver -> AR Android Employee
    // =========================================================================
    await resetServer(baseUrl, "branch-payroll");
    const revDeskCtx = await browser.newContext({ viewport: { width: 1440, height: 900 } });
    const revDeskPage = await newCheckedPage(revDeskCtx);
    await revDeskPage.goto(`${desktopUrl}/?workspace=teller&lang=en&qa=1`);
    await revDeskPage.getByTestId("teller-signin-a").click();
    await revDeskPage.getByTestId("teller-open-shift-btn").click();
    await revDeskPage.getByTestId("teller-deposit-btn").click();
    await revDeskPage.getByTestId("teller-receipt").waitFor();
    await revDeskCtx.close();

    const revWebCtx = await browser.newContext({ viewport: { width: 1280, height: 800 } });
    const revWebPage = await newCheckedPage(revWebCtx);
    await revWebPage.goto(`${baseUrl}/web/?app=corporate&lang=ar&qa=1`);
    await revWebPage.getByTestId("corp-signin-prep").click();
    await revWebPage.getByTestId("c02-prepare-btn").click();
    await revWebPage.getByTestId("c02-batch-id").waitFor();
    await assertAccessibleAndBilingual(revWebPage, "web-corporate-prep-reversed-ar", "ar");
    await revWebCtx.close();

    const revMobAppCtx = await browser.newContext({ viewport: { width: 390, height: 844 } });
    const revMobAppPage = await newCheckedPage(revMobAppCtx);
    await revMobAppPage.goto(`${baseUrl}/mobile/?mode=corporate&platform=ios&lang=en&qa=1`);
    await revMobAppPage.getByTestId("login-corp-sign").click();
    await revMobAppPage.getByTestId("c02-batch-id").waitFor();
    await revMobAppPage.getByTestId("c02-approve-btn").click();
    await revMobAppPage.getByTestId("c02-receipt").waitFor();
    await assertAccessibleAndBilingual(revMobAppPage, "mobile-ios-corp-approve-reversed-en", "en");
    await revMobAppCtx.close();

    const revEmpAndCtx = await browser.newContext({ viewport: { width: 390, height: 844 } });
    const revEmpAndPage = await newCheckedPage(revEmpAndCtx);
    await revEmpAndPage.goto(`${baseUrl}/mobile/?mode=personal&platform=android&lang=ar&qa=1`);
    await revEmpAndPage.getByTestId("login-emp-01").click();
    await revEmpAndPage.getByTestId("r02-available-balance").waitFor();
    assert.ok((await revEmpAndPage.getByTestId("r02-available-balance").textContent()).includes("٣٬٠٠٠٫٠٠"));
    await assertAccessibleAndBilingual(revEmpAndPage, "mobile-android-personal-reversed-ar", "ar");
    await revEmpAndCtx.close();

    report.scenarios.push({ id: "SCENARIO-2-AND-3-KIOSK-TABLET-REVERSED-MATRIX", atmRemaining: "450000", convPayoff: "1020000", islGrossOutstanding: "990000" });

    // =========================================================================
    // SCENARIO 4: Public Web (W01-W02), E01-E07/E16/E17 Workspaces & EG07 Denials
    // =========================================================================
    const webCtx = await browser.newContext({ viewport: { width: 1280, height: 800 } });
    const webPage = await newCheckedPage(webCtx);
    await webPage.goto(`${baseUrl}/web/?app=public&lang=en&qa=1`);
    assert.equal(await webPage.getByTestId("w01-expired-apply-btn").isDisabled(), true);
    await webPage.getByTestId("w02-save-draft-btn").click();
    await webPage.getByTestId("w02-auth-resume-btn").click();
    await webPage.getByTestId("w02-submit-e01-btn").click();
    await webPage.waitForFunction(() => document.querySelector('[data-testid="w02-status-box"]')?.textContent?.includes("HANDED_OFF_E01"));
    await assertAccessibleAndBilingual(webPage, "web-public-w01-w02-en", "en");

    await webPage.getByTestId("nav-employee").click();
    await webPage.getByTestId("login-staff-ops").click();
    await webPage.getByTestId("e01-activate-btn").click();
    await webPage.waitForFunction(() => document.querySelector('[data-testid="staff-action-result"]')?.textContent?.includes("E01"));
    await webPage.getByTestId("e02-publish-btn").click();
    await webPage.waitForFunction(() => document.querySelector('[data-testid="staff-action-result"]')?.textContent?.includes("E02"));
    await webPage.getByTestId("e03-possession-checkbox").uncheck();
    await webPage.getByTestId("e03-release-btn").click();
    await webPage.waitForFunction(() => document.querySelector('[data-testid="staff-action-result"]')?.textContent?.includes("ASSET_NOT_POSSESSED"));
    await webPage.getByTestId("e03-possession-checkbox").check();
    await webPage.getByTestId("e03-release-btn").click();
    await webPage.waitForFunction(() => document.querySelector('[data-testid="staff-action-result"]')?.textContent?.includes("E03"));
    await webPage.getByTestId("e04-propose-btn").click();
    await webPage.waitForFunction(() => document.querySelector('[data-testid="staff-action-result"]')?.textContent?.includes("E04"));
    await webPage.getByTestId("e05-timeout-btn").click();
    await webPage.waitForFunction(() => document.querySelector('[data-testid="staff-action-result"]')?.textContent?.includes("E05"));
    await webPage.getByTestId("e06-refund-btn").click();
    await webPage.waitForFunction(() => document.querySelector('[data-testid="staff-action-result"]')?.textContent?.includes("E06"));
    await webPage.getByTestId("e06-refund-btn").click();
    await webPage.waitForFunction(() => document.querySelector('[data-testid="staff-action-result"]')?.textContent?.includes("DUPLICATE_REFUND"));
    await webPage.getByTestId("e07-respond-btn").click();
    await webPage.waitForFunction(() => document.querySelector('[data-testid="staff-action-result"]')?.textContent?.includes("E07"));
    await webPage.getByTestId("e16-self-grant-btn").click();
    await webPage.waitForFunction(() => document.querySelector('[data-testid="staff-action-result"]')?.textContent?.includes("SELF_APPROVAL"));
    await webPage.getByTestId("e16-revoke-btn").click();
    await webPage.waitForFunction(() => document.querySelector('[data-testid="staff-action-result"]')?.textContent?.includes("E16"));

    await webPage.getByTestId("eg07-out-of-scope-btn").click();
    await webPage.waitForFunction(() => document.querySelector('[data-testid="eg07-denial-result"]')?.textContent?.includes("OUT_OF_SCOPE"));
    await webPage.getByTestId("eg07-aml-btn").click();
    await webPage.waitForFunction(() => document.querySelector('[data-testid="eg07-denial-result"]')?.textContent?.includes("RESTRICTED_RECORD"));
    await webPage.getByTestId("eg07-closed-btn").click();
    await webPage.waitForFunction(() => document.querySelector('[data-testid="eg07-denial-result"]')?.textContent?.includes("404"));
    await assertAccessibleAndBilingual(webPage, "web-employee-eg07-en", "en");
    await webPage.getByTestId("locale-toggle").click();
    await assertAccessibleAndBilingual(webPage, "web-employee-eg07-ar", "ar");

    // Verify Tech Ops (E17) read-only isolation even if navigating to Branch tab
    await webPage.getByTestId("login-tech-ops").click();
    await webPage.getByTestId("e17-tech-ops-panel").waitFor();
    await webPage.getByTestId("nav-branch").click();
    await webPage.getByTestId("e17-tech-ops-panel").waitFor();
    assert.equal(await webPage.getByTestId("b02-recount-btn").count(), 0, "E17 tech-ops must not see B02 mutation buttons on branch tab");
    const e17ControlCount = await webPage.locator('[data-testid="e17-tech-ops-panel"] button, [data-testid="e17-tech-ops-panel"] input').count();
    assert.equal(e17ControlCount, 0, "E17 tech-ops panel must contain zero mutation controls");
    const techMutationCheck = await webPage.request.post(`${baseUrl}/api/v1/p3/employee/action`, {
      data: { action: "ACTIVATE_E01" }
    });
    assert.equal(techMutationCheck.status(), 403, "EG07: server must deny tech-ops mutation with 403");
    await webCtx.close();

    report.scenarios.push({ id: "SCENARIO-4-PUBLIC-E01-E17-AND-EG07", expiredOfferBlocked: true, e17MutableControls: e17ControlCount });
    report.passed = true;

    fs.writeFileSync(path.join(EVIDENCE_DIR, "p3-report.json"), `${JSON.stringify(report, null, 2)}\n`);

    const hashLines = [];
    for (const file of fs.readdirSync(PHOTOS_DIR).sort()) {
      const p = path.join(PHOTOS_DIR, file);
      hashLines.push(`${crypto.createHash("sha256").update(fs.readFileSync(p)).digest("hex")}  photos/${file}`);
    }
    for (const file of fs.readdirSync(PRINT_DIR).sort()) {
      const p = path.join(PRINT_DIR, file);
      hashLines.push(`${crypto.createHash("sha256").update(fs.readFileSync(p)).digest("hex")}  print/${file}`);
    }
    const repPath = path.join(EVIDENCE_DIR, "p3-report.json");
    hashLines.push(`${crypto.createHash("sha256").update(fs.readFileSync(repPath)).digest("hex")}  p3-report.json`);
    fs.writeFileSync(path.join(EVIDENCE_DIR, "artifacts.sha256"), `${hashLines.join("\n")}\n`);

    console.log(`P3_E2E_OK scenarios=${report.scenarios.length} a11yChecks=${report.accessibilityChecks.length} pdfs=${report.pdfChecks.length}`);
  } finally {
    await browser.close();
    desktopProc.kill("SIGTERM");
    await new Promise((resolve) => apiServer.close(resolve));
  }
}

main().catch((err) => {
  console.error("P3_E2E_FAILED:", err);
  process.exit(1);
});
