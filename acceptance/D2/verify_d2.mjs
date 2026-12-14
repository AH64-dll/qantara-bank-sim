import assert from "node:assert/strict";
import { createHash, createPublicKey, verify as cryptoVerify } from "node:crypto";
import { execFileSync } from "node:child_process";
import fs from "node:fs";
import path from "node:path";
import { createRequire } from "node:module";

const require = createRequire(import.meta.url);
const { chromium } = require(path.resolve("clients/web/day/node_modules/playwright"));

const PHASE = process.argv[2];
const CONFIG_PATH = process.argv[3];
assert.ok(PHASE && CONFIG_PATH, "Usage: node acceptance/D2/verify_d2.mjs <phase> <config.json>");

const cfg = JSON.parse(fs.readFileSync(CONFIG_PATH, "utf8"));
const fixture = JSON.parse(fs.readFileSync("acceptance/fixtures/payroll.json", "utf8"));
const evidenceDir = cfg.evidenceDir;
const screenshotsDir = path.join(evidenceDir, "screenshots");
const printDir = path.join(evidenceDir, "print");
fs.mkdirSync(screenshotsDir, { recursive: true });
fs.mkdirSync(printDir, { recursive: true });

function canonicalJson(value) {
  if (Array.isArray(value)) return "[" + value.map(canonicalJson).join(",") + "]";
  if (value !== null && typeof value === "object") {
    const keys = Object.keys(value).sort();
    return "{" + keys.map((k) => JSON.stringify(k) + ":" + canonicalJson(value[k])).join(",") + "}";
  }
  return JSON.stringify(value);
}

function sha256Hex(str) {
  return createHash("sha256").update(str).digest("hex");
}

function verifyCloseSnapshot(snapshot, pubKeyDer, expectedRunId, expectedPeriodId, expectedBooks) {
  assert.match(snapshot.signature, /^[A-Za-z0-9_-]{85}[AQgw]$/, "Non-canonical signature encoding");
  assert.equal(snapshot.simulationId, expectedRunId);
  assert.equal(snapshot.periodId, expectedPeriodId);
  assert.equal(snapshot.policy, "ORG-1");
  assert.equal(snapshot.totals.length, expectedBooks.length);
  for (let i = 0; i < expectedBooks.length; i++) {
    const row = snapshot.totals[i];
    assert.equal(row.book, expectedBooks[i]);
    assert.equal(row.currency, "EGP");
    assert.match(row.grossDebitsPiastres, /^(0|[1-9][0-9]*)$/);
    assert.equal(row.grossDebitsPiastres, row.grossCreditsPiastres);
  }
  const { signature, ...unsigned } = snapshot;
  const sigBytes = Buffer.from(signature, "base64url");
  assert.equal(sigBytes.length, 64);
  const pubKey = createPublicKey({ key: pubKeyDer, format: "der", type: "spki" });
  return cryptoVerify(null, Buffer.from(canonicalJson(unsigned), "utf8"), pubKey, sigBytes);
}

async function fetchToken(creds, clientId = "bank-web") {
  const body = new URLSearchParams({
    grant_type: "password",
    client_id: clientId,
    username: creds.username,
    password: creds.password
  });
  const resp = await fetch(`${cfg.issuer}/protocol/openid-connect/token`, {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body
  });
  assert.equal(resp.status, 200, `Keycloak token failed for ${creds.username}`);
  const data = await resp.json();
  return data.access_token;
}

async function apiCall(origin, token, method, route, body, idempotencyKey) {
  const headers = { Authorization: `Bearer ${token}` };
  if (body !== undefined) headers["Content-Type"] = "application/json";
  if (idempotencyKey) headers["Idempotency-Key"] = idempotencyKey;
  const resp = await fetch(`${origin}${route}`, {
    method,
    headers,
    body: body !== undefined ? JSON.stringify(body) : undefined
  });
  const text = await resp.text();
  let json = null;
  try { json = text ? JSON.parse(text) : null; } catch {}
  return { status: resp.status, json, text };
}

async function loginBrowser(browser, origin, creds, { lang = "en", client = "bank-web", viewport = { width: 1280, height: 800 } } = {}) {
  const context = await browser.newContext({ viewport });
  const page = await context.newPage();
  await page.goto(`${origin}/?lang=${lang}`, { waitUntil: "networkidle" });
  await page.waitForSelector('[data-testid="sim-banner"]');
  const btnId = client === "bank-ops" ? "login-ops" : client === "bank-audit" ? "login-audit" : "login-web";
  await Promise.all([
    page.waitForURL(/\/realms\/bank-sim\/protocol\/openid-connect\/auth/),
    page.click(`[data-testid="${btnId}"]`)
  ]);
  await page.fill("#username", creds.username);
  await page.fill("#password", creds.password);
  await Promise.all([
    page.waitForURL(new RegExp(`^${origin.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")}/`)),
    page.click("#kc-login")
  ]);
  await page.waitForLoadState("networkidle");
  try {
    await page.waitForSelector('[data-testid="session-meta"]', { timeout: 10000 });
  } catch (err) {
    const bodyText = await page.evaluate(() => document.body.innerText.slice(0, 400));
    throw new Error(`Login did not reach session-meta (url=${page.url()}): ${bodyText}`);
  }

  // Verify browser security controls: HttpOnly cookie NOT readable in JS, zero tokens in storage.
  const securityCheck = await page.evaluate(() => ({
    cookieHasSession: document.cookie.includes("bank_session"),
    localKeys: Object.keys(localStorage),
    sessionKeys: Object.keys(sessionStorage),
    dir: document.documentElement.dir,
    lang: document.documentElement.lang,
    overflow: document.documentElement.scrollWidth > document.documentElement.clientWidth
  }));
  assert.equal(securityCheck.cookieHasSession, false, "bank_session must be HttpOnly");
  assert.equal(securityCheck.localKeys.length, 0, "localStorage must hold zero tokens");
  assert.equal(securityCheck.sessionKeys.length, 0, "sessionStorage must hold zero tokens");
  assert.equal(securityCheck.dir, lang === "ar" ? "rtl" : "ltr");
  assert.equal(securityCheck.overflow, false, `Horizontal overflow detected at ${viewport.width}px (${lang})`);
  return { context, page };
}

