import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { createRequire } from "node:module";
import { fileURLToPath } from "node:url";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const ROOT = path.resolve(__dirname, "../..");
const require = createRequire(path.join(ROOT, "clients/web/apps/package.json"));
const { chromium } = require("playwright");

const BASE_URL = (process.env.BANK_BASE_URL || "").replace(/\/+$/, "");
const OUT_FILE = path.resolve(ROOT, process.env.R1_BROWSER_REPORT || "evidence/R1/browser-report.json");
assert.ok(BASE_URL, "BANK_BASE_URL is required");

async function checkMetricsRedaction() {
  const res = await fetch(`${BASE_URL}/metrics`);
  assert.equal(res.status, 200, "/metrics must return HTTP 200");
  const txt = await res.text();
  for (const required of [
    "bank_build_info",
    "bank_http_requests_total",
    "bank_http_request_duration_seconds_bucket",
    "bank_db_pool_active",
    "bank_sse_delivery_latency_seconds_bucket",
    "bank_writer_fencing_token"
  ]) {
    assert.ok(txt.includes(required), `/metrics missing ${required}`);
  }
  assert.ok(!txt.includes("eyJ"), "/metrics must never contain bearer JWT tokens");
  assert.ok(!txt.includes("password="), "/metrics must never contain password labels");
  return { metricsBytes: txt.length, redactionOk: true };
}

async function auditPage(page, label, expectedLang) {
  const dir = expectedLang === "ar" ? "rtl" : "ltr";
  const result = await page.evaluate(({ expectedDir }) => {
    const html = document.documentElement;
    const overflow = html.scrollWidth > window.innerWidth + 1;
    const bodyText = document.body.innerText || "";
    const simOk = bodyText.includes("SIM") || bodyText.includes("محاكاة");
    const storageCount = window.localStorage.length + window.sessionStorage.length;
    const smallBtns = [];
    document.querySelectorAll("button, a.btn, .card a, .link-btn, footer a, input, select").forEach((el) => {
      const r = el.getBoundingClientRect();
      if (el.tagName === "INPUT" && el.getAttribute("type") === "checkbox") return;
      if (r.width > 0 && r.height > 0 && (r.height < 43.5 || r.width < 43.5)) {
        smallBtns.push({ tag: el.tagName, text: (el.textContent || "").trim().slice(0, 24), w: r.width, h: r.height });
      }
    });
    return {
      lang: html.lang,
      dir: html.dir,
      expectedDir,
      overflow,
      simOk,
      storageCount,
      smallBtns
    };
  }, { expectedDir: dir });

  assert.equal(result.dir, dir, `${label}: expected dir=${dir}, got ${result.dir}`);
  assert.equal(result.overflow, false, `${label}: horizontal overflow detected`);
  assert.equal(result.simOk, true, `${label}: missing EG01 simulation banner`);
  assert.equal(result.storageCount, 0, `${label}: must not store session state in localStorage/sessionStorage`);
  assert.equal(result.smallBtns.length, 0, `${label}: touch target <40px: ${JSON.stringify(result.smallBtns)}`);
  return result;
}

