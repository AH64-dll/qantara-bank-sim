import type {
  ApiError,
  ApprovalRequest,
  ApprovalResponse,
  CloseRequest,
  CloseSnapshot,
  CloseStatus,
  PaymentPosted,
  PayrollRequest,
  PayrollResponse,
  Position,
  Statement,
  TillCount,
  TillFunding,
  TillMovement,
  TillReceipt,
  TillReconciliation,
  TillReview,
  TillStatus
} from "../../../../contracts/generated/ts/index.js";

export interface WorkspaceAccount {
  id: string;
  reference: string;
  book: "CONV" | "ISL";
  position: Position;
}

export interface WorkspacePayrollItem {
  itemId: string;
  creditAccountId: string;
  amountPiastres: string;
  state: string;
  journalId?: string;
}

export interface WorkspaceInstruction {
  instructionId: string;
  clientInstructionId: string;
  state: string;
  revision: number;
  totalPiastres: string;
  actions: string[];
  references: string[];
  items: WorkspacePayrollItem[];
}

export interface WorkspaceContext {
  simulationId: string;
  actorId: string;
  alias: string;
  policy: string;
  businessDate: string;
  clockInstant: string;
  simulation: boolean;
  roles: string[];
  accounts: WorkspaceAccount[];
  tills: TillStatus[];
  instructions: WorkspaceInstruction[];
  cashCounts: TillReconciliation[];
  periods: CloseStatus[];
}

export class ApiClientError extends Error {
  readonly status: number;
  readonly code: string;
  readonly correlationId: string;
  readonly retryable: boolean;

  constructor(status: number, err: ApiError) {
    super(err.code);
    this.status = status;
    this.code = err.code;
    this.correlationId = err.correlationId;
    this.retryable = err.retryable;
  }
}

async function requestJson<T>(
  method: string,
  url: string,
  body?: unknown,
  idempotencyKey?: string
): Promise<T> {
  const headers: Record<string, string> = {};
  if (body !== undefined) headers["Content-Type"] = "application/json";
  if (idempotencyKey) headers["Idempotency-Key"] = idempotencyKey;

  let resp: Response;
  try {
    resp = await fetch(url, {
      method,
      headers,
      credentials: "same-origin",
      body: body !== undefined ? JSON.stringify(body) : undefined
    });
  } catch {
    throw new ApiClientError(0, {
      code: "NETWORK_INTERRUPTED",
      correlationId: "",
      retryable: true,
      fields: []
    });
  }

  if (resp.status === 204) return undefined as T;
  const payload = await resp.json();
  if (!resp.ok) {
    throw new ApiClientError(resp.status, payload as ApiError);
  }
  return payload as T;
}

export const api = {
  me: () => requestJson<WorkspaceContext>("GET", "/auth/me"),
  logout: () => requestJson<void>("POST", "/auth/logout"),
  readTill: (id: string) => requestJson<TillStatus>("GET", `/v1/tills/${encodeURIComponent(id)}`),
  fundTill: (id: string, body: TillFunding, key: string) =>
    requestJson<TillReceipt>("POST", `/v1/tills/${encodeURIComponent(id)}/funding`, body, key),
  depositCash: (id: string, body: TillMovement, key: string) =>
    requestJson<TillReceipt>("POST", `/v1/tills/${encodeURIComponent(id)}/deposits`, body, key),
  withdrawCash: (id: string, body: TillMovement, key: string) =>
    requestJson<TillReceipt>("POST", `/v1/tills/${encodeURIComponent(id)}/withdrawals`, body, key),
  countTill: (id: string, body: TillCount, key: string) =>
    requestJson<TillReconciliation>("POST", `/v1/tills/${encodeURIComponent(id)}/counts`, body, key),
  reviewCount: (id: string, body: TillReview, key: string) =>
    requestJson<TillReconciliation>("POST", `/v1/cash-counts/${encodeURIComponent(id)}/reviews`, body, key),
  submitPayroll: (body: PayrollRequest, key: string) =>
    requestJson<PayrollResponse>("POST", "/v1/payroll", body, key),
  approvePayroll: (id: string, body: ApprovalRequest, key: string) =>
    requestJson<ApprovalResponse>("POST", `/v1/payroll/${encodeURIComponent(id)}/approvals`, body, key),
  position: (ref: string) =>
    requestJson<Position>("GET", `/v1/accounts/${encodeURIComponent(ref)}/position`),
  entries: (ref: string) =>
    requestJson<Statement>("GET", `/v1/accounts/${encodeURIComponent(ref)}/entries`),
  closePeriod: (id: string, body: CloseRequest, key: string) =>
    requestJson<CloseStatus>("POST", `/v1/periods/${encodeURIComponent(id)}/close`, body, key),
  getPeriod: (id: string) =>
    requestJson<CloseStatus>("GET", `/v1/periods/${encodeURIComponent(id)}`),
  getSnapshot: (id: string) =>
    requestJson<CloseSnapshot>("GET", `/v1/periods/${encodeURIComponent(id)}/snapshot`)
};

export type ActivityEvent = PaymentPosted | {
  eventId: string;
  type: string;
  simulationId: string;
  aggregateId: string;
  version: number;
  occurredAt: string;
  postingId?: string;
  businessDate?: string;
  state?: string;
};
