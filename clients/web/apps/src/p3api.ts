export interface ActorSession {
  authenticated: boolean;
  actorId: string;
  displayNameEn: string;
  displayNameAr: string;
  role: string;
  branchId: string;
  divisionScope: "CONV" | "ISL" | "ALL";
  grants: string[];
  businessDate: string;
  policyVersion: string;
}

export interface ApiResult<T> {
  ok: boolean;
  status: number;
  data?: T;
  error?: {
    code: string;
    messageEn: string;
    messageAr: string;
    correlationId: string;
  };
  networkError?: boolean;
}

export interface P3Receipt {
  postingReference: string;
  instructionReference: string;
  clientInstructionId: string;
  idempotencyKey: string;
  timestampUtc: string;
  businessDate: string;
  division: "CONV" | "ISL";
  policyVersion: string;
  amountPiastres: string;
  status: "AWAITING_APPROVAL" | "POSTED" | "SETTLED" | "REJECTED" | "REVERSED" | "UNKNOWN";
  debitPartyMasked: string;
  creditPartyMasked: string;
  note?: string;
}

export interface PositionSnapshot {
  accountId: string;
  labelEn: string;
  labelAr: string;
  maskedId: string;
  division: "CONV" | "ISL";
  branchId: string;
  bookedPiastres: string;
  availablePiastres: string;
  reservedPiastres: string;
  asOfUtc: string;
  businessDate: string;
  version: number;
}

export interface LedgerEntryRecord {
  entryId: string;
  postingId: string;
  accountId: string;
  side: "D" | "C";
  amountPiastres: string;
  businessDate: string;
  timestampUtc: string;
  descriptionEn: string;
  descriptionAr: string;
  linkedOriginalId?: string;
}

export interface FinancingSnapshot {
  contractId: string;
  division: "CONV" | "ISL";
  titleEn: string;
  titleAr: string;
  principalOrCostPiastres: string;
  accruedOrProfitPiastres: string;
  deferredProfitRemainingPiastres: string;
  remainingCostBasisPiastres: string;
  totalObligationPiastres: string;
  grossOutstandingPiastres: string;
  installmentAmountPiastres: string;
  installmentsPaid: number;
  installmentsTotal: number;
  daysElapsed: number;
  rateBps: number;
  rateShockInvariant: boolean;
  possessionEvidenced: boolean;
  settlementQuote?: {
    quoteId: string;
    payoffPiastres: string;
    principalComponentPiastres: string;
    profitOrInterestComponentPiastres: string;
    validThroughDate: string;
    division: "CONV" | "ISL";
  };
}

export interface PayrollBatchRecord {
  batchId: string;
  clientInstructionId: string;
  idempotencyKey: string;
  preparerActorId: string;
  approverActorId: string | null;
  revision: number;
  status: "AWAITING_APPROVAL" | "POSTED" | "SETTLED" | "REJECTED";
  debitAccountId: string;
  debitAccountMasked: string;
  creditAccountId: string;
  amountPiastres: string;
  feesPiastres: string;
  businessDate: string;
  division: "CONV" | "ISL";
  items: Array<{
    itemId: string;
    recipientMasked: string;
    amountPiastres: string;
    status: "SETTLED" | "REJECTED" | "PENDING";
    failureReasonEn?: string;
    failureReasonAr?: string;
  }>;
  receipt?: P3Receipt;
}

export interface TillState {
  tillId: string;
  branchId: string;
  shiftOpen: boolean;
  assignedTellerId: string;
  openingPiastres: string;
  currentBalancePiastres: string;
  closingCountedPiastres: string | null;
  shortagePiastres: string;
  shortageCaseId: string | null;
  recountStatus: "NONE" | "PENDING_RECOUNT" | "CONFIRMED_SHORTAGE" | "ADJUSTED";
}

export interface AtmState {
  atmId: string;
  branchId: string;
  cassettePiastres: string;
  uncertainInvestigationCaseId: string | null;
}

export interface ApplicationDraftRecord {
  applicationId: string;
  applicantName: string;
  ownershipSummary: string;
  division: "CONV" | "ISL";
  status: "DRAFT" | "HANDED_OFF_E01" | "PENDING_KYC" | "ACTIVATED";
  beneficialOwnersResolved: boolean;
  submittedByActorId: string;
}

