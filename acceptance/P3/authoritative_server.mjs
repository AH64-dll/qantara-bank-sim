import http from "node:http";
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { fileURLToPath } from "node:url";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const ROOT = path.resolve(__dirname, "../..");

const STATIC_MOUNTS = [
  { prefix: "/web", dir: path.join(ROOT, "clients/web/apps/dist") },
  { prefix: "/desktop", dir: path.join(ROOT, "clients/desktop/dist") },
  { prefix: "/kiosk", dir: path.join(ROOT, "clients/kiosk/dist") },
  { prefix: "/mobile", dir: path.join(ROOT, "clients/mobile/web-preview/dist") }
];

const MIME_MAP = {
  ".html": "text/html; charset=utf-8",
  ".js": "application/javascript; charset=utf-8",
  ".mjs": "application/javascript; charset=utf-8",
  ".css": "text/css; charset=utf-8",
  ".json": "application/json; charset=utf-8",
  ".svg": "image/svg+xml",
  ".png": "image/png"
};

const PERSONAS = {
  "teller-a": {
    actorId: "teller-a",
    displayNameEn: "Tariq Nabil (Teller A)",
    displayNameAr: "طارق نبيل (صرّاف فرع أ)",
    role: "TELLER",
    branchId: "BRANCH-A",
    divisionScope: "ALL",
    grants: ["TELLER_CASH", "VIEW_BRANCH_A"]
  },
  "teller-b": {
    actorId: "teller-b",
    displayNameEn: "Salma Adel (Teller B)",
    displayNameAr: "سلمى عادل (صرّاف فرع ب)",
    role: "TELLER",
    branchId: "BRANCH-B",
    divisionScope: "ALL",
    grants: ["TELLER_CASH", "VIEW_BRANCH_B"]
  },
  "corp-prep": {
    actorId: "corp-prep",
    displayNameEn: "Mona Sherif (Payroll Preparer)",
    displayNameAr: "منى شريف (معدّة الرواتب)",
    role: "CORP_PREPARER",
    branchId: "BRANCH-A",
    divisionScope: "CONV",
    grants: ["CORP_PREPARE", "CORP_MANDATE", "CORP_FACILITY"]
  },
  "corp-sign": {
    actorId: "corp-sign",
    displayNameEn: "Hossam El-Din (Authorized Signatory)",
    displayNameAr: "حسام الدين (الموقّع المعتمد)",
    role: "CORP_SIGNATORY",
    branchId: "BRANCH-A",
    divisionScope: "CONV",
    grants: ["CORP_APPROVE", "CORP_FACILITY"]
  },
  "emp-01": {
    actorId: "emp-01",
    displayNameEn: "Karim Mahmoud (Customer / Employee)",
    displayNameAr: "كريم محمود (عميل وموظف)",
    role: "CUSTOMER",
    branchId: "BRANCH-B",
    divisionScope: "ALL",
    grants: ["RETAIL_SELF", "KIOSK_ATM"]
  },
  "branch-mgr-b": {
    actorId: "branch-mgr-b",
    displayNameEn: "Omnia Fouad (Branch Manager B)",
    displayNameAr: "أمنية فؤاد (مديرة فرع ب)",
    role: "BRANCH_MANAGER",
    branchId: "BRANCH-B",
    divisionScope: "ALL",
    grants: ["BRANCH_B_VAULT", "BRANCH_B_RECOUNT"]
  },
  "staff-ops": {
    actorId: "staff-ops",
    displayNameEn: "Youssef Zaki (Operations Branch A)",
    displayNameAr: "يوسف زكي (عمليات فرع أ)",
    role: "STAFF_OPS",
    branchId: "BRANCH-A",
    divisionScope: "ALL",
    grants: ["E01_INTAKE", "E05_CLEARING", "E07_SUPPORT", "E12_FINANCE"]
  },
  "tech-ops": {
    actorId: "tech-ops",
    displayNameEn: "Ramy Hassan (Tech Ops Read-Only)",
    displayNameAr: "رامي حسن (العمليات التقنية للقراءة)",
    role: "TECH_OPS",
    branchId: "BRANCH-A",
    divisionScope: "ALL",
    grants: ["E17_READONLY"]
  }
};