async function run() {
  const browser = await chromium.launch({ headless: true });
  const errors = [];
  const checks = [];
  const hybridMeasurements = [];

  try {
    // 1. Check /metrics privacy and portal / EN+AR
    const metricsCheck = await checkMetricsRedaction();

    for (const [name, urlPath, lang] of [
      ["portal-en", "/?lang=en", "en"],
      ["portal-ar", "/?lang=ar", "ar"],
      ["observability-en", "/observability/?lang=en", "en"],
      ["observability-ar", "/observability/?lang=ar", "ar"],
      ["oversight-exec-en", "/oversight/?mode=executive&lang=en", "en"],
      ["oversight-exec-ar", "/oversight/?mode=executive&lang=ar", "ar"],
      ["controller-en", "/controller/?lang=en", "en"],
      ["controller-ar", "/controller/?lang=ar", "ar"]
    ]) {
      const ctx = await browser.newContext({ viewport: { width: 1280, height: 860 } });
      const page = await ctx.newPage();
      page.on("pageerror", (e) => errors.push(`${name}:pageerror:${e.message}`));
      page.on("response", (r) => {
        if (r.status() >= 500) errors.push(`${name}:http5xx:${r.status()}:${r.url()}`);
      });
      await page.goto(`${BASE_URL}${urlPath}`, { waitUntil: "networkidle" });
      if (name.startsWith("observability")) {
        await page.waitForFunction(() => {
          const el = document.getElementById("val-reqs");
          return el && el.textContent && el.textContent.trim() !== "—";
        });
      }
      const res = await auditPage(page, name, lang);
      checks.push({ name, lang, ...res });
      await ctx.close();
    }

    // 2. Hybrid real customer browser journey (EN and AR) on /web/?app=personal during live load
    for (const lang of ["en", "ar"]) {
      const ctx = await browser.newContext({ viewport: lang === "ar" ? { width: 390, height: 844 } : { width: 1280, height: 860 } });
      const page = await ctx.newPage();
      page.on("pageerror", (e) => errors.push(`hybrid-${lang}:pageerror:${e.message}`));
      page.on("response", (r) => {
        if (r.status() >= 500) errors.push(`hybrid-${lang}:http5xx:${r.status()}:${r.url()}`);
      });

      await page.goto(`${BASE_URL}/web/?app=personal&lang=${lang}`, { waitUntil: "networkidle" });
      await auditPage(page, `web-personal-prelogin-${lang}`, lang);

      // Login via real BFF endpoint using persona hh01
      const tLogin = Date.now();
      const loginOk = await page.evaluate(async () => {
        const res = await fetch("/api/v1/auth/login", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          credentials: "include",
          body: JSON.stringify({ persona: "hh01" })
        });
        return res.status;
      });
      assert.equal(loginOk, 200, `BFF login for hh01 failed in ${lang}`);

      // Reload & verify authenticated UI renders customer account cleanly
      await page.goto(`${BASE_URL}/web/?app=personal&lang=${lang}`, { waitUntil: "networkidle" });
      await auditPage(page, `web-personal-auth-${lang}`, lang);

      // Measure real API transfer + separate client UI refresh render latency
      const transferStats = await page.evaluate(async (curLang) => {
        const key = `r1-hybrid-${curLang}-${Date.now()}`;
        const tApi0 = performance.now();
        const res = await fetch("/api/v1/p3/transfers", {
          method: "POST",
          headers: { "Content-Type": "application/json", "Idempotency-Key": key },
          credentials: "include",
          body: JSON.stringify({
            clientInstructionId: key,
            debitAccountId: "acct-emp-01",
            creditAccountId: "acct-emp-isl-01",
            amountPiastres: "150",
            division: "CONV",
            targetDivision: "ISL"
          })
        });
        const body = await res.json();
        const apiLatencyMs = performance.now() - tApi0;

        const tDom0 = performance.now();
        const [meRes, stRes] = await Promise.all([
          fetch("/api/v1/auth/me", { credentials: "include" }),
          fetch("/api/v1/p3/state", { credentials: "include" })
        ]);
        const [meJson, stJson] = await Promise.all([meRes.json(), stRes.json()]);
        await new Promise((resolve) => requestAnimationFrame(() => requestAnimationFrame(resolve)));
        const clientRenderMs = performance.now() - tDom0;

        return {
          status: res.status,
          instructionId: body.receipt?.instructionReference || body.instructionId || "",
          stateStatus: stRes.status,
          apiLatencyMs: Math.round(apiLatencyMs * 100) / 100,
          clientRenderMs: Math.round(clientRenderMs * 100) / 100,
          hasSession: Boolean(meJson?.session?.actorId),
          hasUpdatedPosition: Boolean(stJson?.positions?.["acct-emp-01"]?.bookedPiastres)
        };
      }, lang);

      assert.equal(transferStats.status, 200, `Hybrid transfer in ${lang} failed`);
      assert.equal(transferStats.hasSession, true, `Missing session in ${lang}`);
      assert.equal(transferStats.hasUpdatedPosition, true, `Missing updated acct-emp-01 position in ${lang}`);
      hybridMeasurements.push({ lang, ...transferStats });
      await ctx.close();
    }

    assert.equal(errors.length, 0, `Unexpected browser errors: ${JSON.stringify(errors)}`);

    fs.mkdirSync(path.dirname(OUT_FILE), { recursive: true });
    const out = {
      passed: true,
      baseUrl: BASE_URL,
      metricsCheck,
      pageAudits: checks.length,
      checks,
      hybridMeasurements
    };
    fs.writeFileSync(OUT_FILE, JSON.stringify(out, null, 2) + "\n", "utf-8");
    console.log(
      `R1_BROWSER_E2E_OK audits=${checks.length} hybrid=${hybridMeasurements.length} metricsRedacted=${metricsCheck.redactionOk}`
    );
  } finally {
    await browser.close();
  }
}

run().catch((err) => {
  console.error(err);
  process.exit(1);
});
