import { useCallback, useEffect, useRef, useState } from "react";
import { BidiText } from "@shared/components/BidiText.js";
import type { Locale } from "@shared/money.js";
import { formatPiastresEgp, tOversight, type OversightKey } from "./i18n.js";

type AppMode = "executive" | "supervision";
type Division = "CONSOLIDATED" | "CONV" | "ISL";

interface SessionInfo {
  actorId: string;
  actorUuid: string;
  role: string;
  runId: string;
}

interface BookMetrics {
  liquidAssetsPiastres?: string;
  netCashOutflows30dPiastres?: string;
  lcrBps?: number;
  nsfrBps?: number;
  maturityGap30dPiastres?: string;
  totalAssetsPiastres?: string;
  totalLiabilitiesPiastres?: string;
  totalEquityPiastres?: string;
  capitalRatioBps?: number;
  liquidityStatus?: string;
  solvencyStatus?: string;
  overallStatus?: string;
  totalIncomePiastres?: string;
  totalExpensePiastres?: string;
  netIncomePiastres?: string;
}

interface ExecOverview {
  runId: string;
  businessDate: string;
  policyVersion: string;
  books?: Record<string, BookMetrics>;
  divisions?: Record<string, BookMetrics>;
  arrearsContractsCount: number;
  shocks: Array<{ id: string; shockKind: string; causalEventId: string; businessDate: string; intensityBps: number; status: string }>;
  escalations: Array<{ id: string; escalationRef: string; kind?: string; resolutionStatus?: string; status?: string; createdAt?: string }>;
  replays: Array<{ scenarioName: string; trialBalanceDigest: string; checkpointRef: string }>;
}

interface SupervisionData {
  runId: string;
  businessDate: string;
  snapshots: Array<{ id: string; asOfDate: string; phase: string; versionNo: number; snapshotDigest: string; published: boolean }>;
  inquiries: Array<{ id: string; inquiryRef: string; snapshotId: string; sourceKind: string; questionText: string; responseText?: string; remediationStatus: string }>;
}

async function apiJson<T>(url: string, init?: RequestInit): Promise<{ ok: boolean; status: number; data?: T; error?: string }> {
  const res = await fetch(url, {
    credentials: "include",
    headers: { "Content-Type": "application/json", ...(init?.headers ?? {}) },
    ...init
  });
  const txt = await res.text();
  let parsed: unknown = undefined;
  try { parsed = txt ? JSON.parse(txt) : undefined; } catch { /* ignore */ }
  if (!res.ok) {
    const errObj = parsed as { error?: { messageEn?: string }; code?: string } | undefined;
    return { ok: false, status: res.status, error: errObj?.error?.messageEn ?? errObj?.code ?? `HTTP ${res.status}` };
  }
  return { ok: true, status: res.status, data: parsed as T };
}

function detectInitialMode(): AppMode {
  if (typeof window === "undefined") return "executive";
  const q = new URLSearchParams(window.location.search).get("app");
  return q === "supervision" ? "supervision" : "executive";
}

function detectInitialLocale(): Locale {
  if (typeof window === "undefined") return "en";
  return new URLSearchParams(window.location.search).get("lang") === "ar" ? "ar" : "en";
}

function statusBadgeClass(st?: string): string {
  if (!st) return "badge";
  if (st.includes("INSOLVENT") || st.includes("BREACH")) return "badge badge--insolvent";
  if (st.includes("STRESS") || st.includes("WARNING") || st.includes("ELEVATED")) return "badge badge--stress";
  return "badge badge--normal";
}

interface StatementVersionItem {
  id: string;
  runId: string;
  snapshotId: string;
  statementKind: string;
  bookLabel: string;
  totalAssetsPiastres: number | string;
  totalLiabilitiesPiastres: number | string;
  totalEquityPiastres: number | string;
  totalIncomePiastres?: number | string;
  totalExpensePiastres?: number | string;
  netIncomePiastres: number | string;
  eliminatedReciprocalPiastres?: number | string;
  statementDigest: string;
}

