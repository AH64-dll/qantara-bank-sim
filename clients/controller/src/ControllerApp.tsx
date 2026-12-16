import { useCallback, useEffect, useRef, useState } from "react";
import { BidiText } from "@shared/components/BidiText.js";
import type { Locale } from "@shared/money.js";
import { SCALE_PROFILES, tController, type ControllerKey, type ScaleProfileKey } from "./i18n.js";

type TabId = "m01" | "m02";

interface SessionInfo {
  actorId: string;
  role: string;
  runId: string;
}

interface SimStateData {
  runId: string;
  businessDate: string;
  clockInstant: string;
  shocks: Array<{ id: string; shockKind: string; causalEventId: string; businessDate: string; intensityBps: number; status: string }>;
  replays: Array<{ id: string; scenarioName: string; seed: number; checkpointRef: string; trialBalanceDigest: string; unbalancedCount: number }>;
  executive?: {
    books?: {
      CONSOLIDATED?: { lcrBps?: number; overallStatus?: string; solvencyStatus?: string; totalEquityPiastres?: string };
    };
    divisions?: {
      CONSOLIDATED?: { lcrBps?: number; overallStatus?: string; solvencyStatus?: string; totalEquityPiastres?: string };
    };
  };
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
    const errObj = parsed as { error?: { messageEn?: string }; errors?: string[]; code?: string } | undefined;
    const msg = errObj?.errors?.join("; ") ?? errObj?.error?.messageEn ?? errObj?.code ?? `HTTP ${res.status}`;
    return { ok: false, status: res.status, data: parsed as T, error: msg };
  }
  return { ok: true, status: res.status, data: parsed as T };
}