export interface ComplaintRecord {
  complaintId: string;
  accountId: string;
  subject: string;
  status: "REGISTERED" | "RESPONDED" | "OBJECTED_SECOND_REVIEW" | "ESCALATED";
  referenceSlaDays: number;
  responseSlaDays: number;
  objectionSlaDays: number;
  customerSafeNoteEn: string;
  customerSafeNoteAr: string;
  secondReviewerId: string | null;
}

export interface SnapshotOverview {
  runMode: string;
  businessDate: string;
  policyVersion: string;
  assignedTaskCount: number;
  lastUpdatedUtc: string;
  positions: Record<string, PositionSnapshot>;
  entries: LedgerEntryRecord[];
  payrollBatches: PayrollBatchRecord[];
  financing: FinancingSnapshot[];
  tills: Record<string, TillState>;
  atm: AtmState;
  complaints: ComplaintRecord[];
  applications: ApplicationDraftRecord[];
  card: {
    cardId: string;
    maskedPan: string;
    frozen: boolean;
    dailyLimitPiastres: string;
    authorizedPiastres: string;
    capturedPiastres: string;
    releasedPiastres: string;
    refundedPiastres: string;
    netDebitPiastres: string;
    disputeId: string | null;
    disputeStatus: string;
  } | null;
  bills: Array<{
    billId: string;
    supplierNameEn: string;
    supplierNameAr: string;
    amountPiastres: string;
    status: "SETTLED" | "FAILED" | "CANCELLED" | "SCHEDULED";
    scheduledDate: string;
  }>;
  suppliers: Array<{
    itemId: string;
    supplierMasked: string;
    amountPiastres: string;
    duplicateFlag: boolean;
    status: "QUEUED" | "SETTLED" | "RETURNED";
    reasonEn: string;
    reasonAr: string;
  }>;
  facility: {
    facilityId: string;
    limitPiastres: string;
    utilizedPiastres: string;
    availablePiastres: string;
  } | null;
  closeSnapshot: {
    periodId: string;
    cleanCloseBlocked: boolean;
    blockReasonEn: string | null;
    blockReasonAr: string | null;
    grossDebitsPiastres: string;
    grossCreditsPiastres: string;
    signedDigest: string;
  };
  mandateChanges: Array<{
    requestId: string;
    proposedActorId: string;
    status: "PENDING_INDEPENDENT_VERIFICATION" | "VERIFIED";
    grantsNewRights: boolean;
  }>;
  employees: Array<{
    actorId: string;
    role: string;
    branchId: string;
    revokedPrevious: boolean;
  }>;
  employeeOps: {
    productVersion: number;
    murabahaPossessionVerified: boolean;
    clearingTimeoutCaseId: string | null;
    disputeRefundCount: number;
    vaultReleases: Array<{ releaseId: string; amountPiastres: string; witness1: string; witness2: string }>;
  };
  activity: Array<{
    seq: number;
    eventId: string;
    kind: string;
    scopeBranch: string | null;
    businessDate: string;
    timestampUtc: string;
    summaryEn: string;
    summaryAr: string;
  }>;
}

async function requestJson<T>(url: string, init: RequestInit = {}): Promise<ApiResult<T>> {
  try {
    const headers = new Headers(init.headers ?? {});
    if (init.body && !headers.has("Content-Type")) {
      headers.set("Content-Type", "application/json");
    }
    const resp = await fetch(url, {
      ...init,
      credentials: "include",
      headers
    });
    const text = await resp.text();
    let parsed: Record<string, unknown> = {};
    if (text) {
      try {
        parsed = JSON.parse(text) as Record<string, unknown>;
      } catch {
        parsed = {};
      }
    }
    if (!resp.ok) {
      const errObj = parsed.error as
        | { code?: string; messageEn?: string; messageAr?: string; correlationId?: string }
        | undefined;
      return {
        ok: false,
        status: resp.status,
        error: {
          code: errObj?.code ?? `HTTP_${resp.status}`,
          messageEn: errObj?.messageEn ?? `Request failed (${resp.status})`,
          messageAr: errObj?.messageAr ?? `فشل الطلب (${resp.status})`,
          correlationId: errObj?.correlationId ?? "corr-unknown"
        },
        networkError: resp.status >= 502
      };
    }
    return { ok: true, status: resp.status, data: parsed as unknown as T };
  } catch {
    return {
      ok: false,
      status: 0,
      error: {
        code: "OFFLINE_UNCERTAIN",
        messageEn: "Transport connection dropped before acknowledgement.",
        messageAr: "انقطع الاتصال قبل استلام التأكيد.",
        correlationId: "corr-transport-drop"
      },
      networkError: true
    };
  }
}