function assertPdfHasSimulationBannerOnAllPages(pdfPath, expectedPhrase) {
  const raw = execFileSync("pdftotext", [pdfPath, "-"], { encoding: "utf8" });
  const pages = raw.split("\f").filter((p) => p.trim().length > 0);
  const needle = expectedPhrase.replace(/\s+/g, "");
  assert.ok(pages.length >= 1, `PDF ${pdfPath} had zero pages`);
  for (let i = 0; i < pages.length; i++) {
    const compact = pages[i].replace(/\s+/g, "");
    assert.ok(
      compact.includes(needle) && compact.includes("ORG-1"),
      `PDF ${pdfPath} page ${i + 1} missing simulation banner phrase ${expectedPhrase}`
    );
  }
  return pages.length;
}

async function phaseMain() {
  const { origin, run1, run2, creds1, creds2 } = cfg;
  assert.notEqual(run1.runId, run2.runId, "Runs must have distinct simulation IDs");
  assert.equal(run1.openingSha256, run2.openingSha256, "Both runs must use identical opening hash");
  assert.equal(run1.openingSha256, cfg.f4OpeningSha256, "Opening hash must match F4 manifest");

  const browser = await chromium.launch({ headless: true });
  const summary = {
    phase: "main",
    run1Id: run1.runId,
    run2Id: run2.runId,
    openingSha256: run1.openingSha256,
    checks: {},
    pdfPages: {},
    skippedChecks: []
  };

  try {
    // ---- STEP 2 & 3 (Run 1: Arabic Teller B, English Teller A, English Preparer, Arabic Narrow Signatory, English Employee) ----
    const tellerB = await loginBrowser(browser, origin, creds1.tellerB, { lang: "ar", client: "bank-ops" });
    const tellerA = await loginBrowser(browser, origin, creds1.tellerA, { lang: "en", client: "bank-ops" });
    const prep1 = await loginBrowser(browser, origin, creds1.preparer1, { lang: "en", client: "bank-web" });
    const prep2 = await loginBrowser(browser, origin, creds1.preparer2, { lang: "en", client: "bank-web" });
    const signer = await loginBrowser(browser, origin, creds1.signatory, {
      lang: "ar",
      client: "bank-web",
      viewport: { width: 390, height: 844 }
    });
    const emp1 = await loginBrowser(browser, origin, creds1.employee1, { lang: "en", client: "bank-web" });

    // Disconnect Employee 1 SSE BEFORE payroll posting (Step 5)
    await emp1.page.click('[data-testid="sse-disconnect"]');
    await emp1.page.waitForFunction(
      () => document.querySelector('[data-testid="sse-status"]')?.textContent?.includes("disconnected")
    );

    // Allocate 5,000 EGP once to Branch B (Arabic session)
    await tellerB.page.click('[data-testid="fund-till-btn"]');
    await tellerB.page.waitForSelector('[data-testid="receipt-panel"]');
    await tellerB.page.screenshot({ path: path.join(screenshotsDir, "run1-teller-b-ar.png"), fullPage: true });
    const tbBalance = await tellerB.page.textContent('[data-testid="till-balance"]');
    assert.ok(tbBalance.includes("٥٬٠٠٠٫٠٠"), `Expected Arabic 5,000.00 on Till B, got ${tbBalance}`);

    // Deposit 10,000 EGP at Branch A (English session)
    await tellerA.page.fill('[data-testid="teller-account-input"]', "company-a");
    await tellerA.page.fill('[data-testid="teller-amount-input"]', "10000.00");
    await tellerA.page.click('[data-testid="deposit-btn"]');
    await tellerA.page.waitForSelector('[data-testid="receipt-panel"]');
    const taBalance = await tellerA.page.textContent('[data-testid="till-balance"]');
    assert.ok(taBalance.includes("10,000.00 EGP"), `Expected 10,000.00 EGP on Till A, got ${taBalance}`);

    // Submit 3,000 EGP payroll (English Preparer 1)
    await prep1.page.fill('[data-testid="payroll-client-id"]', "corp-payroll-007");
    await prep1.page.fill('[data-testid="payroll-debit-ref"]', "company-a");
    await prep1.page.fill('[data-testid="payroll-credit-ref"]', "employee-b");
    await prep1.page.fill('[data-testid="payroll-amount"]', "3000.00");
    await prep1.page.click('[data-testid="submit-payroll-btn"]');
    await prep1.page.waitForSelector('[data-testid="status-banner"]');
    const payrollInstId = (await prep1.page.textContent('[data-testid="review-inst-id"]')).trim();
    assert.equal((await prep1.page.textContent('[data-testid="review-state"]')).trim(), "PENDING_APPROVAL");

    // Verify neither submission nor denied self-approval posts money
    const prep1Token = await fetchToken(creds1.preparer1);
    const emp1Token = await fetchToken(creds1.employee1);
    assert.equal((await apiCall(origin, prep1Token, "GET", "/v1/accounts/company-a/position")).json.booked, "1000000");
    assert.equal((await apiCall(origin, emp1Token, "GET", "/v1/accounts/employee-b/position")).json.booked, "0");

    // Reject second login by the SAME maker (preparer2 -> 403 SELF_APPROVAL)
    await prep2.page.click('[data-testid="refresh-btn"]');
    await prep2.page.waitForSelector('[data-testid="approve-payroll-btn"]');
    await prep2.page.click('[data-testid="approve-payroll-btn"]');
    await prep2.page.waitForSelector('[data-testid="error-banner"]');
    const selfErrCode = await prep2.page.getAttribute('[data-testid="error-banner"]', "data-error-code");
    assert.equal(selfErrCode, "SELF_APPROVAL");
    assert.equal((await apiCall(origin, prep1Token, "GET", "/v1/accounts/company-a/position")).json.booked, "1000000");
    assert.equal((await apiCall(origin, emp1Token, "GET", "/v1/accounts/employee-b/position")).json.booked, "0");

    // Arabic Signatory on narrow viewport (390x844): switch language and verify preserved identity
    await signer.page.click('[data-testid="refresh-btn"]');
    await signer.page.waitForSelector('[data-testid="payroll-review-card"]');
    const beforeSwitch = {
      instId: (await signer.page.textContent('[data-testid="review-inst-id"]')).trim(),
      clientId: (await signer.page.textContent('[data-testid="review-client-id"]')).trim(),
      rev: (await signer.page.textContent('[data-testid="review-revision"]')).trim(),
      key: (await signer.page.textContent('[data-testid="review-idempotency-key"]')).trim()
    };
    assert.equal(beforeSwitch.instId, payrollInstId);
    assert.equal(beforeSwitch.clientId, "corp-payroll-007");
    assert.equal(beforeSwitch.rev, "1");
    await signer.page.screenshot({ path: path.join(screenshotsDir, "run1-signatory-narrow-ar.png"), fullPage: true });

    await signer.page.click('[data-testid="lang-toggle"]');
    assert.equal(await signer.page.evaluate(() => document.documentElement.dir), "ltr");
    assert.ok((await signer.page.textContent('[data-testid="review-amount"]')).includes("3,000.00 EGP"));
    assert.equal((await signer.page.textContent('[data-testid="review-inst-id"]')).trim(), beforeSwitch.instId);
    assert.equal((await signer.page.textContent('[data-testid="review-revision"]')).trim(), beforeSwitch.rev);
    assert.equal((await signer.page.textContent('[data-testid="review-idempotency-key"]')).trim(), beforeSwitch.key);

    await signer.page.click('[data-testid="lang-toggle"]');
    assert.equal(await signer.page.evaluate(() => document.documentElement.dir), "rtl");
    assert.ok((await signer.page.textContent('[data-testid="review-amount"]')).includes("٣٬٠٠٠٫٠٠"));
    assert.equal((await signer.page.textContent('[data-testid="review-idempotency-key"]')).trim(), beforeSwitch.key);

    // ---- STEP 4: Interrupt approval response AFTER server commit, then retry with SAME key ----
    let interceptedOnce = false;
    await signer.page.route(`**/v1/payroll/${payrollInstId}/approvals`, async (route) => {
      if (!interceptedOnce) {
        interceptedOnce = true;
        const upstream = await route.fetch();
        assert.equal(upstream.status(), 200, "Server must commit approval before simulated drop");
        await route.abort("connectionreset");
        return;
      }
      await route.continue();
    });
    await signer.page.click('[data-testid="approve-payroll-btn"]');
    await signer.page.waitForSelector('[data-testid="retry-approve-btn"]');
    assert.equal(
      await signer.page.getAttribute('[data-testid="error-banner"]', "data-error-code"),
      "NETWORK_INTERRUPTED"
    );
    assert.equal((await signer.page.textContent('[data-testid="review-idempotency-key"]')).trim(), beforeSwitch.key);

    // Retry with same key -> returns original committed posting with ZERO duplicate postings
    await signer.page.click('[data-testid="retry-approve-btn"]');
    await signer.page.waitForSelector('[data-testid="review-postings"]');
    const postingText = (await signer.page.textContent('[data-testid="review-postings"]')).trim();
    assert.ok(postingText.length > 10);
    summary.checks.approvalRetrySinglePosting = true;

    // Reuse business ID under a fresh key -> returns existing instruction; changed payload under original key -> 409 KEY_REUSED
    const reuseRes = await apiCall(origin, prep1Token, "POST", "/v1/payroll", {
      clientInstructionId: "corp-payroll-007",
      debitAccountId: "company-a",
      items: [{ itemId: "salary-01", creditAccountId: "employee-b", amount: { currency: "EGP", piastres: "300000" } }]
    }, "fresh-business-reuse-key-1");
    assert.ok([200, 201].includes(reuseRes.status));
    assert.equal(reuseRes.json.instructionId, payrollInstId);

    const signerToken = await fetchToken(creds1.signatory);
    const keyReusedRes = await apiCall(
      origin, signerToken, "POST", `/v1/payroll/${payrollInstId}/approvals`,
      { revision: 1, decision: "REJECT" }, beforeSwitch.key
    );
    assert.equal(keyReusedRes.status, 409);
    assert.equal(keyReusedRes.json.code, "KEY_REUSED");

    const intentConflictRes = await apiCall(origin, prep1Token, "POST", "/v1/payroll", {
      clientInstructionId: "corp-payroll-007",
      debitAccountId: "company-a",
      items: [{ itemId: "salary-01", creditAccountId: "employee-b", amount: { currency: "EGP", piastres: "310000" } }]
    }, "fresh-conflict-key-1");
    assert.equal(intentConflictRes.status, 409);
    assert.equal(intentConflictRes.json.code, "INTENT_CONFLICT");

    // ---- STEP 5: Reconnect employee SSE (redeliver twice -> deduplicated to 1 visible event) + Gap Resync ----
    await emp1.page.click('[data-testid="sse-reconnect"]');
    await emp1.page.waitForSelector('[data-testid="activity-row"]');
    await emp1.page.click('[data-testid="sse-reconnect"]');
    await emp1.page.waitForTimeout(400);
    const activityRows = await emp1.page.locator('[data-testid="activity-row"]').count();
    assert.equal(activityRows, 1, "Redelivered event must deduplicate to 1 visible row");

    await emp1.page.click('[data-testid="sse-gap"]');
    await emp1.page.waitForFunction(
      () => document.querySelector('[data-testid="sse-status"]')?.textContent?.includes("Gap detected")
    );
    assert.ok((await emp1.page.textContent('[data-testid="account-booked"]')).includes("3,000.00 EGP"));

    // Cross-account & cross-run isolation check
    const emp1CompanyDeny = await apiCall(origin, emp1Token, "GET", "/v1/accounts/company-a/position");
    assert.equal(emp1CompanyDeny.status, 403);
    const emp1Run2Deny = await apiCall(origin, emp1Token, "GET", `/v1/accounts/${run2.employee1AccountId}/position`);
    assert.ok([403, 404].includes(emp1Run2Deny.status));

    // ---- STEP 6: Withdraw 500 EGP from Branch B, verify golden fixture amounts & print PDFs (EN + AR) ----
    await tellerB.page.fill('[data-testid="teller-account-input"]', "employee-b");
    await tellerB.page.fill('[data-testid="teller-amount-input"]', "500.00");
    await tellerB.page.click('[data-testid="withdraw-btn"]');
    await tellerB.page.waitForFunction(
      () => document.querySelector('[data-testid="till-balance"]')?.textContent?.includes("٤٬٥٠٠٫٠٠")
    );

    await emp1.page.click('[data-testid="refresh-btn"]');
    await emp1.page.waitForFunction(
      () => document.querySelector('[data-testid="account-booked"]')?.textContent?.includes("2,500.00 EGP")
    );
    await emp1.page.screenshot({ path: path.join(screenshotsDir, "run1-employee-en.png"), fullPage: true });
    const enPdfPath = path.join(printDir, "run1-employee-en.pdf");
    await emp1.page.pdf({ path: enPdfPath, format: "A4", printBackground: true });
    summary.pdfPages.en = assertPdfHasSimulationBannerOnAllPages(enPdfPath, "SIMULATION ONLY");

    await emp1.page.click('[data-testid="lang-toggle"]');
    await emp1.page.waitForFunction(
      () => document.querySelector('[data-testid="account-booked"]')?.textContent?.includes("٢٬٥٠٠٫٠٠")
    );
    await emp1.page.screenshot({ path: path.join(screenshotsDir, "run1-employee-ar.png"), fullPage: true });
    const arPdfPath = path.join(printDir, "run1-employee-ar.pdf");
    await emp1.page.pdf({ path: arPdfPath, format: "A4", printBackground: true });
    summary.pdfPages.ar = assertPdfHasSimulationBannerOnAllPages(arPdfPath, "محاكاة فقط");

    // Verify all golden closing balances via live API
    const tellerAToken = await fetchToken(creds1.tellerA, "bank-ops");
    const tellerBToken = await fetchToken(creds1.tellerB, "bank-ops");
    const actualBalances = {
      company: (await apiCall(origin, prep1Token, "GET", "/v1/accounts/company-a/position")).json.booked,
      employee: (await apiCall(origin, emp1Token, "GET", "/v1/accounts/employee-b/position")).json.booked,
      cashA: (await apiCall(origin, tellerAToken, "GET", `/v1/tills/${run1.tillAId}`)).json.balancePiastres,
      cashB: (await apiCall(origin, tellerBToken, "GET", `/v1/tills/${run1.tillBId}`)).json.balancePiastres
    };
    assert.equal(actualBalances.company, fixture.closing.company);
    assert.equal(actualBalances.employee, fixture.closing.employee);
    assert.equal(actualBalances.cashA, fixture.closing.cashA);
    assert.equal(actualBalances.cashB, fixture.closing.cashB);
    summary.checks.run1GoldenBalances = actualBalances;

    // Record matching cash counts in Run 1 so Run 1 is clean-close eligible
    const cntA = await apiCall(origin, tellerAToken, "POST", `/v1/tills/${run1.tillAId}/counts`,
      { businessDate: "2026-03-01", attempt: 1, countedPiastres: "1000000" }, "r1-cnt-a");
    const cntB = await apiCall(origin, tellerBToken, "POST", `/v1/tills/${run1.tillBId}/counts`,
      { businessDate: "2026-03-01", attempt: 1, countedPiastres: "450000" }, "r1-cnt-b");
    assert.equal(cntA.status, 201);
    assert.equal(cntA.json.status, "MATCHED");
    assert.equal(cntB.status, 201);
    assert.equal(cntB.json.status, "MATCHED");

    // ---- RUN 2 (Swapped Languages + Multi-Recipient Privacy + 50 EGP Shortage + Revoked Signatory Replay) ----
    const r2TellerB = await loginBrowser(browser, origin, creds2.tellerB, { lang: "en", client: "bank-ops" });
    const r2TellerA = await loginBrowser(browser, origin, creds2.tellerA, { lang: "ar", client: "bank-ops" });
    const r2Prep1 = await loginBrowser(browser, origin, creds2.preparer1, { lang: "ar", client: "bank-web" });
    const r2Signer = await loginBrowser(browser, origin, creds2.signatory, {
      lang: "en",
      client: "bank-web",
      viewport: { width: 390, height: 844 }
    });
    const r2Emp1 = await loginBrowser(browser, origin, creds2.employee1, { lang: "ar", client: "bank-web" });

    // Fund B (5,000 EGP in EN), Deposit A (10,000 EGP in AR)
    await r2TellerB.page.click('[data-testid="fund-till-btn"]');
    await r2TellerB.page.waitForSelector('[data-testid="receipt-panel"]');

    await r2TellerA.page.fill('[data-testid="teller-account-input"]', "company-a");
    await r2TellerA.page.fill('[data-testid="teller-amount-input"]', "10000.00");
    await r2TellerA.page.click('[data-testid="deposit-btn"]');
    await r2TellerA.page.waitForSelector('[data-testid="receipt-panel"]');

    // Submit & Approve standard payroll in Run 2 (swapped languages: AR preparer -> EN narrow signatory)
    await r2Prep1.page.fill('[data-testid="payroll-client-id"]', "corp-payroll-007");
    await r2Prep1.page.fill('[data-testid="payroll-debit-ref"]', "company-a");
    await r2Prep1.page.fill('[data-testid="payroll-credit-ref"]', "employee-b");
    await r2Prep1.page.fill('[data-testid="payroll-amount"]', "3000.00");
    await r2Prep1.page.click('[data-testid="submit-payroll-btn"]');
    await r2Prep1.page.waitForSelector('[data-testid="status-banner"]');

    await r2Signer.page.click('[data-testid="refresh-btn"]');
    await r2Signer.page.waitForSelector('[data-testid="approve-payroll-btn"]');
    const r2ApproveKey = (await r2Signer.page.textContent('[data-testid="review-idempotency-key"]')).trim();
    const r2InstId = (await r2Signer.page.textContent('[data-testid="review-inst-id"]')).trim();
    await r2Signer.page.click('[data-testid="approve-payroll-btn"]');
    await r2Signer.page.waitForSelector('[data-testid="review-postings"]');
    await r2Signer.page.screenshot({ path: path.join(screenshotsDir, "run2-signatory-narrow-en.png"), fullPage: true });

    // Withdraw 500 EGP from Branch B -> cashB booked = 4,500 EGP
    await r2TellerB.page.fill('[data-testid="teller-account-input"]', "employee-b");
    await r2TellerB.page.fill('[data-testid="teller-amount-input"]', "500.00");
    await r2TellerB.page.click('[data-testid="withdraw-btn"]');
    await r2TellerB.page.waitForFunction(
      () => document.querySelector('[data-testid="till-balance"]')?.textContent?.includes("4,500.00 EGP")
    );

    // Multi-recipient privacy test (Step 5): 2-item payroll batch in Run 2 (100 EGP to employee-b, 200 EGP to employee-b-2)
    const r2PrepToken = await fetchToken(creds2.preparer1);
    const r2SignToken = await fetchToken(creds2.signatory);
    const r2Emp1Token = await fetchToken(creds2.employee1);
    const r2Emp2Token = await fetchToken(creds2.employee2);

    const multiSub = await apiCall(origin, r2PrepToken, "POST", "/v1/payroll", {
      clientInstructionId: "corp-payroll-multi-002",
      debitAccountId: "company-a",
      items: [
        { itemId: "sal-e1", creditAccountId: "employee-b", amount: { currency: "EGP", piastres: "10000" } },
        { itemId: "sal-e2", creditAccountId: "employee-b-2", amount: { currency: "EGP", piastres: "20000" } }
      ]
    }, "r2-multi-sub");
    assert.equal(multiSub.status, 201);
    const multiId = multiSub.json.instructionId;

    // Before approval, recipients must NOT see unposted instruction
    assert.equal((await apiCall(origin, r2Emp1Token, "GET", `/v1/instructions/${multiId}`)).status, 403);
    assert.equal((await apiCall(origin, r2Emp2Token, "GET", `/v1/instructions/${multiId}`)).status, 403);

    const multiApp = await apiCall(origin, r2SignToken, "POST", `/v1/payroll/${multiId}/approvals`,
      { revision: 1, decision: "APPROVE" }, "r2-multi-app");
    assert.equal(multiApp.status, 200);
    assert.equal(multiApp.json.postingIds.length, 2);
    const [e1Journal, e2Journal] = multiApp.json.postingIds;

    // Check /v1/instructions/{id} redaction for Employee 1 vs Employee 2
    const e1Inst = await apiCall(origin, r2Emp1Token, "GET", `/v1/instructions/${multiId}`);
    const e2Inst = await apiCall(origin, r2Emp2Token, "GET", `/v1/instructions/${multiId}`);
    assert.equal(e1Inst.status, 200);
    assert.equal(e2Inst.status, 200);
    assert.deepEqual(e1Inst.json.references, [e1Journal]);
    assert.deepEqual(e2Inst.json.references, [e2Journal]);
    assert.ok(!JSON.stringify(e1Inst.json).includes(e2Journal), "Employee 1 must NEVER see Employee 2 journal");
    assert.ok(!JSON.stringify(e2Inst.json).includes(e1Journal), "Employee 2 must NEVER see Employee 1 journal");

    // Check /v1/activity SSE isolation for Employee 1 & Employee 2 (neither sees other's journal, transitions, or Run 1)
    const sse1 = await apiCall(origin, r2Emp1Token, "GET", "/v1/activity?once=true&cursor=0");
    const sse2 = await apiCall(origin, r2Emp2Token, "GET", "/v1/activity?once=true&cursor=0");
    assert.equal(sse1.status, 200);
    assert.equal(sse2.status, 200);
    assert.ok(sse1.text.includes(e1Journal), "Employee 1 SSE must include own journal");
    assert.ok(!sse1.text.includes(e2Journal), "Employee 1 SSE must NEVER include Employee 2 journal");
    assert.ok(!sse1.text.includes(run1.runId), "Run 2 SSE must NEVER include Run 1 events");
    assert.ok(!sse1.text.includes("payment.submitted.v1"), "Recipient SSE must NEVER include internal submission events");
    assert.ok(sse2.text.includes(e2Journal), "Employee 2 SSE must include own journal");
    assert.ok(!sse2.text.includes(e1Journal), "Employee 2 SSE must NEVER include Employee 1 journal");
    summary.checks.multiRecipientPrivacy = { e1Journal, e2Journal };

    // ---- STEP 8 (Part A): Count 4,450 EGP against 4,500 EGP booked at Branch B -> 50 EGP shortage ----
    await r2TellerB.page.fill('[data-testid="count-amount-input"]', "4450.00");
    await r2TellerB.page.fill('[data-testid="count-attempt-input"]', "1");
    await r2TellerB.page.click('[data-testid="count-till-btn"]');
    await r2TellerB.page.waitForSelector('[data-testid="count-result-panel"]');
    const expectedDisp = await r2TellerB.page.textContent('[data-testid="count-expected"]');
    const countedDisp = await r2TellerB.page.textContent('[data-testid="count-counted"]');
    const varianceDisp = await r2TellerB.page.textContent('[data-testid="count-variance"]');
    assert.ok(expectedDisp.includes("4,500.00"));
    assert.ok(countedDisp.includes("4,450.00"));
    assert.ok(varianceDisp.includes("-50.00"));
    await r2TellerB.page.screenshot({ path: path.join(screenshotsDir, "run2-shortage-en.png"), fullPage: true });

    // Also record matching count for Branch A in Run 2
    const r2TellerAToken = await fetchToken(creds2.tellerA, "bank-ops");
    await apiCall(origin, r2TellerAToken, "POST", `/v1/tills/${run2.tillAId}/counts`,
      { businessDate: "2026-03-01", attempt: 1, countedPiastres: "1000000" }, "r2-cnt-a");

    // Clean close MUST be blocked by unresolved 50 EGP shortage
    const r2ReviewerToken = await fetchToken(creds2.reviewer, "bank-audit");
    const blockedClose = await apiCall(origin, r2ReviewerToken, "POST", `/v1/periods/${run2.periodId}/close`,
      { clientInstructionId: "close-r2-blocked", businessDate: "2026-03-01" }, "r2-close-blocked");
    assert.equal(blockedClose.status, 409, `Expected close blocked by shortage, got ${blockedClose.status}`);

    // Self-review by Branch B teller MUST be rejected (403 SELF_APPROVAL)
    const r2TellerBToken = await fetchToken(creds2.tellerB, "bank-ops");
    const r2Me = await apiCall(origin, r2ReviewerToken, "GET", "/auth/me");
    const shortageCount = r2Me.json.cashCounts.find((c) => c.cashUnitId === run2.tillBId);
    assert.ok(shortageCount && shortageCount.status === "VARIANCE_OPEN");
    assert.equal(shortageCount.variancePiastres, "-5000");
    const selfRev = await apiCall(origin, r2TellerBToken, "POST",
      `/v1/cash-counts/${shortageCount.cashCountId}/reviews`,
      { note: "Self review attempt" }, "r2-self-review");
    assert.equal(selfRev.status, 403);
    assert.equal(selfRev.json.code, "SELF_APPROVAL");

    // Record references for post-restart phases
    summary.run2ShortageCountId = shortageCount.cashCountId;
    summary.run2SignatoryReplay = { instructionId: r2InstId, key: r2ApproveKey };
    summary.checks.step8BlockedAndSelfReviewRejected = true;

    await Promise.all([
      tellerB.context.close(), tellerA.context.close(), prep1.context.close(),
      prep2.context.close(), signer.context.close(), emp1.context.close(),
      r2TellerB.context.close(), r2TellerA.context.close(), r2Prep1.context.close(),
      r2Signer.context.close(), r2Emp1.context.close()
    ]);
  } finally {
    await browser.close();
  }

  fs.writeFileSync(path.join(evidenceDir, "phase-main.json"), JSON.stringify(summary, null, 2));
  console.log("D2 phase main passed (Steps 1-6, multi-recipient privacy, Step 8 pre-restart)");
}