export function ControllerApp() {
  const initialLang: Locale = typeof window !== "undefined" && new URLSearchParams(window.location.search).get("lang") === "ar" ? "ar" : "en";
  const initialTab: TabId = typeof window !== "undefined" && new URLSearchParams(window.location.search).get("view") === "m01" ? "m01" : "m02";
  const [locale, setLocale] = useState<Locale>(initialLang);
  const [tab, setTab] = useState<TabId>(initialTab);
  const [session, setSession] = useState<SessionInfo | null>(null);
  const [simState, setSimState] = useState<SimStateData | null>(null);
  const [workerState, setWorkerState] = useState("RUNNING");
  const [checkpointRef, setCheckpointRef] = useState("initial");
  const [errorMsg, setErrorMsg] = useState<string | null>(null);
  const [infoMsg, setInfoMsg] = useState<string | null>(null);

  // M01 form state
  const [profile, setProfile] = useState<ScaleProfileKey>("Small");
  const [branches, setBranches] = useState("5");
  const [customers, setCustomers] = useState("10000");
  const [employees, setEmployees] = useState("200");
  const [debits, setDebits] = useState("500000000000");
  const [credits, setCredits] = useState("500000000000");
  const [manifestResult, setManifestResult] = useState<{ valid: boolean; estimatedStorageBytes: number; errors: string[] } | null>(null);

  // M02 form state
  const [targetDate, setTargetDate] = useState("2026-03-31");
  const [shockKind, setShockKind] = useState("DEPOSIT_FLIGHT");
  const [causalId, setCausalId] = useState("SHOCK-UI-01");
  const [intensityBps, setIntensityBps] = useState("2500");
  const [scenarioName, setScenarioName] = useState("live-ui-shock");
  const langBtnRef = useRef<HTMLButtonElement | null>(null);

  const t = useCallback((k: ControllerKey) => tController(locale, k), [locale]);

  useEffect(() => {
    document.documentElement.lang = locale === "ar" ? "ar-EG" : "en";
    document.documentElement.dir = locale === "ar" ? "rtl" : "ltr";
  }, [locale]);

  const loadState = useCallback(async (active: SessionInfo | null) => {
    if (!active) return;
    const res = await apiJson<SimStateData>("/api/v1/simulation/state");
    if (res.ok && res.data) {
      setSimState(res.data);
      setTargetDate(res.data.businessDate);
    } else if (res.error) setErrorMsg(res.error);
  }, []);

  useEffect(() => {
    void (async () => {
      const me = await apiJson<SessionInfo>("/api/v1/auth/me");
      if (me.ok && me.data) {
        setSession(me.data);
        await loadState(me.data);
      }
    })();
  }, [loadState]);

  const signInController = async () => {
    setErrorMsg(null);
    const res = await apiJson<{ session: SessionInfo }>("/api/v1/auth/login", {
      method: "POST",
      body: JSON.stringify({ actorId: "sim-controller" })
    });
    if (!res.ok || !res.data) {
      setErrorMsg(res.error ?? "Authentication failed");
      return;
    }
    setSession(res.data.session);
    await loadState(res.data.session);
  };

  const signOut = async () => {
    await apiJson("/api/v1/auth/logout", { method: "POST" });
    setSession(null);
    setSimState(null);
  };

  const selectProfile = (next: ScaleProfileKey) => {
    setProfile(next);
    const p = SCALE_PROFILES[next];
    setBranches(String(p.branches));
    setCustomers(String(p.customers));
    setEmployees(String(p.employees));
  };

  const validateManifest = async () => {
    setErrorMsg(null);
    const res = await apiJson<{ valid: boolean; estimatedStorageBytes: number; errors: string[] }>("/api/v1/simulation/validate-manifest", {
      method: "POST",
      headers: { "Idempotency-Key": `m01-val-${Date.now()}` },
      body: JSON.stringify({
        profile,
        branches: Number(branches),
        customers: Number(customers),
        employees: Number(employees),
        openingDebitsPiastres: debits,
        openingCreditsPiastres: credits
      })
    });
    if (res.data) setManifestResult(res.data);
    if (!res.ok) setErrorMsg(res.error ?? "Manifest invalid");
  };

  const controlWorker = async (action: "PAUSE" | "RESUME" | "STATUS") => {
    setErrorMsg(null);
    const res = await apiJson<{ workerState: string; checkpointRef: string }>("/api/v1/simulation/control", {
      method: "POST",
      headers: { "Idempotency-Key": `m02-ctl-${action}-${Date.now()}` },
      body: JSON.stringify({ action })
    });
    if (!res.ok || !res.data) setErrorMsg(res.error ?? "Control command failed");
    else {
      setWorkerState(res.data.workerState);
      setCheckpointRef(res.data.checkpointRef);
    }
  };

  const advanceClock = async () => {
    setErrorMsg(null);
    const res = await apiJson("/api/v1/simulation/clock", {
      method: "POST",
      headers: { "Idempotency-Key": `m02-clk-${Date.now()}` },
      body: JSON.stringify({ businessDate: targetDate })
    });
    if (!res.ok) setErrorMsg(res.error ?? "Clock advance failed");
    else await loadState(session);
  };

  const injectShock = async () => {
    setErrorMsg(null);
    setInfoMsg(null);
    const res = await apiJson<{ causalEventId: string; lcrBps?: number; overallStatus?: string }>("/api/v1/simulation/shocks", {
      method: "POST",
      headers: { "Idempotency-Key": `m02-shk-${Date.now()}` },
      body: JSON.stringify({
        shockKind,
        causalEventId: causalId.trim() || `SHOCK-${Date.now()}`,
        intensityBps: Number(intensityBps)
      })
    });
    if (!res.ok || !res.data) setErrorMsg(res.error ?? "Shock injection failed");
    else {
      setInfoMsg(`${res.data.causalEventId}: ${res.data.overallStatus ?? "APPLIED"} (LCR=${res.data.lcrBps ?? "N/A"})`);
      await loadState(session);
    }
  };

  const recordReplay = async () => {
    setErrorMsg(null);
    const res = await apiJson<{ trialBalanceDigest: string }>("/api/v1/simulation/compare", {
      method: "POST",
      headers: { "Idempotency-Key": `m02-rep-${Date.now()}` },
      body: JSON.stringify({
        scenarioName: scenarioName.trim() || "live-run",
        seed: 20260301,
        checkpointRef,
        metrics: { lcrBps: simState?.executive?.books?.CONSOLIDATED?.lcrBps ?? simState?.executive?.divisions?.CONSOLIDATED?.lcrBps ?? 0 }
      })
    });
    if (!res.ok) setErrorMsg(res.error ?? "Replay record failed");
    else await loadState(session);
  };

  const toggleLocaleKeepFocus = () => {
    const prevFocus = document.activeElement as HTMLElement | null;
    setLocale((prev) => (prev === "en" ? "ar" : "en"));
    requestAnimationFrame(() => {
      if (prevFocus && document.contains(prevFocus)) prevFocus.focus();
      else langBtnRef.current?.focus();
    });
  };

  const cons = simState?.executive?.books?.CONSOLIDATED ?? simState?.executive?.divisions?.CONSOLIDATED;

  return (
    <div>
      <a className="skip-link" href="#main-content">{t("common.skip")}</a>
      <div className="sim-banner" data-testid="environment-banner">
        <span>{t("environment.simulated")}</span>
        <span className="badge"><BidiText mono>{t("common.policyBadge")}</BidiText></span>
      </div>

      <header className="topbar">
        <nav className="cluster" aria-label="Simulation control navigation">
          <div className="cluster" role="tablist" aria-label="Simulation control tabs">
            <button type="button" className="btn" role="tab" aria-selected={tab === "m01"} onClick={() => setTab("m01")} data-testid="ctrl-tab-m01">
              {t("nav.m01")}
            </button>
            <button type="button" className="btn" role="tab" aria-selected={tab === "m02"} onClick={() => setTab("m02")} data-testid="ctrl-tab-m02">
              {t("nav.m02")}
            </button>
          </div>
        </nav>
        <div className="cluster">
          {session && (
            <button type="button" className="btn" onClick={() => void loadState(session)} data-testid="ctrl-refresh-btn">
              {t("common.refresh")}
            </button>
          )}
          <button ref={langBtnRef} type="button" className="btn" onClick={toggleLocaleKeepFocus} data-testid="ctrl-lang-toggle">
            {t("common.langSwitch")}
          </button>
          {session && (
            <button type="button" className="btn" onClick={() => void signOut()} data-testid="ctrl-signout-btn">
              {t("common.signOut")}
            </button>
          )}
        </div>
      </header>

      <main id="main-content" className="page-shell">
        {errorMsg && <div role="alert" className="alert alert--danger" data-testid="ctrl-error-banner">{errorMsg}</div>}
        {infoMsg && <div role="status" className="alert alert--info" data-testid="ctrl-info-banner"><BidiText mono>{infoMsg}</BidiText></div>}

        <section className="card" data-testid="ctrl-auth-card">
          <h2 className="card__title">{t("auth.heading")}</h2>
          {session ? (
            <div className="cluster" data-testid="ctrl-session-info">
              <span>{t("auth.signedInAs")}:</span>
              <BidiText mono>{`${session.actorId} (${session.role})`}</BidiText>
            </div>
          ) : (
            <button type="button" className="btn btn--primary" onClick={() => void signInController()} data-testid="ctrl-signin-btn">
              {t("auth.signInBtn")}
            </button>
          )}
        </section>

        {tab === "m01" && (
          <section className="card" data-testid="m01-panel">
            <h1 className="card__title">{t("m01.title")}</h1>
            <p style={{ margin: 0 }}>{t("m01.subtitle")}</p>
            <div className="grid-2">
              <label>{t("m01.profile")}
                <select aria-label={t("m01.profile")} className="field-input" value={profile} onChange={(e) => selectProfile(e.target.value as ScaleProfileKey)} data-testid="m01-profile-select">
                  <option value="Small">Small (5 branches · 10k)</option>
                  <option value="Medium">Medium (50 branches · 500k)</option>
                  <option value="Egypt-Large">Egypt-Large (500 branches · 10M)</option>
                </select>
              </label>
              <label>{t("m01.branches")}<input aria-label={t("m01.branches")} className="field-input" value={branches} onChange={(e) => setBranches(e.target.value)} data-testid="m01-branches-input" /></label>
              <label>{t("m01.customers")}<input aria-label={t("m01.customers")} className="field-input" value={customers} onChange={(e) => setCustomers(e.target.value)} data-testid="m01-customers-input" /></label>
              <label>{t("m01.employees")}<input aria-label={t("m01.employees")} className="field-input" value={employees} onChange={(e) => setEmployees(e.target.value)} data-testid="m01-employees-input" /></label>
              <label>{t("m01.debits")}<input aria-label={t("m01.debits")} className="field-input" value={debits} onChange={(e) => setDebits(e.target.value)} data-testid="m01-debits-input" /></label>
              <label>{t("m01.credits")}<input aria-label={t("m01.credits")} className="field-input" value={credits} onChange={(e) => setCredits(e.target.value)} data-testid="m01-credits-input" /></label>
            </div>
            <div className="cluster">
              <button type="button" className="btn btn--primary" onClick={() => void validateManifest()} data-testid="m01-validate-btn">
                {t("m01.validateBtn")}
              </button>
            </div>
            {manifestResult && manifestResult.valid && (
              <div className="alert alert--info" data-testid="m01-valid-banner">
                {t("m01.validPass")} · {t("m01.storage")}: <BidiText mono>{`${manifestResult.estimatedStorageBytes} bytes`}</BidiText>
              </div>
            )}
          </section>
        )}

        {tab === "m02" && (
          <section className="card" data-testid="m02-panel">
            <h1 className="card__title">{t("m02.title")}</h1>
            <p style={{ margin: 0 }}>{t("m02.subtitle")}</p>

            <div className="kpi-grid">
              <div className="kpi-tile"><span className="kpi-label">{t("m02.businessDate")}</span><span className="kpi-value" data-testid="m02-biz-date"><BidiText mono>{simState?.businessDate ?? "2026-01-01"}</BidiText></span></div>
              <div className="kpi-tile"><span className="kpi-label">{t("m02.workerState")}</span><span className="kpi-value" data-testid="m02-worker-state"><BidiText mono>{workerState}</BidiText></span></div>
              <div className="kpi-tile"><span className="kpi-label">{t("m02.lcr")}</span><span className="kpi-value" data-testid="m02-lcr"><BidiText mono>{String(cons?.lcrBps ?? 100000)}</BidiText></span></div>
              <div className="kpi-tile"><span className="kpi-label">{t("m02.riskStatus")}</span><span className="kpi-value" data-testid="m02-risk-status"><BidiText mono>{cons?.overallStatus ?? "NORMAL"}</BidiText></span></div>
              <div className="kpi-tile"><span className="kpi-label">{t("m02.checkpoint")}</span><span className="kpi-value"><BidiText mono>{checkpointRef.slice(0, 16)}</BidiText></span></div>
            </div>

            <div className="cluster">
              <button type="button" className="btn" onClick={() => void controlWorker("PAUSE")} data-testid="m02-pause-btn">{t("m02.pauseBtn")}</button>
              <button type="button" className="btn" onClick={() => void controlWorker("RESUME")} data-testid="m02-resume-btn">{t("m02.resumeBtn")}</button>
              <button type="button" className="btn" onClick={() => void controlWorker("STATUS")} data-testid="m02-status-btn">{t("m02.statusBtn")}</button>
            </div>

            <div className="grid-2">
              <label>{t("m02.targetDate")}<input aria-label={t("m02.targetDate")} className="field-input" value={targetDate} onChange={(e) => setTargetDate(e.target.value)} data-testid="m02-date-input" /></label>
              <div style={{ display: "flex", alignItems: "flex-end" }}>
                <button type="button" className="btn" onClick={() => void advanceClock()} data-testid="m02-advance-clock-btn">{t("m02.advanceClockBtn")}</button>
              </div>
            </div>

            <hr style={{ width: "100%", border: 0, borderTop: "1px solid var(--border-subtle)" }} />
            <h2 className="card__title">{t("m02.shockHeading")}</h2>
            <div className="grid-2">
              <label>{t("m02.shockKind")}
                <select aria-label={t("m02.shockKind")} className="field-input" value={shockKind} onChange={(e) => setShockKind(e.target.value)} data-testid="m02-shock-kind">
                  <option value="DEPOSIT_FLIGHT">DEPOSIT_FLIGHT</option>
                  <option value="CREDIT_LOSS">CREDIT_LOSS</option>
                  <option value="RATE_SHOCK">RATE_SHOCK</option>
                  <option value="SETTLEMENT_DELAY">SETTLEMENT_DELAY</option>
                  <option value="MISSED_SALARY">MISSED_SALARY</option>
                </select>
              </label>
              <label>{t("m02.causalId")}<input aria-label={t("m02.causalId")} className="field-input" value={causalId} onChange={(e) => setCausalId(e.target.value)} data-testid="m02-shock-causal-input" /></label>
              <label>{t("m02.intensity")}<input aria-label={t("m02.intensity")} className="field-input" value={intensityBps} onChange={(e) => setIntensityBps(e.target.value)} data-testid="m02-shock-intensity-input" /></label>
              <div style={{ display: "flex", alignItems: "flex-end" }}>
                <button type="button" className="btn btn--danger" onClick={() => void injectShock()} data-testid="m02-inject-shock-btn">
                  {t("m02.injectShockBtn")}
                </button>
              </div>
            </div>

            <hr style={{ width: "100%", border: 0, borderTop: "1px solid var(--border-subtle)" }} />
            <h2 className="card__title">{t("m02.replayHeading")}</h2>
            <div className="cluster">
              <input className="field-input" style={{ maxWidth: "280px" }} aria-label={t("m02.scenarioName")} value={scenarioName} onChange={(e) => setScenarioName(e.target.value)} data-testid="m02-scenario-input" />
              <button type="button" className="btn btn--primary" onClick={() => void recordReplay()} data-testid="m02-record-replay-btn">
                {t("m02.recordReplayBtn")}
              </button>
            </div>

            {simState && (
              <div className="table-wrap">
                <table className="ops-table" data-testid="m02-replay-table">
                  <thead><tr><th>{t("col.scenario")}</th><th>{t("col.digest")}</th><th>{t("col.unbalanced")}</th></tr></thead>
                  <tbody>
                    {simState.replays.map((r) => (
                      <tr key={r.id}>
                        <td><BidiText mono>{r.scenarioName}</BidiText></td>
                        <td><BidiText mono>{r.trialBalanceDigest.slice(0, 24)}</BidiText></td>
                        <td><BidiText mono>{String(r.unbalancedCount)}</BidiText></td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            )}
          </section>
        )}
      </main>
      <footer className="topbar" data-testid="controller-footer" style={{ fontSize: "0.85rem" }}>
        <span>{t("environment.simulated")}</span>
        <BidiText mono>SIM-CAIRO-01 · EG01 · EG10 · M01/M02</BidiText>
      </footer>
    </div>
  );
}