function createInitialState(mode = "branch-payroll") {
  const isAtmRun = mode === "atm-branch-b";
  const businessDate = "2026-05-10";
  const nowUtc = "2026-05-10T10:15:00Z";
  return {
    runMode: mode,
    businessDate,
    policyVersion: "ORG-1",
    seq: 1,
    faults: {
      dropNextApprovalResponse: false
    },
    idempotency: new Map(),
    instructionsByClient: new Map(),
    positions: {
      "acct-corp-01": {
        accountId: "acct-corp-01",
        labelEn: "Nile Textile Manufacturing Co. (CONV)",
        labelAr: "شركة النيل للمنسوجات (تقليدي)",
        maskedId: "ACCT-****-CORP01",
        division: "CONV",
        branchId: "BRANCH-A",
        bookedPiastres: isAtmRun ? "700000" : "0",
        availablePiastres: isAtmRun ? "700000" : "0",
        reservedPiastres: "0",
        asOfUtc: nowUtc,
        businessDate,
        version: 1
      },
      "acct-emp-01": {
        accountId: "acct-emp-01",
        labelEn: "Karim Mahmoud Salary & Personal (CONV)",
        labelAr: "حساب كريم محمود الشخصي والراتب (تقليدي)",
        maskedId: "ACCT-****-EMP01",
        division: "CONV",
        branchId: "BRANCH-B",
        bookedPiastres: isAtmRun ? "300000" : "0",
        availablePiastres: isAtmRun ? "300000" : "0",
        reservedPiastres: "0",
        asOfUtc: nowUtc,
        businessDate,
        version: 1
      }
    },
    entries: isAtmRun
      ? [
          {
            entryId: "ENT-INIT-01",
            postingId: "POST-PAYROLL-0001",
            accountId: "acct-emp-01",
            side: "C",
            amountPiastres: "300000",
            businessDate,
            timestampUtc: nowUtc,
            descriptionEn: "Settled monthly payroll batch",
            descriptionAr: "دفعة راتب شهري مسوّاة"
          }
        ]
      : [],
    payrollBatches: [],
    financing: [
      {
        contractId: "FIN-CONV-001",
        division: "CONV",
        titleEn: "Conventional Term Loan (10% actual/365)",
        titleAr: "تمويل تقليدي لأجل (١٠٪ فعلي/٣٦٥)",
        principalOrCostPiastres: "1000000",
        accruedOrProfitPiastres: "20000",
        deferredProfitRemainingPiastres: "0",
        remainingCostBasisPiastres: "1000000",
        totalObligationPiastres: "1020000",
        grossOutstandingPiastres: "1020000",
        installmentAmountPiastres: "1020000",
        installmentsPaid: 0,
        installmentsTotal: 1,
        daysElapsed: 73,
        rateBps: 1000,
        rateShockInvariant: false,
        possessionEvidenced: false
      },
      {
        contractId: "FIN-ISL-001",
        division: "ISL",
        titleEn: "Islamic Murabaha Asset Financing (10 installments)",
        titleAr: "تمويل مرابحة إسلامية لأصل مملوك (١٠ أقساط)",
        principalOrCostPiastres: "1000000",
        accruedOrProfitPiastres: "100000",
        deferredProfitRemainingPiastres: "90000",
        remainingCostBasisPiastres: "900000",
        totalObligationPiastres: "990000",
        grossOutstandingPiastres: "990000",
        installmentAmountPiastres: "110000",
        installmentsPaid: 1,
        installmentsTotal: 10,
        daysElapsed: 30,
        rateBps: 0,
        rateShockInvariant: true,
        possessionEvidenced: true
      }
    ],
    tills: {
      "TILL-A-01": {
        tillId: "TILL-A-01",
        branchId: "BRANCH-A",
        shiftOpen: false,
        assignedTellerId: "teller-a",
        openingPiastres: "0",
        currentBalancePiastres: "0",
        closingCountedPiastres: null,
        shortagePiastres: "0",
        shortageCaseId: null,
        recountStatus: "NONE"
      },
      "TILL-B-01": {
        tillId: "TILL-B-01",
        branchId: "BRANCH-B",
        shiftOpen: false,
        assignedTellerId: "teller-b",
        openingPiastres: "500000",
        currentBalancePiastres: "500000",
        closingCountedPiastres: null,
        shortagePiastres: "0",
        shortageCaseId: null,
        recountStatus: "NONE"
      }
    },
    atm: {
      atmId: "ATM-B-01",
      branchId: "BRANCH-B",
      cassettePiastres: isAtmRun ? "500000" : "0",
      uncertainInvestigationCaseId: null
    },
    complaints: [],
    applications: [],
    card: {
      cardId: "CARD-EMP-01",
      maskedPan: "****-****-****-4412",
      frozen: false,
      dailyLimitPiastres: "200000",
      authorizedPiastres: "10000",
      capturedPiastres: "7000",
      releasedPiastres: "3000",
      refundedPiastres: "2000",
      netDebitPiastres: "5000",
      disputeId: null,
      disputeStatus: "NONE"
    },
    bills: [
      {
        billId: "BILL-ELEC-01",
        supplierNameEn: "Cairo Electricity Simulation",
        supplierNameAr: "كهرباء القاهرة (محاكاة)",
        amountPiastres: "15000",
        status: "SETTLED",
        scheduledDate: "2026-05-01"
      },
      {
        billId: "BILL-WATER-02",
        supplierNameEn: "Cairo Water Utility (Failed Occurrence)",
        supplierNameAr: "مياه القاهرة (دفعة فاشلة)",
        amountPiastres: "8000",
        status: "FAILED",
        scheduledDate: "2026-05-08"
      },
      {
        billId: "BILL-TELECOM-03",
        supplierNameEn: "Nile Telecom Recurring",
        supplierNameAr: "اتصالات النيل المتكررة",
        amountPiastres: "12000",
        status: "SCHEDULED",
        scheduledDate: "2026-06-01"
      }
    ],
    suppliers: [
      {
        itemId: "SUP-001",
        supplierMasked: "SUP-****-COTTON",
        amountPiastres: "40000",
        duplicateFlag: false,
        status: "QUEUED",
        reasonEn: "Ready for clearing batch",
        reasonAr: "جاهز لدفعة المقاصة"
      },
      {
        itemId: "SUP-002-DUP",
        supplierMasked: "SUP-****-DYE",
        amountPiastres: "15000",
        duplicateFlag: true,
        status: "RETURNED",
        reasonEn: "Returned: duplicate invoice reference",
        reasonAr: "مرتجع: رقم فاتورة مكرر"
      }
    ],
    facility: {
      facilityId: "FAC-CORP-01",
      limitPiastres: "1000000",
      utilizedPiastres: "400000",
      availablePiastres: "600000"
    },
    closeSnapshot: {
      periodId: "EOD-2026-05-10",
      cleanCloseBlocked: false,
      blockReasonEn: null,
      blockReasonAr: null,
      grossDebitsPiastres: isAtmRun ? "300000" : "0",
      grossCreditsPiastres: isAtmRun ? "300000" : "0",
      signedDigest: "sha256:sim-snapshot-org1-v1"
    },
    mandateChanges: [],
    employees: Object.values(PERSONAS).map((p) => ({
      actorId: p.actorId,
      role: p.role,
      branchId: p.branchId,
      revokedPrevious: false
    })),
    activity: []
  };
}