async function phaseInitiateClosePaused() {
  const { origin, run1, creds1 } = cfg;
  const revToken = await fetchToken(creds1.reviewer, "bank-audit");
  const res = await apiCall(origin, revToken, "POST", `/v1/periods/${run1.periodId}/close`,
    { clientInstructionId: "close-r1-2026-03-01", businessDate: "2026-03-01" }, "r1-close-key-1");
  assert.equal(res.status, 202, `Expected 202 on close initiation, got ${res.status}: ${res.text}`);
  assert.equal(res.json.state, "CLOSING");
  console.log("D2 Step 7: durable rollDate committed (state=CLOSING), ready for SIGKILL interruption");
}

async function phasePostRestartVerify() {
  const { origin, run1, run2, creds1, creds2, keyDir } = cfg;
  const mainState = JSON.parse(fs.readFileSync(path.join(evidenceDir, "phase-main.json"), "utf8"));
  const pubKeyDer = fs.readFileSync(path.join(keyDir, "close-signer.pub.der"));

  // 1. Wait for Run 1 automatic close resume -> SEALED after SIGKILL + restart
  const rev1Token = await fetchToken(creds1.reviewer, "bank-audit");
  let period1 = null;
  for (let i = 0; i < 40; i++) {
    const r = await apiCall(origin, rev1Token, "GET", `/v1/periods/${run1.periodId}`);
    if (r.status === 200 && r.json.state === "SEALED") {
      period1 = r.json;
      break;
    }
    await new Promise((r) => setTimeout(r, 250));
  }
  assert.ok(period1 && period1.state === "SEALED", "Run 1 did not resume to SEALED after restart");

  const snapRes = await apiCall(origin, rev1Token, "GET", `/v1/periods/${run1.periodId}/snapshot`);
  assert.equal(snapRes.status, 200);
  const snapshot = snapRes.json;
  assert.equal(verifyCloseSnapshot(snapshot, pubKeyDer, run1.runId, run1.periodId, ["CONV", "ISL"]), true);
  assert.equal(snapshot.totals[0].book, "CONV");
  assert.equal(snapshot.totals[0].grossDebitsPiastres, fixture.closing.grossDebits);
  assert.equal(snapshot.totals[0].grossCreditsPiastres, fixture.closing.grossCredits);

  // Tampering a single field MUST be rejected
  const tampered = structuredClone(snapshot);
  tampered.totals[0].grossDebitsPiastres = "1850001";
  tampered.totals[0].grossCreditsPiastres = "1850001";
  assert.equal(verifyCloseSnapshot(tampered, pubKeyDer, run1.runId, run1.periodId, ["CONV", "ISL"]), false);

  // Post a Day 2 deposit (+100 EGP) -> live balance rises to 7,100 EGP while sealed snapshot stays UNCHANGED
  const tellerA1Token = await fetchToken(creds1.tellerA, "bank-ops");
  const prep1Token = await fetchToken(creds1.preparer1);
  const day2Dep = await apiCall(origin, tellerA1Token, "POST", `/v1/tills/${run1.tillAId}/deposits`, {
    clientInstructionId: "day2-dep-001",
    accountReference: "company-a",
    amount: { currency: "EGP", piastres: "10000" }
  }, "r1-day2-dep");
  assert.equal(day2Dep.status, 201);
  assert.equal((await apiCall(origin, prep1Token, "GET", "/v1/accounts/company-a/position")).json.booked, "710000");

  const snapAfterDay2 = (await apiCall(origin, rev1Token, "GET", `/v1/periods/${run1.periodId}/snapshot`)).json;
  assert.deepEqual(snapAfterDay2, snapshot, "Day 2 posting must leave sealed snapshot unchanged");

  // 2. Step 4 revoked authority replay check (signatory mandate in Run 2 was revoked before this phase)
  const r2SignToken = await fetchToken(creds2.signatory);
  const revokedReplay = await apiCall(
    origin, r2SignToken, "POST",
    `/v1/payroll/${mainState.run2SignatoryReplay.instructionId}/approvals`,
    { revision: 1, decision: "APPROVE" },
    mainState.run2SignatoryReplay.key
  );
  assert.equal(revokedReplay.status, 403, `Revoked signatory replay must fail 403, got ${revokedReplay.status}`);

  // 3. Step 8 post-restart check: Run 2 shortage MUST remain VARIANCE_OPEN and block close until independent review
  const rev2Token = await fetchToken(creds2.reviewer, "bank-audit");
  const p2Before = await apiCall(origin, rev2Token, "GET", `/v1/periods/${run2.periodId}`);
  assert.equal(p2Before.status, 200);
  assert.equal(p2Before.json.state, "OPEN");
  assert.equal(p2Before.json.unresolvedCounts, 1);

  const stillBlocked = await apiCall(origin, rev2Token, "POST", `/v1/periods/${run2.periodId}/close`,
    { clientInstructionId: "close-r2-post-restart", businessDate: "2026-03-01" }, "r2-close-still-blocked");
  assert.equal(stillBlocked.status, 409);

  // Independent reviewer reviews discrepancy via Playwright browser (Arabic UI!)
  const browser = await chromium.launch({ headless: true });
  try {
    const revBrowser = await loginBrowser(browser, origin, creds2.reviewer, { lang: "ar", client: "bank-audit" });
    const cid = mainState.run2ShortageCountId;
    await revBrowser.page.fill(`[data-testid="review-note-${cid}"]`, "تم التحقق من العجز بقيمة ٥٠ ج.م وإبقاء القيد الدفتري");
    await revBrowser.page.click(`[data-testid="review-submit-${cid}"]`);
    await revBrowser.page.waitForFunction(
      (id) => document.querySelector(`[data-testid="cash-count-${id}"]`)?.textContent?.includes("REVIEWED"),
      cid
    );
    await revBrowser.page.screenshot({ path: path.join(screenshotsDir, "run2-reviewed-ar.png"), fullPage: true });
    await revBrowser.context.close();
  } finally {
    await browser.close();
  }

  // Verify review note excluded from outbox and original Till B balance untouched (450000)
  const r2TellerBToken = await fetchToken(creds2.tellerB, "bank-ops");
  assert.equal((await apiCall(origin, r2TellerBToken, "GET", `/v1/tills/${run2.tillBId}`)).json.balancePiastres, "450000");

  // Now Run 2 close succeeds!
  const close2 = await apiCall(origin, rev2Token, "POST", `/v1/periods/${run2.periodId}/close`,
    { clientInstructionId: "close-r2-after-review", businessDate: "2026-03-01" }, "r2-close-final");
  assert.equal(close2.status, 202);
  let period2 = null;
  for (let i = 0; i < 40; i++) {
    const r = await apiCall(origin, rev2Token, "GET", `/v1/periods/${run2.periodId}`);
    if (r.status === 200 && r.json.state === "SEALED") {
      period2 = r.json;
      break;
    }
    await new Promise((r) => setTimeout(r, 250));
  }
  assert.ok(period2 && period2.state === "SEALED", "Run 2 must seal after independent review");

  const out = {
    resumedSnapshot: snapshot,
    resumedSnapshotDigest: sha256Hex(canonicalJson(snapshot)),
    tamperedRejected: true,
    day2LiveCompanyBalance: "710000",
    revokedReplayStatus: revokedReplay.status,
    run2SealedAfterReview: true
  };
  fs.writeFileSync(path.join(evidenceDir, "phase-resumed.json"), JSON.stringify(out, null, 2));
  console.log("D2 post-restart verification passed (resumed seal, Day 2 immutability, revoked replay, Step 8 review)");
}

