import fixtures from "../../../design/fixtures/f5-fixtures.json" with { type: "json" };
import type { ApiError, PayrollRequest } from "./contracts.js";
import { normalizeEgpInput } from "./money.js";

export type PaymentLifecycleState =
  | "PENDING_APPROVAL"
  | "POSTED"
  | "PENDING_SETTLEMENT"
  | "SETTLED"
  | "REJECTED"
  | "REVERSED";

export type ReviewActorId = "prep-nile-01" | "sig-nile-02";

export interface PayrollReviewState {
  clientInstructionId: string;
  idempotencyKey: string;
  instructionId: string;
  postingId: string | null;
  debitAccountId: string;
  debitAccountMasked: string;
  creditAccountId: string;
  creditAccountMasked: string;
  beneficiaryEn: string;
  beneficiaryAr: string;
  amountInput: string;
  normalizedPiastres: string;
  feesPiastres: string;
  division: "CONV" | "ISL";
  businessDate: string;
  revision: number;
  viewedRevision: number;
  preparerActorId: ReviewActorId;
  activeActorId: ReviewActorId;
  state: PaymentLifecycleState;
  decisionNote: string;
  submissionsSent: number;
  statusChecksSent: number;
  disconnectedUncertain: boolean;
  lastError: ApiError | null;
  lastSubmittedPayload: PayrollRequest | null;
}

export function createInitialPayrollReviewState(): PayrollReviewState {
  const f = fixtures.payrollContractFixture;
  return {
    clientInstructionId: f.clientInstructionId,
    idempotencyKey: f.idempotencyKey,
    instructionId: f.instructionId,
    postingId: null,
    debitAccountId: f.debitAccountId,
    debitAccountMasked: f.debitAccountMasked,
    creditAccountId: f.creditAccountId,
    creditAccountMasked: f.creditAccountMasked,
    beneficiaryEn: "Employee B · Synthetic Payroll Beneficiary",
    beneficiaryAr: "الموظف ب · مستفيد رواتب تجريبي",
    amountInput: "3,000.00",
    normalizedPiastres: f.amount.piastres,
    feesPiastres: f.fees.piastres,
    division: "CONV",
    businessDate: fixtures.businessDate,
    revision: f.revision,
    viewedRevision: f.revision,
    preparerActorId: "prep-nile-01",
    activeActorId: "prep-nile-01",
    state: "PENDING_APPROVAL",
    decisionNote: "",
    submissionsSent: 1,
    statusChecksSent: 0,
    disconnectedUncertain: false,
    lastError: null,
    lastSubmittedPayload: {
      clientInstructionId: f.clientInstructionId,
      debitAccountId: f.debitAccountId,
      items: [
        {
          itemId: f.itemId,
          creditAccountId: f.creditAccountId,
          amount: { currency: "EGP", piastres: f.amount.piastres }
        }
      ]
    }
  };
}

export const companyOpening = 1_000_000n;

export function matchesSubmission(state: PayrollReviewState): boolean {
  const parsed = normalizeEgpInput(state.amountInput);
  return parsed.ok && parsed.piastres === state.normalizedPiastres &&
    state.normalizedPiastres === state.lastSubmittedPayload?.items[0]?.amount.piastres;
}

