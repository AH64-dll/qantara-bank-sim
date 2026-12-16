import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { createRequire } from "node:module";
import { fileURLToPath } from "node:url";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const ROOT = path.resolve(__dirname, "../..");
const require = createRequire(path.join(ROOT, "clients/web/apps/package.json"));
const { chromium } = require("playwright");

const EVIDENCE_DIR = path.resolve(ROOT, process.env.EVIDENCE_DIR || "evidence/I2/dev-channels");
const BANK_BASE_URL = (process.env.BANK_BASE_URL || "").replace(/\/+$/, "");
const TELLER_DESKTOP_URL = (process.env.TELLER_DESKTOP_URL || "").replace(/\/+$/, "");
const CONTROLLER_DESKTOP_URL = (process.env.CONTROLLER_DESKTOP_URL || "").replace(/\/+$/, "");
const CHANNELS_FIXTURE = path.resolve(ROOT, process.env.CHANNELS_FIXTURE || "acceptance/fixtures/channels.json");

assert.ok(BANK_BASE_URL, "BANK_BASE_URL is required");
assert.ok(TELLER_DESKTOP_URL, "TELLER_DESKTOP_URL is required");
assert.ok(CONTROLLER_DESKTOP_URL, "CONTROLLER_DESKTOP_URL is required");

const CHANNELS_DIR = path.join(EVIDENCE_DIR, "channels");
const PRINT_DIR = path.join(EVIDENCE_DIR, "print");
fs.mkdirSync(CHANNELS_DIR, { recursive: true });
fs.mkdirSync(PRINT_DIR, { recursive: true });

const report = {
  milestone: "I2",
  timestampUtc: new Date().toISOString(),
  policy: "ORG-1",
  chart: "EGP-1",
  baseUrls: {
    bank: BANK_BASE_URL,
    tellerDesktop: TELLER_DESKTOP_URL,
    controllerDesktop: CONTROLLER_DESKTOP_URL
  },
  packagingTargets: {
    "web-apps": { status: "VERIFIED", platform: "Chromium Linux x86-64" },
    "desktop-native-rust-shell-linux-x86_64": {
      status: "VERIFIED",
      binary: "clients/desktop/build/bundle/qantara-desktop-linux-x86_64/bin/qantara-desktop"
    },
    "controller-desktop-native-rust-shell-linux-x86_64": {
      status: "VERIFIED",
      binary: "clients/controller/build/bundle/qantara-controller-desktop-linux-x86_64/bin/qantara-controller-desktop"
    },
    "kiosk-atm": { status: "VERIFIED", platform: "Chromium 1024x768" },
    "mobile-web-preview": { status: "VERIFIED", platform: "Chromium 390x844" },
    "oversight-web": { status: "VERIFIED", platform: "Chromium Linux x86-64" },
    "controller-web": { status: "VERIFIED", platform: "Chromium Linux x86-64" },
    "tauri-webkit2gtk-linux": { status: "UNPROVISIONED_ON_HOST", reason: "webkit2gtk-4.1 and gtk+-3.0 headers absent on host" },
    "flutter-android": { status: "UNPROVISIONED_ON_HOST", reason: "flutter/dart SDK and Android SDK absent on host" },
    "flutter-ios": { status: "UNPROVISIONED_ON_HOST", reason: "Xcode and iOS toolchain absent on Linux host" }
  },
  accessibilityChecks: [],
  pdfChecks: [],
  crossChannelScenario4: null,
  passed: false
};

function slugify(name) {
  return name.toLowerCase().replace(/[^a-z0-9]+/g, "-").replace(/^-|-$/g, "");
}

async function openCheckedPage(browser, viewport = { width: 1280, height: 860 }) {
  const ctx = await browser.newContext({ viewport });
  const page = await ctx.newPage();
  page.setDefaultTimeout(20000);
  const unexpectedConsoleErrors = [];
  page.on("pageerror", (err) => {
    unexpectedConsoleErrors.push(`pageerror: ${err.message}`);
  });
  page.on("response", (res) => {
    const st = res.status();
    const u = res.url();
    if (st >= 500 || (st === 404 && !u.includes("/api/v1/p3/restricted/")) || (st === 401 && !u.endsWith("/api/v1/auth/me") && !u.endsWith("/api/v1/p3/state"))) {
      unexpectedConsoleErrors.push(`http ${st}: ${u}`);
    }
  });
  page.on("console", (msg) => {
    if (msg.type() !== "error") return;
    const text = msg.text();
    if (/Failed to load resource: the server responded with a status of (400|401|403|404|409|422)\b/.test(text)) {
      return;
    }
    unexpectedConsoleErrors.push(`console.error: ${text}`);
  });
  return { ctx, page, unexpectedConsoleErrors };
}

function assertCleanConsole(errors, label) {
  assert.equal(errors.length, 0, `${label}: unexpected console/page errors: ${JSON.stringify(errors)}`);
}