let state = createInitialState("branch-payroll");
const sessions = new Map();

function addBigInt(a, b) {
  return (BigInt(a) + BigInt(b)).toString();
}
function subBigInt(a, b) {
  return (BigInt(a) - BigInt(b)).toString();
}

function sendJson(res, status, payload, extraHeaders = {}) {
  const body = JSON.stringify(payload);
  res.writeHead(status, {
    "Content-Type": "application/json; charset=utf-8",
    "Cache-Control": "no-store",
    "X-Content-Type-Options": "nosniff",
    "X-Frame-Options": "DENY",
    ...extraHeaders
  });
  res.end(body);
}

function sendErr(res, status, code, messageEn, messageAr) {
  sendJson(res, status, {
    error: {
      code,
      messageEn,
      messageAr,
      correlationId: `corr-${crypto.randomBytes(4).toString("hex")}`
    }
  });
}

function getSessionFromReq(req) {
  const cookieHeader = req.headers.cookie ?? "";
  for (const part of cookieHeader.split(";")) {
    const [k, ...rest] = part.trim().split("=");
    if (k === "qantara_sim_sid") {
      const sid = decodeURIComponent(rest.join("="));
      return sessions.get(sid) ?? null;
    }
  }
  return null;
}

function readJsonBody(req) {
  return new Promise((resolve) => {
    let raw = "";
    req.on("data", (chunk) => {
      raw += chunk.toString("utf8");
    });
    req.on("end", () => {
      if (!raw.trim()) return resolve({});
      try {
        resolve(JSON.parse(raw));
      } catch {
        resolve({});
      }
    });
  });
}

function nextId(prefix) {
  const n = state.seq;
  state.seq += 1;
  return `${prefix}-${String(n).padStart(4, "0")}`;
}

function serveStatic(req, res, pathname) {
  if (pathname === "/") {
    res.writeHead(302, { Location: "/web/" });
    res.end();
    return true;
  }
  for (const mount of STATIC_MOUNTS) {
    if (pathname === mount.prefix) {
      res.writeHead(302, { Location: `${mount.prefix}/` });
      res.end();
      return true;
    }
    if (pathname.startsWith(`${mount.prefix}/`)) {
      const rel = pathname.slice(mount.prefix.length + 1) || "index.html";
      const safeRel = path.normalize(rel).replace(/^(\.\.[/\\])+/, "");
      let filePath = path.join(mount.dir, safeRel);
      if (!fs.existsSync(filePath) || fs.statSync(filePath).isDirectory()) {
        filePath = path.join(mount.dir, "index.html");
      }
      if (!fs.existsSync(filePath)) {
        res.writeHead(404);
        res.end("Asset not built");
        return true;
      }
      const ext = path.extname(filePath);
      res.writeHead(200, {
        "Content-Type": MIME_MAP[ext] ?? "application/octet-stream",
        "X-Content-Type-Options": "nosniff",
        "X-Frame-Options": "DENY",
        "Cache-Control": "no-store"
      });
      fs.createReadStream(filePath).pipe(res);
      return true;
    }
  }
  return false;
}

function sanitizeStateForSession(session) {
  if (!session) {
    return {
      runMode: state.runMode,
      businessDate: state.businessDate,
      policyVersion: state.policyVersion,
      positions: {},
      entries: [],
      payrollBatches: [],
      financing: [],
      tills: {},
      atm: { atmId: state.atm.atmId, branchId: state.atm.branchId, cassettePiastres: "0", uncertainInvestigationCaseId: null },
      complaints: [],
      applications: state.applications,
      card: null,
      bills: [],
      suppliers: [],
      facility: null,
      closeSnapshot: state.closeSnapshot,
      mandateChanges: [],
      employees: [],
      activity: []
    };
  }
  return {
    runMode: state.runMode,
    businessDate: state.businessDate,
    policyVersion: state.policyVersion,
    positions: state.positions,
    entries: state.entries,
    payrollBatches: state.payrollBatches,
    financing: state.financing,
    tills: state.tills,
    atm: state.atm,
    complaints: state.complaints,
    applications: state.applications,
    card: state.card,
    bills: state.bills,
    suppliers: state.suppliers,
    facility: state.facility,
    closeSnapshot: state.closeSnapshot,
    mandateChanges: state.mandateChanges,
    employees: state.employees,
    activity: state.activity
  };
}

