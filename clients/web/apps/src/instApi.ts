export interface InstResponse<T> {
  ok: boolean;
  status: number;
  data?: T;
  code?: string;
  message?: string;
}

async function callInst<T>(method: "GET" | "POST", path: string, body?: unknown, idemKey?: string): Promise<InstResponse<T>> {
  const headers: Record<string, string> = { "Content-Type": "application/json" };
  if (method === "POST") {
    headers["Idempotency-Key"] = idemKey ?? `inst-ui-${Date.now()}-${Math.random().toString(16).slice(2, 8)}`;
  }
  const res = await fetch(path, {
    method,
    credentials: "include",
    headers,
    body: method === "POST" ? JSON.stringify(body ?? {}) : undefined
  });
  const text = await res.text();
  let parsed: unknown = undefined;
  try { parsed = text ? JSON.parse(text) : undefined; } catch { /* ignore */ }
  if (!res.ok) {
    const err = parsed as { code?: string; error?: { code?: string; messageEn?: string; messageAr?: string } } | undefined;
    return {
      ok: false,
      status: res.status,
      code: err?.error?.code ?? err?.code ?? `HTTP_${res.status}`,
      message: err?.error?.messageEn ?? text
    };
  }
  return { ok: true, status: res.status, data: parsed as T };
}

export const instApi = {
  getLadder: () => callInst<Record<string, unknown>>("GET", "/api/v1/institutional/treasury/ladder"),
  getCollateral: () => callInst<Record<string, unknown>>("GET", "/api/v1/institutional/treasury/collateral"),
  evalRisk: (book = "CONSOLIDATED") => callInst<Record<string, unknown>>("POST", "/api/v1/institutional/risk/evaluate", { book }),
  getEscalations: () => callInst<Record<string, unknown>>("GET", "/api/v1/institutional/risk/escalations"),
  probeSuppression: () => callInst<Record<string, unknown>>("POST", "/api/v1/institutional/risk/suppress", { reason: "Suppression probe" }),
  getComplianceReports: () => callInst<Record<string, unknown>>("GET", "/api/v1/institutional/compliance/reports"),
  getAmlCases: () => callInst<Record<string, unknown>>("GET", "/api/v1/institutional/aml/cases"),
  getSnapshots: () => callInst<Record<string, unknown>>("GET", "/api/v1/institutional/snapshots"),
  inspectSnapshot: (snapshotId: string, inspectorRole: "INTERNAL_AUDITOR" | "EXTERNAL_AUDITOR") =>
    callInst<Record<string, unknown>>("POST", `/api/v1/institutional/snapshots/${snapshotId}/inspect`, { inspectorRole }),
  verifyGovernance: () => callInst<Record<string, unknown>>("GET", "/api/v1/institutional/governance/verify"),
  getMeetings: () => callInst<Record<string, unknown>>("GET", "/api/v1/institutional/governance/meetings"),
  getPrivacyDisclosures: () => callInst<Record<string, unknown>>("GET", "/api/v1/institutional/privacy/disclosures"),
  submitSeriousFinding: (snapshotId: string, findingText: string) =>
    callInst<Record<string, unknown>>("POST", "/api/v1/institutional/supervision/serious-findings", { snapshotId, findingText })
};
