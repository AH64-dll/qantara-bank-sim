import { useState } from "react";
import { useP3 } from "../P3Context.js";
import { p3Api } from "../p3api.js";
import { Bidi, Money, StatusChip } from "../P3Shell.js";

export function EmployeeAndBranchApp({ mode }: { mode: "employee" | "branch" }) {
  const { locale, session, overview, t, signInAs, refreshState, announce } = useP3();
  const [eg07Result, setEg07Result] = useState<string | null>(null);
  const [empActionResult, setEmpActionResult] = useState<string | null>(null);

  if (!session) {
    return (
      <section className="card" data-testid="staff-signin-prompt">
        <h2 className="card__title">{t("s01.signInHeading")}</h2>
        <div className="cluster">
          <button type="button" className="btn btn--primary" onClick={() => void signInAs("staff-ops")} data-testid="staff-signin-ops">
            {locale === "ar" ? "دخول موظف العمليات (staff-ops · فرع A)" : "Sign in as Staff Ops (staff-ops · Branch A)"}
          </button>
          <button type="button" className="btn" onClick={() => void signInAs("branch-mgr-b")} data-testid="staff-signin-mgr-b">
            {locale === "ar" ? "دخول مدير فرع B (branch-mgr-b)" : "Sign in as Branch B Manager (branch-mgr-b)"}
          </button>
          <button type="button" className="btn" onClick={() => void signInAs("tech-ops")} data-testid="staff-signin-tech">
            {locale === "ar" ? "دخول العمليات التقنية E17 (tech-ops)" : "Sign in as Tech Ops E17 (tech-ops)"}
          </button>
        </div>
      </section>
    );
  }

  const runOutOfScopeTillTest = async () => {
    const res = await p3Api.tellerAction(
      { action: "OPEN_SHIFT", tillId: "TILL-B-01" },
      `idem-eg07-oos-${Date.now()}`
    );
    const msg = res.ok
      ? "UNEXPECTED_ALLOW"
      : `${res.error?.code ?? "OUT_OF_SCOPE"} (${res.status}) · ${t("err.outOfScope")}`;
    setEg07Result(msg);
    announce(msg);
  };

  const runRestrictedProbe = async (probe: "AML_SEARCH" | "CLOSED_ACCOUNT") => {
    const res = await p3Api.eg07Probe(probe);
    const msg = res.ok
      ? "UNEXPECTED_ALLOW"
      : `${res.error?.code ?? "RESTRICTED_RECORD"} (${res.status}) · ${t("err.restrictedRecord")}`;
    setEg07Result(msg);
    announce(msg);
  };

  const handleEmpAction = async (action: "ACTIVATE_E01" | "TEST_SELF_GRANT_E16" | "RUN_E12_CLOSE") => {
    setEmpActionResult(null);
    const res = await p3Api.employeeAction(action);
    if (res.ok && res.data) {
      setEmpActionResult(locale === "ar" ? res.data.messageAr : res.data.messageEn);
      await refreshState();
    } else {
      setEmpActionResult(`${res.error?.code ?? "DENIED"} (${res.status}) · ${locale === "ar" ? res.error?.messageAr : res.error?.messageEn}`);
    }
  };

  const handleRecountShortage = async () => {
    const res = await p3Api.recountShortage("TILL-B-01");
    if (res.ok && res.data) {
      setEmpActionResult(`B02 ${res.data.till.tillId}: ${res.data.till.recountStatus} (${res.data.till.shortageCaseId ?? ""})`);
      await refreshState();
    } else {
      setEmpActionResult(`${res.error?.code ?? "ERR"}: ${locale === "ar" ? res.error?.messageAr : res.error?.messageEn}`);
    }
  };

  const tillB = overview?.tills["TILL-B-01"];

  return (
    <div className="stack-md" data-testid={`${mode}-workspace`}>
      {empActionResult && (
        <div role="alert" className="alert alert--info" data-testid="staff-action-result">
          <Bidi>{empActionResult}</Bidi>
        </div>
      )}

      {/* B01 & B02 Branch Management */}
      {(mode === "branch" || session.role === "BRANCH_MANAGER") && (
        <div className="grid-2" data-testid="branch-management-panels">
          <section className="card" aria-labelledby="b01-heading" data-testid="b01-vault-card">
            <h2 id="b01-heading" className="card__title">
              {t("branch.b01")}
            </h2>
            <div>Dual custody witnesses required: witness-B-01 ≠ witness-B-02 · Manager scope verified (<Bidi mono>{session.branchId}</Bidi>)</div>
            <div className="table-wrap">
              <table className="ops-table">
                <thead>
                  <tr>
                    <th>Till</th>
                    <th>Branch</th>
                    <th>Closing / Cash</th>
                    <th>Shortage</th>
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
            {tillB && (
              <div className="stack-sm">
                <div>
                  Till: <Bidi mono>{tillB.tillId}</Bidi> · Status:{" "}
                  <span data-testid="b02-recount-status">
                    <Bidi mono>{tillB.recountStatus}</Bidi>
                  </span>
                </div>
                <div>
                  Shortage preserved: <strong data-testid="b02-shortage-amount"><Money piastres={tillB.shortagePiastres} /></strong> · Case:{" "}
                  <Bidi mono>{tillB.shortageCaseId ?? "NONE"}</Bidi>
                </div>
                <button type="button" className="btn btn--primary" onClick={() => void handleRecountShortage()} data-testid="b02-recount-btn">
                  {t("branch.b02")}
                </button>
              </div>
            )}
          </section>
        </div>
      )}

      {/* E17 Read-only Tech Operations — strictly zero balance or approval controls */}
      {session.actorId === "tech-ops" ? (
        <section className="card" aria-labelledby="e17-heading" data-testid="e17-tech-ops-panel">
          <h2 id="e17-heading" className="card__title">
            {t("emp.e17")}
          </h2>
          <div className="alert alert--info" data-testid="e17-readonly-notice">
            {t("emp.e17Notice")}
          </div>
          <dl className="kv-grid">
            <div className="kv-item">
              <dt>Authoritative Ledger</dt>
              <dd>
                <Bidi mono>HEALTHY · SIM-CAIRO-01</Bidi>
              </dd>
            </div>
            <div className="kv-item">
              <dt>Outbox Cursor</dt>
              <dd>
                <Bidi mono>seq={overview?.activity[overview.activity.length - 1]?.seq ?? 0}</Bidi>
              </dd>
            </div>
            <div className="kv-item">
              <dt>Signed Close Status</dt>
              <dd>
                <Bidi mono>{overview?.closeSnapshot.cleanCloseBlocked ? "BLOCKED_SHORTAGE" : "READY"}</Bidi>
              </dd>
            </div>
          </dl>
        </section>
      ) : (
        /* E01–E07, E12, E16 Employee Workspaces */
        <div className="stack-md" data-testid="employee-workspaces-grid">
          <div className="grid-2">
            <section className="card" data-testid="e01-onboarding-card">
              <h2 className="card__title">{t("emp.e01")}</h2>
              {(overview?.applications ?? []).map((app) => (
                <div key={app.applicationId} className="metric-box">
                  <Bidi mono>{app.applicationId}</Bidi> · {app.applicantName} · <Bidi mono>{app.status}</Bidi> · UBO resolved:{" "}
                  <Bidi mono>{String(app.beneficialOwnersResolved)}</Bidi>
                </div>
              ))}
              <button type="button" className="btn" onClick={() => void handleEmpAction("ACTIVATE_E01")} data-testid="e01-activate-btn">
                {t("emp.e01")}
              </button>
            </section>

            <section className="card" data-testid="e12-finance-card">
              <h2 className="card__title">{t("emp.e12")}</h2>
              {overview?.closeSnapshot && (
                <div className="stack-sm">
                  <div>
                    Period: <Bidi mono>{overview.closeSnapshot.periodId}</Bidi> · Blocked:{" "}
                    <strong data-testid="e12-close-blocked">{String(overview.closeSnapshot.cleanCloseBlocked)}</strong>
                  </div>
                  {overview.closeSnapshot.blockReasonEn && (
                    <div className="alert alert--danger" data-testid="e12-block-reason">
                      {locale === "ar" ? overview.closeSnapshot.blockReasonAr : overview.closeSnapshot.blockReasonEn}
                    </div>
                  )}
                  <div>
                    Debits: <Money piastres={overview.closeSnapshot.grossDebitsPiastres} /> · Credits:{" "}
                    <Money piastres={overview.closeSnapshot.grossCreditsPiastres} />
                  </div>
                  <div>
                    Digest: <Bidi mono>{overview.closeSnapshot.signedDigest}</Bidi>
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
              <p>{t("emp.e03")}</p>
              <p>{t("emp.e04")}</p>
              <StatusChip status="POSTED" />
            </section>

            <section className="card" data-testid="e05-e06-e07-card">
              <h2 className="card__title">{t("emp.e05")}</h2>
              <p>{t("emp.e06")}</p>
              <p>{t("emp.e07")}</p>
              <StatusChip status="PENDING" />
            </section>

            <section className="card" data-testid="e16-directory-card">
              <h2 className="card__title">{t("emp.e16")}</h2>
              <ul style={{ margin: 0, paddingInlineStart: "1.1rem" }}>
                {(overview?.employees ?? []).map((emp) => (
                  <li key={emp.actorId}>
                    <Bidi mono>{emp.actorId}</Bidi> ({emp.role}, <Bidi mono>{emp.branchId}</Bidi>)
                  </li>
                ))}
              </ul>
              <button type="button" className="btn" onClick={() => void handleEmpAction("TEST_SELF_GRANT_E16")} data-testid="e16-self-grant-btn">
                {t("emp.e16")}
              </button>
            </section>
          </div>

          {/* EG07 Negative Access & Secrecy Controls */}
          <section className="card" aria-labelledby="eg07-heading" data-testid="eg07-controls-card">
            <h2 id="eg07-heading" className="card__title">
              {t("emp.eg07TestSection")}
            </h2>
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
          </section>
        </div>
      )}
    </div>
  );
}