interface DrilldownSourceRow {
  id: string;
  statementId: string;
  snapshotId: string;
  bookLabel: string;
  glCode: string;
  sourceKind: string;
  journalId: string;
  lineSeq?: number;
  debitAmountPiastres: number | string;
  creditAmountPiastres: number | string;
  netBalancePiastres: number | string;
  eliminated?: boolean;
}

export function OversightApp() {
  const [mode, setMode] = useState<AppMode>(detectInitialMode);
  const [locale, setLocale] = useState<Locale>(detectInitialLocale);
  const [division, setDivision] = useState<Division>("CONSOLIDATED");
  const [session, setSession] = useState<SessionInfo | null>(null);
  const [execData, setExecData] = useState<ExecOverview | null>(null);
  const [supData, setSupData] = useState<SupervisionData | null>(null);
  const [selectedSnapshotId, setSelectedSnapshotId] = useState("");
  const [statements, setStatements] = useState<StatementVersionItem[]>([]);
  const [inspectedSnapshotId, setInspectedSnapshotId] = useState("");
  const [drilldownRows, setDrilldownRows] = useState<DrilldownSourceRow[]>([]);
  const [drilldownStmtId, setDrilldownStmtId] = useState("");
  const [questionText, setQuestionText] = useState("");
  const [seriousText, setSeriousText] = useState("");
  const [responseText, setResponseText] = useState("");
  const [errorBanner, setErrorBanner] = useState<string | null>(null);
  const langBtnRef = useRef<HTMLButtonElement | null>(null);

  useEffect(() => {
    setStatements([]);
    setInspectedSnapshotId("");
    setDrilldownRows([]);
    setDrilldownStmtId("");
  }, [mode, session?.actorId]);

  const t = useCallback((k: OversightKey) => tOversight(locale, k), [locale]);

  useEffect(() => {
    document.documentElement.lang = locale === "ar" ? "ar-EG" : "en";
    document.documentElement.dir = locale === "ar" ? "rtl" : "ltr";
  }, [locale]);

  const loadData = useCallback(async (activeSession: SessionInfo | null, currentMode: AppMode) => {
    if (!activeSession) return;
    setErrorBanner(null);
    if (currentMode === "executive") {
      const res = await apiJson<ExecOverview>("/api/v1/institutional/executive/overview");
      if (res.ok && res.data) setExecData(res.data);
      else if (res.error) setErrorBanner(res.error);
    } else {
      const res = await apiJson<SupervisionData>("/api/v1/institutional/supervision/filings");
      if (res.ok && res.data) {
        setSupData(res.data);
        if (!selectedSnapshotId && res.data.snapshots.length > 0) {
          setSelectedSnapshotId(res.data.snapshots[0].id);
        }
      } else if (res.error) setErrorBanner(res.error);
    }
  }, [selectedSnapshotId]);

  useEffect(() => {
    void (async () => {
      const me = await apiJson<SessionInfo>("/api/v1/auth/me");
      if (me.ok && me.data) {
        setSession(me.data);
        await loadData(me.data, mode);
      }
    })();
  }, [mode, loadData]);

  const signInAs = async (actorId: string) => {
    setErrorBanner(null);
    const res = await apiJson<{ session: SessionInfo }>("/api/v1/auth/login", {
      method: "POST",
      body: JSON.stringify({ actorId })
    });
    if (!res.ok || !res.data) {
      setErrorBanner(res.error ?? "Login failed");
      return;
    }
    setSession(res.data.session);
    await loadData(res.data.session, mode);
  };

  const signOut = async () => {
    await apiJson("/api/v1/auth/logout", { method: "POST" });
    setSession(null);
    setExecData(null);
    setSupData(null);
  };

  const toggleLocaleKeepFocus = () => {
    const prevFocus = document.activeElement as HTMLElement | null;
    setLocale((prev) => (prev === "en" ? "ar" : "en"));
    requestAnimationFrame(() => {
      if (prevFocus && document.contains(prevFocus)) prevFocus.focus();
      else langBtnRef.current?.focus();
    });
  };

  const submitInquiry = async () => {
    if (!selectedSnapshotId || !questionText.trim()) return;
    const res = await apiJson("/api/v1/institutional/supervision/inquiries", {
      method: "POST",
      headers: { "Idempotency-Key": `v01-inq-${Date.now()}` },
      body: JSON.stringify({ snapshotId: selectedSnapshotId, questionText: questionText.trim() })
    });
    if (!res.ok) setErrorBanner(res.error ?? "Inquiry failed");
    else {
      setQuestionText("");
      await loadData(session, mode);
    }
  };

  const submitSeriousFinding = async () => {
    if (!selectedSnapshotId || !seriousText.trim()) return;
    const res = await apiJson("/api/v1/institutional/supervision/serious-findings", {
      method: "POST",
      headers: { "Idempotency-Key": `v01-eg05-${Date.now()}` },
      body: JSON.stringify({ snapshotId: selectedSnapshotId, findingText: seriousText.trim() })
    });
    if (!res.ok) setErrorBanner(res.error ?? "Serious finding failed");
    else {
      setSeriousText("");
      await loadData(session, mode);
    }
  };

  const respondInquiry = async (id: string) => {
    const res = await apiJson(`/api/v1/institutional/supervision/inquiries/${id}/respond`, {
      method: "POST",
      headers: { "Idempotency-Key": `v01-rsp-${Date.now()}` },
      body: JSON.stringify({ responseText: responseText.trim() || "Verified remediation submitted." })
    });
    if (!res.ok) setErrorBanner(res.error ?? "Response failed");
    else {
      setResponseText("");
      await loadData(session, mode);
    }
  };

  const inspectSnapshot = async (snapshotId: string) => {
    setErrorBanner(null);
    const res = await apiJson<StatementVersionItem[]>(
      `/api/v1/institutional/snapshots/${encodeURIComponent(snapshotId)}/statements`
    );
    if (!res.ok || !res.data) {
      setErrorBanner(res.error ?? "Failed to load statement versions");
      return;
    }
    setInspectedSnapshotId(snapshotId);
    setStatements(res.data);
    setDrilldownRows([]);
    setDrilldownStmtId("");
  };

  const drilldownStatement = async (snapshotId: string, statementId: string) => {
    setErrorBanner(null);
    const res = await apiJson<DrilldownSourceRow[]>(
      `/api/v1/institutional/snapshots/${encodeURIComponent(snapshotId)}/drilldown?statementId=${encodeURIComponent(statementId)}`
    );
    if (!res.ok || !res.data) {
      setErrorBanner(res.error ?? "Failed to load ledger drilldown");
      return;
    }
    setDrilldownStmtId(statementId);
    setDrilldownRows(res.data);
  };

  const retestInquiry = async (id: string) => {
    const res = await apiJson(`/api/v1/institutional/supervision/inquiries/${id}/retest`, {
      method: "POST",
      headers: { "Idempotency-Key": `v01-ret-${Date.now()}` },
      body: JSON.stringify({})
    });
    if (!res.ok) setErrorBanner(res.error ?? "Retest failed");
    else await loadData(session, mode);
  };

  const activeDiv = execData?.books?.[division] ?? execData?.divisions?.[division] ?? {};

  return (
    <div>
      <a className="skip-link" href="#main-content">{t("common.skip")}</a>
      <div className="sim-banner" data-testid="environment-banner">
        <span>{t("environment.simulated")}</span>
        <span className="badge"><BidiText mono>{t("common.policyBadge")}</BidiText></span>
      </div>

      <header className="topbar">
        <nav className="cluster" aria-label="Oversight portals">
          <span className="brand-crest" aria-hidden="true">
            <svg width="26" height="26" viewBox="0 0 32 32" fill="none">
              <rect x="3" y="25" width="26" height="3" rx="1.5" fill="#C5933A" />
              <path d="M5 23V16C5 9.925 9.925 5 16 5C22.075 5 27 9.925 27 16V23" stroke="#E5C787" strokeWidth="2.6" strokeLinecap="round" />
              <path d="M10.5 23V16.5C10.5 13.462 12.962 11 16 11C19.038 11 21.5 13.462 21.5 16.5V23" stroke="#C5933A" strokeWidth="2.2" strokeLinecap="round" />
              <circle cx="16" cy="7.5" r="1.8" fill="#FBF4E4" />
            </svg>
          </span>
          <div className="cluster" role="tablist" aria-label="Oversight views">
            <button
              type="button"
              className="btn"
              role="tab"
              aria-selected={mode === "executive"}
              onClick={() => setMode("executive")}
              data-testid="oversight-tab-executive"
            >
              {t("nav.executive")}
            </button>
            <button
              type="button"
              className="btn"
              role="tab"
              aria-selected={mode === "supervision"}
              onClick={() => setMode("supervision")}
              data-testid="oversight-tab-supervision"
            >
              {t("nav.supervision")}
            </button>
          </div>
        </nav>

        <div className="cluster">
          {session && (
            <button type="button" className="btn" onClick={() => void loadData(session, mode)} data-testid="oversight-refresh-btn">
              {t("common.refresh")}
            </button>
          )}
          <button
            ref={langBtnRef}
            type="button"
            className="btn"
            onClick={toggleLocaleKeepFocus}
            data-testid="oversight-lang-toggle"
          >
            {t("common.langSwitch")}
          </button>
          {session && (
            <button type="button" className="btn" onClick={() => void signOut()} data-testid="oversight-signout-btn">
              {t("common.signOut")}
            </button>
          )}
        </div>
      </header>

      <main id="main-content" className="page-shell">
        <section className="guide-banner no-print" aria-label={t(mode === "executive" ? "guide.x01.title" : "guide.v01.title")} data-testid="oversight-guide-banner">
          <div className="guide-banner__head">
            <h2 className="guide-banner__title">{t(mode === "executive" ? "guide.x01.title" : "guide.v01.title")}</h2>
            <span className="guide-banner__badge">{t("guide.badge")}</span>
          </div>
          <p className="guide-banner__desc">{t(mode === "executive" ? "guide.x01.summary" : "guide.v01.summary")}</p>
          <div className="grid-2">
            <details className="guide-details">
              <summary>{t("guide.stepsTitle")}</summary>
              <ol className="guide-steps">
                <li>{t(mode === "executive" ? "guide.x01.s1" : "guide.v01.s1")}</li>
                <li>{t(mode === "executive" ? "guide.x01.s2" : "guide.v01.s2")}</li>
                <li>{t(mode === "executive" ? "guide.x01.s3" : "guide.v01.s3")}</li>
              </ol>
            </details>
            <details className="guide-details">
              <summary>{t("guide.glossaryTitle")}</summary>
              <div className="glossary-grid">
                <article className="glossary-item"><strong>{t("glossary.lcrName")}</strong><span>{t("glossary.lcrDef")}</span></article>
                <article className="glossary-item"><strong>{t("glossary.nsfrName")}</strong><span>{t("glossary.nsfrDef")}</span></article>
                <article className="glossary-item"><strong>{t("glossary.dualBookName")}</strong><span>{t("glossary.dualBookDef")}</span></article>
                <article className="glossary-item"><strong>{t("glossary.eg05Name")}</strong><span>{t("glossary.eg05Def")}</span></article>
                <article className="glossary-item"><strong>{t("glossary.eg08Name")}</strong><span>{t("glossary.eg08Def")}</span></article>
                <article className="glossary-item"><strong>{t("glossary.snapshotName")}</strong><span>{t("glossary.snapshotDef")}</span></article>
              </div>
            </details>
          </div>
        </section>

        {errorBanner && (
          <div role="alert" className="alert alert--danger" data-testid="oversight-error-banner">
            {errorBanner}
          </div>
        )}

        <section className="card" data-testid="oversight-auth-card">
          <h2 className="card__title">{t("auth.heading")}</h2>
          <p style={{ margin: 0, fontSize: "0.9rem" }}>{t("auth.roleNote")}</p>
          {session ? (
            <div className="cluster" data-testid="oversight-session-info">
              <span>{t("auth.signedInAs")}:</span>
              <BidiText mono>{`${session.actorId} (${session.role})`}</BidiText>
            </div>
          ) : (
            <div className="cluster">
              <button type="button" className="btn btn--primary" onClick={() => void signInAs("ceo-exec")} data-testid="oversight-signin-ceo">
                {t("auth.ceo")}
              </button>
              <button type="button" className="btn btn--primary" onClick={() => void signInAs("supervisor")} data-testid="oversight-signin-supervisor">
                {t("auth.supervisor")}
              </button>
              <button type="button" className="btn" onClick={() => void signInAs("ext-aud-1")} data-testid="oversight-signin-auditor">
                {t("auth.auditor")}
              </button>
              <button type="button" className="btn" onClick={() => void signInAs("finance-controller")} data-testid="oversight-signin-controller">
                {t("auth.controller")}
              </button>
            </div>
          )}
        </section>

        {mode === "executive" && (
          <section className="stack" data-testid="x01-executive-view">
            <div className="card">
              <h1 className="card__title">{t("x01.title")}</h1>
              <p style={{ margin: 0 }}>{t("x01.subtitle")}</p>
              <div className="alert alert--info" data-testid="x01-readonly-notice">{t("x01.readonlyNotice")}</div>
              <div className="cluster" role="group" aria-label={t("x01.divisionLabel")}>
                <button type="button" className="btn" aria-pressed={division === "CONSOLIDATED"} onClick={() => setDivision("CONSOLIDATED")} data-testid="x01-div-CONSOLIDATED">
                  {t("x01.divConsolidated")}
                </button>
                <button type="button" className="btn" aria-pressed={division === "CONV"} onClick={() => setDivision("CONV")} data-testid="x01-div-CONV">
                  {t("x01.divConv")}
                </button>
                <button type="button" className="btn" aria-pressed={division === "ISL"} onClick={() => setDivision("ISL")} data-testid="x01-div-ISL">
                  {t("x01.divIsl")}
                </button>
              </div>

              {execData && (
                <div className="kpi-grid" data-testid="x01-kpi-grid">
                  <div className="kpi-tile"><span className="kpi-label">{t("x01.assets")}</span><span className="kpi-value"><BidiText mono>{formatPiastresEgp(activeDiv.totalAssetsPiastres, locale)}</BidiText></span></div>
                  <div className="kpi-tile"><span className="kpi-label">{t("x01.liabilities")}</span><span className="kpi-value"><BidiText mono>{formatPiastresEgp(activeDiv.totalLiabilitiesPiastres, locale)}</BidiText></span></div>
                  <div className="kpi-tile"><span className="kpi-label">{t("x01.equity")}</span><span className="kpi-value"><BidiText mono>{formatPiastresEgp(activeDiv.totalEquityPiastres, locale)}</BidiText></span></div>
                  <div className="kpi-tile"><span className="kpi-label">{t("x01.netIncome")}</span><span className="kpi-value"><BidiText mono>{formatPiastresEgp(activeDiv.netIncomePiastres, locale)}</BidiText></span></div>
                  <div className="kpi-tile"><span className="kpi-label">{t("x01.lcr")}</span><span className="kpi-value" data-testid="x01-lcr-val"><BidiText mono>{String(activeDiv.lcrBps ?? 100000)}</BidiText></span></div>
                  <div className="kpi-tile"><span className="kpi-label">{t("x01.nsfr")}</span><span className="kpi-value"><BidiText mono>{String(activeDiv.nsfrBps ?? 100000)}</BidiText></span></div>
                  <div className="kpi-tile"><span className="kpi-label">{t("x01.overallStatus")}</span><span data-testid="x01-overall-status" className={statusBadgeClass(activeDiv.overallStatus)}><BidiText mono>{activeDiv.overallStatus ?? "NORMAL"}</BidiText></span></div>
                  <div className="kpi-tile"><span className="kpi-label">{t("x01.liquidityStatus")}</span><span className={statusBadgeClass(activeDiv.liquidityStatus)}><BidiText mono>{activeDiv.liquidityStatus ?? "HEALTHY"}</BidiText></span></div>
                  <div className="kpi-tile"><span className="kpi-label">{t("x01.solvencyStatus")}</span><span className={statusBadgeClass(activeDiv.solvencyStatus)}><BidiText mono>{activeDiv.solvencyStatus ?? "SOLVENT"}</BidiText></span></div>
                  <div className="kpi-tile"><span className="kpi-label">{t("x01.arrears")}</span><span className="kpi-value"><BidiText mono>{String(execData.arrearsContractsCount)}</BidiText></span></div>
                </div>
              )}
            </div>

            <div className="card" data-testid="x01-shocks-card">
              <h2 className="card__title">{t("x01.shocksHeading")}</h2>
              {execData && execData.shocks.length > 0 ? (
                <div className="table-wrap">
                  <table className="ops-table">
                    <thead><tr><th>{t("col.id")}</th><th>{t("col.kind")}</th><th>{t("col.date")}</th><th>{t("col.intensity")}</th><th>{t("col.phase")}</th></tr></thead>
                    <tbody>
                      {execData.shocks.map((s) => (
                        <tr key={s.id}>
                          <td><BidiText mono>{s.causalEventId}</BidiText></td>
                          <td><BidiText mono>{s.shockKind}</BidiText></td>
                          <td><BidiText mono>{s.businessDate}</BidiText></td>
                          <td><BidiText mono>{String(s.intensityBps)}</BidiText></td>
                          <td><span className="badge badge--stress"><BidiText mono>{s.status}</BidiText></span></td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
              ) : <p style={{ margin: 0 }}>{t("common.noData")}</p>}
            </div>

            <div className="card" data-testid="x01-escalations-card">
              <h2 className="card__title">{t("x01.escalationsHeading")}</h2>
              {execData && execData.escalations.length > 0 ? (
                <div className="table-wrap">
                  <table className="ops-table">
                    <thead><tr><th>{t("col.id")}</th><th>{t("col.phase")}</th></tr></thead>
                    <tbody>
                      {execData.escalations.map((e) => (
                        <tr key={e.id}>
                          <td><BidiText mono>{e.escalationRef}</BidiText></td>
                          <td><span className={statusBadgeClass(e.resolutionStatus ?? e.status)}><BidiText mono>{e.resolutionStatus ?? e.status ?? "OPEN"}</BidiText></span></td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
              ) : <p style={{ margin: 0 }}>{t("common.noData")}</p>}
            </div>
          </section>
        )}

        {mode === "supervision" && (
          <section className="card" data-testid="v01-supervision-view">
            <h1 className="card__title">{t("v01.title")}</h1>
            <p style={{ margin: 0 }}>{t("v01.subtitle")}</p>
            <div className="alert alert--info" data-testid="v01-readonly-notice">{t("v01.readonlyNotice")}</div>

            <h2 className="card__title">{t("v01.snapshotsHeading")}</h2>
            {supData && supData.snapshots.length > 0 ? (
              <div className="table-wrap">
                <table className="ops-table" data-testid="v01-snapshots-table">
                  <thead>
                    <tr>
                      <th scope="col">{t("col.date")}</th>
                      <th scope="col">{t("col.phase")}</th>
                      <th scope="col">{t("col.digest")}</th>
                      <th scope="col">{t("col.actions")}</th>
                    </tr>
                  </thead>
                  <tbody>
                    {supData.snapshots.map((snap) => (
                      <tr key={snap.id}>
                        <td><BidiText mono>{snap.asOfDate}</BidiText></td>
                        <td><BidiText mono>{`${snap.phase} (v${snap.versionNo})`}</BidiText></td>
                        <td><BidiText mono>{snap.snapshotDigest.slice(0, 20)}</BidiText></td>
                        <td>
                          <button
                            type="button"
                            className="btn"
                            onClick={() => void inspectSnapshot(snap.id)}
                            data-testid={`v01-inspect-${snap.id}`}
                          >
                            {t("v01.inspectBtn")}
                          </button>
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            ) : <p style={{ margin: 0 }}>{t("common.noData")}</p>}

            {statements.length > 0 && (
              <div className="stack" data-testid="v01-statements-panel">
                <h3 className="card__title">
                  {t("v01.statementsHeading")} {inspectedSnapshotId ? <BidiText mono>{`(${inspectedSnapshotId.slice(0, 8)})`}</BidiText> : null}
                </h3>
                <div className="table-wrap">
                  <table className="ops-table">
                    <thead>
                      <tr>
                        <th scope="col">{locale === "ar" ? "القائمة" : "Statement"}</th>
                        <th scope="col">{locale === "ar" ? "الدفتر" : "Book"}</th>
                        <th scope="col">{locale === "ar" ? "الأصول" : "Assets"}</th>
                        <th scope="col">{locale === "ar" ? "صافي الدخل" : "Net income"}</th>
                        <th scope="col">{t("col.digest")}</th>
                        <th scope="col">{t("col.actions")}</th>
                      </tr>
                    </thead>
                    <tbody>
                      {statements.map((s, i) => (
                        <tr key={s.id}>
                          <td><BidiText mono>{s.statementKind}</BidiText></td>
                          <td><BidiText mono>{s.bookLabel}</BidiText></td>
                          <td><BidiText mono>{formatPiastresEgp(String(s.totalAssetsPiastres), locale)}</BidiText></td>
                          <td><BidiText mono>{formatPiastresEgp(String(s.netIncomePiastres), locale)}</BidiText></td>
                          <td><BidiText mono>{s.statementDigest.slice(0, 16)}</BidiText></td>
                          <td>
                            <button
                              type="button"
                              className="btn"
                              onClick={() => void drilldownStatement(s.snapshotId, s.id)}
                              data-testid={`v01-drilldown-btn-${i}`}
                            >
                              {t("v01.drilldownBtn")}
                            </button>
                          </td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
              </div>
            )}

            {drilldownStmtId && (
              <div className="stack" data-testid="v01-drilldown-panel">
                <h3 className="card__title">
                  {t("v01.drilldownHeading")} <BidiText mono>{`(${drilldownStmtId.slice(0, 8)})`}</BidiText>
                </h3>
                {drilldownRows.length > 0 ? (
                  <div className="table-wrap">
                    <table className="ops-table">
                      <thead>
                        <tr>
                          <th scope="col">{locale === "ar" ? "حساب الأستاذ" : "GL code"}</th>
                          <th scope="col">{locale === "ar" ? "المصدر" : "Source"}</th>
                          <th scope="col">{locale === "ar" ? "القيد" : "Journal"}</th>
                          <th scope="col">{locale === "ar" ? "مدين" : "Debit"}</th>
                          <th scope="col">{locale === "ar" ? "دائن" : "Credit"}</th>
                        </tr>
                      </thead>
                      <tbody>
                        {drilldownRows.map((r) => (
                          <tr key={r.id}>
                            <td><BidiText mono>{r.glCode}</BidiText></td>
                            <td><BidiText mono>{r.sourceKind}</BidiText></td>
                            <td><BidiText mono>{r.journalId.slice(0, 12)}</BidiText></td>
                            <td><BidiText mono>{formatPiastresEgp(String(r.debitAmountPiastres), locale)}</BidiText></td>
                            <td><BidiText mono>{formatPiastresEgp(String(r.creditAmountPiastres), locale)}</BidiText></td>
                          </tr>
                        ))}
                      </tbody>
                    </table>
                  </div>
                ) : (
                  <p style={{ margin: 0 }}>{t("common.noData")}</p>
                )}
              </div>
            )}

            {supData && supData.snapshots.length > 0 && (
              <div className="card" data-testid="v01-inquiry-form">
                <h2 className="card__title">{t("v01.askHeading")}</h2>
                <label htmlFor="v01-snap-select">{t("v01.selectSnapshot")}</label>
                <select
                  id="v01-snap-select"
                  className="field-input"
                  value={selectedSnapshotId}
                  onChange={(e) => setSelectedSnapshotId(e.target.value)}
                >
                  {supData.snapshots.map((s) => (
                    <option key={s.id} value={s.id}>{`${s.asOfDate} · ${s.phase} · ${s.snapshotDigest.slice(0, 12)}`}</option>
                  ))}
                </select>
                <label htmlFor="v01-question-input">{t("v01.questionLabel")}</label>
                <input
                  id="v01-question-input"
                  className="field-input"
                  value={questionText}
                  onChange={(e) => setQuestionText(e.target.value)}
                  data-testid="v01-inquiry-input"
                />
                <button type="button" className="btn btn--primary" onClick={() => void submitInquiry()} data-testid="v01-inquiry-submit">
                  {t("v01.submitInquiry")}
                </button>

                <hr style={{ width: "100%", border: 0, borderTop: "1px solid var(--border-subtle)" }} />
                <h3 className="card__title">{t("v01.seriousHeading")}</h3>
                <label htmlFor="v01-serious-input">{t("v01.seriousLabel")}</label>
                <input
                  id="v01-serious-input"
                  className="field-input"
                  value={seriousText}
                  onChange={(e) => setSeriousText(e.target.value)}
                  data-testid="v01-serious-input"
                />
                <button type="button" className="btn" onClick={() => void submitSeriousFinding()} data-testid="v01-serious-submit">
                  {t("v01.submitSerious")}
                </button>
              </div>
            )}

            <h2 className="card__title">{t("v01.inquiriesHeading")}</h2>
            {supData && supData.inquiries.length > 0 ? (
              <div className="table-wrap">
                <table className="ops-table" data-testid="v01-inquiries-table">
                  <thead><tr><th>{t("col.id")}</th><th>{t("col.source")}</th><th>{t("col.details")}</th><th>{t("col.phase")}</th><th>{t("col.actions")}</th></tr></thead>
                  <tbody>
                    {supData.inquiries.map((inq) => (
                      <tr key={inq.id}>
                        <td><BidiText mono>{inq.inquiryRef}</BidiText></td>
                        <td><BidiText mono>{inq.sourceKind}</BidiText></td>
                        <td>
                          <div>{inq.questionText}</div>
                          {inq.responseText && <div className="mono" style={{ marginTop: "0.25rem" }}>{inq.responseText}</div>}
                        </td>
                        <td><span className="badge"><BidiText mono>{inq.remediationStatus}</BidiText></span></td>
                        <td>
                          <div className="cluster">
                            {inq.remediationStatus === "OPEN" && (
                              <button type="button" className="btn" onClick={() => void respondInquiry(inq.id)} data-testid={`v01-respond-${inq.inquiryRef}`}>
                                {t("v01.submitResponse")}
                              </button>
                            )}
                            {inq.remediationStatus !== "RETESTED_CLOSED" && (
                              <button type="button" className="btn" onClick={() => void retestInquiry(inq.id)} data-testid={`v01-retest-${inq.inquiryRef}`}>
                                {t("v01.retestBtn")}
                              </button>
                            )}
                          </div>
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            ) : <p style={{ margin: 0 }}>{t("common.noData")}</p>}
          </section>
        )}
      </main>
      <footer className="topbar" data-testid="oversight-footer" style={{ fontSize: "0.85rem" }}>
        <span>{t("environment.simulated")}</span>
        <BidiText mono>SIM-CAIRO-01 · EG01 · EG03 · EG05 · EG08 · EG10</BidiText>
      </footer>
    </div>
  );
}