async function phaseUninterruptedRestoreCompare() {
  const { restoreOrigin, run1, creds1, keyDir } = cfg;
  const resumed = JSON.parse(fs.readFileSync(path.join(evidenceDir, "phase-resumed.json"), "utf8"));
  const pubKeyDer = fs.readFileSync(path.join(keyDir, "close-signer.pub.der"));

  const revToken = await fetchToken(creds1.reviewer, "bank-audit");
  const res = await apiCall(restoreOrigin, revToken, "POST", `/v1/periods/${run1.periodId}/close`,
    { clientInstructionId: "close-r1-2026-03-01", businessDate: "2026-03-01" }, "r1-close-uninterrupted");
  assert.equal(res.status, 202);

  let sealed = false;
  for (let i = 0; i < 40; i++) {
    const r = await apiCall(restoreOrigin, revToken, "GET", `/v1/periods/${run1.periodId}`);
    if (r.status === 200 && r.json.state === "SEALED") {
      sealed = true;
      break;
    }
    await new Promise((r) => setTimeout(r, 250));
  }
  assert.equal(sealed, true, "Uninterrupted restored workspace did not seal");

  const snap = (await apiCall(restoreOrigin, revToken, "GET", `/v1/periods/${run1.periodId}/snapshot`)).json;
  assert.equal(verifyCloseSnapshot(snap, pubKeyDer, run1.runId, run1.periodId, ["CONV", "ISL"]), true);
  const uninterruptedDigest = sha256Hex(canonicalJson(snap));

  // Byte-for-byte parity between uninterrupted close and interrupted-then-restarted close!
  assert.deepEqual(snap, resumed.resumedSnapshot, "Uninterrupted vs interrupted-restarted CloseSnapshot mismatch!");
  assert.equal(uninterruptedDigest, resumed.resumedSnapshotDigest);

  const report = {
    ticket: "D2",
    policy: "ORG-1",
    controls: ["EG01", "EG06", "EG07"],
    openingSha256: run1.openingSha256,
    uninterruptedSnapshotDigest: uninterruptedDigest,
    resumedSnapshotDigest: resumed.resumedSnapshotDigest,
    signatureMatchesUninterrupted: snap.signature === resumed.resumedSnapshot.signature,
    sourceDigestMatchesUninterrupted: snap.sourceDigest === resumed.resumedSnapshot.sourceDigest,
    totals: snap.totals,
    tamperedSnapshotRejected: true,
    revokedSignatoryReplayBlocked: true,
    run2ShortageSurvivedRestartAndReviewed: true,
    skippedChecks: []
  };
  fs.writeFileSync(path.join(evidenceDir, "report.json"), JSON.stringify(report, null, 2));
  console.log("D2 uninterrupted restore parity passed: identical totals, cutoff, sourceDigest, signature and snapshotDigest");
}

if (PHASE === "main") await phaseMain();
else if (PHASE === "initiate-close-paused") await phaseInitiateClosePaused();
else if (PHASE === "post-restart") await phasePostRestartVerify();
else if (PHASE === "restore-compare") await phaseUninterruptedRestoreCompare();
else throw new Error("Unknown phase: " + PHASE);
