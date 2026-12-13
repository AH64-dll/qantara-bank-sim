import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import fs from "node:fs";
import http from "node:http";
import path from "node:path";
import { chromium } from "playwright";

const SHARED_ROOT = path.resolve(import.meta.dirname, "..");
const DESIGN_TOKENS = JSON.parse(
  fs.readFileSync(path.resolve(SHARED_ROOT, "../../design/tokens.json"), "utf8")
);
const EXPECTED_LARGE_SCALE = Number(DESIGN_TOKENS.typography.largeScaleMultiplier);
const A4_PRINTABLE_WIDTH_PX = 688;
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
  const report = await page.evaluate(() => {
    const clientWidth = document.documentElement.clientWidth;
    const docOverflowX = getComputedStyle(document.documentElement).overflowX;
    const bodyOverflowX = getComputedStyle(document.body).overflowX;
    const scrollWidth = document.documentElement.scrollWidth;
    const bodyScrollWidth = document.body.scrollWidth;
    const offenders = [];
    const selector = [
      ".card",
      ".receipt-card",
      ".alert",
      ".env-banner",
      ".app-header",
      ".shell-nav",
      ".table-wrap",
      ".metric-box",
      ".kv-item",
      ".timeline__step",
      ".status-badge"
    ].join(", ");

    for (const el of document.querySelectorAll(selector)) {
      if (el.closest(".table-wrap") && !el.classList.contains("table-wrap")) {
        continue;
      }
      const rect = el.getBoundingClientRect();
      if (rect.width === 0 && rect.height === 0) continue;
      if (rect.left < -1 || rect.right > clientWidth + 1) {
        offenders.push({
          className: el.className,
          testId: el.getAttribute("data-testid"),
          left: Math.round(rect.left * 10) / 10,
          right: Math.round(rect.right * 10) / 10,
          width: Math.round(rect.width * 10) / 10
        });
      }
    }

    return {
      clientWidth,
      docOverflowX,
      bodyOverflowX,
      scrollWidth,
      bodyScrollWidth,
      offenders
    };
  });

  assert.notEqual(
    report.docOverflowX,
    "clip",
    `html overflow-x: clip must not mask overflow in ${label}`
  );
  assert.notEqual(
    report.bodyOverflowX,
    "clip",
    `body overflow-x: clip must not mask overflow in ${label}`
  );
  assert.ok(
    report.scrollWidth <= report.clientWidth + 1,
    `Document horizontal overflow in ${label}: scrollWidth=${report.scrollWidth} > clientWidth=${report.clientWidth}`
  );
  assert.ok(
    report.bodyScrollWidth <= report.clientWidth + 1,
    `Body horizontal overflow in ${label}: bodyScrollWidth=${report.bodyScrollWidth} > clientWidth=${report.clientWidth}`
  );
  assert.deepEqual(
    report.offenders,
    [],
    `Element bounds overflowed viewport (${report.clientWidth}px) in ${label}: ${JSON.stringify(report.offenders.slice(0, 5))}`
  );
}

async function assertLargeTextScale(page, label, baseFontSizePx) {
  const scaleInfo = await page.evaluate(() => {
    const cs = getComputedStyle(document.documentElement);
    return {
      datasetScale: document.documentElement.dataset.textScale,
      fontSizePx: parseFloat(cs.fontSize),
      cssVarScale: cs.getPropertyValue("--text-scale").trim()
    };
  });
  assert.equal(scaleInfo.datasetScale, "large", `Expected large text scale in ${label}`);
  assert.equal(
    Number(scaleInfo.cssVarScale),
    EXPECTED_LARGE_SCALE,
    `Expected --text-scale=${EXPECTED_LARGE_SCALE} in ${label}, got ${scaleInfo.cssVarScale}`
  );
  const actualRatio = scaleInfo.fontSizePx / baseFontSizePx;
  assert.ok(
    Math.abs(actualRatio - EXPECTED_LARGE_SCALE) <= 0.02,
    `Expected root font-size multiplier ${EXPECTED_LARGE_SCALE} in ${label}, got ${actualRatio.toFixed(3)} (${scaleInfo.fontSizePx}px / ${baseFontSizePx}px)`
  );
}