function recordReceipt(clientInstructionId, idempotencyKey, payload) {
  const postingRef = payload.postingReference;
  const instRef = payload.instructionReference;
  const receipt = {
    postingReference: postingRef,
    instructionReference: instRef,
    clientInstructionId,
    idempotencyKey,
    timestampUtc: "2026-05-10T10:30:00Z",
    businessDate: state.businessDate,
    division: payload.division ?? "CONV",
    policyVersion: state.policyVersion,
    amountPiastres: payload.amountPiastres,
    status: payload.status ?? "SETTLED",
    debitPartyMasked: payload.debitPartyMasked,
    creditPartyMasked: payload.creditPartyMasked,
    note: payload.note
  };
  state.instructionsByClient.set(clientInstructionId, {
    found: true,
    status: receipt.status,
    instructionId: instRef,
    postingReference: postingRef,
    receipt
  });
  return receipt;
}

export function startAuthoritativeServer(port = 4199) {
  const server = http.createServer(async (req, res) => {
    const parsedUrl = new URL(req.url ?? "/", "http://127.0.0.1");
    const pathname = parsedUrl.pathname;
    const method = req.method ?? "GET";

    if (!pathname.startsWith("/api/")) {
      if (serveStatic(req, res, pathname)) return;
      res.writeHead(404);
      res.end("Not found");
      return;
    }

    const session = getSessionFromReq(req);

    if (method === "GET" && pathname === "/api/v1/auth/me") {
      if (!session) return sendErr(res, 401, "UNAUTHENTICATED", "No active session", "لا توجد جلسة نشطة");
      return sendJson(res, 200, { session });
    }

    if (method === "POST" && pathname === "/api/v1/auth/login") {
      const body = await readJsonBody(req);
      const persona = PERSONAS[body.actorId];
      if (!persona) return sendErr(res, 400, "UNKNOWN_PERSONA", "Unknown persona", "شخصية غير معروفة");
      const sid = crypto.randomBytes(18).toString("hex");
      const active = { authenticated: true, ...persona, businessDate: state.businessDate, policyVersion: state.policyVersion };
      sessions.set(sid, active);
      return sendJson(res, 200, { session: active }, {
        "Set-Cookie": `qantara_sim_sid=${sid}; HttpOnly; SameSite=Lax; Path=/`
      });
    }

    if (method === "POST" && pathname === "/api/v1/auth/logout") {
      const cookieHeader = req.headers.cookie ?? "";
      for (const part of cookieHeader.split(";")) {
        const [k, ...rest] = part.trim().split("=");
        if (k === "qantara_sim_sid") sessions.delete(decodeURIComponent(rest.join("=")));
      }
      return sendJson(res, 200, { ok: true }, {
        "Set-Cookie": "qantara_sim_sid=; HttpOnly; SameSite=Lax; Path=/; Max-Age=0"
      });
    }

    if (method === "POST" && pathname === "/api/v1/test/reset") {
      const body = await readJsonBody(req);
      state = createInitialState(body.mode ?? "branch-payroll");
      return sendJson(res, 200, { ok: true, runMode: state.runMode });
    }

    if (method === "POST" && pathname === "/api/v1/test/fault") {
      const body = await readJsonBody(req);
      state.faults.dropNextApprovalResponse = Boolean(body.dropNextApprovalResponse);
      return sendJson(res, 200, { armed: state.faults.dropNextApprovalResponse });
    }

    if (method === "GET" && pathname === "/api/v1/p3/state") {
      return sendJson(res, 200, sanitizeStateForSession(session));
    }

    if (method === "POST" && pathname === "/api/v1/p3/applications") {
      const body = await readJsonBody(req);
      const record = {
        applicationId: body.applicationId || nextId("APP-W02"),
        applicantName: String(body.applicantName || "Synthetic Applicant"),
        ownershipSummary: String(body.ownershipSummary || "100% owner"),
        division: body.division === "ISL" ? "ISL" : "CONV",
        status: body.submitToE01 ? "HANDED_OFF_E01" : "DRAFT",
        beneficialOwnersResolved: true,
        submittedByActorId: session?.actorId ?? "public-draft"
      };
      const idx = state.applications.findIndex((a) => a.applicationId === record.applicationId);
      if (idx >= 0) state.applications[idx] = record;
      else state.applications.push(record);
      return sendJson(res, 200, { application: record });
    }

    if (!session) {
      return sendErr(res, 401, "UNAUTHENTICATED", "Sign in required", "يجب تسجيل الدخول أولاً");
    }

    if (method === "POST" && pathname === "/api/v1/p3/accounts/open") {
      const body = await readJsonBody(req);
      const record = {
        applicationId: nextId("APP-R01"),
        applicantName: session.displayNameEn,
        ownershipSummary: "Verified personal applicant",
        division: body.division === "ISL" ? "ISL" : "CONV",
        status: "PENDING_KYC",
        beneficialOwnersResolved: true,
        submittedByActorId: session.actorId
      };
      state.applications.push(record);
      return sendJson(res, 200, { application: record });
    }

    if (method === "POST" && pathname === "/api/v1/p3/transfers") {
      const idem = req.headers["idempotency-key"] || nextId("idem-r03");
      if (state.idempotency.has(idem)) return sendJson(res, 200, state.idempotency.get(idem));
      const body = await readJsonBody(req);
      const debit = state.positions[body.debitAccountId];
      const credit = state.positions[body.creditAccountId];
      if (!debit || !credit) return sendErr(res, 404, "NOT_FOUND", "Account not found", "الحساب غير موجود");
      const amt = BigInt(body.amountPiastres || "0");
      if (amt <= 0n) return sendErr(res, 422, "INVALID_AMOUNT", "Positive amount required", "مبلغ غير صالح");
      if (BigInt(debit.availablePiastres) < amt) {
        return sendErr(res, 422, "INSUFFICIENT_FUNDS", "Insufficient available balance", "الرصيد المتاح لا يكفي");
      }
      debit.availablePiastres = subBigInt(debit.availablePiastres, amt);
      debit.bookedPiastres = subBigInt(debit.bookedPiastres, amt);
      credit.availablePiastres = addBigInt(credit.availablePiastres, amt);
      credit.bookedPiastres = addBigInt(credit.bookedPiastres, amt);
      const postingRef = nextId("POST-R03");
      state.entries.push({
        entryId: nextId("ENT"),
        postingId: postingRef,
        accountId: credit.accountId,
        side: body.reverseOriginalPostingId ? "C" : "C",
        amountPiastres: amt.toString(),
        businessDate: state.businessDate,
        timestampUtc: "2026-05-10T10:22:00Z",
        descriptionEn: body.reverseOriginalPostingId ? `Compensating reversal for ${body.reverseOriginalPostingId}` : "Personal transfer",
        descriptionAr: body.reverseOriginalPostingId ? `قيد عكسي لمرجع ${body.reverseOriginalPostingId}` : "تحويل شخصي",
        linkedOriginalId: body.reverseOriginalPostingId
      });
      const receipt = recordReceipt(body.clientInstructionId || nextId("cli-r03"), String(idem), {
        postingReference: postingRef,
        instructionReference: nextId("INST"),
        division: credit.division,
        amountPiastres: amt.toString(),
        status: body.reverseOriginalPostingId ? "REVERSED" : "SETTLED",
        debitPartyMasked: debit.maskedId,
        creditPartyMasked: credit.maskedId
      });
      const out = { receipt };
      state.idempotency.set(idem, out);
      return sendJson(res, 200, out);
    }

    if (method === "POST" && pathname === "/api/v1/p3/bills") {
      const body = await readJsonBody(req);
      const target = state.bills.find((b) => b.billId === body.billId);
      if (target) {
        if (body.action === "PAY_ONCE" && BigInt(state.positions["acct-emp-01"].availablePiastres) >= BigInt(target.amountPiastres)) {
          state.positions["acct-emp-01"].availablePiastres = subBigInt(state.positions["acct-emp-01"].availablePiastres, target.amountPiastres);
          state.positions["acct-emp-01"].bookedPiastres = subBigInt(state.positions["acct-emp-01"].bookedPiastres, target.amountPiastres);
          target.status = "SETTLED";
        } else if (body.action === "CANCEL_FUTURE") {
          target.status = "CANCELLED";
        }
      }
      return sendJson(res, 200, { bills: state.bills });
    }

    if (method === "POST" && pathname === "/api/v1/p3/cards") {
      const body = await readJsonBody(req);
      if (body.action === "TOGGLE_FREEZE") state.card.frozen = !state.card.frozen;
      if (body.action === "RAISE_DISPUTE") {
        state.card.disputeId = state.card.disputeId ?? "DISP-CARD-01";
        state.card.disputeStatus = "UNDER_INVESTIGATION";
      }
      return sendJson(res, 200, { card: state.card });
    }

    if (method === "POST" && pathname === "/api/v1/p3/financing/quote") {
      const body = await readJsonBody(req);
      const fin = state.financing.find((f) => f.contractId === body.contractId);
      if (!fin) return sendErr(res, 404, "NOT_FOUND", "Contract not found", "العقد غير موجود");
      fin.settlementQuote = {
        quoteId: `QUOTE-${fin.division}-01`,
        payoffPiastres: fin.totalObligationPiastres,
        principalComponentPiastres: fin.remainingCostBasisPiastres,
        profitOrInterestComponentPiastres: fin.division === "CONV" ? fin.accruedOrProfitPiastres : fin.deferredProfitRemainingPiastres,
        validThroughDate: state.businessDate,
        division: fin.division
      };
      return sendJson(res, 200, { financing: fin });
    }

    if (method === "POST" && pathname === "/api/v1/p3/complaints") {
      const body = await readJsonBody(req);
      if (body.action === "OBJECT_ESCALATE" && body.complaintId) {
        const c = state.complaints.find((x) => x.complaintId === body.complaintId);
        if (c) {
          c.status = "OBJECTED_SECOND_REVIEW";
          c.secondReviewerId = "qa-second-reviewer-02";
        }
        return sendJson(res, 200, { complaint: c });
      }
      const created = {
        complaintId: nextId("CMP-EG10"),
        accountId: body.accountId || "acct-emp-01",
        subject: String(body.subject || "Fee complaint"),
        status: "RESPONDED",
        referenceSlaDays: 2,
        responseSlaDays: 15,
        objectionSlaDays: 15,
        customerSafeNote: "Initial reasoned written response issued within EG10 window (non-confidential summary).",
        secondReviewerId: null
      };
      state.complaints.push(created);
      return sendJson(res, 200, { complaint: created });
    }

    if (method === "POST" && pathname === "/api/v1/p3/corporate/mandates") {
      const body = await readJsonBody(req);
      state.mandateChanges.push({
        requestId: nextId("MND"),
        proposedActorId: String(body.proposedActorId || "emp-01"),
        status: "PENDING_INDEPENDENT_VERIFICATION",
        grantsNewRights: false
      });
      return sendJson(res, 200, { mandateChanges: state.mandateChanges });
    }

    if (method === "POST" && pathname === "/api/v1/p3/payroll/prepare") {
      if (session.role !== "CORP_PREPARER") {
        return sendErr(res, 403, "OUT_OF_SCOPE", "Preparer grant required", "صلاحية معد الرواتب مطلوبة");
      }
      const idem = String(req.headers["idempotency-key"] || nextId("idem-prep"));
      if (state.idempotency.has(idem)) return sendJson(res, 200, state.idempotency.get(idem));
      const body = await readJsonBody(req);
      const batch = {
        batchId: nextId("PAYBATCH"),
        clientInstructionId: String(body.clientInstructionId || "cli-payroll-corp-001"),
        idempotencyKey: idem,
        preparerActorId: session.actorId,
        approverActorId: null,
        revision: 1,
        status: "AWAITING_APPROVAL",
        debitAccountId: String(body.debitAccountId || "acct-corp-01"),
        creditAccountId: String(body.creditAccountId || "acct-emp-01"),
        amountPiastres: String(body.amountPiastres || "300000"),
        feesPiastres: "0",
        businessDate: state.businessDate,
        division: body.division === "ISL" ? "ISL" : "CONV",
        items: [
          {
            itemId: "PAY-ITEM-01",
            recipientMasked: "ACCT-****-EMP01",
            amountPiastres: String(body.amountPiastres || "300000"),
            status: "PENDING"
          },
          {
            itemId: "PAY-ITEM-02-EXCLUDED",
            recipientMasked: "ACCT-****-CLOSED",
            amountPiastres: "0",
            status: "REJECTED",
            failureReasonEn: "Closed payee excluded from total",
            failureReasonAr: "حساب مستفيد مغلق مستبعد من الإجمالي"
          }
        ]
      };
      state.payrollBatches.push(batch);
      const out = { batch };
      state.idempotency.set(idem, out);
      return sendJson(res, 200, out);
    }

    const approveMatch = pathname.match(/^\/api\/v1\/p3\/payroll\/([^/]+)\/approve$/);
    if (method === "POST" && approveMatch) {
      const batchId = decodeURIComponent(approveMatch[1]);
      const batch = state.payrollBatches.find((b) => b.batchId === batchId);
      if (!batch) return sendErr(res, 404, "NOT_FOUND", "Payroll batch not found", "كشف الرواتب غير موجود");
      if (session.actorId === batch.preparerActorId || session.role !== "CORP_SIGNATORY") {
        return sendErr(
          res,
          403,
          "SELF_APPROVAL",
          "Another authorized person must approve this payment.",
          "يجب أن يعتمد هذه الدفعة شخص آخر مخوّل بذلك."
        );
      }
      const idem = String(req.headers["idempotency-key"] || batch.idempotencyKey);
      if (state.idempotency.has(`approve:${idem}`)) {
        return sendJson(res, 200, state.idempotency.get(`approve:${idem}`));
      }
      const body = await readJsonBody(req);
      const debit = state.positions[batch.debitAccountId];
      const credit = state.positions[batch.creditAccountId];
      if (BigInt(debit.availablePiastres) < BigInt(batch.amountPiastres)) {
        return sendErr(res, 422, "INSUFFICIENT_FUNDS", "Insufficient corporate balance", "رصيد الشركة لا يكفي");
      }
      debit.availablePiastres = subBigInt(debit.availablePiastres, batch.amountPiastres);
      debit.bookedPiastres = subBigInt(debit.bookedPiastres, batch.amountPiastres);
      credit.availablePiastres = addBigInt(credit.availablePiastres, batch.amountPiastres);
      credit.bookedPiastres = addBigInt(credit.bookedPiastres, batch.amountPiastres);
      batch.status = "SETTLED";
      batch.approverActorId = session.actorId;
      batch.items[0].status = "SETTLED";
      const postingRef = nextId("POST-PAYROLL");
      state.entries.push({
        entryId: nextId("ENT"),
        postingId: postingRef,
        accountId: debit.accountId,
        side: "D",
        amountPiastres: batch.amountPiastres,
        businessDate: state.businessDate,
        timestampUtc: "2026-05-10T10:30:00Z",
        descriptionEn: "Corporate payroll batch debit",
        descriptionAr: "خصم كشف رواتب الشركة"
      });
      state.entries.push({
        entryId: nextId("ENT"),
        postingId: postingRef,
        accountId: credit.accountId,
        side: "C",
        amountPiastres: batch.amountPiastres,
        businessDate: state.businessDate,
        timestampUtc: "2026-05-10T10:30:00Z",
        descriptionEn: "Monthly salary credit",
        descriptionAr: "إيداع الراتب الشهري"
      });
      state.closeSnapshot.grossDebitsPiastres = addBigInt(state.closeSnapshot.grossDebitsPiastres, batch.amountPiastres);
      state.closeSnapshot.grossCreditsPiastres = addBigInt(state.closeSnapshot.grossCreditsPiastres, batch.amountPiastres);

      const receipt = recordReceipt(batch.clientInstructionId, idem, {
        postingReference: postingRef,
        instructionReference: batch.batchId,
        division: batch.division,
        amountPiastres: batch.amountPiastres,
        status: "SETTLED",
        debitPartyMasked: debit.maskedId,
        creditPartyMasked: credit.maskedId,
        note: String(body.note || "")
      });
      batch.receipt = receipt;
      const out = { batch, receipt };
      state.idempotency.set(`approve:${idem}`, out);

      if (state.faults.dropNextApprovalResponse) {
        state.faults.dropNextApprovalResponse = false;
        return sendErr(
          res,
          504,
          "OFFLINE_UNCERTAIN",
          "Gateway response lost after ledger commit — check authoritative instruction status.",
          "انقطع الرد بعد الترحيل في الدفتر — تحقق من الحالة الموثوقة للتعليمات."
        );
      }
      return sendJson(res, 200, out);
    }

    const lookupMatch = pathname.match(/^\/api\/v1\/instructions\/by-client\/([^/]+)$/);
    if (method === "GET" && lookupMatch) {
      const cid = decodeURIComponent(lookupMatch[1]);
      return sendJson(res, 200, state.instructionsByClient.get(cid) ?? { found: false });
    }

    if (method === "POST" && pathname === "/api/v1/p3/corporate/suppliers") {
      state.suppliers[0].status = "SETTLED";
      state.suppliers[0].reasonEn = "Settled via simulated peer rail";
      state.suppliers[0].reasonAr = "تمت التسوية عبر نظام المقاصة التجريبي";
      return sendJson(res, 200, { suppliers: state.suppliers });
    }

    if (method === "POST" && pathname === "/api/v1/p3/corporate/facility/draw") {
      const body = await readJsonBody(req);
      const draw = BigInt(body.amountPiastres || "0");
      if (draw > BigInt(state.facility.availablePiastres)) {
        return sendErr(res, 422, "OVER_LIMIT", "Requested draw exceeds facility headroom", "يتجاوز السحب حد التسهيل المتاح");
      }
      state.facility.utilizedPiastres = addBigInt(state.facility.utilizedPiastres, draw);
      state.facility.availablePiastres = subBigInt(state.facility.availablePiastres, draw);
      return sendJson(res, 200, { facility: state.facility });
    }

    if (method === "POST" && pathname === "/api/v1/p3/teller") {
      const body = await readJsonBody(req);
      const till = state.tills[body.tillId];
      if (!till) return sendErr(res, 404, "NOT_FOUND", "Till not found", "الخزينة غير موجودة");
      if (session.branchId !== till.branchId || session.role !== "TELLER") {
        return sendErr(res, 403, "OUT_OF_SCOPE", "Actor lacks grant for target branch till", "لا يملك الموظف صلاحية على خزينة هذا الفرع");
      }
      const idem = String(req.headers["idempotency-key"] || nextId("idem-teller"));
      if (state.idempotency.has(idem)) return sendJson(res, 200, state.idempotency.get(idem));

      let receipt;
      if (body.action === "OPEN_SHIFT") {
        till.shiftOpen = true;
      } else if (body.action === "DEPOSIT") {
        const amt = BigInt(body.amountPiastres || "0");
        const acct = state.positions[body.accountId];
        acct.availablePiastres = addBigInt(acct.availablePiastres, amt);
        acct.bookedPiastres = addBigInt(acct.bookedPiastres, amt);
        till.currentBalancePiastres = addBigInt(till.currentBalancePiastres, amt);
        state.closeSnapshot.grossDebitsPiastres = addBigInt(state.closeSnapshot.grossDebitsPiastres, amt);
        state.closeSnapshot.grossCreditsPiastres = addBigInt(state.closeSnapshot.grossCreditsPiastres, amt);
        receipt = recordReceipt(nextId("cli-tdep"), idem, {
          postingReference: nextId("POST-TDEP"),
          instructionReference: nextId("INST"),
          division: acct.division,
          amountPiastres: amt.toString(),
          status: "SETTLED",
          debitPartyMasked: till.tillId,
          creditPartyMasked: acct.maskedId
        });
      } else if (body.action === "WITHDRAW") {
        const amt = BigInt(body.amountPiastres || "0");
        const acct = state.positions[body.accountId];
        if (BigInt(acct.availablePiastres) < amt || BigInt(till.currentBalancePiastres) < amt) {
          return sendErr(res, 422, "INSUFFICIENT_FUNDS", "Insufficient cash or balance", "النقد أو الرصيد غير كافٍ");
        }
        acct.availablePiastres = subBigInt(acct.availablePiastres, amt);
        acct.bookedPiastres = subBigInt(acct.bookedPiastres, amt);
        till.currentBalancePiastres = subBigInt(till.currentBalancePiastres, amt);
        state.closeSnapshot.grossDebitsPiastres = addBigInt(state.closeSnapshot.grossDebitsPiastres, amt);
        state.closeSnapshot.grossCreditsPiastres = addBigInt(state.closeSnapshot.grossCreditsPiastres, amt);
        receipt = recordReceipt(nextId("cli-twd"), idem, {
          postingReference: nextId("POST-TWD"),
          instructionReference: nextId("INST"),
          division: acct.division,
          amountPiastres: amt.toString(),
          status: "SETTLED",
          debitPartyMasked: acct.maskedId,
          creditPartyMasked: till.tillId
        });
      } else if (body.action === "CLOSE_COUNT") {
        const counted = BigInt(body.amountPiastres || "0");
        till.closingCountedPiastres = counted.toString();
        const diff = BigInt(till.currentBalancePiastres) - counted;
        till.shortagePiastres = diff > 0n ? diff.toString() : "0";
        if (diff > 0n) {
          till.shortageCaseId = "CASE-B02-SHORT-01";
          till.recountStatus = "PENDING_RECOUNT";
          state.closeSnapshot.cleanCloseBlocked = true;
          state.closeSnapshot.blockReasonEn = `Unresolved till shortage (${diff.toString()} piastres) at ${till.tillId}`;
          state.closeSnapshot.blockReasonAr = `عجز نقدي غير مسوى (${diff.toString()} قرش) في ${till.tillId}`;
        }
      }
      const out = { till, receipt };
      state.idempotency.set(idem, out);
      return sendJson(res, 200, out);
    }

    if (method === "POST" && pathname === "/api/v1/p3/branch/recount") {
      const body = await readJsonBody(req);
      const till = state.tills[body.tillId];
      if (!till) return sendErr(res, 404, "NOT_FOUND", "Till not found", "الخزينة غير موجودة");
      if (session.branchId !== till.branchId || session.role !== "BRANCH_MANAGER") {
        return sendErr(res, 403, "OUT_OF_SCOPE", "Branch Manager for target branch required", "صلاحية مدير الفرع المعني مطلوبة");
      }
      if (BigInt(till.shortagePiastres) > 0n) {
        till.recountStatus = "CONFIRMED_SHORTAGE";
      }
      return sendJson(res, 200, { till });
    }

    if (method === "POST" && pathname === "/api/v1/p3/kiosk/withdraw") {
      const body = await readJsonBody(req);
      const idem = String(req.headers["idempotency-key"] || nextId("idem-kiosk"));
      if (state.idempotency.has(idem)) return sendJson(res, 200, state.idempotency.get(idem));
      if (body.uncertainDispense) {
        state.atm.uncertainInvestigationCaseId = "CASE-ATM-UNCERTAIN-01";
        const out = { atm: state.atm, investigationCaseId: state.atm.uncertainInvestigationCaseId };
        state.idempotency.set(idem, out);
        return sendJson(res, 202, out);
      }
      const amt = BigInt(body.amountPiastres || "0");
      const emp = state.positions["acct-emp-01"];
      if (BigInt(emp.availablePiastres) < amt || BigInt(state.atm.cassettePiastres) < amt) {
        return sendErr(res, 422, "INSUFFICIENT_FUNDS", "Insufficient ATM or account balance", "رصيد الجهاز أو الحساب لا يكفي");
      }
      emp.availablePiastres = subBigInt(emp.availablePiastres, amt);
      emp.bookedPiastres = subBigInt(emp.bookedPiastres, amt);
      state.atm.cassettePiastres = subBigInt(state.atm.cassettePiastres, amt);
      const receipt = recordReceipt(body.clientInstructionId || nextId("cli-kiosk"), idem, {
        postingReference: nextId("POST-ATM"),
        instructionReference: nextId("INST-ATM"),
        division: "CONV",
        amountPiastres: amt.toString(),
        status: "SETTLED",
        debitPartyMasked: emp.maskedId,
        creditPartyMasked: state.atm.atmId
      });
      const out = { atm: state.atm, receipt };
      state.idempotency.set(idem, out);
      return sendJson(res, 200, out);
    }

    if (method === "GET" && pathname.startsWith("/api/v1/p3/restricted/")) {
      return sendErr(
        res,
        404,
        "RESTRICTED_RECORD",
        "No matching record available under EG07 scope and secrecy rules.",
        "لا يوجد سجل متاح أو السجل مقيد بموجب ضوابط EG07."
      );
    }

    if (method === "POST" && pathname === "/api/v1/p3/employee/action") {
      const body = await readJsonBody(req);
      if (body.action === "TEST_SELF_GRANT_E16") {
        return sendErr(res, 403, "SELF_APPROVAL", "Self-grant of conflicting role prohibited.", "يُحظر منح الصلاحية الذاتي أو تعارض الأدوار.");
      }
      if (body.action === "ACTIVATE_E01") {
        if (state.applications.length > 0) state.applications[0].status = "ACTIVATED";
        return sendJson(res, 200, { messageEn: "E01 activated verified application.", messageAr: "تم تفعيل الطلب في E01." });
      }
      if (body.action === "RUN_E12_CLOSE") {
        if (state.closeSnapshot.cleanCloseBlocked) {
          return sendErr(res, 409, "CLOSE_BLOCKED", state.closeSnapshot.blockReasonEn, state.closeSnapshot.blockReasonAr);
        }
        return sendJson(res, 200, { messageEn: "E12 close snapshot signed.", messageAr: "تم توقيع إقفال E12." });
      }
    }

    return sendErr(res, 404, "NOT_FOUND", "Unsupported endpoint", "مسار غير مدعوم");
  });

  return new Promise((resolve) => {
    server.listen(port, "127.0.0.1", () => {
      const addr = server.address();
      resolve({ server, port: typeof addr === "object" && addr ? addr.port : port });
    });
  });
}

if (import.meta.url === `file://${process.argv[1]}`) {
  const port = Number(process.env.P3_PORT ?? "4199");
  startAuthoritativeServer(port).then(({ port: bound }) => {
    console.log(`P3_AUTHORITATIVE_SERVER http://127.0.0.1:${bound}`);
  });
}