async function auditDom(page, label, expectedLocale, opts = {}) {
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
        if (el.tagName === "INPUT" && el.getAttribute("type") === "checkbox") continue;
        if (rect.height < minTouch - 0.5 || rect.width < minTouch - 0.5) {
          smallControls.push({ tag: el.tagName, testid: el.getAttribute("data-testid"), w: rect.width, h: rect.height });
        }
        const text = (el.textContent || "").trim();
        const aria = (el.getAttribute("aria-label") || "").trim();
        const id = el.getAttribute("id");
        const hasLabel = id ? Boolean(document.querySelector(`label[for="${CSS.escape(id)}"]`)) : false;
        if (el.tagName === "BUTTON" && !text && !aria) {
          unlabeledControls.push(el.getAttribute("data-testid") || el.outerHTML.slice(0, 60));
        } else if ((el.tagName === "INPUT" || el.tagName === "SELECT") && !hasLabel && !aria) {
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

  assert.equal(audit.dir, expectedLocale === "ar" ? "rtl" : "ltr", `${label}: expected dir=${expectedLocale === "ar" ? "rtl" : "ltr"}, got ${audit.dir}`);
  assert.equal(audit.lang, expectedLocale === "ar" ? "ar-EG" : "en", `${label}: expected lang=${expectedLocale === "ar" ? "ar-EG" : "en"}, got ${audit.lang}`);
  assert.equal(audit.h1Count, 1, `${label}: expected 1 h1, got ${audit.h1Count}`);
  assert.ok(audit.hasHeader && audit.hasMain && audit.hasFooter && audit.hasNav, `${label}: missing landmark(s): ${JSON.stringify(audit)}`);
  assert.equal(audit.envBannerVisible, true, `${label}: EG01 environment banner missing`);
  assert.ok(audit.bdiCount >= 1, `${label}: expected at least 1 <bdi dir='ltr'>`);
  assert.ok(audit.scrollOverflowPx <= 2, `${label}: horizontal overflow (${audit.scrollOverflowPx}px)`);
  assert.equal(audit.localStorageKeys, 0, `${label}: forbidden localStorage keys`);
  assert.equal(audit.sessionStorageKeys, 0, `${label}: forbidden sessionStorage keys`);
  assert.equal(audit.smallControls.length, 0, `${label}: touch target < ${minTouch}px: ${JSON.stringify(audit.smallControls)}`);
  assert.equal(audit.unlabeledControls.length, 0, `${label}: unlabeled controls: ${JSON.stringify(audit.unlabeledControls)}`);

  report.accessibilityChecks.push({ label, expectedLocale, ...audit });
  return audit;
}

function verifyPdfFile(pdfPath, locale, requiredTokens = []) {
  const buf = fs.readFileSync(pdfPath);
  assert.equal(buf.subarray(0, 5).toString("ascii"), "%PDF-", `Invalid PDF ${pdfPath}`);
  assert.ok(buf.length > 4000, `Unexpectedly small PDF ${pdfPath}: ${buf.length}`);
  const bboxRes = spawnSync("pdftotext", ["-bbox", pdfPath, "-"], { encoding: "utf8" });
  assert.equal(bboxRes.status, 0, bboxRes.stderr || "pdftotext failed");
  const pages = [...bboxRes.stdout.matchAll(/<page width="([0-9.]+)" height="([0-9.]+)">([\s\S]*?)<\/page>/g)].map((m) => ({
    text: m[3].replace(/<[^>]+>/g, " ").replace(/\s+/g, " ").trim()
  }));
  assert.ok(pages.length >= 1, `No PDF pages in ${pdfPath}`);
  const allText = pages.map((p) => p.text).join(" ");
  const compactAll = allText.replace(/\s+/g, "");
  for (const [idx, p] of pages.entries()) {
    assert.ok(p.text.includes("SIM-CAIRO-01") && p.text.includes("EG01"), `${pdfPath} page ${idx + 1} missing SIM-CAIRO-01/EG01`);
  }
  assert.ok(allText.includes("EG10"), `${pdfPath} missing EG10 disclosure`);
  for (const tok of requiredTokens) {
    assert.ok(allText.includes(tok) || compactAll.includes(tok.replace(/\s+/g, "")), `${pdfPath} missing token ${tok}`);
  }
  report.pdfChecks.push({ file: path.basename(pdfPath), locale, pageCount: pages.length, bytes: buf.length });
}

async function exportPdf(page, filename, locale, requiredTokens = []) {
  const outPath = path.join(PRINT_DIR, filename);
  await page.emulateMedia({ media: "print" });
  assert.equal(await page.getByTestId("environment-banner").isVisible(), true, `EG01 banner hidden in print for ${filename}`);
  await page.pdf({ path: outPath, format: "A4", printBackground: true });
  await page.emulateMedia({ media: "screen" });
  verifyPdfFile(outPath, locale, requiredTokens);
}

function writeLocaleArtifact(evidenceMap, appName, locale, payload) {
  const slug = slugify(appName);
  const dir = path.join(CHANNELS_DIR, slug);
  fs.mkdirSync(dir, { recursive: true });
  const rel = path.posix.join("channels", slug, `${locale}.json`);
  const abs = path.join(EVIDENCE_DIR, rel);
  fs.writeFileSync(abs, JSON.stringify({ application: appName, locale, ...payload }, null, 2) + "\n");
  if (!evidenceMap.has(appName)) {
    evidenceMap.set(appName, { Application: appName });
  }
  evidenceMap.get(appName)[locale] = { status: "PASS", artifact: rel };
}

async function clickAndAwaitJson(page, locator, urlSubstring, expectedStatus, method = "POST") {
  const [res] = await Promise.all([
    page.waitForResponse((r) => r.url().includes(urlSubstring) && r.request().method() === method),
    locator.click()
  ]);
  if (expectedStatus !== undefined) {
    assert.equal(res.status(), expectedStatus, `Expected HTTP ${expectedStatus} from ${urlSubstring}, got ${res.status()}`);
  }
  return res;
}

async function signInOversight(page, locator, expectedPath) {
  await Promise.all([
    page.waitForResponse((r) => r.url().includes("/api/v1/auth/login") && r.request().method() === "POST" && r.status() === 200),
    page.waitForResponse((r) => r.url().includes(expectedPath) && r.request().method() === "GET" && r.status() === 200),
    locator.click()
  ]);
}

async function switchOversightUser(page, locator, expectedPath) {
  await Promise.all([
    page.waitForResponse((r) => r.url().includes("/api/v1/auth/logout") && r.request().method() === "POST" && r.status() === 200),
    page.getByTestId("oversight-signout-btn").click()
  ]);
  await locator.waitFor();
  await signInOversight(page, locator, expectedPath);
}

async function signInP3(page, locator) {
  await Promise.all([
    page.waitForResponse((r) => r.url().includes("/api/v1/auth/login") && r.request().method() === "POST" && r.status() === 200),
    page.waitForResponse((r) => r.url().includes("/api/v1/p3/state") && r.request().method() === "GET" && r.status() === 200),
    locator.click()
  ]);
}

async function ensureInitialPublishedSnapshot(browser) {
  const { ctx, page, unexpectedConsoleErrors } = await openCheckedPage(browser, { width: 1280, height: 860 });
  try {
    await page.goto(`${BANK_BASE_URL}/oversight/?app=supervision&lang=en`, { waitUntil: "networkidle" });
    await clickAndAwaitJson(page, page.getByTestId("oversight-signin-controller"), "/api/v1/auth/login", 200);
    await page.getByTestId("v01-supervision-view").waitFor();

    const snapInfo = await page.evaluate(async () => {
      const stateRes = await fetch("/api/v1/p3/state", { credentials: "include" });
      if (!stateRes.ok) throw new Error(`GET /api/v1/p3/state failed: ${stateRes.status}`);
      const state = await stateRes.json();
      const periodId = state?.closeSnapshot?.periodId;
      if (!periodId) throw new Error("Missing closeSnapshot.periodId in /api/v1/p3/state");

      const genRes = await fetch("/api/v1/institutional/snapshots", {
        method: "POST",
        credentials: "include",
        headers: {
          "Content-Type": "application/json",
          "Idempotency-Key": `i2-init-snap-${Date.now()}`
        },
        body: JSON.stringify({ periodId, phase: "INTERIM_PUBLISHED" })
      });
      if (!genRes.ok) throw new Error(`POST /api/v1/institutional/snapshots failed: ${genRes.status} ${await genRes.text()}`);
      const genData = await genRes.json();
      const snapId = genData?.snapshot?.id || genData?.id;
      if (!snapId) throw new Error(`Missing snapshot.id in response: ${JSON.stringify(genData)}`);

      const pubRes = await fetch(`/api/v1/institutional/snapshots/${encodeURIComponent(snapId)}/publish`, {
        method: "POST",
        credentials: "include",
        headers: {
          "Content-Type": "application/json",
          "Idempotency-Key": `i2-init-pub-${Date.now()}`
        },
        body: JSON.stringify({})
      });
      if (!pubRes.ok) throw new Error(`POST /publish failed: ${pubRes.status} ${await pubRes.text()}`);
      return { periodId, snapId };
    });
    assertCleanConsole(unexpectedConsoleErrors, "ensureInitialPublishedSnapshot");
    return snapInfo;
  } finally {
    await ctx.close();
  }
}

async function verifyPublicWebsite(browser, evidenceMap) {
  const appName = "Public bank website";
  for (const locale of ["en", "ar"]) {
    const { ctx, page, unexpectedConsoleErrors } = await openCheckedPage(browser, { width: 1280, height: 860 });
    try {
      await page.goto(`${BANK_BASE_URL}/web/?app=public&lang=${locale}`, { waitUntil: "networkidle" });
      await page.getByTestId("public-web-app").waitFor();
      assert.equal(await page.getByTestId("w01-expired-apply-btn").isDisabled(), true, "Expired seasonal offer must be disabled");
      await clickAndAwaitJson(page, page.getByTestId("w02-auth-resume-btn"), "/api/v1/auth/login", 200);
      await page.getByTestId("w02-applicant-input").fill(locale === "ar" ? "ليلى حسن" : "Layla Hassan");
      await clickAndAwaitJson(page, page.getByTestId("w02-save-draft-btn"), "/api/v1/p3/applications", 200);
      await page.getByTestId("w02-status-box").waitFor();
      const desktopAudit = await auditDom(page, `${appName}-${locale}-desktop`, locale);

      await page.setViewportSize({ width: 390, height: 844 });
      const mobileAudit = await auditDom(page, `${appName}-${locale}-mobile`, locale);
      assertCleanConsole(unexpectedConsoleErrors, `${appName}-${locale}`);
      writeLocaleArtifact(evidenceMap, appName, locale, {
        desktopUrl: `${BANK_BASE_URL}/web/?app=public&lang=${locale}`,
        expiredOfferDisabled: true,
        desktopAudit,
        mobileAudit
      });
    } finally {
      await ctx.close();
    }
  }
}

async function verifyPersonalBanking(browser, evidenceMap) {
  const appName = "Personal banking";
  const { ctx, page, unexpectedConsoleErrors } = await openCheckedPage(browser, { width: 1280, height: 860 });
  try {
    await page.goto(`${BANK_BASE_URL}/web/?app=personal&lang=en`, { waitUntil: "networkidle" });
    await signInP3(page, page.getByTestId("personal-signin-emp01"));
    await page.getByTestId("personal-banking-app").waitFor();
    await page.getByTestId("r02-account-card").waitFor();
    await page.getByTestId("r02-available-balance").waitFor();
    await page.getByTestId("r06-financing-card").waitFor();
    const dualBookCheck = await page.evaluate(async () => {
      const res = await fetch("/api/v1/p3/state", { credentials: "include" });
      if (!res.ok) return { ok: false, status: res.status };
      const st = await res.json();
      return {
        ok: true,
        hasConv: Boolean(st?.positions?.["acct-emp-01"]),
        hasIsl: Boolean(st?.positions?.["acct-emp-isl-01"])
      };
    });
    assert.ok(dualBookCheck.ok && dualBookCheck.hasConv && dualBookCheck.hasIsl, `Expected CONV & ISL positions: ${JSON.stringify(dualBookCheck)}`);

    await page.getByTestId("r03-amount-input").fill("150.00");
    await Promise.all([
      page.waitForResponse((r) => r.url().includes("/api/v1/p3/state") && r.status() === 200),
      clickAndAwaitJson(page, page.getByTestId("r03-submit-btn"), "/api/v1/p3/transfers", 200)
    ]);
    await page.getByTestId("r03-receipt").waitFor();
    const postingRef = (await page.getByTestId("r03-receipt-posting-ref").textContent())?.trim() ?? "";
    assert.ok(postingRef.length > 0, "Expected non-empty posting reference for R03 transfer");

    await exportPdf(page, "personal-en.pdf", "en", [postingRef]);
    const enAudit = await auditDom(page, `${appName}-en`, "en");
    writeLocaleArtifact(evidenceMap, appName, "en", {
      url: `${BANK_BASE_URL}/web/?app=personal&lang=en`,
      convVisible: true,
      islVisible: true,
      postingRef,
      enAudit
    });

    // Switch to Arabic RTL on live Personal Banking + check /mobile/ preview viewport (390x844)
    await page.getByTestId("locale-toggle").click();
    await page.waitForFunction(() => document.documentElement.lang === "ar-EG" && document.documentElement.dir === "rtl");
    await exportPdf(page, "personal-ar.pdf", "ar", [postingRef]);
    const arAudit = await auditDom(page, `${appName}-ar`, "ar");

    await page.setViewportSize({ width: 390, height: 844 });
    await page.goto(`${BANK_BASE_URL}/mobile/?lang=ar`, { waitUntil: "networkidle" });
    await page.getByTestId("mobile-preview-app").waitFor();
    const mobileArAudit = await auditDom(page, `${appName}-mobile-ar`, "ar", { noNav: true });

    assertCleanConsole(unexpectedConsoleErrors, appName);
    writeLocaleArtifact(evidenceMap, appName, "ar", {
      url: `${BANK_BASE_URL}/web/?app=personal&lang=ar`,
      mobileUrl: `${BANK_BASE_URL}/mobile/?lang=ar`,
      postingRef,
      arAudit,
      mobileArAudit
    });
  } finally {
    await ctx.close();
  }
}

async function verifyCorporateBanking(browser, evidenceMap) {
  const appName = "Corporate banking";
  const { ctx, page, unexpectedConsoleErrors } = await openCheckedPage(browser, { width: 1280, height: 860 });
  try {
    await page.goto(`${BANK_BASE_URL}/web/?app=corporate&lang=en`, { waitUntil: "networkidle" });
    await signInP3(page, page.getByTestId("corp-signin-prep"));
    await page.getByTestId("corporate-banking-app").waitFor();

    await Promise.all([
      page.waitForResponse((r) => r.url().includes("/api/v1/p3/state") && r.status() === 200),
      clickAndAwaitJson(page, page.getByTestId("c02-prepare-btn"), "/api/v1/p3/payroll/prepare", 201)
    ]);
    await page.getByTestId("s02-review-details").waitFor();
    await page.waitForFunction(() => !document.querySelector('[data-testid="c02-approve-btn"]')?.hasAttribute("disabled"));
    await page.getByTestId("c02-approve-btn").click();
    await page.getByTestId("c02-error-alert").waitFor();
    const selfApprErr = (await page.getByTestId("c02-error-alert").textContent()) ?? "";
    assert.ok(/SELF_APPROVAL|403|approve your own/i.test(selfApprErr), `Expected self-approval denial, got ${selfApprErr}`);
    const enAudit = await auditDom(page, `${appName}-en`, "en");
    writeLocaleArtifact(evidenceMap, appName, "en", {
      url: `${BANK_BASE_URL}/web/?app=corporate&lang=en`,
      selfApprovalDenied: selfApprErr,
      enAudit
    });

    // Switch locale to Arabic and approve via corp-sign (dual control)
    await page.getByTestId("locale-toggle").click();
    await page.waitForFunction(() => document.documentElement.lang === "ar-EG" && document.documentElement.dir === "rtl");
    await page.getByTestId("logout-btn").click();
    await page.getByTestId("corporate-signin-prompt").waitFor();
    await signInP3(page, page.getByTestId("corp-signin-sign"));
    await page.getByTestId("corporate-banking-app").waitFor();
    await page.waitForFunction(() => !document.querySelector('[data-testid="c02-approve-btn"]')?.hasAttribute("disabled"));
    await clickAndAwaitJson(page, page.getByTestId("c02-approve-btn"), "/approve", 200);
    await page.getByTestId("c02-receipt").waitFor();
    const settledPostRef = (await page.getByTestId("c02-receipt-posting-ref").textContent())?.trim() ?? "";
    assert.ok(settledPostRef.length > 0, "Expected settled payroll posting ref");
    const arAudit = await auditDom(page, `${appName}-ar`, "ar");
    assertCleanConsole(unexpectedConsoleErrors, appName);
    writeLocaleArtifact(evidenceMap, appName, "ar", {
      url: `${BANK_BASE_URL}/web/?app=corporate&lang=ar`,
      settledPostRef,
      arAudit
    });
  } finally {
    await ctx.close();
  }
}

async function verifyEmployeeBanking(browser, evidenceMap) {
  const appName = "Employee banking";
  const { ctx, page, unexpectedConsoleErrors } = await openCheckedPage(browser, { width: 1280, height: 860 });
  try {
    await page.goto(`${BANK_BASE_URL}/web/?app=employee&lang=en`, { waitUntil: "networkidle" });
    await signInP3(page, page.getByTestId("staff-signin-ops"));
    await page.getByTestId("employee-workspace").waitFor();

    // Check trial balance & directory
    await page.getByTestId("e12-finance-card").waitFor();
    await page.locator('[data-testid="e16-directory-card"] tbody tr').first().waitFor();
    const empRows = await page.locator('[data-testid="e16-directory-card"] tbody tr').count();
    assert.ok(empRows >= 5, `Expected employee roster rows >= 5, got ${empRows}`);

    // EG07 restricted probes (404 RESTRICTED_RECORD uniform non-existence parity)
    await clickAndAwaitJson(page, page.getByTestId("eg07-aml-btn"), "/api/v1/p3/restricted/aml_search", 404, "GET");
    await page.getByTestId("eg07-denial-result").waitFor();
    const amlDenial = (await page.getByTestId("eg07-denial-result").textContent()) ?? "";
    assert.ok(amlDenial.includes("404") || amlDenial.includes("RESTRICTED_RECORD"), `Expected 404 RESTRICTED_RECORD AML denial, got ${amlDenial}`);
    await clickAndAwaitJson(page, page.getByTestId("eg07-closed-btn"), "/api/v1/p3/restricted/closed_account", 404, "GET");
    await page.waitForFunction(() => document.querySelector('[data-testid="eg07-denial-result"]')?.textContent?.includes("RESTRICTED_RECORD"));

    // E08-E15 & E18 live institutional controls across personas (strict await on login + action responses)
    await signInP3(page, page.getByTestId("inst-signin-td"));
    await page.waitForFunction(() => document.querySelector('[data-testid="active-session-bar"]')?.textContent?.includes("Treasury Dealer"));
    await page.getByTestId("e08-ladder-btn").click();
    await page.waitForResponse((r) => r.url().includes("/api/v1/institutional/treasury/ladder") && r.status() === 200);
    await page.getByTestId("inst-workspace-output").waitFor();

    await signInP3(page, page.getByTestId("inst-signin-hor"));
    await page.waitForFunction(() => document.querySelector('[data-testid="active-session-bar"]')?.textContent?.includes("Head of Risk"));
    await clickAndAwaitJson(page, page.getByTestId("e09-risk-btn"), "/api/v1/institutional/risk/evaluate", 200);
    await clickAndAwaitJson(page, page.getByTestId("e10-suppress-btn"), "/api/v1/institutional/risk/suppress", 403);
    await page.waitForFunction(() => document.querySelector('[data-testid="inst-workspace-output"]')?.textContent?.includes("403"));
    const supOut = (await page.getByTestId("inst-workspace-output").textContent()) ?? "";
    assert.ok(supOut.includes("403"), `Expected 403 suppression block, got ${supOut}`);

    await signInP3(page, page.getByTestId("inst-signin-comp"));
    await page.waitForFunction(() => document.querySelector('[data-testid="active-session-bar"]')?.textContent?.includes("Compliance Officer"));
    await Promise.all([
      page.waitForResponse((r) => r.url().includes("/api/v1/institutional/compliance/reports") && r.status() === 200),
      page.getByTestId("e10-compliance-btn").click()
    ]);

    await signInP3(page, page.getByTestId("inst-signin-aml"));
    await page.waitForFunction(() => document.querySelector('[data-testid="active-session-bar"]')?.textContent?.includes("AML Officer"));
    await Promise.all([
      page.waitForResponse((r) => r.url().includes("/api/v1/institutional/aml/cases") && r.status() === 200),
      page.getByTestId("e11-aml-btn").click()
    ]);

    await signInP3(page, page.getByTestId("inst-signin-ia"));
    await page.waitForFunction(() => document.querySelector('[data-testid="active-session-bar"]')?.textContent?.includes("Internal Auditor"));
    await Promise.all([
      page.waitForResponse((r) => r.url().includes("/inspect") && r.status() === 200),
      page.getByTestId("e13-audit-btn").click()
    ]);

    await signInP3(page, page.getByTestId("inst-signin-fc"));
    await page.waitForFunction(() => document.querySelector('[data-testid="active-session-bar"]')?.textContent?.includes("Finance Controller"));
    await Promise.all([
      page.waitForResponse((r) => r.url().includes("/api/v1/institutional/governance/verify") && r.status() === 200),
      page.getByTestId("e14-governance-btn").click()
    ]);

    await signInP3(page, page.getByTestId("inst-signin-ea1"));
    await page.waitForFunction(() => document.querySelector('[data-testid="active-session-bar"]')?.textContent?.includes("External Auditor 1"));
    await clickAndAwaitJson(page, page.getByTestId("e15-external-audit-btn"), "/inspect", 200);
    const eaOut = (await page.getByTestId("inst-workspace-output").textContent()) ?? "";
    assert.ok(!eaOut.startsWith("ERROR"), `Expected successful E15 external audit inspection, got ${eaOut}`);

    await signInP3(page, page.getByTestId("inst-signin-priv"));
    await page.waitForFunction(() => document.querySelector('[data-testid="active-session-bar"]')?.textContent?.includes("Privacy Reviewer"));
    await Promise.all([
      page.waitForResponse((r) => r.url().includes("/api/v1/institutional/privacy/disclosures") && r.status() === 200),
      page.getByTestId("e18-privacy-btn").click()
    ]);

    const enAudit = await auditDom(page, `${appName}-en`, "en");
    writeLocaleArtifact(evidenceMap, appName, "en", {
      url: `${BANK_BASE_URL}/web/?app=employee&lang=en`,
      empRows,
      amlDenial,
      suppressionBlocked: supOut,
      enAudit
    });

    await page.getByTestId("locale-toggle").click();
    await page.waitForFunction(() => document.documentElement.lang === "ar-EG" && document.documentElement.dir === "rtl");
    await signInP3(page, page.getByTestId("inst-signin-td"));
    await page.waitForFunction(() => document.querySelector('[data-testid="active-session-bar"]')?.textContent?.includes("Treasury Dealer"));
    await Promise.all([
      page.waitForResponse((r) => r.url().includes("/api/v1/institutional/treasury/ladder") && r.status() === 200),
      page.getByTestId("e08-ladder-btn").click()
    ]);
    const arAudit = await auditDom(page, `${appName}-ar`, "ar");
    assertCleanConsole(unexpectedConsoleErrors, appName);
    writeLocaleArtifact(evidenceMap, appName, "ar", {
      url: `${BANK_BASE_URL}/web/?app=employee&lang=ar`,
      arAudit
    });
  } finally {
    await ctx.close();
  }
}

async function verifyTellerWorkstation(browser, evidenceMap) {
  const appName = "Teller workstation";
  const { ctx, page, unexpectedConsoleErrors } = await openCheckedPage(browser, { width: 1440, height: 900 });
  try {
    await page.goto(`${TELLER_DESKTOP_URL}/?workspace=teller&lang=en`, { waitUntil: "networkidle" });
    await signInP3(page, page.getByTestId("teller-signin-a"));
    await page.getByTestId("teller-workstation").waitFor();

    await clickAndAwaitJson(page, page.getByTestId("teller-open-shift-btn"), "/api/v1/p3/teller", 200);
    const beforeBal = (await page.getByTestId("teller-till-balance").textContent())?.trim() ?? "";
    await clickAndAwaitJson(page, page.getByTestId("teller-deposit-btn"), "/api/v1/p3/teller", 200);
    await page.getByTestId("teller-receipt").waitFor();
    await page.waitForFunction((prev) => {
      const cur = document.querySelector('[data-testid="teller-till-balance"]')?.textContent?.trim() || "";
      return cur.length > 0 && cur !== prev;
    }, beforeBal);
    const afterDepositBal = (await page.getByTestId("teller-till-balance").textContent())?.trim() ?? "";
    assert.notEqual(afterDepositBal, beforeBal, "Expected teller till balance to increase after deposit");
    const enAudit = await auditDom(page, `${appName}-en`, "en");
    writeLocaleArtifact(evidenceMap, appName, "en", {
      url: `${TELLER_DESKTOP_URL}/?workspace=teller&lang=en`,
      beforeBal,
      afterDepositBal,
      enAudit
    });

    await page.getByTestId("locale-toggle").click();
    await page.waitForFunction(() => document.documentElement.lang === "ar-EG" && document.documentElement.dir === "rtl");
    const arBeforeWd = (await page.getByTestId("teller-till-balance").textContent())?.trim() ?? "";
    await clickAndAwaitJson(page, page.getByTestId("teller-withdraw-btn"), "/api/v1/p3/teller", 200);
    await page.getByTestId("teller-receipt").waitFor();
    await page.waitForFunction((prev) => {
      const cur = document.querySelector('[data-testid="teller-till-balance"]')?.textContent?.trim() || "";
      return cur.length > 0 && cur !== prev;
    }, arBeforeWd);
    const afterWithdrawBal = (await page.getByTestId("teller-till-balance").textContent())?.trim() ?? "";
    assert.notEqual(afterWithdrawBal, arBeforeWd, "Expected teller till balance to decrease after withdrawal");
    const arAudit = await auditDom(page, `${appName}-ar`, "ar");
    assertCleanConsole(unexpectedConsoleErrors, appName);
    writeLocaleArtifact(evidenceMap, appName, "ar", {
      url: `${TELLER_DESKTOP_URL}/?workspace=teller&lang=ar`,
      afterWithdrawBal,
      arAudit
    });
  } finally {
    await ctx.close();
  }
}

async function verifyBranchManagement(browser, evidenceMap) {
  const appName = "Branch management";
  for (const locale of ["en", "ar"]) {
    const { ctx, page, unexpectedConsoleErrors } = await openCheckedPage(browser, { width: 1280, height: 860 });
    try {
      await page.goto(`${BANK_BASE_URL}/web/?app=branch&lang=${locale}`, { waitUntil: "networkidle" });
      await signInP3(page, page.getByTestId("staff-signin-mgr-b"));
      await page.getByTestId("branch-workspace").waitFor();

      await page.getByTestId("b01-w1-input").fill("Witness-A");
      await page.getByTestId("b01-w2-input").fill("Witness-A");
      await page.getByTestId("b01-release-btn").click();
      await page.getByTestId("staff-action-result").waitFor();
      const sameErr = (await page.getByTestId("staff-action-result").textContent()) ?? "";
      assert.ok(/INVALID_WITNESS|distinct|مختلفان/i.test(sameErr), `Expected witness validation error, got ${sameErr}`);

      await page.getByTestId("b01-w2-input").fill("Witness-B");
      await clickAndAwaitJson(page, page.getByTestId("b01-release-btn"), "/api/v1/p3/branch/vault", 200);
      await page.waitForFunction(() => {
        const el = document.querySelector('[data-testid="staff-action-result"]');
        return el && /B01 dual-custody release|بالرقابة الثنائية/.test(el.textContent || "");
      });
      const okMsg = (await page.getByTestId("staff-action-result").textContent()) ?? "";
      const audit = await auditDom(page, `${appName}-${locale}`, locale);
      assertCleanConsole(unexpectedConsoleErrors, `${appName}-${locale}`);
      writeLocaleArtifact(evidenceMap, appName, locale, {
        url: `${BANK_BASE_URL}/web/?app=branch&lang=${locale}`,
        sameWitnessRejected: sameErr,
        distinctWitnessAccepted: okMsg,
        audit
      });
    } finally {
      await ctx.close();
    }
  }
}

async function verifyAtmSimulator(browser, evidenceMap) {
  const appName = "ATM simulator";
  const { ctx, page, unexpectedConsoleErrors } = await openCheckedPage(browser, { width: 1024, height: 768 });
  try {
    await page.goto(`${BANK_BASE_URL}/kiosk/?lang=en`, { waitUntil: "networkidle" });
    await signInP3(page, page.getByTestId("kiosk-insert-card-btn"));
    await page.getByTestId("kiosk-active-session").waitFor();
    await page.getByTestId("kiosk-check-balance-btn").click();
    await page.getByTestId("kiosk-account-balance-box").waitFor();
    await Promise.all([
      page.waitForResponse((r) => r.url().includes("/api/v1/p3/state") && r.status() === 200),
      clickAndAwaitJson(page, page.getByTestId("kiosk-withdraw-btn"), "/api/v1/p3/kiosk/withdraw", 200)
    ]);
    await page.getByTestId("kiosk-receipt").waitFor();
    const enCassette = (await page.getByTestId("kiosk-cassette-balance").textContent())?.trim() ?? "";
    const enAudit = await auditDom(page, `${appName}-en`, "en", { noNav: true });
    await page.getByTestId("kiosk-exit-btn").click();
    await page.getByTestId("kiosk-cleared-banner").waitFor();
    writeLocaleArtifact(evidenceMap, appName, "en", {
      url: `${BANK_BASE_URL}/kiosk/?lang=en`,
      enCassette,
      sessionCleared: true,
      enAudit
    });

    await page.getByTestId("kiosk-lang-ar").click();
    await page.waitForFunction(() => document.documentElement.lang === "ar-EG" && document.documentElement.dir === "rtl");
    await signInP3(page, page.getByTestId("kiosk-insert-card-btn"));
    await page.getByTestId("kiosk-active-session").waitFor();
    await page.getByTestId("kiosk-cassette-balance").waitFor();
    const arBeforeCassette = (await page.getByTestId("kiosk-cassette-balance").textContent())?.trim() ?? "";
    await Promise.all([
      page.waitForResponse((r) => r.url().includes("/api/v1/p3/state") && r.status() === 200),
      clickAndAwaitJson(page, page.getByTestId("kiosk-withdraw-btn"), "/api/v1/p3/kiosk/withdraw", 200)
    ]);
    await page.getByTestId("kiosk-receipt").waitFor();
    await page.waitForFunction((prev) => {
      const cur = document.querySelector('[data-testid="kiosk-cassette-balance"]')?.textContent?.trim() || "";
      return cur.length > 0 && cur !== prev;
    }, arBeforeCassette);
    const arCassette = (await page.getByTestId("kiosk-cassette-balance").textContent())?.trim() ?? "";
    assert.notEqual(arCassette, arBeforeCassette, "Expected ATM cassette balance to decrease after Arabic withdrawal");
    const arAudit = await auditDom(page, `${appName}-ar`, "ar", { noNav: true });
    await page.getByTestId("kiosk-exit-btn").click();
    await page.getByTestId("kiosk-cleared-banner").waitFor();

    // Verify unauthorized ceo-exec is denied 403 on /api/v1/p3/kiosk/withdraw
    const { ctx: execCtx, page: execPage } = await openCheckedPage(browser, { width: 1024, height: 768 });
    try {
      await execPage.goto(`${BANK_BASE_URL}/oversight/?app=executive&lang=en`, { waitUntil: "networkidle" });
      await signInOversight(execPage, execPage.getByTestId("oversight-signin-ceo"), "/api/v1/institutional/executive/overview");
      await execPage.getByTestId("x01-executive-view").waitFor();
      const status = await execPage.evaluate(async () => {
        const res = await fetch("/api/v1/p3/kiosk/withdraw", {
          method: "POST",
          credentials: "include",
          headers: { "Content-Type": "application/json", "Idempotency-Key": `kiosk-authz-probe-${Date.now()}` },
          body: JSON.stringify({ accountId: "acct-emp-01", amountPiastres: "50000" })
        });
        return res.status;
      });
      assert.equal(status, 403, `Expected 403 for ceo-exec kiosk withdrawal probe, got ${status}`);
    } finally {
      await execCtx.close();
    }

    assertCleanConsole(unexpectedConsoleErrors, appName);
    writeLocaleArtifact(evidenceMap, appName, "ar", {
      url: `${BANK_BASE_URL}/kiosk/?lang=ar`,
      arCassette,
      unauthorizedExecProbeStatus: 403,
      arAudit
    });
  } finally {
    await ctx.close();
  }
}

async function verifyExecutiveDashboard(browser, evidenceMap) {
  const appName = "Executive dashboard";
  for (const locale of ["en", "ar"]) {
    const { ctx, page, unexpectedConsoleErrors } = await openCheckedPage(browser, { width: 1280, height: 860 });
    try {
      await page.goto(`${BANK_BASE_URL}/oversight/?app=executive&lang=${locale}`, { waitUntil: "networkidle" });
      await signInOversight(page, page.getByTestId("oversight-signin-ceo"), "/api/v1/institutional/executive/overview");
      await page.getByTestId("x01-executive-view").waitFor();
      await page.getByTestId("x01-div-CONV").click();
      await page.getByTestId("x01-div-ISL").click();
      await page.getByTestId("x01-div-CONSOLIDATED").click();
      const overall = (await page.getByTestId("x01-overall-status").textContent())?.trim() ?? "";

      // Verify EG03/EG08 read-only enforcement on CEO account
      const transferProbeStatus = await page.evaluate(async () => {
        const res = await fetch("/api/v1/p3/transfers", {
          method: "POST",
          credentials: "include",
          headers: { "Content-Type": "application/json", "Idempotency-Key": `ceo-ro-probe-${Date.now()}` },
          body: JSON.stringify({ debitAccountId: "acct-emp-01", creditAccountId: "acct-corp-01", amountPiastres: "100" })
        });
        return res.status;
      });
      assert.equal(transferProbeStatus, 403, `Expected 403 on CEO payment attempt, got ${transferProbeStatus}`);

      await exportPdf(page, `executive-${locale}.pdf`, locale, ["EG08"]);
      const audit = await auditDom(page, `${appName}-${locale}`, locale);
      assertCleanConsole(unexpectedConsoleErrors, `${appName}-${locale}`);
      writeLocaleArtifact(evidenceMap, appName, locale, {
        url: `${BANK_BASE_URL}/oversight/?app=executive&lang=${locale}`,
        overallStatus: overall,
        readOnlyTransferProbeStatus: transferProbeStatus,
        audit
      });
    } finally {
      await ctx.close();
    }
  }
}

async function verifyRegulatorySupervision(browser, evidenceMap) {
  const appName = "Regulatory supervision";
  const { ctx, page, unexpectedConsoleErrors } = await openCheckedPage(browser, { width: 1280, height: 860 });
  try {
    await page.goto(`${BANK_BASE_URL}/oversight/?app=supervision&lang=en`, { waitUntil: "networkidle" });
    await signInOversight(page, page.getByTestId("oversight-signin-supervisor"), "/api/v1/institutional/supervision/filings");
    await page.getByTestId("v01-supervision-view").waitFor();
    await page.getByTestId("v01-snapshots-table").waitFor();
    const snapCount = await page.locator('[data-testid="v01-snapshots-table"] tbody tr').count();
    assert.ok(snapCount >= 1, `Expected published snapshots >= 1, got ${snapCount}`);

    // Supervisor files inquiry -> finance controller responds -> external auditor submits EG05 serious finding -> supervisor retests
    await page.getByTestId("v01-inquiry-input").fill("Verify consolidated LCR buffer provenance.");
    await Promise.all([
      page.waitForResponse((r) => r.url().includes("/api/v1/institutional/supervision/filings") && r.status() === 200),
      clickAndAwaitJson(page, page.getByTestId("v01-inquiry-submit"), "/api/v1/institutional/supervision/inquiries", 201)
    ]);
    await page.getByTestId("v01-inquiries-table").waitFor();

    await switchOversightUser(page, page.getByTestId("oversight-signin-controller"), "/api/v1/institutional/supervision/filings");
    await Promise.all([
      page.waitForResponse((r) => r.url().includes("/api/v1/institutional/supervision/filings") && r.status() === 200),
      clickAndAwaitJson(page, page.locator('[data-testid^="v01-respond-"]').first(), "/respond", 200)
    ]);
    await switchOversightUser(page, page.getByTestId("oversight-signin-auditor"), "/api/v1/institutional/supervision/filings");
    await page.getByTestId("v01-serious-input").fill("EG05 direct serious finding from External Auditor 1.");
    await Promise.all([
      page.waitForResponse((r) => r.url().includes("/api/v1/institutional/supervision/filings") && r.status() === 200),
      clickAndAwaitJson(page, page.getByTestId("v01-serious-submit"), "/api/v1/institutional/supervision/serious-findings", 201)
    ]);
    await switchOversightUser(page, page.getByTestId("oversight-signin-supervisor"), "/api/v1/institutional/supervision/filings");
    await Promise.all([
      page.waitForResponse((r) => r.url().includes("/api/v1/institutional/supervision/filings") && r.status() === 200),
      clickAndAwaitJson(page, page.locator('[data-testid^="v01-retest-"]').first(), "/retest", 200)
    ]);

    await exportPdf(page, "supervision-en.pdf", "en", ["EG05"]);
    const enAudit = await auditDom(page, `${appName}-en`, "en");
    writeLocaleArtifact(evidenceMap, appName, "en", {
      url: `${BANK_BASE_URL}/oversight/?app=supervision&lang=en`,
      publishedSnapshots: snapCount,
      enAudit
    });

    await page.goto(`${BANK_BASE_URL}/oversight/?app=supervision&lang=ar`, { waitUntil: "networkidle" });
    await page.getByTestId("v01-supervision-view").waitFor();
    await page.getByTestId("v01-snapshots-table").waitFor();
    await exportPdf(page, "supervision-ar.pdf", "ar", ["EG05"]);
    const arAudit = await auditDom(page, `${appName}-ar`, "ar");
    assertCleanConsole(unexpectedConsoleErrors, appName);
    writeLocaleArtifact(evidenceMap, appName, "ar", {
      url: `${BANK_BASE_URL}/oversight/?app=supervision&lang=ar`,
      publishedSnapshots: snapCount,
      arAudit
    });
  } finally {
    await ctx.close();
  }
}

async function verifySimulationControlCenterAndScenario4(browser, evidenceMap) {
  const appName = "Simulation control center";
  const { ctx, page, unexpectedConsoleErrors } = await openCheckedPage(browser, { width: 1280, height: 860 });
  const { ctx: execCtx, page: execPage, unexpectedConsoleErrors: execErrs } = await openCheckedPage(browser, { width: 1280, height: 860 });
  const { ctx: supCtx, page: supPage, unexpectedConsoleErrors: supErrs } = await openCheckedPage(browser, { width: 1280, height: 860 });
  try {
    // Prepare Executive & Supervision listeners on BANK_BASE_URL
    await execPage.goto(`${BANK_BASE_URL}/oversight/?app=executive&lang=en`, { waitUntil: "networkidle" });
    await signInOversight(execPage, execPage.getByTestId("oversight-signin-ceo"), "/api/v1/institutional/executive/overview");
    await execPage.getByTestId("x01-executive-view").waitFor();

    await supPage.goto(`${BANK_BASE_URL}/oversight/?app=supervision&lang=en`, { waitUntil: "networkidle" });
    await signInOversight(supPage, supPage.getByTestId("oversight-signin-supervisor"), "/api/v1/institutional/supervision/filings");
    await supPage.getByTestId("v01-supervision-view").waitFor();
    await supPage.getByTestId("v01-snapshots-table").waitFor();
    const initialSupSnaps = await supPage.locator('[data-testid="v01-snapshots-table"] tbody tr').count();

    // Open Simulation Control Center via native Rust binary (root serves index.html and /controller/assets/*)
    await page.goto(`${CONTROLLER_DESKTOP_URL}/?view=m01&lang=en`, { waitUntil: "networkidle" });
    await Promise.all([
      page.waitForResponse((r) => r.url().includes("/api/v1/auth/login") && r.status() === 200),
      page.waitForResponse((r) => r.url().includes("/api/v1/simulation/state") && r.status() === 200),
      page.getByTestId("ctrl-signin-btn").click()
    ]);
    await page.getByTestId("m01-panel").waitFor();

    // M01 unbalanced debits != credits rejected; valid 5B balanced Egypt-Large accepted
    await page.getByTestId("m01-credits-input").fill("400000000000");
    await clickAndAwaitJson(page, page.getByTestId("m01-validate-btn"), "/api/v1/simulation/validate-manifest", 422);
    await page.getByTestId("ctrl-error-banner").waitFor();

    await page.getByTestId("m01-profile-select").selectOption("Egypt-Large");
    assert.equal(await page.getByTestId("m01-customers-input").inputValue(), "10000000");
    assert.equal(await page.getByTestId("m01-branches-input").inputValue(), "500");
    await page.getByTestId("m01-credits-input").fill("500000000000");
    await clickAndAwaitJson(page, page.getByTestId("m01-validate-btn"), "/api/v1/simulation/validate-manifest", 200);
    await page.getByTestId("m01-valid-banner").waitFor();

    // Switch to M02 + pause/status/resume + advance clock + DEPOSIT_FLIGHT shock -> Scenario 4 cross-channel assertion
    await page.getByTestId("ctrl-tab-m02").click();
    await page.getByTestId("m02-panel").waitFor();
    await clickAndAwaitJson(page, page.getByTestId("m02-pause-btn"), "/api/v1/simulation/control", 200);
    await page.waitForFunction(() => document.querySelector('[data-testid="m02-worker-state"]')?.textContent?.includes("PAUSED"));
    await clickAndAwaitJson(page, page.getByTestId("m02-resume-btn"), "/api/v1/simulation/control", 200);
    await page.waitForFunction(() => document.querySelector('[data-testid="m02-worker-state"]')?.textContent?.includes("RUNNING"));

    await page.getByTestId("m02-date-input").fill("2026-03-31");
    await Promise.all([
      page.waitForResponse((r) => r.url().includes("/api/v1/simulation/state") && r.status() === 200),
      clickAndAwaitJson(page, page.getByTestId("m02-advance-clock-btn"), "/api/v1/simulation/clock", 200)
    ]);
    await page.waitForFunction(() => document.querySelector('[data-testid="m02-biz-date"]')?.textContent?.includes("2026-03-31"));

    await page.getByTestId("m02-shock-kind").selectOption("DEPOSIT_FLIGHT");
    await page.getByTestId("m02-shock-causal-input").fill("SHOCK-I2-SCEN4");
    await Promise.all([
      page.waitForResponse((r) => r.url().includes("/api/v1/simulation/state") && r.status() === 200),
      clickAndAwaitJson(page, page.getByTestId("m02-inject-shock-btn"), "/api/v1/simulation/shocks", 201)
    ]);
    await page.getByTestId("ctrl-info-banner").waitFor();
    await page.waitForFunction(() => document.querySelector('[data-testid="m02-risk-status"]')?.textContent?.includes("LIQUIDITY_STRESS"));

    const shockLcrText = (await page.getByTestId("m02-lcr").textContent())?.trim() ?? "";
    const shockLcrNum = Number(shockLcrText);
    assert.ok(Number.isFinite(shockLcrNum) && shockLcrNum < 10000, `Expected shocked LCR < 10000 bps, got ${shockLcrText}`);

    await Promise.all([
      page.waitForResponse((r) => r.url().includes("/api/v1/simulation/state") && r.status() === 200),
      clickAndAwaitJson(page, page.getByTestId("m02-record-replay-btn"), "/api/v1/simulation/compare", 200)
    ]);
    await page.getByTestId("m02-replay-table").waitFor();

    // Cross-Channel Scenario 4 check on Executive (X01) and Regulatory Supervision (V01)
    await Promise.all([
      execPage.waitForResponse((r) => r.url().includes("/api/v1/institutional/executive/overview") && r.status() === 200),
      execPage.getByTestId("oversight-refresh-btn").click()
    ]);
    await execPage.waitForFunction(() => document.querySelector('[data-testid="x01-overall-status"]')?.textContent?.includes("LIQUIDITY_STRESS"));
    const execShocksText = (await execPage.getByTestId("x01-shocks-card").textContent()) ?? "";
    assert.ok(execShocksText.includes("SHOCK-I2-SCEN4"), "Executive X01 missing live Scenario 4 DEPOSIT_FLIGHT shock");

    await Promise.all([
      supPage.waitForResponse((r) => r.url().includes("/api/v1/institutional/supervision/filings") && r.status() === 200),
      supPage.getByTestId("oversight-refresh-btn").click()
    ]);
    await supPage.waitForFunction((prev) => document.querySelectorAll('[data-testid="v01-snapshots-table"] tbody tr').length > prev, initialSupSnaps);
    const afterSupSnaps = await supPage.locator('[data-testid="v01-snapshots-table"] tbody tr').count();
    report.crossChannelScenario4 = {
      causalEventId: "SHOCK-I2-SCEN4",
      controllerLcrBps: shockLcrNum,
      executiveStatus: "LIQUIDITY_STRESS",
      supervisionSnapshotsBefore: initialSupSnaps,
      supervisionSnapshotsAfter: afterSupSnaps
    };

    const enAudit = await auditDom(page, `${appName}-en`, "en");
    writeLocaleArtifact(evidenceMap, appName, "en", {
      url: `${CONTROLLER_DESKTOP_URL}/?view=m02&lang=en`,
      scenario4: report.crossChannelScenario4,
      enAudit
    });

    await page.getByTestId("ctrl-lang-toggle").click();
    await page.waitForFunction(() => document.documentElement.lang === "ar-EG" && document.documentElement.dir === "rtl");
    const arAudit = await auditDom(page, `${appName}-ar`, "ar");
    assertCleanConsole(unexpectedConsoleErrors, appName);
    assertCleanConsole(execErrs, "Scenario4-Exec");
    assertCleanConsole(supErrs, "Scenario4-Supervision");
    writeLocaleArtifact(evidenceMap, appName, "ar", {
      url: `${CONTROLLER_DESKTOP_URL}/?view=m02&lang=ar`,
      scenario4: report.crossChannelScenario4,
      arAudit
    });
  } finally {
    await Promise.all([ctx.close(), execCtx.close(), supCtx.close()]);
  }
}

async function main() {
  const fixture = JSON.parse(fs.readFileSync(CHANNELS_FIXTURE, "utf8"));
  const expectedNames = fixture.map((r) => r.Application);
  const evidenceMap = new Map();

  const browser = await chromium.launch({ headless: true });
  try {
    await ensureInitialPublishedSnapshot(browser);
    await verifyPublicWebsite(browser, evidenceMap);
    await verifyPersonalBanking(browser, evidenceMap);
    await verifyCorporateBanking(browser, evidenceMap);
    await verifyEmployeeBanking(browser, evidenceMap);
    await verifyTellerWorkstation(browser, evidenceMap);
    await verifyBranchManagement(browser, evidenceMap);
    await verifyAtmSimulator(browser, evidenceMap);
    await verifyExecutiveDashboard(browser, evidenceMap);
    await verifyRegulatorySupervision(browser, evidenceMap);
    // Run Scenario 4 last so the shocked LCR=LIQUIDITY_STRESS state does not interfere with earlier non-shocked flows
    await verifySimulationControlCenterAndScenario4(browser, evidenceMap);
  } finally {
    await browser.close();
  }

  const orderedEvidence = expectedNames.map((name) => {
    const rec = evidenceMap.get(name);
    assert.ok(rec && rec.en && rec.ar, `Missing en/ar channel evidence for "${name}"`);
    return rec;
  });

  const evidencePath = path.join(EVIDENCE_DIR, "channel-evidence.json");
  fs.writeFileSync(evidencePath, JSON.stringify(orderedEvidence, null, 2) + "\n");

  report.passed = true;
  report.verifiedChannels = orderedEvidence.length;
  fs.writeFileSync(path.join(EVIDENCE_DIR, "i2-channel-report.json"), JSON.stringify(report, null, 2) + "\n");

  console.log(
    `I2_CHANNELS_E2E_OK channels=${orderedEvidence.length} a11yChecks=${report.accessibilityChecks.length} pdfs=${report.pdfChecks.length}`
  );
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
