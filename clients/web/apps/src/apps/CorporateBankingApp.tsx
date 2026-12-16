import { useState } from "react";
import { useP3 } from "../P3Context.js";
import { p3BoolLabel, p3StatusLabel } from "../p3i18n.js";
import { p3Api, type P3Receipt } from "../p3api.js";
import {
  applyAuthoritativeLookup,
  createInitialInstructionState,
  markTransportUncertain,
  type IdempotentInstructionState
} from "../p3state.js";
import { ChannelGuideBanner, QaOnlySection, SectionIntro, WorkspaceTabs, useQaMode } from "../GuideKit.js";
import { AmountInput, Bidi, Money, ReceiptPanel, ReconnectPanel, StatusChip } from "../P3Shell.js";

export function CorporateBankingApp() {
  const { locale, session, overview, t, signInAs, refreshState, announce } = useP3();
  const [qaMode] = useQaMode();
  const [tab, setTab] = useState<"payroll" | "suppliers" | "mandates">("payroll");
  const [payrollAmtRaw, setPayrollAmtRaw] = useState("3,000.00");
  const [payrollPiastres, setPayrollPiastres] = useState<string | null>("300000");
  const [clientInstructionId] = useState("cli-payroll-corp-001");
  const [idempotencyKey] = useState("idem-payroll-corp-001");
  const [noteInput, setNoteInput] = useState("Reviewed payroll batch against ORG-1");
  const [drawRaw, setDrawRaw] = useState("5,000.00");
  const [drawPiastres, setDrawPiastres] = useState<string | null>("500000");
  const [instState, setInstState] = useState<IdempotentInstructionState>(() =>
    createInitialInstructionState("cli-payroll-corp-001", "idem-payroll-corp-001", "300000", "CONV")
  );
  const [approvalError, setApprovalError] = useState<string | null>(null);
  const [reconcileExported, setReconcileExported] = useState<string | null>(null);
  const [receipt, setReceipt] = useState<P3Receipt | null>(null);
  const [faultArmed, setFaultArmed] = useState(false);

  const corpAcct = overview?.positions["acct-corp-01"];
  const pendingBatch =
    overview?.payrollBatches.find((b) => b.clientInstructionId === clientInstructionId) ?? overview?.payrollBatches[0];

  const handlePrepare = async () => {
    if (!payrollPiastres) return;
    setApprovalError(null);
    const res = await p3Api.preparePayroll(
      {
        clientInstructionId,
        debitAccountId: "acct-corp-01",
        creditAccountId: "acct-emp-01",
        amountPiastres: payrollPiastres,
        division: "CONV"
      },
      idempotencyKey
    );
    if (res.ok && res.data) {
      await refreshState();
      announce(t("payment.pending"));
    } else {
      setApprovalError(`${res.error?.code ?? "ERR"}: ${locale === "ar" ? res.error?.messageAr : res.error?.messageEn}`);
    }
  };

  const handleApprove = async () => {
    if (!pendingBatch) return;
    setApprovalError(null);
    const res = await p3Api.approvePayroll(
      pendingBatch.batchId,
      {
        expectedRevision: pendingBatch.revision,
        note: noteInput,
        clientInstructionId: pendingBatch.clientInstructionId
      },
      pendingBatch.idempotencyKey
    );
    if (res.ok && res.data) {
      setFaultArmed(false);
      setReceipt(res.data.receipt);
      setInstState((prev) =>
        applyAuthoritativeLookup(prev, {
          found: true,
          status: "SETTLED",
          instructionId: res.data!.receipt.instructionReference,
          postingReference: res.data!.receipt.postingReference
        })
      );
      await refreshState();
    } else if (res.networkError) {
      setFaultArmed(false);
      setInstState((prev) => markTransportUncertain(prev, res.error?.code));
      announce(t("payment.unknown"));
    } else {
      const msg =
        res.error?.code === "SELF_APPROVAL"
          ? t("err.selfApproval")
          : `${res.error?.code ?? "ERR"}: ${locale === "ar" ? res.error?.messageAr : res.error?.messageEn}`;
      setApprovalError(msg);
      announce(msg);
    }
  };

  const handleCheckStatus = async () => {
    const cid = pendingBatch?.clientInstructionId ?? instState.clientInstructionId;
    const res = await p3Api.lookupInstructionByClient(cid);
    if (res.ok && res.data) {
      setInstState((prev) => applyAuthoritativeLookup(prev, res.data!));
      if (res.data.receipt) {
        setReceipt(res.data.receipt);
      }
      await refreshState();
    }
  };

  const handleFacilityDraw = async () => {
    if (!drawPiastres) return;
    const res = await p3Api.drawFacility(drawPiastres);
    if (res.ok) {
      setApprovalError(null);
      await refreshState();
    } else {
      setApprovalError(`${res.error?.code ?? "ERR"}: ${locale === "ar" ? res.error?.messageAr : res.error?.messageEn}`);
    }
  };

  if (!session) {
    return (
      <div className="stack-md">
        <ChannelGuideBanner
          titleKey="guide.corporate.title"
          summaryKey="guide.corporate.summary"
          stepKeys={["guide.corporate.s1", "guide.corporate.s2", "guide.corporate.s3"]}
          testId="corporate-guide-banner"
        />
        <section className="card" data-testid="corporate-signin-prompt">
          <h2 className="card__title">{t("s01.signInHeading")}</h2>
          <SectionIntro textKey="guide.corporate.summary" />
          <div className="cluster">
            <button type="button" className="btn btn--primary" onClick={() => void signInAs("corp-prep")} data-testid="corp-signin-prep">
              {locale === "ar" ? "دخول معدّ الرواتب (corp-prep)" : "Sign in as Corporate Preparer (corp-prep)"}
            </button>
            <button type="button" className="btn" onClick={() => void signInAs("corp-sign")} data-testid="corp-signin-sign">
              {locale === "ar" ? "دخول الموقّع المعتمد (corp-sign)" : "Sign in as Second Signatory (corp-sign)"}
            </button>
          </div>
        </section>
      </div>
    );
  }

  return (
    <div className="stack-md" data-testid="corporate-banking-app">
      <ChannelGuideBanner
        titleKey="guide.corporate.title"
        summaryKey="guide.corporate.summary"
        stepKeys={["guide.corporate.s1", "guide.corporate.s2", "guide.corporate.s3"]}
        testId="corporate-guide-banner"
      />
      <WorkspaceTabs
        tabs={[
          { id: "payroll", label: locale === "ar" ? "كشوف المرتبات والموافقات" : "Payroll & Approvals" },
          { id: "suppliers", label: locale === "ar" ? "الموردون والمدفوعات" : "Suppliers & Payments" },
          { id: "mandates", label: locale === "ar" ? "الصلاحيات والتسهيلات" : "Mandates & Facility" }
        ]}
        activeId={tab}
        onSelect={(id) => setTab(id as "payroll" | "suppliers" | "mandates")}
        testId="corporate-tabs"
      />
      {corpAcct && (
        <section className="card" aria-labelledby="corp-acct-heading" data-testid="corp-account-summary">
          <div className="card__header">
            <div>
              <h2 id="corp-acct-heading" className="card__title">
                {locale === "ar" ? corpAcct.labelAr : corpAcct.labelEn} <Bidi mono>{`(${corpAcct.maskedId})`}</Bidi>
              </h2>
              <SectionIntro textKey="guide.corporate.summaryIntro" />
            </div>
            <span style={{ fontSize: "0.8125rem" }}>
              {t("account.freshness")}: <Bidi mono>{corpAcct.asOfUtc}</Bidi>
            </span>
          </div>
          <div className="grid-3">
            <div className="metric-box metric-box--primary">
              <div className="metric-box__label">{t("account.available")}</div>
              <div className="metric-box__value" data-testid="corp-available-balance">
                <Money piastres={corpAcct.availablePiastres} />
              </div>
            </div>
            <div className="metric-box">
              <div className="metric-box__label">{t("account.booked")}</div>
              <div className="metric-box__value">
                <Money piastres={corpAcct.bookedPiastres} />
              </div>
            </div>
            <div className="metric-box">
              <div className="metric-box__label">{t("account.reserved")}</div>
              <div className="metric-box__value">
                <Money piastres={corpAcct.reservedPiastres} />
              </div>
            </div>
          </div>
        </section>
      )}

      {/* C02 + S02 Payroll */}
      {(qaMode || tab === "payroll") && (
      <section className="card" aria-labelledby="c02-heading" data-testid="c02-payroll-card">
        <div className="card__header">
          <div>
            <h2 id="c02-heading" className="card__title">
              {t("c02.title")}
            </h2>
            <SectionIntro textKey="guide.corporate.c02Intro" />
          </div>
          {pendingBatch && <StatusChip status={instState.status === "UNKNOWN" ? "UNKNOWN" : pendingBatch.status} testId="c02-batch-status" />}
        </div>

        <div className="grid-2 no-print">
          <AmountInput
            id="c02-payroll-amt"
            value={payrollAmtRaw}
            onChange={(raw, res) => {
              setPayrollAmtRaw(raw);
              setPayrollPiastres(res.ok ? res.piastres : null);
            }}
            testId="c02-amount-input"
          />
          <div className="field">
            <label className="field__label" htmlFor="c02-note-input">
              {t("c02.noteLabel")}
            </label>
            <input
              id="c02-note-input"
              className="field__input"
              value={noteInput}
              placeholder={t("c02.notePlaceholder")}
              onChange={(e) => setNoteInput(e.target.value)}
              data-testid="c02-note-input"
            />
          </div>
        </div>

        {pendingBatch && (
          <dl className="kv-grid" data-testid="s02-review-details">
            <div className="kv-item">
              <dt>{t("receipt.debitMasked")}</dt>
              <dd>
                <Bidi mono>{pendingBatch.debitAccountMasked}</Bidi>
              </dd>
            </div>
            <div className="kv-item">
              <dt>{t("receipt.instructionRef")}</dt>
              <dd data-testid="c02-batch-id">
                <Bidi mono>{pendingBatch.batchId}</Bidi>
              </dd>
            </div>
            <div className="kv-item">
              <dt>{t("receipt.clientRef")}</dt>
              <dd data-testid="c02-client-inst-id">
                <Bidi mono>{pendingBatch.clientInstructionId}</Bidi>
              </dd>
            </div>
            <div className="kv-item">
              <dt>{t("reconnect.idempotencyKey")}</dt>
              <dd data-testid="c02-idempotency-key">
                <Bidi mono>{pendingBatch.idempotencyKey}</Bidi>
              </dd>
            </div>
            <div className="kv-item">
              <dt>{t("receipt.amount")}</dt>
              <dd data-testid="c02-batch-amount">
                <Money piastres={pendingBatch.amountPiastres} />
              </dd>
            </div>
            <div className="kv-item">
              <dt>{t("s02.fees")}</dt>
              <dd>
                <Money piastres={pendingBatch.feesPiastres} />
              </dd>
            </div>
            <div className="kv-item">
              <dt>{t("receipt.businessDate")}</dt>
              <dd data-testid="c02-business-date">
                <Bidi mono>{pendingBatch.businessDate}</Bidi>
              </dd>
            </div>
            <div className="kv-item">
              <dt>{t("receipt.division")}</dt>
              <dd>
                <Bidi mono>{pendingBatch.division}</Bidi> · {t("s02.revisionLabel")} <Bidi mono>{pendingBatch.revision}</Bidi> ·{" "}
                {t("s02.preparerLabel")} <Bidi mono>{pendingBatch.preparerActorId}</Bidi>
              </dd>
            </div>
            <div className="kv-item">
              <dt>{t("s02.requiredApprovals")}</dt>
              <dd>{t("s02.dualControlRule")}</dd>
            </div>
          </dl>
        )}

        {pendingBatch && (
          <div className="table-wrap">
            <table className="ops-table" data-testid="c02-items-table">
              <thead>
                <tr>
                  <th>{t("table.item")}</th>
                  <th>{t("receipt.creditMasked")}</th>
                  <th>{t("receipt.amount")}</th>
                  <th>{t("table.status")}</th>
                </tr>
              </thead>
              <tbody>
                {pendingBatch.items.map((item) => (
                  <tr key={item.itemId}>
                    <td>
                      <Bidi mono>{item.itemId}</Bidi>
                    </td>
                    <td>
                      <Bidi mono>{item.recipientMasked}</Bidi>
                    </td>
                    <td>
                      <Money piastres={item.amountPiastres} />
                    </td>
                    <td>
                      <span>{p3StatusLabel(locale, item.status)}</span>
                      {item.failureReasonEn && (
                        <span> — {locale === "ar" ? item.failureReasonAr : item.failureReasonEn}</span>
                      )}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}

        {approvalError && (
          <div role="alert" className="alert alert--danger" data-testid="c02-error-alert">
            {approvalError}
          </div>
        )}

        {instState.status === "UNKNOWN" && (
          <ReconnectPanel
            clientInstructionId={pendingBatch?.clientInstructionId ?? instState.clientInstructionId}
            idempotencyKey={pendingBatch?.idempotencyKey ?? instState.idempotencyKey}
            onCheckStatus={() => void handleCheckStatus()}
            testId="c02-reconnect-panel"
          />
        )}

        <div className="cluster no-print">
          <button
            type="button"
            className="btn btn--primary"
            disabled={!payrollPiastres}
            onClick={() => void handlePrepare()}
            data-testid="c02-prepare-btn"
          >
            {t("c02.prepareBtn")}
          </button>
          <button
            type="button"
            className="btn btn--primary"
            disabled={!pendingBatch || pendingBatch.status !== "AWAITING_APPROVAL" || instState.status === "UNKNOWN"}
            onClick={() => void handleApprove()}
            data-testid="c02-approve-btn"
          >
            {t("c02.approveBtn")}
          </button>
        </div>

        <QaOnlySection
          titleEn="QA Verification: Fault Injection & Self-Approval Block"
          titleAr="اختبار التحقق: محاكاة الأعطال ومنع الموافقة الذاتية"
          testId="c02-qa-section"
        >
          <div className="cluster">
            <button
              type="button"
              className="btn"
              onClick={async () => {
                const r = await p3Api.injectApprovalFault();
                if (r.ok && r.data?.armed) setFaultArmed(true);
              }}
              data-testid="c02-fault-arm-btn"
            >
              {t("c02.injectFaultBtn")}
            </button>
            {faultArmed && (
              <span className="status-badge status-badge--UNKNOWN" data-testid="c02-fault-armed-status">
                {t("c02.faultArmedBadge")}
              </span>
            )}
            {session.actorId === "corp-prep" && pendingBatch?.status === "AWAITING_APPROVAL" && (
              <button type="button" className="btn btn--danger" onClick={() => void handleApprove()} data-testid="c02-self-approve-btn">
                {t("c02.testSelfApproval")}
              </button>
            )}
          </div>
        </QaOnlySection>

        {(receipt || pendingBatch?.receipt) && (
          <ReceiptPanel receipt={(receipt ?? pendingBatch!.receipt)!} testId="c02-receipt" />
        )}
      </section>
      )}

      {/* C01, C03, C04 */}
      {(qaMode || tab === "mandates") && (
      <div className="grid-2 no-print">
        <section className="card" aria-labelledby="c01-heading" data-testid="c01-mandate-card">
          <h2 id="c01-heading" className="card__title">
            {t("c01.title")}
          </h2>
          <SectionIntro textKey="guide.corporate.c01Intro" />
          <p>{t("c01.pendingNoRights")}</p>
          <button
            type="button"
            className="btn"
            onClick={async () => {
              await p3Api.proposeMandateChange("emp-01");
              await refreshState();
            }}
            data-testid="c01-propose-btn"
          >
            {t("c01.proposeBtn")}
          </button>
          {(overview?.mandateChanges ?? []).map((m) => (
            <div key={m.requestId} className="metric-box" data-testid={`c01-req-${m.requestId}`}>
              <Bidi mono>{m.requestId}</Bidi> · <Bidi mono>{m.proposedActorId}</Bidi> ·{" "}
              {p3StatusLabel(locale, m.status)} · {t("c01.grantsRightsLabel")}: <strong>{p3BoolLabel(locale, m.grantsNewRights)}</strong>
            </div>
          ))}
        </section>

        <section className="card" aria-labelledby="c04-heading" data-testid="c04-facility-card">
          <h2 id="c04-heading" className="card__title">
            {t("c04.title")}
          </h2>
          <SectionIntro textKey="guide.corporate.c04Intro" />
          {overview?.facility && (
            <div>
              {t("c04.availableLimit")}:{" "}
              <strong data-testid="c04-available-limit">
                <Money piastres={overview.facility.availablePiastres} />
              </strong>
            </div>
          )}
          <AmountInput
            id="c04-draw-amt"
            value={drawRaw}
            onChange={(raw, res) => {
              setDrawRaw(raw);
              setDrawPiastres(res.ok ? res.piastres : null);
            }}
            testId="c04-draw-input"
          />
          <button type="button" className="btn btn--primary" onClick={() => void handleFacilityDraw()} data-testid="c04-draw-btn">
            {t("c04.drawBtn")}
          </button>
        </section>
      </div>
      )}

      {(qaMode || tab === "suppliers") && (
      <section className="card no-print" aria-labelledby="c03-heading" data-testid="c03-suppliers-card">
        <div className="card__header">
          <div>
            <h2 id="c03-heading" className="card__title">
              {t("c03.title")}
            </h2>
            <SectionIntro textKey="guide.corporate.c03Intro" />
          </div>
          <div className="cluster">
            <button
              type="button"
              className="btn btn--primary"
              onClick={async () => {
                await p3Api.submitSuppliers();
                await refreshState();
              }}
              data-testid="c03-submit-btn"
            >
              {t("c03.submitFile")}
            </button>
            <button
              type="button"
              className="btn"
              onClick={() => setReconcileExported(JSON.stringify(overview?.suppliers ?? []))}
              data-testid="c03-export-btn"
            >
              {t("c03.exportReconcile")}
            </button>
          </div>
        </div>
        <div className="table-wrap">
          <table className="ops-table" data-testid="c03-suppliers-table">
            <thead>
              <tr>
                <th>{t("table.item")}</th>
                <th>{t("receipt.creditMasked")}</th>
                <th>{t("receipt.amount")}</th>
                <th>{t("table.status")}</th>
              </tr>
            </thead>
            <tbody>
              {(overview?.suppliers ?? []).map((s) => (
                <tr key={s.itemId}>
                  <td>
                    <Bidi mono>{s.itemId}</Bidi>
                  </td>
                  <td>
                    <Bidi mono>{s.supplierMasked}</Bidi>
                  </td>
                  <td>
                    <Money piastres={s.amountPiastres} />
                  </td>
                  <td>
                    <StatusChip status={s.status === "RETURNED" ? "REJECTED" : s.status === "SETTLED" ? "SETTLED" : "PENDING"} />{" "}
                    {locale === "ar" ? s.reasonAr : s.reasonEn}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
        {reconcileExported && (
          <pre style={{ fontSize: "0.75rem", overflowX: "auto" }} data-testid="c03-reconcile-json">
            {reconcileExported}
          </pre>
        )}
      </section>
      )}
    </div>
  );
}