export function submitPayrollDraft(state: PayrollReviewState): PayrollReviewState {
  if (state.state !== "PENDING_APPROVAL" || state.disconnectedUncertain ||
      state.activeActorId !== state.preparerActorId || matchesSubmission(state)) return state;
  const norm = normalizeEgpInput(state.amountInput);
  if (!norm.ok || !norm.money) {
    return {
      ...state,
      lastError: {
        code: "INVALID_AMOUNT",
        correlationId: `req-invalid-${state.submissionsSent + 1}`,
        retryable: false,
        fields: ["amount"]
      }
    };
  }
  if (norm.piastresBigInt > companyOpening) {
    return { ...state, lastError: { code: "INSUFFICIENT_FUNDS", correlationId: "req-limit", retryable: false, fields: ["amount"] } };
  }
  const revision = state.revision + 1;
  const payload: PayrollRequest = {
    clientInstructionId: state.clientInstructionId,
    debitAccountId: state.debitAccountId,
    items: [
      {
        itemId: fixtures.payrollContractFixture.itemId,
        creditAccountId: state.creditAccountId,
        amount: norm.money
      }
    ]
  };
  return {
    ...state,
    normalizedPiastres: norm.piastres,
    revision,
    viewedRevision: revision,
    idempotencyKey: fixtures.payrollContractFixture.idempotencyKey + "-r" + revision,
    decisionNote: "",
    state: "PENDING_APPROVAL",
    postingId: null,
    submissionsSent: state.submissionsSent + 1,
    disconnectedUncertain: false,
    lastError: null,
    lastSubmittedPayload: payload
  };
}

export function decidePayrollApproval(
  state: PayrollReviewState,
  decision: "APPROVE" | "REJECT"
): PayrollReviewState {
  if (state.state !== "PENDING_APPROVAL" || state.disconnectedUncertain || !matchesSubmission(state)) return state;
  if (state.activeActorId === state.preparerActorId) {
    return {
      ...state,
      lastError: {
        code: "SELF_APPROVAL",
        correlationId: "req-self-approval-403",
        retryable: false,
        fields: ["actorId"]
      }
    };
  }
  if (state.viewedRevision !== state.revision) {
    return {
      ...state,
      lastError: {
        code: "STALE_REVISION",
        correlationId: "req-stale-rev-409",
        retryable: true,
        fields: ["revision"]
      }
    };
  }
  if (decision === "REJECT") {
    return {
      ...state,
      state: "REJECTED",
      postingId: null,
      disconnectedUncertain: false,
      lastError: null
    };
  }
  return {
    ...state,
    state: "POSTED",
    postingId: fixtures.payrollContractFixture.postingId,
    disconnectedUncertain: false,
    lastError: null
  };
}

export function retrieveUncertainStatus(state: PayrollReviewState): PayrollReviewState {
  return {
    ...state,
    disconnectedUncertain: false,
    statusChecksSent: state.statusChecksSent + 1,
    lastError: null
  };
}

export interface KioskSessionState {
  active: boolean;
  secondsRemaining: number;
  customerNameEn: string | null;
  customerNameAr: string | null;
  maskedAccount: string | null;
  availablePiastres: string | null;
  atmCashPiastres: string;
  lastReceiptRef: string | null;
  clearedAtUtc: string | null;
}

export function createActiveKioskSession(): KioskSessionState {
  return {
    active: true,
    secondsRemaining: 30,
    customerNameEn: "Employee B (Synthetic Cardholder)",
    customerNameAr: "الموظف ب (حامل بطاقة تجريبية)",
    maskedAccount: "EMP-••••-812",
    availablePiastres: "300000",
    atmCashPiastres: "500000",
    lastReceiptRef: null,
    clearedAtUtc: null
  };
}

export function executeKioskWithdrawal(session: KioskSessionState): KioskSessionState {
  if (!session.active || !session.availablePiastres) return session;
  const avail = BigInt(session.availablePiastres);
  const atm = BigInt(session.atmCashPiastres);
  const withdraw = 50000n;
  if (avail < withdraw || atm < withdraw) return session;
  return {
    ...session,
    availablePiastres: (avail - withdraw).toString(),
    atmCashPiastres: (atm - withdraw).toString(),
    lastReceiptRef: "ATM-B-2026-0301-0500"
  };
}

export function clearKioskSession(session: KioskSessionState): KioskSessionState {
  return {
    active: false,
    secondsRemaining: 0,
    customerNameEn: null,
    customerNameAr: null,
    maskedAccount: null,
    availablePiastres: null,
    atmCashPiastres: session.atmCashPiastres,
    lastReceiptRef: null,
    clearedAtUtc: "2026-03-01T08:05:00Z"
  };
}
