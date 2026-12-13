import type {
  ApiError,
  ApprovalRequest,
  ApprovalResponse,
  Entry,
  IdentityScope,
  Instruction,
  Money,
  PaymentPosted,
  PayrollItem,
  PayrollRequest,
  PayrollResponse,
  Position,
  ReversalRequest,
  Statement,
  TransferRequest
} from "../../../contracts/generated/ts/index.js";
import {
  activityEndpoint,
  approvePayrollEndpoint,
  entriesEndpoint,
  getInstructionEndpoint,
  positionEndpoint,
  reverseEndpoint,
  submitPayrollEndpoint,
  transferEndpoint
} from "../../../contracts/generated/ts/index.js";

export type {
  ApiError,
  ApprovalRequest,
  ApprovalResponse,
  Entry,
  IdentityScope,
  Instruction,
  Money,
  PaymentPosted,
  PayrollItem,
  PayrollRequest,
  PayrollResponse,
  Position,
  ReversalRequest,
  Statement,
  TransferRequest
};

export const CONTRACT_ENDPOINTS = {
  submitPayrollEndpoint,
  approvePayrollEndpoint,
  transferEndpoint,
  getInstructionEndpoint,
  reverseEndpoint,
  positionEndpoint,
  entriesEndpoint,
  activityEndpoint
} as const;

export const MAX_PIASTRE_INT64 = 9223372036854775807n;
export const CONTRACT_ID_PATTERN = /^[A-Za-z0-9._:-]{1,128}$/;
export const POSITIVE_PIASTRE_PATTERN = /^[1-9][0-9]{0,18}$/;
export const SIGNED_PIASTRE_PATTERN = /^(0|-?[1-9][0-9]*)$/;
export const BUSINESS_DATE_PATTERN = /^[0-9]{4}-[0-9]{2}-[0-9]{2}$/;

export function isValidContractMoney(value: unknown): value is Money {
  if (!value || typeof value !== "object") return false;
  const candidate = value as Record<string, unknown>;
  if (candidate.currency !== "EGP") return false;
  if (typeof candidate.piastres !== "string") return false;
  if (!POSITIVE_PIASTRE_PATTERN.test(candidate.piastres)) return false;
  try {
    const parsed = BigInt(candidate.piastres);
    return parsed >= 1n && parsed <= MAX_PIASTRE_INT64;
  } catch {
    return false;
  }
}

export function isValidPayrollRequest(req: PayrollRequest): boolean {
  if (!CONTRACT_ID_PATTERN.test(req.clientInstructionId)) return false;
  if (!CONTRACT_ID_PATTERN.test(req.debitAccountId)) return false;
  if (!Array.isArray(req.items) || req.items.length < 1) return false;
  return req.items.every(
    (item) =>
      CONTRACT_ID_PATTERN.test(item.itemId) &&
      CONTRACT_ID_PATTERN.test(item.creditAccountId) &&
      isValidContractMoney(item.amount)
  );
}

export function isValidPosition(pos: Position): boolean {
  return (
    pos.currency === "EGP" &&
    SIGNED_PIASTRE_PATTERN.test(pos.booked) &&
    SIGNED_PIASTRE_PATTERN.test(pos.available) &&
    /^(0|[1-9][0-9]*)$/.test(pos.reserved) &&
    Number.isInteger(pos.version) &&
    pos.version >= 1 &&
    pos.asOf.endsWith("Z")
  );
}

export function isValidStatement(stmt: Statement): boolean {
  return (
    CONTRACT_ID_PATTERN.test(stmt.upperBound) &&
    typeof stmt.nextCursor === "string" &&
    Array.isArray(stmt.entries) &&
    stmt.entries.every(
      (entry) =>
        CONTRACT_ID_PATTERN.test(entry.entryId) &&
        CONTRACT_ID_PATTERN.test(entry.postingId) &&
        (entry.side === "D" || entry.side === "C") &&
        BUSINESS_DATE_PATTERN.test(entry.businessDate) &&
        isValidContractMoney(entry.amount)
    )
  );
}