export const p3Api = {
  getMe: () => requestJson<{ session: ActorSession }>("/api/v1/auth/me"),
  login: (actorId: string) =>
    requestJson<{ session: ActorSession }>("/api/v1/auth/login", {
      method: "POST",
      body: JSON.stringify({ actorId })
    }),
  logout: () => requestJson<{ ok: true }>("/api/v1/auth/logout", { method: "POST" }),
  getState: () => requestJson<SnapshotOverview>("/api/v1/p3/state"),
  saveApplicationDraft: (payload: {
    applicationId: string;
    applicantName: string;
    ownershipSummary: string;
    division: "CONV" | "ISL";
    submitToE01: boolean;
  }) =>
    requestJson<{ application: ApplicationDraftRecord }>("/api/v1/p3/applications", {
      method: "POST",
      body: JSON.stringify(payload)
    }),
  openRetailAccount: (division: "CONV" | "ISL", consentAccepted: boolean) =>
    requestJson<{ application: ApplicationDraftRecord }>("/api/v1/p3/accounts/open", {
      method: "POST",
      body: JSON.stringify({ division, consentAccepted })
    }),
  postTransfer: (
    payload: {
      clientInstructionId: string;
      debitAccountId: string;
      creditAccountId: string;
      amountPiastres: string;
      reverseOriginalPostingId?: string;
    },
    idempotencyKey: string
  ) =>
    requestJson<{ receipt: P3Receipt }>("/api/v1/p3/transfers", {
      method: "POST",
      headers: { "Idempotency-Key": idempotencyKey },
      body: JSON.stringify(payload)
    }),
  payBill: (action: "PAY_ONCE" | "CANCEL_FUTURE", billId: string) =>
    requestJson<{ bills: SnapshotOverview["bills"] }>("/api/v1/p3/bills", {
      method: "POST",
      body: JSON.stringify({ action, billId })
    }),
  cardAction: (action: "TOGGLE_FREEZE" | "RAISE_DISPUTE" | "DECIDE_REFUND", idempotencyKey?: string) =>
    requestJson<{ card: SnapshotOverview["card"] }>("/api/v1/p3/cards", {
      method: "POST",
      headers: idempotencyKey ? { "Idempotency-Key": idempotencyKey } : {},
      body: JSON.stringify({ action })
    }),
  requestFinancingQuote: (contractId: string) =>
    requestJson<{ financing: FinancingSnapshot }>("/api/v1/p3/financing/quote", {
      method: "POST",
      body: JSON.stringify({ contractId })
    }),
  submitComplaint: (payload: { action: "LODGE" | "OBJECT_ESCALATE"; accountId: string; subject?: string; complaintId?: string }) =>
    requestJson<{ complaint: ComplaintRecord }>("/api/v1/p3/complaints", {
      method: "POST",
      body: JSON.stringify(payload)
    }),
  proposeMandateChange: (proposedActorId: string) =>
    requestJson<{ mandateChanges: SnapshotOverview["mandateChanges"] }>("/api/v1/p3/corporate/mandates", {
      method: "POST",
      body: JSON.stringify({ proposedActorId })
    }),
  preparePayroll: (
    payload: {
      clientInstructionId: string;
      debitAccountId: string;
      creditAccountId: string;
      amountPiastres: string;
      division: "CONV" | "ISL";
    },
    idempotencyKey: string
  ) =>
    requestJson<{ batch: PayrollBatchRecord }>("/api/v1/p3/payroll/prepare", {
      method: "POST",
      headers: { "Idempotency-Key": idempotencyKey },
      body: JSON.stringify(payload)
    }),
  approvePayroll: (
    batchId: string,
    payload: { expectedRevision: number; note: string; clientInstructionId: string },
    idempotencyKey: string
  ) =>
    requestJson<{ batch: PayrollBatchRecord; receipt: P3Receipt }>(
      `/api/v1/p3/payroll/${encodeURIComponent(batchId)}/approve`,
      {
        method: "POST",
        headers: { "Idempotency-Key": idempotencyKey },
        body: JSON.stringify(payload)
      }
    ),
  lookupInstructionByClient: (clientInstructionId: string) =>
    requestJson<{
      found: boolean;
      status?: "AWAITING_APPROVAL" | "POSTED" | "SETTLED" | "REJECTED";
      instructionId?: string;
      postingReference?: string;
      receipt?: P3Receipt;
    }>(`/api/v1/instructions/by-client/${encodeURIComponent(clientInstructionId)}`),
  submitSuppliers: () =>
    requestJson<{ suppliers: SnapshotOverview["suppliers"] }>("/api/v1/p3/corporate/suppliers", {
      method: "POST"
    }),
  drawFacility: (amountPiastres: string) =>
    requestJson<{ facility: SnapshotOverview["facility"] }>("/api/v1/p3/corporate/facility/draw", {
      method: "POST",
      body: JSON.stringify({ amountPiastres })
    }),
  injectApprovalFault: () =>
    requestJson<{ armed: boolean }>("/api/v1/test/fault", {
      method: "POST",
      body: JSON.stringify({ dropNextApprovalResponse: true })
    }),
  tellerAction: (
    payload: {
      action: "OPEN_SHIFT" | "DEPOSIT" | "WITHDRAW" | "CLOSE_COUNT";
      tillId: string;
      accountId?: string;
      amountPiastres?: string;
    },
    idempotencyKey: string
  ) =>
    requestJson<{ till: TillState; receipt?: P3Receipt }>("/api/v1/p3/teller", {
      method: "POST",
      headers: { "Idempotency-Key": idempotencyKey },
      body: JSON.stringify(payload)
    }),
  recountShortage: (tillId: string) =>
    requestJson<{ till: TillState }>("/api/v1/p3/branch/recount", {
      method: "POST",
      body: JSON.stringify({ tillId })
    }),
  releaseVault: (witness1: string, witness2: string, amountPiastres: string) =>
    requestJson<{ messageEn: string; messageAr: string }>("/api/v1/p3/branch/vault", {
      method: "POST",
      body: JSON.stringify({ witness1, witness2, amountPiastres })
    }),
  kioskWithdraw: (
    payload: { amountPiastres: string; uncertainDispense?: boolean; clientInstructionId: string },
    idempotencyKey: string
  ) =>
    requestJson<{ atm: AtmState; receipt?: P3Receipt; investigationCaseId?: string }>(
      "/api/v1/p3/kiosk/withdraw",
      {
        method: "POST",
        headers: { "Idempotency-Key": idempotencyKey },
        body: JSON.stringify(payload)
      }
    ),
  eg07Probe: (probe: "AML_SEARCH" | "CLOSED_ACCOUNT") =>
    requestJson<{ allowed: boolean }>(`/api/v1/p3/restricted/${probe.toLowerCase()}`),
  employeeAction: (
    action:
      | "ACTIVATE_E01"
      | "PUBLISH_E02_V2"
      | "RELEASE_E03_MURABAHA"
      | "PROPOSE_E04_RESTRUCTURE"
      | "FLAG_E05_TIMEOUT"
      | "REFUND_E06_DISPUTE"
      | "RESPOND_E07_SUPPORT"
      | "TEST_SELF_GRANT_E16"
      | "GRANT_REVOKE_E16"
      | "RUN_E12_CLOSE",
    extra?: Record<string, unknown>
  ) =>
    requestJson<{ messageEn: string; messageAr: string }>("/api/v1/p3/employee/action", {
      method: "POST",
      body: JSON.stringify({ action, ...(extra ?? {}) })
    })
};
