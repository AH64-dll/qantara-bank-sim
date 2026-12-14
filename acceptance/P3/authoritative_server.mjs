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
    grants: ["E01_INTAKE", "E02_PROD", "E03_CREDIT", "E04_ARREARS", "E05_CLEARING", "E06_DISPUTE", "E07_SUPPORT", "E12_FINANCE", "E16_STAFF"]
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
    lastUpdatedUtc: nowUtc,
    seq: 1,
    faults: { dropNextApprovalResponse: false },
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
    employeeOps: {
      productVersion: 1,
      murabahaPossessionVerified: false,
      clearingTimeoutCaseId: null,
      disputeRefundCount: 0,
      vaultReleases: []
    },
    activity: [
      {
        seq: 1,
        eventId: "EVT-S03-INIT",
        kind: "SYSTEM_READY",
        scopeBranch: null,
        businessDate,
        timestampUtc: nowUtc,
        summaryEn: "Synthetic bank day ready under ORG-1",
        summaryAr: "يوم العمل المصرفي التجريبي جاهز وفق ORG-1"
      }
    ]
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
function pushActivity(kind, scopeBranch, summaryEn, summaryAr) {
  const seq = state.activity.length + 1;
  state.lastUpdatedUtc = "2026-05-10T10:35:00Z";
  state.activity.push({
    seq,
    eventId: `EVT-S03-${String(seq).padStart(4, "0")}`,
    kind,
    scopeBranch,
    businessDate: state.businessDate,
    timestampUtc: state.lastUpdatedUtc,
    summaryEn,
    summaryAr
  });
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
      assignedTaskCount: 0,
      lastUpdatedUtc: state.lastUpdatedUtc,
      positions: {},
      entries: [],
      payrollBatches: [],
      financing: [],
      tills: {},
      atm: { atmId: state.atm.atmId, branchId: state.atm.branchId, cassettePiastres: "0", uncertainInvestigationCaseId: null },
      complaints: [],
      applications: state.applications.filter((a) => a.status === "DRAFT"),
      card: null,
      bills: [],
      suppliers: [],
      facility: null,
      closeSnapshot: state.closeSnapshot,
      mandateChanges: [],
      employees: [],
      employeeOps: { productVersion: state.employeeOps.productVersion, murabahaPossessionVerified: false, clearingTimeoutCaseId: null, disputeRefundCount: 0, vaultReleases: [] },
      activity: []
    };
  }

  const isCustomer = session.role === "CUSTOMER";
  const isCorp = session.role === "CORP_PREPARER" || session.role === "CORP_SIGNATORY";
  const isTeller = session.role === "TELLER";
  const isBranchMgr = session.role === "BRANCH_MANAGER";
  const isStaffOps = session.role === "STAFF_OPS";
  const isTechOps = session.role === "TECH_OPS";

  let positions = {};
  if (isCustomer) {
    positions = { "acct-emp-01": state.positions["acct-emp-01"] };
  } else if (isCorp) {
    positions = { "acct-corp-01": state.positions["acct-corp-01"] };
  } else if (isTeller) {
    positions = state.positions;
  }

  const allowedAcctIds = new Set(Object.keys(positions));
  const entries = isCustomer || isCorp ? state.entries.filter((e) => allowedAcctIds.has(e.accountId)) : [];

  const tills = {};
  if (isTeller || isBranchMgr || isStaffOps) {
    for (const [k, v] of Object.entries(state.tills)) {
      if (v.branchId === session.branchId) tills[k] = v;
    }
  }

  const scopedActivity = isTechOps
    ? state.activity.slice(-1)
    : state.activity.filter((a) => a.scopeBranch === null || a.scopeBranch === session.branchId);

  const awaitingBatches = isCorp ? state.payrollBatches.filter((b) => b.status === "AWAITING_APPROVAL").length : 0;
  const openRecounts = isBranchMgr && state.tills["TILL-B-01"].recountStatus === "PENDING_RECOUNT" ? 1 : 0;
  const assignedTaskCount = awaitingBatches + openRecounts + (isStaffOps ? state.applications.length : 0);

  return {
    runMode: state.runMode,
    businessDate: state.businessDate,
    policyVersion: state.policyVersion,
    assignedTaskCount,
    lastUpdatedUtc: state.lastUpdatedUtc,
    positions,
    entries,
    payrollBatches: isCorp ? state.payrollBatches : [],
    financing: isCustomer ? state.financing : [],
    tills,
    atm: isCustomer ? state.atm : { atmId: state.atm.atmId, branchId: state.atm.branchId, cassettePiastres: "0", uncertainInvestigationCaseId: null },
    complaints: isCustomer || isStaffOps ? state.complaints : [],
    applications: isCustomer || isStaffOps ? state.applications : [],
    card: isCustomer ? state.card : null,
    bills: isCustomer ? state.bills : [],
    suppliers: isCorp ? state.suppliers : [],
    facility: isCorp ? state.facility : null,
    closeSnapshot: isTechOps || isStaffOps || isBranchMgr ? state.closeSnapshot : { ...state.closeSnapshot, signedDigest: "scoped" },
    mandateChanges: isCorp ? state.mandateChanges : [],
    employees: isStaffOps || isBranchMgr ? state.employees : [],
    employeeOps: isStaffOps || isBranchMgr ? state.employeeOps : { productVersion: state.employeeOps.productVersion, murabahaPossessionVerified: false, clearingTimeoutCaseId: null, disputeRefundCount: 0, vaultReleases: [] },
    activity: scopedActivity
  };
}

