import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import type {
  CloseSnapshot,
  Entry,
  Position,
  TillReceipt,
  TillReconciliation
} from "../../../../contracts/generated/ts/index.js";
import {
  api,
  ApiClientError,
  type ActivityEvent,
  type WorkspaceContext,
  type WorkspaceInstruction
} from "./api.js";
import { egpToPiastres, formatPiastres, tr, translateError, type Locale } from "./i18n.js";

function initialLocale(): Locale {
  const params = new URLSearchParams(window.location.search);
  return params.get("lang") === "ar" ? "ar" : "en";
}

function makeKey(prefix: string): string {
  const rand = crypto.randomUUID().replaceAll("-", "").slice(0, 12);
  return `${prefix}-${rand}`;
}

export function App() {
  const [locale, setLocale] = useState<Locale>(initialLocale);
  const [ctx, setCtx] = useState<WorkspaceContext | null>(null);
  const [loading, setLoading] = useState(true);
  const [errorCode, setErrorCode] = useState<string | null>(null);
  const [statusMessage, setStatusMessage] = useState<string | null>(null);

  // Teller state (preserved across EN <-> AR toggles)
  const [selectedTillId, setSelectedTillId] = useState<string>("");
  const [tellerAccountRef, setTellerAccountRef] = useState("company-a");
  const [tellerAmount, setTellerAmount] = useState("10000.00");
  const [tellerClientInstId, setTellerClientInstId] = useState(() => makeKey("till"));
  const [tellerReqKey, setTellerReqKey] = useState(() => makeKey("req"));
  const [countedAmount, setCountedAmount] = useState("4500.00");
  const [countAttempt, setCountAttempt] = useState("1");
  const [lastReceipt, setLastReceipt] = useState<TillReceipt | null>(null);
  const [lastCount, setLastCount] = useState<TillReconciliation | null>(null);

  // Payroll submit & approval state (preserved across EN <-> AR toggles)
  const [payrollClientInstId, setPayrollClientInstId] = useState("corp-payroll-007");
  const [payrollSubmitKey, setPayrollSubmitKey] = useState(() => makeKey("pay-sub"));
  const [payrollDebitRef, setPayrollDebitRef] = useState("company-a");
  const [payrollCreditRef, setPayrollCreditRef] = useState("employee-b");
  const [payrollAmount, setPayrollAmount] = useState("3000.00");
  const [selectedInstId, setSelectedInstId] = useState<string>("");
  const [approveKey] = useState<string>(() => makeKey("pay-app"));
  const [pendingRetryKey, setPendingRetryKey] = useState<string | null>(null);
  const [lastPostingIds, setLastPostingIds] = useState<string[]>([]);

  // Employee statement & SSE live stream state
  const [selectedAccountRef, setSelectedAccountRef] = useState<string>("");
  const [livePosition, setLivePosition] = useState<Position | null>(null);
  const [entries, setEntries] = useState<Entry[]>([]);
  const [sseConnected, setSseConnected] = useState(false);
  const [sseResynced, setSseResynced] = useState(false);
  const [events, setEvents] = useState<ActivityEvent[]>([]);
  const seenEventIdsRef = useRef<Set<string>>(new Set());
  const cursorRef = useRef<string>("0");
  const sseRef = useRef<EventSource | null>(null);

  // Reviewer & daily close state
  const [reviewNotes, setReviewNotes] = useState<Record<string, string>>({});
  const [snapshot, setSnapshot] = useState<CloseSnapshot | null>(null);

  useEffect(() => {
    document.documentElement.lang = locale === "ar" ? "ar-EG" : "en";
    document.documentElement.dir = locale === "ar" ? "rtl" : "ltr";
  }, [locale]);

  const loadAccountData = useCallback(async (accountRef: string) => {
    if (!accountRef) return;
    const [pos, stmt] = await Promise.all([api.position(accountRef), api.entries(accountRef)]);
    setLivePosition(pos);
    setEntries(stmt.entries);
  }, []);

  const refreshContext = useCallback(async () => {
    try {
      const data = await api.me();
      setCtx(data);
      setSelectedTillId((prev) => prev || data.tills[0]?.cashUnitId || "");
      setSelectedInstId((prev) => prev || data.instructions[0]?.instructionId || "");
      const acctRef = selectedAccountRef || data.accounts[0]?.reference || "";
      if (acctRef) {
        setSelectedAccountRef(acctRef);
        await loadAccountData(acctRef);
      }
    } catch (err) {
      if (err instanceof ApiClientError && err.status === 401) {
        setCtx(null);
      }
    } finally {
      setLoading(false);
    }
  }, [loadAccountData, selectedAccountRef]);

  useEffect(() => {
    void refreshContext();
  }, [refreshContext]);

  const disconnectStream = useCallback(() => {
    if (sseRef.current) {
      sseRef.current.close();
      sseRef.current = null;
    }
    setSseConnected(false);
  }, []);

  const connectStream = useCallback(
    (opts: { cursor?: string; simulateGap?: boolean } = {}) => {
      disconnectStream();
      const useCursor = opts.cursor ?? cursorRef.current;
      const params = new URLSearchParams();
      if (useCursor && useCursor !== "0") params.set("cursor", useCursor);
      if (opts.simulateGap) params.set("simulateGap", "true");
      const url = `/v1/activity${params.toString() ? "?" + params.toString() : ""}`;
      const es = new EventSource(url);
      sseRef.current = es;

      es.onopen = () => setSseConnected(true);
      es.onerror = () => setSseConnected(false);

      const handleEvent = (ev: MessageEvent) => {
        if (ev.lastEventId) cursorRef.current = ev.lastEventId;
        const parsed = JSON.parse(ev.data) as ActivityEvent;
        if (!seenEventIdsRef.current.has(parsed.eventId)) {
          seenEventIdsRef.current.add(parsed.eventId);
          setEvents((prev) => [...prev, parsed]);
        }
        if (selectedAccountRef) {
          void loadAccountData(selectedAccountRef);
        }
      };

      es.addEventListener("payment.posted.v1", handleEvent as EventListener);
      es.addEventListener("payment.submitted.v1", handleEvent as EventListener);
      es.addEventListener("payment.rejected.v1", handleEvent as EventListener);
      es.addEventListener("period.closing.v1", handleEvent as EventListener);
      es.addEventListener("period.sealed.v1", handleEvent as EventListener);
      es.addEventListener("cash.count.recorded.v1", handleEvent as EventListener);
      es.addEventListener("cash.count.reviewed.v1", handleEvent as EventListener);
      es.addEventListener("gap", () => {
        setSseResynced(true);
        if (selectedAccountRef) {
          void loadAccountData(selectedAccountRef);
        }
        void refreshContext();
      });
    },
    [disconnectStream, loadAccountData, refreshContext, selectedAccountRef]
  );

  useEffect(() => {
    if (!ctx) return;
    connectStream();
    return () => disconnectStream();
  }, [ctx?.actorId, connectStream, disconnectStream]);

  const selectedInst: WorkspaceInstruction | undefined = useMemo(
    () => ctx?.instructions.find((i) => i.instructionId === selectedInstId) ?? ctx?.instructions[0],
    [ctx, selectedInstId]
  );

  const selectedTill = useMemo(
    () => ctx?.tills.find((t) => t.cashUnitId === selectedTillId) ?? ctx?.tills[0],
    [ctx, selectedTillId]
  );

  const runAction = async (fn: () => Promise<void>) => {
    setErrorCode(null);
    setStatusMessage(null);
    try {
      await fn();
      await refreshContext();
    } catch (err) {
      if (err instanceof ApiClientError) {
        setErrorCode(err.code);
      } else {
        setErrorCode("UNKNOWN");
      }
    }
  };

  const handleFundTill = () =>
    runAction(async () => {
      if (!selectedTill) return;
      const receipt = await api.fundTill(
        selectedTill.cashUnitId,
        {
          clientInstructionId: tellerClientInstId || "open-b-001",
          allocationKey: "opening-capital-v1",
          amount: { currency: "EGP", piastres: "500000" }
        },
        tellerReqKey
      );
      await refreshContext();
      setLastReceipt(receipt);
      setTellerClientInstId(makeKey("till"));
      setTellerReqKey(makeKey("req"));
    });

  const handleCashMovement = (kind: "deposit" | "withdraw") =>
    runAction(async () => {
      if (!selectedTill) return;
      const piastres = egpToPiastres(tellerAmount);
      if (!piastres) throw new ApiClientError(400, { code: "INVALID_INPUT", correlationId: "", retryable: false, fields: ["amount"] });
      const body = {
        clientInstructionId: tellerClientInstId,
        accountReference: tellerAccountRef,
        amount: { currency: "EGP" as const, piastres }
      };
      const receipt =
        kind === "deposit"
          ? await api.depositCash(selectedTill.cashUnitId, body, tellerReqKey)
          : await api.withdrawCash(selectedTill.cashUnitId, body, tellerReqKey);
      await refreshContext();
      setLastReceipt(receipt);
      setTellerClientInstId(makeKey("till"));
      setTellerReqKey(makeKey("req"));
    });

  const handleCountTill = () =>
    runAction(async () => {
      if (!selectedTill || !ctx) return;
      const piastres = egpToPiastres(countedAmount);
      if (!piastres) throw new ApiClientError(400, { code: "INVALID_INPUT", correlationId: "", retryable: false, fields: ["countedPiastres"] });
      const rec = await api.countTill(
        selectedTill.cashUnitId,
        {
          businessDate: ctx.businessDate,
          attempt: Number(countAttempt) || 1,
          countedPiastres: piastres
        },
        tellerReqKey
      );
      setLastCount(rec);
      setTellerReqKey(makeKey("req"));
    });

  const handleSubmitPayroll = () =>
    runAction(async () => {
      const piastres = egpToPiastres(payrollAmount);
      if (!piastres) throw new ApiClientError(400, { code: "INVALID_INPUT", correlationId: "", retryable: false, fields: ["amount"] });
      const resp = await api.submitPayroll(
        {
          clientInstructionId: payrollClientInstId,
          debitAccountId: payrollDebitRef,
          items: [
            {
              itemId: "salary-01",
              creditAccountId: payrollCreditRef,
              amount: { currency: "EGP", piastres }
            }
          ]
        },
        payrollSubmitKey
      );
      await refreshContext();
      setSelectedInstId(resp.instructionId);
      setStatusMessage(`${resp.instructionId} (${resp.state})`);
    });

  const handleDecidePayroll = async (decision: "APPROVE" | "REJECT", keyOverride?: string) => {
    if (!selectedInst) return;
    const keyToUse = keyOverride ?? approveKey;
    setErrorCode(null);
    setStatusMessage(null);
    try {
      const resp = await api.approvePayroll(
        selectedInst.instructionId,
        { revision: selectedInst.revision, decision },
        keyToUse
      );
      setPendingRetryKey(null);
      setLastPostingIds(resp.postingIds);
      setStatusMessage(`${resp.state}: ${resp.postingIds.join(", ")}`);
      await refreshContext();
    } catch (err) {
      if (err instanceof ApiClientError) {
        setErrorCode(err.code);
        if (err.retryable || err.code === "NETWORK_INTERRUPTED") {
          setPendingRetryKey(keyToUse);
        }
      } else {
        setErrorCode("UNKNOWN");
      }
    }
  };

  const handleReviewCount = (cashCountId: string) =>
    runAction(async () => {
      const note = reviewNotes[cashCountId] ?? "";
      const res = await api.reviewCount(cashCountId, { note }, makeKey("rev-cnt"));
      setLastCount(res);
    });

  const handleClosePeriod = (periodId: string, businessDate: string) =>
    runAction(async () => {
      const st = await api.closePeriod(
        periodId,
        { clientInstructionId: `close-${businessDate}`, businessDate },
        makeKey("close")
      );
      setStatusMessage(`${st.periodId}: ${st.state}`);
    });

  const handleLoadSnapshot = (periodId: string) =>
    runAction(async () => {
      const snap = await api.getSnapshot(periodId);
      setSnapshot(snap);
    });

  const hasTeller = (ctx?.tills.length ?? 0) > 0 && (ctx?.roles.includes("HEAD_TELLER") ?? false);
  const hasPayroll = (ctx?.roles.some((r) => r === "COMPANY_PREPARER" || r === "COMPANY_SIGNATORY") ?? false);
  const hasEmployee = (ctx?.accounts.length ?? 0) > 0;
  const hasReviewClose = (ctx?.roles.some((r) => r === "BRANCH_MANAGER" || r === "CONTROLLER") ?? false);

  return (
    <>
      <div className="sim-banner" data-testid="sim-banner">
        <span>{tr(locale, "simBanner")}</span>
        {ctx && (
          <span className="mono" data-testid="sim-run-id">
            {tr(locale, "runLabel")}: {ctx.simulationId} · {ctx.policy}
          </span>
        )}
      </div>

      <header className="topbar no-print">
        <div className="topbar__brand">
          <svg width="34" height="34" viewBox="0 0 32 32" fill="none" aria-hidden="true">
            <rect x="3" y="25" width="26" height="3" rx="1.5" fill="#C5933A" />
            <path d="M5 23V16C5 9.925 9.925 5 16 5C22.075 5 27 9.925 27 16V23" stroke="#E5C787" strokeWidth="2.6" strokeLinecap="round" />
            <path d="M10.5 23V16.5C10.5 13.462 12.962 11 16 11C19.038 11 21.5 13.462 21.5 16.5V23" stroke="#C5933A" strokeWidth="2.2" strokeLinecap="round" />
            <circle cx="16" cy="7.5" r="1.8" fill="#FBF4E4" />
          </svg>
          <div className="topbar__brand-text">
            <span className="topbar__title">{tr(locale, "brand")}</span>
            <span className="topbar__sub">{tr(locale, "subtitle")}</span>
          </div>
        </div>
        <div className="topbar__actions">
          <button
            type="button"
            className="secondary"
            data-testid="lang-toggle"
            onClick={() => setLocale((l) => (l === "en" ? "ar" : "en"))}
          >
            {tr(locale, "switchLang")}
          </button>
          {ctx && (
            <>
              <button
                type="button"
                className="secondary"
                data-testid="refresh-btn"
                onClick={() => void refreshContext()}
              >
                {tr(locale, "refresh")}
              </button>
              <button
                type="button"
                className="secondary"
                data-testid="print-btn"
                onClick={() => window.print()}
              >
                {tr(locale, "printBtn")}
              </button>
              <button
                type="button"
                className="danger"
                data-testid="logout-btn"
                onClick={async () => {
                  disconnectStream();
                  await api.logout();
                  setCtx(null);
                }}
              >
                {tr(locale, "signOut")}
              </button>
            </>
          )}
        </div>
      </header>

      <main className="container">
        <section className="guide-banner no-print" data-testid="day-guide-banner">
          <div style={{ display: "flex", flexWrap: "wrap", justifyContent: "space-between", alignItems: "center", gap: "0.5rem" }}>
            <strong style={{ color: "#0B1F2E" }}>{tr(locale, "guideTitle")}</strong>
            <span style={{ fontSize: "0.8rem", fontWeight: 700, padding: "0.2rem 0.65rem", borderRadius: 999, background: "#FBF4E4", border: "1px solid #C5933A", color: "#5C2D06" }}>
              {tr(locale, "guideBadge")}
            </span>
          </div>
          <p className="section-intro">{tr(locale, "guideSummary")}</p>
          <div className="form-row">
            <details className="guide-details">
              <summary>{tr(locale, "guideStepsTitle")}</summary>
              <ol style={{ margin: "0.4rem 0 0.2rem", paddingInlineStart: "1.25rem", display: "grid", gap: "0.35rem", fontSize: "0.875rem" }}>
                <li>{tr(locale, "guideStep1")}</li>
                <li>{tr(locale, "guideStep2")}</li>
                <li>{tr(locale, "guideStep3")}</li>
              </ol>
            </details>
            <details className="guide-details">
              <summary>{tr(locale, "glossaryTitle")}</summary>
              <div className="glossary-grid">
                <div className="glossary-item"><strong>{tr(locale, "glossaryAvailableTitle")}</strong><span>{tr(locale, "glossaryAvailableDef")}</span></div>
                <div className="glossary-item"><strong>{tr(locale, "glossaryDualControlTitle")}</strong><span>{tr(locale, "glossaryDualControlDef")}</span></div>
                <div className="glossary-item"><strong>{tr(locale, "glossaryIdempotencyTitle")}</strong><span>{tr(locale, "glossaryIdempotencyDef")}</span></div>
                <div className="glossary-item"><strong>{tr(locale, "glossaryCloseTitle")}</strong><span>{tr(locale, "glossaryCloseDef")}</span></div>
              </div>
            </details>
          </div>
        </section>

        {loading && <div className="card">...</div>}

        {!loading && !ctx && (
          <section className="card" data-testid="login-card">
            <h2>{tr(locale, "signInHeading")}</h2>
            <p>{tr(locale, "signInHint")}</p>
            <div className="btn-row">
              <a href={`/auth/login?client=bank-web&lang=${locale}`}>
                <button type="button" data-testid="login-web">{tr(locale, "signInWeb")}</button>
              </a>
              <a href={`/auth/login?client=bank-ops&lang=${locale}`}>
                <button type="button" className="secondary" data-testid="login-ops">{tr(locale, "signInOps")}</button>
              </a>
              <a href={`/auth/login?client=bank-audit&lang=${locale}`}>
                <button type="button" className="secondary" data-testid="login-audit">{tr(locale, "signInAudit")}</button>
              </a>
            </div>
          </section>
        )}

        {ctx && (
          <>
            <section className="card" data-testid="session-meta">
              <div className="meta-grid">
                <div className="meta-item">
                  <div className="meta-item__label">{tr(locale, "actorLabel")}</div>
                  <div className="meta-item__value" data-testid="actor-alias">{ctx.alias}</div>
                </div>
                <div className="meta-item">
                  <div className="meta-item__label">{tr(locale, "dateLabel")}</div>
                  <div className="meta-item__value num-ltr" data-testid="business-date">{ctx.businessDate}</div>
                </div>
                <div className="meta-item">
                  <div className="meta-item__label">{tr(locale, "clockLabel")}</div>
                  <div className="meta-item__value mono" data-testid="clock-instant">{ctx.clockInstant}</div>
                </div>
              </div>
              {errorCode && (
                <div className="alert alert--error" role="alert" data-testid="error-banner" data-error-code={errorCode}>
                  {tr(locale, "errorPrefix")} ({errorCode}): {translateError(locale, errorCode)}
                </div>
              )}
              {statusMessage && (
                <div className="alert alert--ok" data-testid="status-banner">
                  {statusMessage}
                </div>
              )}
            </section>

            {hasTeller && selectedTill && (
              <section className="card" data-testid="teller-section">
                <h2>{tr(locale, "tellerTitle")}</h2>
                <div className="form-row">
                  <label className="field">
                    {tr(locale, "tillSelect")}
                    <select
                      data-testid="till-select"
                      value={selectedTill.cashUnitId}
                      onChange={(e) => setSelectedTillId(e.target.value)}
                    >
                      {ctx.tills.map((t) => (
                        <option key={t.cashUnitId} value={t.cashUnitId}>
                          {t.code} ({t.book})
                        </option>
                      ))}
                    </select>
                  </label>
                  <div className="meta-item">
                    <div className="meta-item__label">{tr(locale, "tillBalance")}</div>
                    <div className="meta-item__value num-ltr" data-testid="till-balance">
                      {formatPiastres(selectedTill.balancePiastres, locale)}
                    </div>
                  </div>
                </div>

                <div className="form-row">
                  <label className="field">
                    {tr(locale, "accountRef")}
                    <input
                      data-testid="teller-account-input"
                      value={tellerAccountRef}
                      onChange={(e) => setTellerAccountRef(e.target.value)}
                    />
                  </label>
                  <label className="field">
                    {tr(locale, "amountEgp")}
                    <input
                      data-testid="teller-amount-input"
                      value={tellerAmount}
                      onChange={(e) => setTellerAmount(e.target.value)}
                    />
                  </label>
                  <label className="field">
                    {tr(locale, "clientInstId")}
                    <input
                      data-testid="teller-client-id-input"
                      value={tellerClientInstId}
                      onChange={(e) => setTellerClientInstId(e.target.value)}
                    />
                  </label>
                </div>

                <div className="btn-row no-print">
                  <button type="button" data-testid="fund-till-btn" onClick={() => void handleFundTill()}>
                    {tr(locale, "fundBtn")}
                  </button>
                  <button type="button" data-testid="deposit-btn" onClick={() => void handleCashMovement("deposit")}>
                    {tr(locale, "depositBtn")}
                  </button>
                  <button type="button" data-testid="withdraw-btn" onClick={() => void handleCashMovement("withdraw")}>
                    {tr(locale, "withdrawBtn")}
                  </button>
                </div>

                <div className="form-row no-print">
                  <label className="field">
                    {tr(locale, "countedEgp")}
                    <input
                      data-testid="count-amount-input"
                      value={countedAmount}
                      onChange={(e) => setCountedAmount(e.target.value)}
                    />
                  </label>
                  <label className="field">
                    {tr(locale, "attemptLabel")}
                    <input
                      data-testid="count-attempt-input"
                      value={countAttempt}
                      onChange={(e) => setCountAttempt(e.target.value)}
                    />
                  </label>
                </div>
                <div className="btn-row no-print">
                  <button type="button" className="secondary" data-testid="count-till-btn" onClick={() => void handleCountTill()}>
                    {tr(locale, "countBtn")}
                  </button>
                </div>

                {lastReceipt && (
                  <div className="meta-item" data-testid="receipt-panel">
                    <h3>{tr(locale, "receiptTitle")}</h3>
                    <div className="mono">Journal: {lastReceipt.journalId}</div>
                    <div className="num-ltr">{formatPiastres(lastReceipt.cashUnitBalancePiastres, locale)}</div>
                  </div>
                )}

                {lastCount && (
                  <div className="meta-item" data-testid="count-result-panel">
                    <div>{tr(locale, "expectedLabel")}: <span className="num-ltr" data-testid="count-expected">{formatPiastres(lastCount.expectedPiastres, locale)}</span></div>
                    <div>{tr(locale, "countedLabel")}: <span className="num-ltr" data-testid="count-counted">{formatPiastres(lastCount.countedPiastres, locale)}</span></div>
                    <div>{tr(locale, "varianceLabel")}: <span className="num-ltr" data-testid="count-variance">{formatPiastres(lastCount.variancePiastres, locale)}</span> ({lastCount.status})</div>
                  </div>
                )}
              </section>
            )}

            {hasPayroll && (
              <section className="card" data-testid="payroll-section">
                <h2>{tr(locale, "payrollTitle")}</h2>
                {ctx.roles.includes("COMPANY_PREPARER") && (
                  <>
                    <div className="form-row">
                      <label className="field">
                        {tr(locale, "clientInstId")}
                        <input
                          data-testid="payroll-client-id"
                          value={payrollClientInstId}
                          onChange={(e) => setPayrollClientInstId(e.target.value)}
                        />
                      </label>
                      <label className="field">
                        {tr(locale, "accountRef")}
                        <input
                          data-testid="payroll-debit-ref"
                          value={payrollDebitRef}
                          onChange={(e) => setPayrollDebitRef(e.target.value)}
                        />
                      </label>
                      <label className="field">
                        {tr(locale, "recipientRef")}
                        <input
                          data-testid="payroll-credit-ref"
                          value={payrollCreditRef}
                          onChange={(e) => setPayrollCreditRef(e.target.value)}
                        />
                      </label>
                      <label className="field">
                        {tr(locale, "amountEgp")}
                        <input
                          data-testid="payroll-amount"
                          value={payrollAmount}
                          onChange={(e) => setPayrollAmount(e.target.value)}
                        />
                      </label>
                    </div>
                    <div className="btn-row no-print">
                      <button type="button" data-testid="submit-payroll-btn" onClick={() => void handleSubmitPayroll()}>
                        {tr(locale, "submitPayrollBtn")}
                      </button>
                      <button
                        type="button"
                        className="secondary"
                        data-testid="fresh-payroll-key-btn"
                        onClick={() => setPayrollSubmitKey(makeKey("pay-sub"))}
                      >
                        New Key
                      </button>
                    </div>
                  </>
                )}

                {selectedInst && (
                  <div className="meta-item" data-testid="payroll-review-card">
                    <div className="meta-grid">
                      <div>
                        <div className="meta-item__label">{tr(locale, "instructionLabel")}</div>
                        <div className="meta-item__value mono" data-testid="review-inst-id">{selectedInst.instructionId}</div>
                      </div>
                      <div>
                        <div className="meta-item__label">{tr(locale, "clientInstId")}</div>
                        <div className="meta-item__value mono" data-testid="review-client-id">{selectedInst.clientInstructionId}</div>
                      </div>
                      <div>
                        <div className="meta-item__label">{tr(locale, "revisionLabel")}</div>
                        <div className="meta-item__value" data-testid="review-revision">{selectedInst.revision}</div>
                      </div>
                      <div>
                        <div className="meta-item__label">{tr(locale, "amountEgp")}</div>
                        <div className="meta-item__value num-ltr" data-testid="review-amount">
                          {formatPiastres(selectedInst.totalPiastres, locale)}
                        </div>
                      </div>
                      <div>
                        <div className="meta-item__label">{tr(locale, "idempotencyKey")}</div>
                        <div className="meta-item__value mono" data-testid="review-idempotency-key">
                          {pendingRetryKey ?? approveKey}
                        </div>
                      </div>
                      <div>
                        <div className="meta-item__label">{tr(locale, "stateLabel")}</div>
                        <div className="meta-item__value" data-testid="review-state">{selectedInst.state}</div>
                      </div>
                    </div>
                    {lastPostingIds.length > 0 && (
                      <div className="mono" data-testid="review-postings">
                        {tr(locale, "postingLabel")}: {lastPostingIds.join(", ")}
                      </div>
                    )}
                    <div className="btn-row no-print" style={{ marginTop: "0.75rem" }}>
                      <button
                        type="button"
                        data-testid="approve-payroll-btn"
                        disabled={selectedInst.state !== "PENDING_APPROVAL"}
                        onClick={() => void handleDecidePayroll("APPROVE")}
                      >
                        {tr(locale, "approveBtn")}
                      </button>
                      <button
                        type="button"
                        className="danger"
                        data-testid="reject-payroll-btn"
                        disabled={selectedInst.state !== "PENDING_APPROVAL"}
                        onClick={() => void handleDecidePayroll("REJECT")}
                      >
                        {tr(locale, "rejectBtn")}
                      </button>
                      {pendingRetryKey && (
                        <button
                          type="button"
                          className="secondary"
                          data-testid="retry-approve-btn"
                          onClick={() => void handleDecidePayroll("APPROVE", pendingRetryKey)}
                        >
                          {tr(locale, "retryApproveBtn")}
                        </button>
                      )}
                    </div>
                  </div>
                )}
              </section>
            )}

            {hasEmployee && (
              <section className="card" data-testid="statement-panel">
                <h2>{tr(locale, "employeeTitle")}</h2>
                <div className="meta-grid">
                  <div className="meta-item">
                    <div className="meta-item__label">{tr(locale, "accountRef")}</div>
                    <div className="meta-item__value mono" data-testid="active-account-ref">{selectedAccountRef}</div>
                  </div>
                  {livePosition && (
                    <>
                      <div className="meta-item">
                        <div className="meta-item__label">{tr(locale, "bookedLabel")}</div>
                        <div className="meta-item__value num-ltr" data-testid="account-booked">
                          {formatPiastres(livePosition.booked, locale)}
                        </div>
                      </div>
                      <div className="meta-item">
                        <div className="meta-item__label">{tr(locale, "availableLabel")}</div>
                        <div className="meta-item__value num-ltr" data-testid="account-available">
                          {formatPiastres(livePosition.available, locale)}
                        </div>
                      </div>
                    </>
                  )}
                </div>

                <h3>{tr(locale, "statementTitle")}</h3>
                {entries.length === 0 ? (
                  <p>{tr(locale, "noEntries")}</p>
                ) : (
                  <table data-testid="entries-table">
                    <thead>
                      <tr>
                        <th>{tr(locale, "colIndex")}</th>
                        <th>{tr(locale, "colDate")}</th>
                        <th>{tr(locale, "colSide")}</th>
                        <th>{tr(locale, "colAmount")}</th>
                        <th>{tr(locale, "colPosting")}</th>
                      </tr>
                    </thead>
                    <tbody>
                      {entries.map((e) => (
                        <tr key={e.entryId} data-testid="entry-row">
                          <td>{e.entryId}</td>
                          <td className="num-ltr">{e.businessDate}</td>
                          <td>{e.side}</td>
                          <td className="num-ltr">{formatPiastres(e.amount.piastres, locale)}</td>
                          <td className="mono">{e.postingId}</td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                )}

                <h3>{tr(locale, "activityTitle")}</h3>
                <div className="btn-row no-print">
                  <span data-testid="sse-status">
                    {sseResynced
                      ? tr(locale, "sseResynced")
                      : sseConnected
                        ? tr(locale, "sseConnected")
                        : tr(locale, "sseDisconnected")}
                  </span>
                  <button type="button" className="secondary" data-testid="sse-disconnect" onClick={disconnectStream}>
                    {tr(locale, "disconnectBtn")}
                  </button>
                  <button type="button" className="secondary" data-testid="sse-reconnect" onClick={() => connectStream({ cursor: "0" })}>
                    {tr(locale, "reconnectBtn")}
                  </button>
                  <button type="button" className="secondary" data-testid="sse-gap" onClick={() => connectStream({ simulateGap: true })}>
                    {tr(locale, "simulateGapBtn")}
                  </button>
                </div>
                {events.length === 0 ? (
                  <p>{tr(locale, "noEvents")}</p>
                ) : (
                  <ul data-testid="activity-list">
                    {events.map((ev) => (
                      <li key={ev.eventId} className="mono" data-testid="activity-row" data-event-id={ev.eventId}>
                        {ev.type} · {ev.postingId ?? ev.aggregateId}
                      </li>
                    ))}
                  </ul>
                )}
              </section>
            )}

            {hasReviewClose && (
              <section className="card" data-testid="review-close-section">
                <h2>{tr(locale, "reviewCloseTitle")}</h2>
                {ctx.cashCounts.map((cnt) => (
                  <div key={cnt.cashCountId} className="meta-item" data-testid={`cash-count-${cnt.cashCountId}`}>
                    <div>
                      {tr(locale, "expectedLabel")}: <strong className="num-ltr">{formatPiastres(cnt.expectedPiastres, locale)}</strong> ·{" "}
                      {tr(locale, "countedLabel")}: <strong className="num-ltr">{formatPiastres(cnt.countedPiastres, locale)}</strong> ·{" "}
                      {tr(locale, "varianceLabel")}: <strong className="num-ltr">{formatPiastres(cnt.variancePiastres, locale)}</strong> ({cnt.status})
                    </div>
                    {cnt.status === "VARIANCE_OPEN" && (
                      <div className="form-row no-print" style={{ marginTop: "0.5rem" }}>
                        <label className="field">
                          {tr(locale, "reviewNoteLabel")}
                          <input
                            data-testid={`review-note-${cnt.cashCountId}`}
                            value={reviewNotes[cnt.cashCountId] ?? ""}
                            onChange={(e) =>
                              setReviewNotes((prev) => ({ ...prev, [cnt.cashCountId]: e.target.value }))
                            }
                          />
                        </label>
                        <button
                          type="button"
                          data-testid={`review-submit-${cnt.cashCountId}`}
                          onClick={() => void handleReviewCount(cnt.cashCountId)}
                        >
                          {tr(locale, "submitReviewBtn")}
                        </button>
                      </div>
                    )}
                  </div>
                ))}

                {ctx.periods.map((p) => (
                  <div key={p.periodId} className="meta-item" data-testid={`period-${p.periodId}`}>
                    <div>
                      <span className="num-ltr">{p.businessDate}</span> · <strong data-testid="period-state">{p.state}</strong> ·{" "}
                      {tr(locale, "unresolvedLabel")}: <strong data-testid="period-unresolved">{p.unresolvedCounts}</strong>
                    </div>
                    <div className="btn-row no-print" style={{ marginTop: "0.5rem" }}>
                      <button
                        type="button"
                        data-testid={`close-period-${p.periodId}`}
                        onClick={() => void handleClosePeriod(p.periodId, p.businessDate)}
                      >
                        {tr(locale, "closePeriodBtn")}
                      </button>
                      <button
                        type="button"
                        className="secondary"
                        data-testid={`load-snapshot-${p.periodId}`}
                        onClick={() => void handleLoadSnapshot(p.periodId)}
                      >
                        {tr(locale, "loadSnapshotBtn")}
                      </button>
                    </div>
                  </div>
                ))}

                {snapshot && (
                  <div className="meta-item" data-testid="snapshot-panel">
                    <h3>{tr(locale, "snapshotTitle")}</h3>
                    <div className="mono">{tr(locale, "cutoffLabel")}: {snapshot.cutoff}</div>
                    <div className="mono">{tr(locale, "sourceDigestLabel")}: {snapshot.sourceDigest}</div>
                    <div className="mono">{tr(locale, "signatureLabel")}: {snapshot.signature}</div>
                    <table>
                      <thead>
                        <tr>
                          <th>{tr(locale, "colBook")}</th>
                          <th>{tr(locale, "colDebits")}</th>
                          <th>{tr(locale, "colCredits")}</th>
                        </tr>
                      </thead>
                      <tbody>
                        {snapshot.totals.map((b) => (
                          <tr key={b.book}>
                            <td>{b.book}</td>
                            <td className="num-ltr">{formatPiastres(b.grossDebitsPiastres, locale)}</td>
                            <td className="num-ltr">{formatPiastres(b.grossCreditsPiastres, locale)}</td>
                          </tr>
                        ))}
                      </tbody>
                    </table>
                  </div>
                )}
              </section>
            )}
          </>
        )}
      </main>
    </>
  );
}
