export type InstructionRecoveryStatus =
  | "IDLE"
  | "REVIEWING"
  | "SUBMITTING"
  | "UNKNOWN"
  | "POSTED"
  | "SETTLED"
  | "REJECTED";

export interface IdempotentInstructionState {
  clientInstructionId: string;
  idempotencyKey: string;
  amountPiastres: string;
  division: "CONV" | "ISL";
  businessDate: string;
  status: InstructionRecoveryStatus;
  instructionId: string | null;
  postingReference: string | null;
  retryCount: number;
  lastErrorCode: string | null;
}

export function createInitialInstructionState(
  clientInstructionId: string,
  idempotencyKey: string,
  amountPiastres: string,
  division: "CONV" | "ISL" = "CONV",
  businessDate = "2026-05-10"
): IdempotentInstructionState {
  return {
    clientInstructionId,
    idempotencyKey,
    amountPiastres,
    division,
    businessDate,
    status: "REVIEWING",
    instructionId: null,
    postingReference: null,
    retryCount: 0,
    lastErrorCode: null
  };
}

export function markTransportUncertain(
  state: IdempotentInstructionState,
  errorCode = "OFFLINE_UNCERTAIN"
): IdempotentInstructionState {
  return {
    ...state,
    status: "UNKNOWN",
    lastErrorCode: errorCode
  };
}

export function applyAuthoritativeLookup(
  state: IdempotentInstructionState,
  serverRecord: {
    found: boolean;
    status?: "AWAITING_APPROVAL" | "POSTED" | "SETTLED" | "REJECTED";
    instructionId?: string;
    postingReference?: string;
  }
): IdempotentInstructionState {
  if (!serverRecord.found) {
    return {
      ...state,
      retryCount: state.retryCount + 1,
      lastErrorCode: null
    };
  }
  const mapped: InstructionRecoveryStatus =
    serverRecord.status === "SETTLED"
      ? "SETTLED"
      : serverRecord.status === "POSTED"
        ? "POSTED"
        : serverRecord.status === "REJECTED"
          ? "REJECTED"
          : "REVIEWING";
  return {
    ...state,
    status: mapped,
    instructionId: serverRecord.instructionId ?? state.instructionId,
    postingReference: serverRecord.postingReference ?? state.postingReference,
    retryCount: state.retryCount + 1,
    lastErrorCode: null
  };
}

export function canSubmitSecondPayment(state: IdempotentInstructionState): boolean {
  // Never permit issuing a fresh duplicate payment while an uncertain or committed instruction exists
  return state.status === "IDLE" || state.status === "REVIEWING";
}