function recordReceipt(clientInstructionId, idempotencyKey, ownerScope, payload) {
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
    ownerScope,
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
      if (session.role !== "CUSTOMER") {
        return sendErr(res, 403, "OUT_OF_SCOPE", "Retail customer grant required", "صلاحية حساب الأفراد مطلوبة");
      }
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
      if (session.role !== "CUSTOMER") {
        return sendErr(res, 403, "OUT_OF_SCOPE", "Personal transfer grant required", "صلاحية التحويل الشخصي مطلوبة");
      }
      const idem = req.headers["idempotency-key"] || nextId("idem-r03");
      if (state.idempotency.has(idem)) return sendJson(res, 200, state.idempotency.get(idem));
      const body = await readJsonBody(req);
      const debit = state.positions[body.debitAccountId];
      const credit = state.positions[body.creditAccountId];
      if (!debit || !credit) return sendErr(res, 404, "NOT_FOUND", "Account not found", "الحساب غير موجود");
      if (!body.reverseOriginalPostingId && debit.accountId !== "acct-emp-01") {
        return sendErr(res, 403, "OUT_OF_SCOPE", "Cannot debit account not owned by customer", "لا يمكن الخصم من حساب غير مملوك للعميل");
      }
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
        accountId: debit.accountId,
        side: "D",
        amountPiastres: amt.toString(),
        businessDate: state.businessDate,
        timestampUtc: "2026-05-10T10:22:00Z",
        descriptionEn: body.reverseOriginalPostingId ? `Reversal offset (${body.reverseOriginalPostingId})` : "Personal outgoing transfer",
        descriptionAr: body.reverseOriginalPostingId ? `تسوية قيد عكسي (${body.reverseOriginalPostingId})` : "تحويل شخصي صادر",
        linkedOriginalId: body.reverseOriginalPostingId
      });
      state.entries.push({
        entryId: nextId("ENT"),
        postingId: postingRef,
        accountId: credit.accountId,
        side: "C",
        amountPiastres: amt.toString(),
        businessDate: state.businessDate,
        timestampUtc: "2026-05-10T10:22:00Z",
        descriptionEn: body.reverseOriginalPostingId ? `Compensating reversal (${body.reverseOriginalPostingId})` : "Personal incoming transfer",
        descriptionAr: body.reverseOriginalPostingId ? `قيد عكسي لمرجع (${body.reverseOriginalPostingId})` : "تحويل شخصي وارد",
        linkedOriginalId: body.reverseOriginalPostingId
      });
      const receipt = recordReceipt(body.clientInstructionId || nextId("cli-r03"), String(idem), "CUSTOMER", {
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
      if (session.role !== "CUSTOMER") {
        return sendErr(res, 403, "OUT_OF_SCOPE", "Customer grant required for bill payments", "صلاحية العميل مطلوبة لسداد الفواتير");
      }
      const body = await readJsonBody(req);
      const target = state.bills.find((b) => b.billId === body.billId);
      if (target) {
        if (body.action === "PAY_ONCE" && BigInt(state.positions["acct-emp-01"].availablePiastres) >= BigInt(target.amountPiastres)) {
          state.positions["acct-emp-01"].availablePiastres = subBigInt(state.positions["acct-emp-01"].availablePiastres, target.amountPiastres);
          state.positions["acct-emp-01"].bookedPiastres = subBigInt(state.positions["acct-emp-01"].bookedPiastres, target.amountPiastres);
          state.entries.push({
            entryId: nextId("ENT"),
            postingId: nextId("POST-BILL"),
            accountId: "acct-emp-01",
            side: "D",
            amountPiastres: target.amountPiastres,
            businessDate: state.businessDate,
            timestampUtc: "2026-05-10T10:24:00Z",
            descriptionEn: `Bill payment: ${target.billId}`,
            descriptionAr: `سداد فاتورة: ${target.billId}`
          });
          target.status = "SETTLED";
        } else if (body.action === "CANCEL_FUTURE") {
          target.status = "CANCELLED";
        }
      }
      return sendJson(res, 200, { bills: state.bills });
    }

    if (method === "POST" && pathname === "/api/v1/p3/cards") {
      if (session.role !== "CUSTOMER") {
        return sendErr(res, 403, "OUT_OF_SCOPE", "Customer grant required for card controls", "صلاحية العميل مطلوبة لإدارة البطاقة");
      }
      const body = await readJsonBody(req);
      if (body.action === "TOGGLE_FREEZE") state.card.frozen = !state.card.frozen;
      if (body.action === "RAISE_DISPUTE") {
        state.card.disputeId = state.card.disputeId ?? "DISP-CARD-01";
        state.card.disputeStatus = "UNDER_INVESTIGATION";
      }
      return sendJson(res, 200, { card: state.card });
    }

    if (method === "POST" && pathname === "/api/v1/p3/financing/quote") {
      if (session.role !== "CUSTOMER") {
        return sendErr(res, 403, "OUT_OF_SCOPE", "Customer grant required for settlement quote", "صلاحية العميل مطلوبة لعرض التسوية");
      }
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
      if (session.role !== "CUSTOMER") {
        return sendErr(res, 403, "OUT_OF_SCOPE", "Customer grant required for complaint portal", "صلاحية العميل مطلوبة لتقديم الشكاوى");
      }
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
        customerSafeNoteEn: "Initial reasoned written response issued within EG10 window (non-confidential summary).",
        customerSafeNoteAr: "تم إصدار رد مكتوب مسبب خلال مهلة EG10 القانونية (ملخص غير سري للعميل).",
        secondReviewerId: null
      };
      state.complaints.push(created);
      return sendJson(res, 200, { complaint: created });
    }

    if (method === "POST" && pathname === "/api/v1/p3/corporate/mandates") {
      if (session.role !== "CORP_PREPARER" && session.role !== "CORP_SIGNATORY") {
        return sendErr(res, 403, "OUT_OF_SCOPE", "Corporate role required", "صلاحية الشركات مطلوبة");
      }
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
      const amt = BigInt(body.amountPiastres || "0");
      if (amt <= 0n) return sendErr(res, 422, "INVALID_AMOUNT", "Positive payroll amount required", "مبلغ الرواتب غير صالح");
      const batch = {
        batchId: nextId("PAYBATCH"),
        clientInstructionId: String(body.clientInstructionId || "cli-payroll-corp-001"),
        idempotencyKey: idem,
        preparerActorId: session.actorId,
        approverActorId: null,
        revision: 1,
        status: "AWAITING_APPROVAL",
        debitAccountId: String(body.debitAccountId || "acct-corp-01"),
        debitAccountMasked: state.positions["acct-corp-01"].maskedId,
        creditAccountId: String(body.creditAccountId || "acct-emp-01"),
        amountPiastres: amt.toString(),
        feesPiastres: "0",
        businessDate: state.businessDate,
        division: body.division === "ISL" ? "ISL" : "CONV",
        items: [
          {
            itemId: "PAY-ITEM-01",
            recipientMasked: "ACCT-****-EMP01",
            amountPiastres: amt.toString(),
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
      pushActivity("PAYROLL_PREPARED", null, `Payroll batch ${batch.batchId} awaiting approval`, `كشف الرواتب ${batch.batchId} بانتظار الموافقة`);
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

      const receipt = recordReceipt(batch.clientInstructionId, idem, "CORP", {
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
      pushActivity("PAYROLL_SETTLED", null, `Payroll ${postingRef} settled`, `تمت تسوية كشف الرواتب ${postingRef}`);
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
      const rec = state.instructionsByClient.get(cid);
      if (!rec) return sendJson(res, 200, { found: false });
      const allowed =
        (rec.ownerScope === "CORP" && (session.role === "CORP_PREPARER" || session.role === "CORP_SIGNATORY")) ||
        (rec.ownerScope === "CUSTOMER" && session.role === "CUSTOMER") ||
        rec.ownerScope === session.branchId;
      if (!allowed) {
        return sendErr(res, 403, "OUT_OF_SCOPE", "Actor cannot query foreign instruction reference", "لا يملك الموظف صلاحية الاستعلام عن هذا المرجع");
      }
      return sendJson(res, 200, rec);
    }

    if (method === "POST" && pathname === "/api/v1/p3/corporate/suppliers") {
      if (session.role !== "CORP_PREPARER" && session.role !== "CORP_SIGNATORY") {
        return sendErr(res, 403, "OUT_OF_SCOPE", "Corporate role required", "صلاحية الشركات مطلوبة");
      }
      state.suppliers[0].status = "SETTLED";
      state.suppliers[0].reasonEn = "Settled via simulated peer rail";
      state.suppliers[0].reasonAr = "تمت التسوية عبر نظام المقاصة التجريبي";
      return sendJson(res, 200, { suppliers: state.suppliers });
    }

    if (method === "POST" && pathname === "/api/v1/p3/corporate/facility/draw") {
      if (session.role !== "CORP_PREPARER" && session.role !== "CORP_SIGNATORY") {
        return sendErr(res, 403, "OUT_OF_SCOPE", "Corporate role required", "صلاحية الشركات مطلوبة");
      }
      const body = await readJsonBody(req);
      const draw = BigInt(body.amountPiastres || "0");
      if (draw <= 0n) return sendErr(res, 422, "INVALID_AMOUNT", "Positive draw amount required", "مبلغ السحب غير صالح");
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
        if (amt <= 0n) return sendErr(res, 422, "INVALID_AMOUNT", "Positive deposit amount required", "مبلغ الإيداع غير صالح");
        const acct = state.positions[body.accountId];
        if (!acct) return sendErr(res, 404, "NOT_FOUND", "Account not found", "الحساب غير موجود");
        const postingRef = nextId("POST-TDEP");
        acct.availablePiastres = addBigInt(acct.availablePiastres, amt);
        acct.bookedPiastres = addBigInt(acct.bookedPiastres, amt);
        till.currentBalancePiastres = addBigInt(till.currentBalancePiastres, amt);
        state.entries.push({
          entryId: nextId("ENT"),
          postingId: postingRef,
          accountId: acct.accountId,
          side: "C",
          amountPiastres: amt.toString(),
          businessDate: state.businessDate,
          timestampUtc: "2026-05-10T10:18:00Z",
          descriptionEn: `Cash deposit at ${till.tillId}`,
          descriptionAr: `إيداع نقدي عبر ${till.tillId}`
        });
        state.closeSnapshot.grossDebitsPiastres = addBigInt(state.closeSnapshot.grossDebitsPiastres, amt);
        state.closeSnapshot.grossCreditsPiastres = addBigInt(state.closeSnapshot.grossCreditsPiastres, amt);
        receipt = recordReceipt(nextId("cli-tdep"), idem, till.branchId, {
          postingReference: postingRef,
          instructionReference: nextId("INST"),
          division: acct.division,
          amountPiastres: amt.toString(),
          status: "SETTLED",
          debitPartyMasked: till.tillId,
          creditPartyMasked: acct.maskedId
        });
      } else if (body.action === "WITHDRAW") {
        const amt = BigInt(body.amountPiastres || "0");
        if (amt <= 0n) return sendErr(res, 422, "INVALID_AMOUNT", "Positive withdrawal amount required", "مبلغ السحب غير صالح");
        const acct = state.positions[body.accountId];
        if (!acct) return sendErr(res, 404, "NOT_FOUND", "Account not found", "الحساب غير موجود");
        if (BigInt(acct.availablePiastres) < amt || BigInt(till.currentBalancePiastres) < amt) {
          return sendErr(res, 422, "INSUFFICIENT_FUNDS", "Insufficient cash or balance", "النقد أو الرصيد غير كافٍ");
        }
        const postingRef = nextId("POST-TWD");
        acct.availablePiastres = subBigInt(acct.availablePiastres, amt);
        acct.bookedPiastres = subBigInt(acct.bookedPiastres, amt);
        till.currentBalancePiastres = subBigInt(till.currentBalancePiastres, amt);
        state.entries.push({
          entryId: nextId("ENT"),
          postingId: postingRef,
          accountId: acct.accountId,
          side: "D",
          amountPiastres: amt.toString(),
          businessDate: state.businessDate,
          timestampUtc: "2026-05-10T10:33:00Z",
          descriptionEn: `Branch teller cash withdrawal (${till.tillId})`,
          descriptionAr: `سحب نقدي من الفرع (${till.tillId})`
        });
        state.closeSnapshot.grossDebitsPiastres = addBigInt(state.closeSnapshot.grossDebitsPiastres, amt);
        state.closeSnapshot.grossCreditsPiastres = addBigInt(state.closeSnapshot.grossCreditsPiastres, amt);
        receipt = recordReceipt(nextId("cli-twd"), idem, till.branchId, {
          postingReference: postingRef,
          instructionReference: nextId("INST"),
          division: acct.division,
          amountPiastres: amt.toString(),
          status: "SETTLED",
          debitPartyMasked: acct.maskedId,
          creditPartyMasked: till.tillId
        });
      } else if (body.action === "CLOSE_COUNT") {
        const counted = BigInt(body.amountPiastres || "-1");
        if (counted < 0n) return sendErr(res, 422, "INVALID_AMOUNT", "Non-negative count required", "قيمة الجرد غير صالحة");
        till.closingCountedPiastres = counted.toString();
        const diff = BigInt(till.currentBalancePiastres) - counted;
        till.shortagePiastres = diff > 0n ? diff.toString() : "0";
        if (diff > 0n) {
          till.shortageCaseId = "CASE-B02-SHORT-01";
          till.recountStatus = "PENDING_RECOUNT";
          state.closeSnapshot.cleanCloseBlocked = true;
          state.closeSnapshot.blockReasonEn = `Unresolved till shortage (${diff.toString()} piastres) at ${till.tillId}`;
          state.closeSnapshot.blockReasonAr = `عجز نقدي غير مسوى (${diff.toString()} قرش) في ${till.tillId}`;
          pushActivity("TILL_SHORTAGE", till.branchId, `Shortage opened ${till.shortageCaseId}`, `تم فتح حالة عجز ${till.shortageCaseId}`);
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

    if (method === "POST" && pathname === "/api/v1/p3/branch/vault") {
      if (session.role !== "BRANCH_MANAGER") {
        return sendErr(res, 403, "OUT_OF_SCOPE", "Branch Manager grant required for dual-custody vault release", "صلاحية مدير الفرع مطلوبة لحركة الخزينة");
      }
      const body = await readJsonBody(req);
      const w1 = String(body.witness1 || "").trim();
      const w2 = String(body.witness2 || "").trim();
      if (!w1 || !w2 || w1 === w2) {
        return sendErr(res, 422, "INVALID_WITNESS", "Two distinct witnesses required for B01 dual custody", "مطلوب شاهدان مختلفان للرقابة الثنائية");
      }
      const relId = nextId("VAULT-REL");
      state.employeeOps.vaultReleases.push({
        releaseId: relId,
        amountPiastres: String(body.amountPiastres || "100000"),
        witness1: w1,
        witness2: w2
      });
      return sendJson(res, 200, {
        messageEn: `B01 dual-custody release ${relId} recorded (${w1} ≠ ${w2}).`,
        messageAr: `تم توثيق حركة الخزينة ${relId} بالرقابة الثنائية (${w1} ≠ ${w2}).`
      });
    }

    if (method === "POST" && pathname === "/api/v1/p3/kiosk/withdraw") {
      if (session.role !== "CUSTOMER") {
        return sendErr(res, 403, "OUT_OF_SCOPE", "Customer ATM card session required", "جلسة بطاقة العميل مطلوبة");
      }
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
      if (amt <= 0n) return sendErr(res, 422, "INVALID_AMOUNT", "Positive ATM withdrawal required", "مبلغ السحب غير صالح");
      const emp = state.positions["acct-emp-01"];
      if (BigInt(emp.availablePiastres) < amt || BigInt(state.atm.cassettePiastres) < amt) {
        return sendErr(res, 422, "INSUFFICIENT_FUNDS", "Insufficient ATM or account balance", "رصيد الجهاز أو الحساب لا يكفي");
      }
      const postingRef = nextId("POST-ATM");
      emp.availablePiastres = subBigInt(emp.availablePiastres, amt);
      emp.bookedPiastres = subBigInt(emp.bookedPiastres, amt);
      state.atm.cassettePiastres = subBigInt(state.atm.cassettePiastres, amt);
      state.entries.push({
        entryId: nextId("ENT"),
        postingId: postingRef,
        accountId: emp.accountId,
        side: "D",
        amountPiastres: amt.toString(),
        businessDate: state.businessDate,
        timestampUtc: "2026-05-10T10:34:00Z",
        descriptionEn: `ATM cash withdrawal (${state.atm.atmId})`,
        descriptionAr: `سحب نقدي من الصراف الآلي (${state.atm.atmId})`
      });
      const receipt = recordReceipt(body.clientInstructionId || nextId("cli-kiosk"), idem, "CUSTOMER", {
        postingReference: postingRef,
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
      if (session.role !== "STAFF_OPS") {
        return sendErr(res, 403, "OUT_OF_SCOPE", "Staff Operations workspace grant required", "صلاحية موظف العمليات مطلوبة");
      }
      const body = await readJsonBody(req);
      if (body.action === "TEST_SELF_GRANT_E16") {
        return sendErr(res, 403, "SELF_APPROVAL", "Self-grant of conflicting role prohibited.", "يُحظر منح الصلاحية الذاتي أو تعارض الأدوار.");
      }
      if (body.action === "ACTIVATE_E01") {
        if (state.applications.length > 0) state.applications[0].status = "ACTIVATED";
        return sendJson(res, 200, { messageEn: "E01 activated verified application.", messageAr: "تم تفعيل الطلب في E01." });
      }
      if (body.action === "PUBLISH_E02_V2") {
        state.employeeOps.productVersion += 1;
        return sendJson(res, 200, {
          messageEn: `E02 published tariff v${state.employeeOps.productVersion} (v1 preserved).`,
          messageAr: `تم نشر الإصدار v${state.employeeOps.productVersion} في E02 مع حفظ v1.`
        });
      }
      if (body.action === "RELEASE_E03_MURABAHA") {
        if (!body.possessionVerified) {
          return sendErr(res, 422, "ASSET_NOT_POSSESSED", "Islamic Murabaha resale blocked without possession evidence.", "يُمنع بيع المرابحة قبل إثبات التملك والقبض.");
        }
        state.employeeOps.murabahaPossessionVerified = true;
        return sendJson(res, 200, {
          messageEn: "E03 verified asset possession and cleared Murabaha resale.",
          messageAr: "تم التحقق من القبض وإجازة إعادة بيع المرابحة في E03."
        });
      }
      if (body.action === "PROPOSE_E04_RESTRUCTURE") {
        return sendJson(res, 200, {
          messageEn: "E04 restructuring proposed; original schedule preserved for checker review.",
          messageAr: "تم اقتراح إعادة الهيكلة في E04 مع حفظ الجدول الأصلي لمراجعة المدقق."
        });
      }
      if (body.action === "FLAG_E05_TIMEOUT") {
        state.employeeOps.clearingTimeoutCaseId = "CLR-TIMEOUT-001";
        return sendJson(res, 200, {
          messageEn: "E05 marked clearing timeout as PENDING pending peer reply.",
          messageAr: "تم تعليق مهلة المقاصة في E05 بانتظار الرد القاطع."
        });
      }
      if (body.action === "REFUND_E06_DISPUTE") {
        if (state.employeeOps.disputeRefundCount >= 1) {
          return sendErr(res, 409, "DUPLICATE_REFUND", "Duplicate card dispute refund blocked.", "يُمنع تكرار رد النزاع على البطاقة.");
        }
        state.employeeOps.disputeRefundCount += 1;
        return sendJson(res, 200, {
          messageEn: "E06 authorized unused-hold refund once.",
          messageAr: "تم اعتماد رد الحجز غير المستخدم مرة واحدة في E06."
        });
      }
      if (body.action === "RESPOND_E07_SUPPORT") {
        return sendJson(res, 200, {
          messageEn: "E07 customer-safe response issued; confidential notes withheld.",
          messageAr: "صدر رد آمن للعميل في E07 مع حجب الملاحظات السرية."
        });
      }
      if (body.action === "GRANT_REVOKE_E16") {
        state.employees[0].revokedPrevious = true;
        return sendJson(res, 200, {
          messageEn: "E16 transferred grant and revoked previous assignment.",
          messageAr: "تم نقل الصلاحية في E16 وإلغاء التكليف السابق."
        });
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