async function assertA4PrintLayout(page, { locale, label, pdfPath }) {
  const expectedTotal = locale === "ar" ? "١٧٬٦٨٤٫٥٠" : "17,684.50";
  const expectedCurrency = locale === "ar" ? "ج.م" : "EGP";
  const expectedInsolvency = locale === "ar" ? "-٢٬٠٠٠٫٠٠" : "-2,000.00";
  const expectedShortage = locale === "ar" ? "-٥٠٫٠٠" : "-50.00";

  const audit = await page.evaluate(() => {
    const vw = document.documentElement.clientWidth;
    const docScrollWidth = document.documentElement.scrollWidth;
    const bodyScrollWidth = document.body.scrollWidth;

    const cardOffenders = [];
    for (const card of document.querySelectorAll(".card, .receipt-card, .env-banner, .app-header")) {
      const r = card.getBoundingClientRect();
      if (r.width === 0 && r.height === 0) continue;
      if (r.left < -1 || r.right > vw + 1) {
        cardOffenders.push({
          className: card.className,
          testId: card.getAttribute("data-testid"),
          left: Math.round(r.left * 10) / 10,
          right: Math.round(r.right * 10) / 10
        });
      }
    }

    const tables = [...document.querySelectorAll(".table-wrap")].map((wrap, index) => {
      const wrapRect = wrap.getBoundingClientRect();
      const table = wrap.querySelector("table");
      const tableRect = table ? table.getBoundingClientRect() : null;
      const clippedCells = [];
      for (const cell of wrap.querySelectorAll("th, td")) {
        const cr = cell.getBoundingClientRect();
        if (
          cr.width <= 0 ||
          cr.left < wrapRect.left - 1 ||
          cr.right > wrapRect.right + 1 ||
          cr.left < -1 ||
          cr.right > vw + 1
        ) {
          clippedCells.push({
            text: cell.textContent?.trim(),
            left: Math.round(cr.left * 10) / 10,
            right: Math.round(cr.right * 10) / 10
          });
        }
      }
      return {
        index,
        headerCount: wrap.querySelectorAll("thead th").length,
        wrapLeft: Math.round(wrapRect.left * 10) / 10,
        wrapRight: Math.round(wrapRect.right * 10) / 10,
        wrapScrollWidth: wrap.scrollWidth,
        wrapClientWidth: wrap.clientWidth,
        tableLeft: tableRect ? Math.round(tableRect.left * 10) / 10 : null,
        tableRight: tableRect ? Math.round(tableRect.right * 10) / 10 : null,
        clippedCells
      };
    });

    const totalCell = document.querySelector('[data-testid="e12-ops-table-total"]');
    const totalWrap = totalCell?.closest(".table-wrap");
    const totalWrapRect = totalWrap?.getBoundingClientRect();
    const totalRect = totalCell?.getBoundingClientRect();
    const totalBdiRect = totalCell?.querySelector("bdi")?.getBoundingClientRect();
    const totalCurrRect = totalCell?.querySelector(".money-text__currency")?.getBoundingClientRect();

    const inspectNegative = (selector) => {
      const bdi = document.querySelector(selector);
      if (!bdi || !bdi.firstChild) {
        return { selector, missing: true };
      }
      const container = bdi.closest(".table-wrap") || bdi.closest(".card");
      const containerRect = container.getBoundingClientRect();
      const moneyEl = bdi.closest(".money-text") || bdi;
      const moneyRect = moneyEl.getBoundingClientRect();
      const bdiRect = bdi.getBoundingClientRect();
      const range = document.createRange();
      range.setStart(bdi.firstChild, 0);
      range.setEnd(bdi.firstChild, 1);
      const minusRect = range.getBoundingClientRect();
      const text = (bdi.textContent || "").trim();
      return {
        selector,
        missing: false,
        text,
        firstChar: text[0] || "",
        minusWidth: Math.round(minusRect.width * 10) / 10,
        minusLeft: Math.round(minusRect.left * 10) / 10,
        minusRight: Math.round(minusRect.right * 10) / 10,
        bdiLeft: Math.round(bdiRect.left * 10) / 10,
        bdiRight: Math.round(bdiRect.right * 10) / 10,
        moneyLeft: Math.round(moneyRect.left * 10) / 10,
        moneyRight: Math.round(moneyRect.right * 10) / 10,
        containerLeft: Math.round(containerRect.left * 10) / 10,
        containerRight: Math.round(containerRect.right * 10) / 10,
        minusWithinContainer:
          minusRect.width > 0 &&
          minusRect.left >= containerRect.left - 0.5 &&
          minusRect.right <= containerRect.right + 0.5 &&
          minusRect.left >= 0 &&
          minusRect.right <= vw,
        moneyWithinContainer:
          moneyRect.width > 0 &&
          moneyRect.left >= containerRect.left - 0.5 &&
          moneyRect.right <= containerRect.right + 0.5 &&
          moneyRect.left >= 0 &&
          moneyRect.right <= vw
      };
    };

    return {
      vw,
      docScrollWidth,
      bodyScrollWidth,
      cardOffenders,
      tables,
      total: totalCell && totalWrapRect && totalRect && totalBdiRect && totalCurrRect
        ? {
            text: totalCell.textContent?.trim() || "",
            withinWrap:
              totalRect.left >= totalWrapRect.left - 1 &&
              totalRect.right <= totalWrapRect.right + 1 &&
              totalBdiRect.left >= totalWrapRect.left - 0.5 &&
              totalBdiRect.right <= totalWrapRect.right + 0.5 &&
              totalCurrRect.left >= totalWrapRect.left - 0.5 &&
              totalCurrRect.right <= totalWrapRect.right + 0.5 &&
              totalRect.left >= 0 &&
              totalRect.right <= vw
          }
        : null,
      negatives: [
        inspectNegative('[data-row-id="post-27"] .ops-table__num bdi'),
        inspectNegative('[data-row-id="post-26"] .ops-table__num bdi'),
        inspectNegative('[data-testid="e12-negative-equity-available"] bdi')
      ]
    };
  });

  assert.ok(
    audit.docScrollWidth <= audit.vw + 1 && audit.bodyScrollWidth <= audit.vw + 1,
    `A4 print horizontal overflow in ${label}: vw=${audit.vw}, doc=${audit.docScrollWidth}, body=${audit.bodyScrollWidth}`
  );
  assert.deepEqual(
    audit.cardOffenders,
    [],
    `A4 print card bounds overflow in ${label}: ${JSON.stringify(audit.cardOffenders)}`
  );
  assert.ok(audit.tables.length >= 2, `Expected at least 2 printable tables in ${label}`);
  assert.equal(audit.tables[0].headerCount, 6, `Expected 6 columns in operations table (${label})`);

  for (const tbl of audit.tables) {
    assert.ok(
      tbl.wrapScrollWidth <= tbl.wrapClientWidth + 1,
      `A4 print .table-wrap[${tbl.index}] clipped horizontally in ${label}: scrollWidth=${tbl.wrapScrollWidth} > clientWidth=${tbl.wrapClientWidth}`
    );
    assert.ok(
      tbl.wrapLeft >= -1 && tbl.wrapRight <= audit.vw + 1,
      `A4 print .table-wrap[${tbl.index}] outside viewport in ${label}: [${tbl.wrapLeft}, ${tbl.wrapRight}] vs ${audit.vw}`
    );
    assert.ok(
      tbl.tableLeft !== null &&
        tbl.tableRight !== null &&
        tbl.tableLeft >= tbl.wrapLeft - 1 &&
        tbl.tableRight <= tbl.wrapRight + 1,
      `A4 print table[${tbl.index}] exceeds .table-wrap in ${label}: table=[${tbl.tableLeft}, ${tbl.tableRight}] wrap=[${tbl.wrapLeft}, ${tbl.wrapRight}]`
    );
    assert.deepEqual(
      tbl.clippedCells,
      [],
      `A4 print clipped table cells in ${label} table[${tbl.index}]: ${JSON.stringify(tbl.clippedCells.slice(0, 5))}`
    );
  }

  assert.ok(audit.total, `Missing operations table total in ${label}`);
  assert.ok(
    audit.total.text.includes(expectedTotal) && audit.total.text.includes(expectedCurrency),
    `Unexpected total text in ${label}: ${audit.total.text}`
  );
  assert.equal(
    audit.total.withinWrap,
    true,
    `A4 print total cell clipped in ${label}: ${JSON.stringify(audit.total)}`
  );

  const expectedNegValues = [expectedInsolvency, expectedShortage, expectedInsolvency];
  audit.negatives.forEach((neg, idx) => {
    assert.equal(neg.missing, false, `Missing negative amount ${neg.selector} in ${label}`);
    assert.equal(
      neg.text,
      expectedNegValues[idx],
      `Unexpected negative amount text for ${neg.selector} in ${label}: ${neg.text}`
    );
    assert.equal(neg.firstChar, "-", `Expected leading minus sign for ${neg.selector} in ${label}`);
    assert.equal(
      neg.minusWithinContainer,
      true,
      `A4 print minus sign clipped for ${neg.selector} in ${label}: ${JSON.stringify(neg)}`
    );
    assert.equal(
      neg.moneyWithinContainer,
      true,
      `A4 print negative amount clipped for ${neg.selector} in ${label}: ${JSON.stringify(neg)}`
    );
  });

  if (pdfPath) {
    const pdfBuf = fs.readFileSync(pdfPath);
    assert.ok(pdfBuf.subarray(0, 5).toString("ascii") === "%PDF-", `Invalid PDF header at ${pdfPath}`);
    assert.ok(pdfBuf.length > 10_000, `Unexpectedly small PDF at ${pdfPath}: ${pdfBuf.length} bytes`);
    const bboxRes = spawnSync("pdftotext", ["-bbox", pdfPath, "-"], { encoding: "utf8" });
    assert.equal(bboxRes.status, 0, bboxRes.error?.message ?? bboxRes.stderr);
    {
      const xml = bboxRes.stdout;
      const pages = [...xml.matchAll(/<page width="([0-9.]+)" height="([0-9.]+)">([\s\S]*?)<\/page>/g)].map(
        (m) => ({
          width: parseFloat(m[1]),
          height: parseFloat(m[2]),
          words: [...m[3].matchAll(/<word xMin="([0-9.-]+)" yMin="([0-9.-]+)" xMax="([0-9.-]+)" yMax="([0-9.-]+)">([\s\S]*?)<\/word>/g)].map(
            (w) => ({
              xMin: parseFloat(w[1]),
              yMin: parseFloat(w[2]),
              xMax: parseFloat(w[3]),
              yMax: parseFloat(w[4]),
              text: w[5]
            })
          )
        })
      );
      assert.ok(pages.length >= 1, `No pages extracted from ${path.basename(pdfPath)}`);
      const allWords = pages.flatMap((p) => p.words.map((w) => ({ ...w, pageWidth: p.width })));
      for (const [index, page] of pages.entries()) {
        const header = page.words.filter((word) => word.yMax < 34).map((word) => word.text).join(" ");
        assert.ok(header.includes("SIM-CAIRO-01") && header.includes("EG01"),
          `PDF ${path.basename(pdfPath)} page ${index + 1} missing simulation header: ${header}`);
      }
      const totalWord = allWords.find((w) => w.text.includes(expectedTotal));
      assert.ok(
        totalWord && totalWord.xMin >= 0 && totalWord.xMax <= totalWord.pageWidth,
        `PDF ${path.basename(pdfPath)} missing or out-of-bounds total ${expectedTotal}: ${JSON.stringify(totalWord)}`
      );

      // Verify the operations table page (the page containing the visible total) also renders the insolvency negative amount with its minus sign
      const tablePage = pages.find((p) => p.words.some((w) => w.text.includes(expectedTotal)));
      assert.ok(tablePage, `PDF ${path.basename(pdfPath)} missing operations table page`);
      const unsignedInsolvency = expectedInsolvency.slice(1);
      const hasTableMinusInsolvency = tablePage.words.some((w, idx) => {
        if (w.xMin < 0 || w.xMax > tablePage.width) return false;
        if (w.text.includes(expectedInsolvency) || w.text.includes(`${unsignedInsolvency}-`)) {
          return true;
        }
        if (w.text.includes(unsignedInsolvency)) {
          const nearbyMinus = tablePage.words.find(
            (other, oIdx) =>
              oIdx !== idx &&
              other.text === "-" &&
              Math.abs(other.yMin - w.yMin) < 8 &&
              other.xMin >= 0 &&
              other.xMax <= tablePage.width &&
              Math.abs(other.xMax - w.xMin) < 10
          );
          return Boolean(nearbyMinus);
        }
        return false;
      });
      assert.equal(
        hasTableMinusInsolvency,
        true,
        `PDF ${path.basename(pdfPath)} operations table page missing unclipped minus sign on insolvency row (${expectedInsolvency})`
      );
    }
  }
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

    const baseRootFontSizePx = await page.evaluate(() =>
      parseFloat(getComputedStyle(document.documentElement).fontSize)
    );
    await page.getByTestId("text-scale-toggle").click();
    await assertLargeTextScale(page, "gallery-large-text-ar", baseRootFontSizePx);
    await assertNoHorizontalOverflow(page, "gallery-large-text-ar");
    await page.getByTestId("text-scale-toggle").click();
    recordCheck("design-states-ltr-rtl-and-large-text", {
      statesVerified: 6,
      timelineStatesVerified: 6,
      bdiIsolationDir: bdiTag,
      largeScaleMultiplier: EXPECTED_LARGE_SCALE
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

    assert.equal(await page.getByTestId("approve-btn").isDisabled(), true);
    // A changed draft cannot replace the amount under review.
    await page.getByTestId("load-sample-en").click();
    assert.equal(await page.getByTestId("approve-btn").isDisabled(), true);
    assert.equal(await page.getByTestId("review-amount").getAttribute("data-piastres"), "300000");
    await page.getByTestId("load-sample-3000").click();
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
      "300000"
    );
    assert.equal((await page.getByTestId("submissions-count").textContent())?.trim(), "1");
    const liveAnnouncement = (await page.getByTestId("live-announcer").textContent())?.trim() ?? "";
    assert.ok(liveAnnouncement.length > 0, "Expected screen reader live announcement on locale switch");
    recordCheck("mid-review-locale-switch-preserves-focus-reference-amount", {
      activeElementId: "reviewer-decision-note",
      clientInstructionId: "corp-payroll-007",
      normalizedPiastres: "300000",
      submissionsSent: 1
    });

    await page.evaluate(() => window.dispatchEvent(new KeyboardEvent("keydown", {
      altKey: true, code: "KeyL", key: "م"
    })));
    await page.waitForFunction(() => document.documentElement.dir === "ltr");
    await page.getByTestId("locale-toggle").click();
    assert.equal(await page.evaluate(() => document.activeElement?.id), "reviewer-decision-note");
    assert.equal(await page.evaluate(() => document.documentElement.dir), "rtl");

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
    assert.match(await page.getByTestId("catalog-recovery-box").innerText(), /v1\.0\.0/);
    await page.getByTestId("restore-catalog").click();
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
    async function assertDecisionLocked(status) {
      assert.equal(await page.getByTestId("approval-status-badge").getAttribute("data-status"), status);
      for (const id of ["c02-amount", "load-sample-en", "c02-disconnect-btn", "bump-revision", "approve-btn", "reject-btn"]) {
        assert.ok(await page.getByTestId(id).isDisabled(), id + " enabled after " + status);
      }
      assert.ok(await page.locator("#reviewer-decision-note").isDisabled());
    }
    await assertDecisionLocked("POSTED");
    await page.goto(`${baseUrl}/?view=c02&lang=en`, { waitUntil: "networkidle" });
    await page.getByTestId("switch-to-signatory").click();
    await page.getByTestId("reject-btn").click();
    await assertDecisionLocked("REJECTED");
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

    // Printed statement & EG01 simulation banner visibility under @media print at A4 width
    await page.setViewportSize({ width: A4_PRINTABLE_WIDTH_PX, height: 1000 });
    await page.emulateMedia({ media: "print" });
    const envBannerVisibleInPrintEn = await page.getByTestId("environment-banner").isVisible();
    const navHiddenInPrintEn = await page.locator(".shell-nav").isHidden();
    assert.equal(envBannerVisibleInPrintEn, true, "EG01 environment banner MUST stay visible in print media");
    assert.equal(navHiddenInPrintEn, true, "Navigation shell should be hidden in print media");
    const statementEnPdfPath = path.join(PRINT_DIR, "statement-en.pdf");
    await page.screenshot({ path: path.join(PRINT_DIR, "statement-en.png"), fullPage: true });
    await page.pdf({ path: statementEnPdfPath, format: "A4", printBackground: true });
    await assertA4PrintLayout(page, {
      locale: "en",
      label: "a4-print-statement-en",
      pdfPath: statementEnPdfPath
    });
    results.artifacts.print.push("print/statement-en.png", "print/statement-en.pdf");

    await page.emulateMedia({ media: "screen" });
    await page.getByTestId("locale-toggle").click();
    await page.emulateMedia({ media: "print" });
    assert.equal(await page.getByTestId("environment-banner").isVisible(), true);
    const statementArPdfPath = path.join(PRINT_DIR, "statement-ar.pdf");
    await page.screenshot({ path: path.join(PRINT_DIR, "statement-ar.png"), fullPage: true });
    await page.pdf({ path: statementArPdfPath, format: "A4", printBackground: true });
    await assertA4PrintLayout(page, {
      locale: "ar",
      label: "a4-print-statement-ar",
      pdfPath: statementArPdfPath
    });
    results.artifacts.print.push("print/statement-ar.png", "print/statement-ar.pdf");
    await page.emulateMedia({ media: "screen" });
    recordCheck("print-statement-preserves-eg01-banner-bilingual", {
      pdfGenerated: true,
      a4PrintableWidthPx: A4_PRINTABLE_WIDTH_PX,
      negativeAmountAndTotalUnclipped: true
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

    // 6. Narrow Reflow (320x640 standard) & Large-Text (390x844 @ 1.3x) Bounds Matrix across all journeys and both locales
    const reflowProfiles = [
      { name: "320x640-standard", width: 320, height: 640, large: false },
      { name: "390x844-large", width: 390, height: 844, large: true }
    ];
    const reflowJourneys = ["gallery", "e12", "s01", "c02", "s03", "t01"];
    let reflowChecksRun = 0;

    for (const profile of reflowProfiles) {
      await page.setViewportSize({ width: profile.width, height: profile.height });
      for (const lang of ["en", "ar"]) {
        for (const view of reflowJourneys) {
          await page.goto(`${baseUrl}/?view=${view}&lang=${lang}`, { waitUntil: "networkidle" });
          const baseFs = await page.evaluate(() =>
            parseFloat(getComputedStyle(document.documentElement).fontSize)
          );
          if (profile.large) {
            await page.getByTestId("text-scale-toggle").click();
            await assertLargeTextScale(page, `${profile.name}-${lang}-${view}`, baseFs);
          }
          await assertNoHorizontalOverflow(page, `${profile.name}-${lang}-${view}`);
          reflowChecksRun += 1;
        }
      }
    }
    recordCheck("reflow-320-standard-and-390-large-bounds-bilingual", {
      profiles: reflowProfiles.map((p) => p.name),
      journeys: reflowJourneys,
      locales: ["en", "ar"],
      largeScaleMultiplier: EXPECTED_LARGE_SCALE,
      checksRun: reflowChecksRun
    });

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
