import { useRef, useState } from "react";
import { useP3 } from "../P3Context.js";
import { p3BoolLabel, p3StatusLabel } from "../p3i18n.js";
import { p3Api } from "../p3api.js";
import { instApi } from "../instApi.js";
import { ChannelGuideBanner, QaOnlySection, SectionIntro, WorkspaceTabs, useQaMode } from "../GuideKit.js";
import { Bidi, Money, StatusChip } from "../P3Shell.js";

export function EmployeeAndBranchApp({ mode }: { mode: "employee" | "branch" }) {
  const { locale, session, overview, t, signInAs, refreshState, announce } = useP3();
  const [qaMode] = useQaMode();
  const [tab, setTab] = useState<"ops" | "governance">(mode === "branch" ? "ops" : "ops");
  const [eg07Result, setEg07Result] = useState<string | null>(null);
  const [empActionResult, setEmpActionResult] = useState<string | null>(null);
  const [murabahaPossessed, setMurabahaPossessed] = useState(true);
  const [witness1, setWitness1] = useState("witness-B-01");
  const [witness2, setWitness2] = useState("witness-B-02");
  const [instOutput, setInstOutput] = useState<string | null>(null);
  const instReqSeq = useRef(0);
  const runInstAction = async (fn: () => Promise<unknown>) => {
    const seq = ++instReqSeq.current;
    const res = await fn();
    if (seq === instReqSeq.current) {
      setInstOutput(JSON.stringify(res));
    }
  };

  if (!session) {
    return (
      <div className="stack-md">
        <ChannelGuideBanner
          titleKey={mode === "branch" ? "guide.branch.title" : "guide.employee.title"}
          summaryKey={mode === "branch" ? "guide.branch.summary" : "guide.employee.summary"}
          stepKeys={
            mode === "branch"
              ? ["guide.branch.s1", "guide.branch.s2", "guide.branch.s3"]
              : ["guide.employee.s1", "guide.employee.s2", "guide.employee.s3"]
          }
          testId="staff-guide-banner"
        />
        <section className="card" data-testid="staff-signin-prompt">
          <h2 className="card__title">{t("s01.signInHeading")}</h2>
          <SectionIntro textKey={mode === "branch" ? "guide.branch.summary" : "guide.employee.summary"} />
          <div className="cluster">
            <button type="button" className="btn btn--primary" onClick={() => void signInAs("staff-ops")} data-testid="staff-signin-ops">
              {locale === "ar" ? "دخول موظف العمليات (staff-ops · فرع أ)" : "Sign in as Staff Ops (staff-ops · Branch A)"}
            </button>
            <button type="button" className="btn" onClick={() => void signInAs("branch-mgr-b")} data-testid="staff-signin-mgr-b">
              {locale === "ar" ? "دخول مدير فرع ب (branch-mgr-b)" : "Sign in as Branch B Manager (branch-mgr-b)"}
            </button>
            <button type="button" className="btn" onClick={() => void signInAs("tech-ops")} data-testid="staff-signin-tech">
              {locale === "ar" ? "دخول العمليات التقنية E17 (tech-ops)" : "Sign in as Tech Ops E17 (tech-ops)"}
            </button>
          </div>
        </section>
      </div>
    );
  }

  // E17 Read-only Tech Operations — always isolated regardless of mode === "branch" or "employee"
  if (session.actorId === "tech-ops") {
    return (
      <div className="stack-md" data-testid={`${mode}-workspace`}>
        <section className="card" aria-labelledby="e17-heading" data-testid="e17-tech-ops-panel">
          <h2 id="e17-heading" className="card__title">
            {t("emp.e17")}
          </h2>
          <SectionIntro textKey="guide.employee.e17Intro" />
          <div className="alert alert--info" data-testid="e17-readonly-notice">
            {t("emp.e17Notice")}
          </div>
          <dl className="kv-grid">
            <div className="kv-item">
              <dt>{t("emp.e17LedgerHealth")}</dt>
              <dd>
                <Bidi mono>HEALTHY · SIM-CAIRO-01</Bidi>
              </dd>
            </div>
            <div className="kv-item">
              <dt>{t("emp.e17OutboxCursor")}</dt>
              <dd>
                <Bidi mono>{`seq=${overview?.activity[overview.activity.length - 1]?.seq ?? 0}`}</Bidi>
              </dd>
            </div>
            <div className="kv-item">
              <dt>{t("emp.e17CloseState")}</dt>
              <dd>
                <Bidi mono>{overview?.closeSnapshot.cleanCloseBlocked ? "BLOCKED_SHORTAGE" : "READY"}</Bidi>
              </dd>
            </div>
          </dl>
        </section>
      </div>
    );
  }

  const runOutOfScopeTillTest = async () => {
    const res = await p3Api.tellerAction({ action: "OPEN_SHIFT", tillId: "TILL-B-01" }, `idem-eg07-oos-${Date.now()}`);
    const msg = res.ok ? "UNEXPECTED_ALLOW" : `${res.error?.code ?? "OUT_OF_SCOPE"} (${res.status}) · ${t("err.outOfScope")}`;
    setEg07Result(msg);
    announce(msg);
  };

  const runRestrictedProbe = async (probe: "AML_SEARCH" | "CLOSED_ACCOUNT") => {
    const res = await p3Api.eg07Probe(probe);
    const msg = res.ok ? "UNEXPECTED_ALLOW" : `${res.error?.code ?? "RESTRICTED_RECORD"} (${res.status}) · ${t("err.restrictedRecord")}`;
    setEg07Result(msg);
    announce(msg);
  };

  const handleEmpAction = async (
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
  ) => {
    setEmpActionResult(null);
    const res = await p3Api.employeeAction(action, extra);
    if (res.ok && res.data) {
      setEmpActionResult(locale === "ar" ? res.data.messageAr : res.data.messageEn);
      await refreshState();
    } else {
      setEmpActionResult(
        `${res.error?.code ?? "DENIED"} (${res.status}) · ${locale === "ar" ? res.error?.messageAr : res.error?.messageEn}`
      );
    }
  };

  const handleRecountShortage = async () => {
    const res = await p3Api.recountShortage("TILL-B-01");
    if (res.ok && res.data) {
      setEmpActionResult(
        `B02 ${res.data.till.tillId}: ${p3StatusLabel(locale, res.data.till.recountStatus)} (${res.data.till.shortageCaseId ?? ""})`
      );
      await refreshState();
    } else {
      setEmpActionResult(`${res.error?.code ?? "ERR"}: ${locale === "ar" ? res.error?.messageAr : res.error?.messageEn}`);
    }
  };

  const handleVaultRelease = async () => {
    const res = await p3Api.releaseVault(witness1, witness2, "100000");
    if (res.ok && res.data) {
      setEmpActionResult(locale === "ar" ? res.data.messageAr : res.data.messageEn);
      await refreshState();
    } else {
      setEmpActionResult(`${res.error?.code ?? "ERR"}: ${locale === "ar" ? res.error?.messageAr : res.error?.messageEn}`);
    }
  };

  const tillB = overview?.tills["TILL-B-01"];

  return (
    <div className="stack-md" data-testid={`${mode}-workspace`}>
      <ChannelGuideBanner
        titleKey={mode === "branch" ? "guide.branch.title" : "guide.employee.title"}
        summaryKey={mode === "branch" ? "guide.branch.summary" : "guide.employee.summary"}
        stepKeys={
          mode === "branch"
            ? ["guide.branch.s1", "guide.branch.s2", "guide.branch.s3"]
            : ["guide.employee.s1", "guide.employee.s2", "guide.employee.s3"]
        }
        testId="staff-guide-banner"
      />
      <WorkspaceTabs
        tabs={[
          { id: "ops", label: locale === "ar" ? (mode === "branch" ? "الخزينة وإدارة الفرع" : "العمليات والطلبات") : (mode === "branch" ? "Vault & Branch Operations" : "Daily Operations") },
          { id: "governance", label: locale === "ar" ? "المخاطر والالتزام والرقابة" : "Risk, Compliance & Audit" }
        ]}
        activeId={tab}
        onSelect={(id) => setTab(id as "ops" | "governance")}
        testId="staff-tabs"
      />
      {empActionResult && (
        <div role="alert" className="alert alert--info" data-testid="staff-action-result">
          {empActionResult}
        </div>
      )}

      {/* B01 & B02 Branch Management */}
      {(mode === "branch" || session.role === "BRANCH_MANAGER") && (
        <div className="grid-2" data-testid="branch-management-panels">
          <section className="card" aria-labelledby="b01-heading" data-testid="b01-vault-card">
            <h2 id="b01-heading" className="card__title">
              {t("branch.b01")}
            </h2>
            <SectionIntro textKey="guide.employee.b01Intro" />
            <p style={{ margin: 0 }}>{t("branch.b01Witnesses")}</p>
            <div className="grid-2 no-print">
              <div className="field">
                <label className="field__label" htmlFor="b01-w1">
                  {locale === "ar" ? "الشاهد الأول (#1)" : "Witness #1"} <Bidi mono>(BRANCH-B)</Bidi>
                </label>
                <input id="b01-w1" className="field__input" value={witness1} onChange={(e) => setWitness1(e.target.value)} data-testid="b01-w1-input" />
              </div>
              <div className="field">
                <label className="field__label" htmlFor="b01-w2">
                  {locale === "ar" ? "الشاهد الثاني (#2)" : "Witness #2"} <Bidi mono>(BRANCH-B)</Bidi>
                </label>
                <input id="b01-w2" className="field__input" value={witness2} onChange={(e) => setWitness2(e.target.value)} data-testid="b01-w2-input" />
              </div>
            </div>
            <button type="button" className="btn btn--primary" onClick={() => void handleVaultRelease()} data-testid="b01-release-btn">
              {t("branch.b01ReleaseBtn")}
            </button>
            <div className="table-wrap">
              <table className="ops-table">
                <thead>
                  <tr>
                    <th>{t("table.till")}</th>
                    <th>{t("table.branch")}</th>
                    <th>{t("table.closingCash")}</th>
                    <th>{t("table.shortage")}</th>
                  </tr>
                </thead>
                <tbody>
                  {Object.values(overview?.tills ?? {}).map((till) => (
                    <tr key={till.tillId}>
                      <td>
                        <Bidi mono>{till.tillId}</Bidi>
                      </td>
                      <td>
                        <Bidi mono>{till.branchId}</Bidi>
                      </td>
                      <td>
                        <Money piastres={till.closingCountedPiastres ?? till.currentBalancePiastres} />
                      </td>
                      <td>
                        <Money piastres={till.shortagePiastres} />
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          </section>

          <section className="card" aria-labelledby="b02-heading" data-testid="b02-shortage-card">
            <h2 id="b02-heading" className="card__title">
              {t("branch.b02")}
            </h2>
            <SectionIntro textKey="guide.employee.b02Intro" />
            {tillB && (
              <div className="stack-sm">
                <div>
                  {t("table.till")}: <Bidi mono>{tillB.tillId}</Bidi> · {t("branch.b02RecountStatus")}:{" "}
                  <strong data-testid="b02-recount-status" data-status-code={tillB.recountStatus}>
                    {p3StatusLabel(locale, tillB.recountStatus)}
                  </strong>
                </div>
                <div>
                  {t("branch.b02ShortagePreserved")}:{" "}
                  <strong data-testid="b02-shortage-amount">
                    <Money piastres={tillB.shortagePiastres} />
                  </strong>{" "}
                  · {t("branch.b02CaseLabel")}: <Bidi mono>{tillB.shortageCaseId ?? t("common.none")}</Bidi>
                </div>
                <button type="button" className="btn btn--primary" onClick={() => void handleRecountShortage()} data-testid="b02-recount-btn">
                  {t("branch.b02")}
                </button>
              </div>
            )}
          </section>
        </div>
      )}

      {/* E01–E07, E12, E16 Employee Workspaces */}
      <div className="stack-md" data-testid="employee-workspaces-grid">
        <div className="grid-2">
          <section className="card" data-testid="e01-onboarding-card">
            <h2 id="e01-heading" className="card__title">{t("emp.e01")}</h2>
            <SectionIntro textKey="guide.employee.e01Intro" />
            {(overview?.applications ?? []).map((app) => (
              <div key={app.applicationId} className="metric-box">
                <Bidi mono>{app.applicationId}</Bidi> · {app.applicantName} · {p3StatusLabel(locale, app.status)} ·{" "}
                {t("emp.e01UboLabel")}: <strong>{p3BoolLabel(locale, app.beneficialOwnersResolved)}</strong>
              </div>
            ))}
            <button type="button" className="btn" onClick={() => void handleEmpAction("ACTIVATE_E01")} data-testid="e01-activate-btn">
              {t("emp.e01")}
            </button>
          </section>

          <section className="card" data-testid="e12-finance-card">
            <h2 className="card__title">{t("emp.e12")}</h2>
            <SectionIntro textKey="guide.employee.e12Intro" />
            {overview?.closeSnapshot && (
              <div className="stack-sm">
                <div>
                  {t("emp.e12PeriodLabel")}: <Bidi mono>{overview.closeSnapshot.periodId}</Bidi> · {t("emp.e12BlockedLabel")}:{" "}
                  <strong data-testid="e12-close-blocked">{p3BoolLabel(locale, overview.closeSnapshot.cleanCloseBlocked)}</strong>
                </div>
                {overview.closeSnapshot.blockReasonEn && (
                  <div className="alert alert--danger" data-testid="e12-block-reason">
                    {locale === "ar" ? overview.closeSnapshot.blockReasonAr : overview.closeSnapshot.blockReasonEn}
                  </div>
                )}
                <div>
                  {t("emp.e12DebitsLabel")}: <Money piastres={overview.closeSnapshot.grossDebitsPiastres} /> ·{" "}
                  {t("emp.e12CreditsLabel")}: <Money piastres={overview.closeSnapshot.grossCreditsPiastres} />
                </div>
                <div>
                  {t("emp.e12DigestLabel")}: <Bidi mono>{overview.closeSnapshot.signedDigest}</Bidi>
                </div>
                <button type="button" className="btn btn--primary" onClick={() => void handleEmpAction("RUN_E12_CLOSE")} data-testid="e12-close-btn">
                  {t("emp.e12")}
                </button>
              </div>
            )}
          </section>
        </div>

        <div className="grid-3">
          <section className="card" data-testid="e02-e03-e04-card">
            <h2 className="card__title">{t("emp.e02")}</h2>
            <SectionIntro textKey="guide.employee.e02Intro" />
            <div className="stack-sm">
              <div>
                v<Bidi mono>{String(overview?.employeeOps.productVersion ?? 1)}</Bidi>
                <button type="button" className="btn" style={{ marginInlineStart: "0.5rem" }} onClick={() => void handleEmpAction("PUBLISH_E02_V2")} data-testid="e02-publish-btn">
                  {t("emp.e02PublishBtn")}
                </button>
              </div>
              <hr style={{ width: "100%", border: 0, borderTop: "1px solid var(--border-subtle)" }} />
              <h3 style={{ margin: 0, fontSize: "0.95rem" }}>{t("emp.e03")}</h3>
              <label className="cluster" style={{ minHeight: "44px" }}>
                <input type="checkbox" checked={murabahaPossessed} onChange={(e) => setMurabahaPossessed(e.target.checked)} data-testid="e03-possession-checkbox" />
                <span>{t("emp.e03PossessionCheck")}</span>
              </label>
              <button
                type="button"
                className="btn"
                onClick={() => void handleEmpAction("RELEASE_E03_MURABAHA", { possessionVerified: murabahaPossessed })}
                data-testid="e03-release-btn"
              >
                {t("emp.e03ReleaseBtn")}
              </button>
              <hr style={{ width: "100%", border: 0, borderTop: "1px solid var(--border-subtle)" }} />
              <h3 style={{ margin: 0, fontSize: "0.95rem" }}>{t("emp.e04")}</h3>
              <button type="button" className="btn" onClick={() => void handleEmpAction("PROPOSE_E04_RESTRUCTURE")} data-testid="e04-propose-btn">
                {t("emp.e04ProposeBtn")}
              </button>
              <StatusChip status="POSTED" />
            </div>
          </section>

          <section className="card" data-testid="e05-e06-e07-card">
            <h2 className="card__title">{t("emp.e05")}</h2>
            <SectionIntro textKey="guide.employee.e05Intro" />
            <div className="stack-sm">
              <button type="button" className="btn" onClick={() => void handleEmpAction("FLAG_E05_TIMEOUT")} data-testid="e05-timeout-btn">
                {t("emp.e05TimeoutBtn")}
              </button>
              {overview?.employeeOps.clearingTimeoutCaseId && (
                <div>
                  <Bidi mono>{overview.employeeOps.clearingTimeoutCaseId}</Bidi>
                </div>
              )}
              <hr style={{ width: "100%", border: 0, borderTop: "1px solid var(--border-subtle)" }} />
              <h3 style={{ margin: 0, fontSize: "0.95rem" }}>{t("emp.e06")}</h3>
              <button type="button" className="btn" onClick={() => void handleEmpAction("REFUND_E06_DISPUTE")} data-testid="e06-refund-btn">
                {t("emp.e06RefundBtn")}
              </button>
              <hr style={{ width: "100%", border: 0, borderTop: "1px solid var(--border-subtle)" }} />
              <h3 style={{ margin: 0, fontSize: "0.95rem" }}>{t("emp.e07")}</h3>
              <button type="button" className="btn" onClick={() => void handleEmpAction("RESPOND_E07_SUPPORT")} data-testid="e07-respond-btn">
                {t("emp.e07DraftBtn")}
              </button>
              <StatusChip status="PENDING" />
            </div>
          </section>

          <section className="card" data-testid="e16-directory-card">
            <h2 className="card__title">{t("emp.e16")}</h2>
            <SectionIntro textKey="guide.employee.e16Intro" />
            <div className="table-wrap">
              <table className="ops-table">
                <thead>
                  <tr>
                    <th>{t("table.actor")}</th>
                    <th>{t("table.role")}</th>
                    <th>{t("table.branch")}</th>
                  </tr>
                </thead>
                <tbody>
                  {(overview?.employees ?? []).map((emp) => (
                    <tr key={emp.actorId}>
                      <td>
                        <Bidi mono>{emp.actorId}</Bidi>
                      </td>
                      <td>
                        <Bidi mono>{emp.role}</Bidi>
                      </td>
                      <td>
                        <Bidi mono>{emp.branchId}</Bidi>
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
            <div className="cluster">
              {qaMode && (
                <button type="button" className="btn btn--danger" onClick={() => void handleEmpAction("TEST_SELF_GRANT_E16")} data-testid="e16-self-grant-btn">
                  {t("emp.e16SelfGrantBtn")}
                </button>
              )}
              <button type="button" className="btn" onClick={() => void handleEmpAction("GRANT_REVOKE_E16")} data-testid="e16-revoke-btn">
                {t("emp.e16RevokeBtn")}
              </button>
            </div>
          </section>
        </div>

        {/* EG07 Negative Access & Secrecy Controls (QA Mode Only) */}
        <QaOnlySection
          titleEn="QA Verification: Banking Secrecy & Out-of-Scope Denial Probes"
          titleAr="اختبار التحقق: السرية المصرفية ورفض الصلاحيات غير المصرح بها"
          testId="eg07-controls-card"
        >
          <div className="cluster">
            <button type="button" className="btn btn--danger" onClick={() => void runOutOfScopeTillTest()} data-testid="eg07-out-of-scope-btn">
              {t("emp.eg07OutOfScopeBtn")}
            </button>
            <button type="button" className="btn btn--danger" onClick={() => void runRestrictedProbe("AML_SEARCH")} data-testid="eg07-aml-btn">
              {t("emp.eg07AmlBtn")}
            </button>
            <button type="button" className="btn btn--danger" onClick={() => void runRestrictedProbe("CLOSED_ACCOUNT")} data-testid="eg07-closed-btn">
              {t("emp.eg07ClosedBtn")}
            </button>
          </div>
          {eg07Result && (
            <div role="alert" className="alert alert--danger" data-testid="eg07-denial-result">
              {eg07Result}
            </div>
          )}
        </QaOnlySection>

        {/* E08-E15 & E18 Institutional Finance, Governance, Audit, AML & Privacy Workspaces */}
        {(qaMode || tab === "governance") && (
        <section className="card" aria-labelledby="inst-emp-heading" data-testid="inst-workspaces-card">
          <h2 id="inst-emp-heading" className="card__title">
            {t("emp.instTitle")}
          </h2>
          <SectionIntro textKey="guide.employee.instIntro" />
          <p style={{ margin: 0 }}>{t("emp.instSubtitle")}</p>
          <div className="cluster">
            <button type="button" className="btn" onClick={() => void signInAs("treasury-dealer")} data-testid="inst-signin-td">
              treasury-dealer
            </button>
            <button type="button" className="btn" onClick={() => void signInAs("head-of-risk")} data-testid="inst-signin-hor">
              head-of-risk
            </button>
            <button type="button" className="btn" onClick={() => void signInAs("compliance-officer")} data-testid="inst-signin-comp">
              compliance-officer
            </button>
            <button type="button" className="btn" onClick={() => void signInAs("aml-officer")} data-testid="inst-signin-aml">
              aml-officer
            </button>
            <button type="button" className="btn" onClick={() => void signInAs("privacy-officer")} data-testid="inst-signin-priv">
              privacy-officer
            </button>
            <button type="button" className="btn" onClick={() => void signInAs("finance-controller")} data-testid="inst-signin-fc">
              finance-controller
            </button>
            <button type="button" className="btn" onClick={() => void signInAs("internal-auditor")} data-testid="inst-signin-ia">
              internal-auditor
            </button>
            <button type="button" className="btn" onClick={() => void signInAs("ext-aud-1")} data-testid="inst-signin-ea1">
              ext-aud-1
            </button>
          </div>
          <div className="grid-2">
            <div className="metric-box">
              <strong>{t("emp.e08")}</strong>
              <button
                type="button"
                className="btn"
                data-testid="e08-ladder-btn"
                onClick={() => void runInstAction(() => instApi.getLadder())}
              >
                {t("emp.e08Btn")}
              </button>
            </div>
            <div className="metric-box">
              <strong>{t("emp.e09")}</strong>
              <button
                type="button"
                className="btn"
                data-testid="e09-risk-btn"
                onClick={() => void runInstAction(() => instApi.evalRisk())}
              >
                {t("emp.e09Btn")}
              </button>
            </div>
            <div className="metric-box">
              <strong>{t("emp.e10")}</strong>
              <div className="cluster">
                <button
                  type="button"
                  className="btn"
                  data-testid="e10-compliance-btn"
                  onClick={() => void runInstAction(() => instApi.getComplianceReports())}
                >
                  {t("emp.e10Btn")}
                </button>
                {qaMode && (
                  <button
                    type="button"
                    className="btn btn--danger"
                    data-testid="e10-suppress-btn"
                    onClick={() => void runInstAction(() => instApi.probeSuppression())}
                  >
                    {t("emp.e10SuppressBtn")}
                  </button>
                )}
              </div>
            </div>
            <div className="metric-box">
              <strong>{t("emp.e11")}</strong>
              <button
                type="button"
                className="btn"
                data-testid="e11-aml-btn"
                onClick={() => void runInstAction(() => instApi.getAmlCases())}
              >
                {t("emp.e11Btn")}
              </button>
            </div>
            <div className="metric-box">
              <strong>{t("emp.e13")}</strong>
              <button
                type="button"
                className="btn"
                data-testid="e13-audit-btn"
                onClick={() =>
                  void runInstAction(async () => {
                    const snaps = await instApi.getSnapshots();
                    const rawData = snaps.data as Array<{ id: string }> | { snapshots?: Array<{ id: string }> } | undefined;
                    const arr = Array.isArray(rawData) ? rawData : (rawData?.snapshots ?? []);
                    return arr.length > 0 ? instApi.inspectSnapshot(arr[0].id, "INTERNAL_AUDITOR") : snaps;
                  })
                }
              >
                {t("emp.e13Btn")}
              </button>
            </div>
            <div className="metric-box">
              <strong>{t("emp.e14")}</strong>
              <button
                type="button"
                className="btn"
                data-testid="e14-governance-btn"
                onClick={() => void runInstAction(() => instApi.verifyGovernance())}
              >
                {t("emp.e14Btn")}
              </button>
            </div>
            <div className="metric-box">
              <strong>{t("emp.e15")}</strong>
              <button
                type="button"
                className="btn"
                data-testid="e15-external-audit-btn"
                onClick={() =>
                  void runInstAction(async () => {
                    const snaps = await instApi.getSnapshots();
                    const rawData = snaps.data as Array<{ id: string }> | { snapshots?: Array<{ id: string }> } | undefined;
                    const arr = Array.isArray(rawData) ? rawData : (rawData?.snapshots ?? []);
                    return arr.length > 0 ? instApi.inspectSnapshot(arr[0].id, "EXTERNAL_AUDITOR") : snaps;
                  })
                }
              >
                {t("emp.e15Btn")}
              </button>
            </div>
            <div className="metric-box">
              <strong>{t("emp.e18")}</strong>
              <button
                type="button"
                className="btn"
                data-testid="e18-privacy-btn"
                onClick={() => void runInstAction(() => instApi.getPrivacyDisclosures())}
              >
                {t("emp.e18Btn")}
              </button>
            </div>
          </div>
          {instOutput && (
            <div role="status" className="alert alert--info" data-testid="inst-workspace-output">
              <Bidi mono>{instOutput}</Bidi>
            </div>
          )}
        </section>
        )}
      </div>
    </div>
  );
}
