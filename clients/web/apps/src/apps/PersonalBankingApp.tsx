import { useState } from "react";
import { sumPiastres } from "@shared/money.js";
import { useP3 } from "../P3Context.js";
import { p3BoolLabel, p3StatusLabel } from "../p3i18n.js";
import { p3Api, type P3Receipt } from "../p3api.js";
import { ChannelGuideBanner, SectionIntro, WorkspaceTabs, useQaMode } from "../GuideKit.js";
import { AmountInput, Bidi, Money, ReceiptPanel, StatusChip } from "../P3Shell.js";

export function PersonalBankingApp() {
  const { locale, session, overview, t, signInAs, refreshState, announce } = useP3();
  const [qaMode] = useQaMode();
  const [tab, setTab] = useState<"accounts" | "transfer" | "bills" | "financing" | "services">("accounts");
  const [transferAmountRaw, setTransferAmountRaw] = useState("250.00");
  const [transferPiastres, setTransferPiastres] = useState<string | null>("25000");
  const [destinationAcct, setDestinationAcct] = useState("acct-corp-01");
  const [transferClientKey, setTransferClientKey] = useState(() => `cli-r03-${Date.now()}-1`);
  const [transferSeq, setTransferSeq] = useState(1);
  const [transferReceipt, setTransferReceipt] = useState<P3Receipt | null>(null);
  const [actionAlert, setActionAlert] = useState<string | null>(null);
  const [complaintText, setComplaintText] = useState("Disputed recurring debit / مراجعة خصم متكرر");
  const [newAcctDivision, setNewAcctDivision] = useState<"CONV" | "ISL">("ISL");
  const [consentChecked, setConsentChecked] = useState(true);
  const [sortAsc, setSortAsc] = useState(false);

  if (!session) {
    return (
      <div className="stack-md">
        <ChannelGuideBanner
          titleKey="guide.personal.title"
          summaryKey="guide.personal.summary"
          stepKeys={["guide.personal.s1", "guide.personal.s2", "guide.personal.s3"]}
          testId="personal-guide-banner"
        />
        <section className="card" data-testid="personal-signin-prompt">
          <h2 className="card__title">{t("s01.signInHeading")}</h2>
          <SectionIntro textKey="guide.personal.summary" />
          <div className="cluster">
            <button type="button" className="btn btn--primary" onClick={() => void signInAs("emp-01")} data-testid="personal-signin-emp01">
              {locale === "ar" ? "دخول العميل/الموظف (emp-01)" : "Sign in as Personal Customer (emp-01)"}
            </button>
          </div>
        </section>
      </div>
    );
  }

  const empAccount = overview?.positions["acct-emp-01"];
  const rawEmpEntries = (overview?.entries ?? []).filter((e) => e.accountId === "acct-emp-01");
  const empEntries = sortAsc
    ? [...rawEmpEntries].sort((a, b) => Number(BigInt(a.amountPiastres) - BigInt(b.amountPiastres)))
    : rawEmpEntries;
  const netEntriesPiastres = sumPiastres(
    rawEmpEntries.map((e) => (e.side === "D" ? `-${e.amountPiastres}` : e.amountPiastres))
  ).toString();
  const convLoan = overview?.financing.find((f) => f.division === "CONV");
  const islMurabaha = overview?.financing.find((f) => f.division === "ISL");

  const rotateTransferKey = () => {
    const next = transferSeq + 1;
    setTransferSeq(next);
    setTransferClientKey(`cli-r03-${Date.now()}-${next}`);
  };

  const handleOpenAccount = async () => {
    const res = await p3Api.openRetailAccount(newAcctDivision, consentChecked);
    if (res.ok && res.data) {
      await refreshState();
      setActionAlert(`${res.data.application.applicationId}: ${t("r01.statusPending")}`);
      announce(t("r01.statusPending"));
    } else {
      setActionAlert(locale === "ar" ? (res.error?.messageAr ?? t("err.generic")) : (res.error?.messageEn ?? t("err.generic")));
    }
  };

  const handleTransfer = async () => {
    if (!transferPiastres) return;
    const activeKey = transferClientKey;
    rotateTransferKey();
    const res = await p3Api.postTransfer(
      {
        clientInstructionId: activeKey,
        debitAccountId: "acct-emp-01",
        creditAccountId: destinationAcct,
        amountPiastres: transferPiastres
      },
      `idem-${activeKey}`
    );
    if (res.ok && res.data) {
      setTransferReceipt(res.data.receipt);
      setActionAlert(null);
      await refreshState();
    } else {
      setActionAlert(
        `${res.error?.code ?? "ERROR"} · ${locale === "ar" ? res.error?.messageAr : res.error?.messageEn}`
      );
    }
  };

  const handleReverseLatest = async () => {
    if (!transferReceipt) return;
    const res = await p3Api.postTransfer(
      {
        clientInstructionId: `rev-${transferReceipt.clientInstructionId}`,
        debitAccountId: transferReceipt.creditPartyMasked.toLowerCase().includes("corp") ? "acct-corp-01" : destinationAcct,
        creditAccountId: "acct-emp-01",
        amountPiastres: transferReceipt.amountPiastres,
        reverseOriginalPostingId: transferReceipt.postingReference
      },
      `idem-rev-${transferReceipt.postingReference}`
    );
    if (res.ok && res.data) {
      setTransferReceipt(res.data.receipt);
      setActionAlert(`${t("r03.reversalLinked")}: ${res.data.receipt.postingReference}`);
      await refreshState();
    }
  };

  const handleBillAction = async (action: "PAY_ONCE" | "CANCEL_FUTURE", billId: string) => {
    const res = await p3Api.payBill(action, billId);
    if (res.ok) {
      await refreshState();
      setActionAlert(t("r04.failedIsolated"));
    }
  };

  const handleCardAction = async (action: "TOGGLE_FREEZE" | "RAISE_DISPUTE") => {
    const res = await p3Api.cardAction(action, `idem-card-${action}`);
    if (res.ok) await refreshState();
  };

  const handleQuote = async (contractId: string) => {
    const res = await p3Api.requestFinancingQuote(contractId);
    if (res.ok && res.data) {
      await refreshState();
      setActionAlert(`${res.data.financing.contractId}: ${res.data.financing.settlementQuote?.quoteId ?? ""}`);
    }
  };

  const handleLodgeComplaint = async () => {
    const res = await p3Api.submitComplaint({
      action: "LODGE",
      accountId: "acct-emp-01",
      subject: complaintText
    });
    if (res.ok) {
      await refreshState();
      announce(t("receipt.eg10Title"));
    }
  };

  const handleEscalateComplaint = async (complaintId: string) => {
    const res = await p3Api.submitComplaint({
      action: "OBJECT_ESCALATE",
      accountId: "acct-emp-01",
      complaintId
    });
    if (res.ok) await refreshState();
  };

  const islSchedule = islMurabaha
    ? Array.from({ length: islMurabaha.installmentsTotal }, (_, idx) => ({
        no: idx + 1,
        dueDate: `2026-${String(((idx + 4) % 12) + 1).padStart(2, "0")}-01`,
        amountPiastres: islMurabaha.installmentAmountPiastres,
        paid: idx < islMurabaha.installmentsPaid
      }))
    : [];

  return (
    <div className="stack-md" data-testid="personal-banking-app">
      <ChannelGuideBanner
        titleKey="guide.personal.title"
        summaryKey="guide.personal.summary"
        stepKeys={["guide.personal.s1", "guide.personal.s2", "guide.personal.s3"]}
        testId="personal-guide-banner"
      />
      <WorkspaceTabs
        tabs={[
          { id: "accounts", label: locale === "ar" ? "حساباتي وكشف الحساب" : "Accounts & Statement" },
          { id: "transfer", label: locale === "ar" ? "تحويل أموال" : "Transfers" },
          { id: "bills", label: locale === "ar" ? "الفواتير والبطاقة" : "Bills & Card" },
          { id: "financing", label: locale === "ar" ? "التمويل والشهادات" : "Financing" },
          { id: "services", label: locale === "ar" ? "حساب جديد والشكاوى" : "New Account & Support" }
        ]}
        activeId={tab}
        onSelect={(id) => setTab(id as "accounts" | "transfer" | "bills" | "financing" | "services")}
        testId="personal-tabs"
      />
      {actionAlert && (
        <div role="alert" className="alert alert--info" data-testid="personal-action-alert">
          {actionAlert}
        </div>
      )}

      {/* R02 Account Summary & Statement */}
      {(qaMode || tab === "accounts") && empAccount && (
        <section className="card" aria-labelledby="r02-heading" data-testid="r02-account-card">
          <div className="card__header">
            <div>
              <h2 id="r02-heading" className="card__title">
                {t("r02.title")}
              </h2>
              <SectionIntro textKey="guide.personal.r02Intro" />
              <div>
                <strong>{locale === "ar" ? empAccount.labelAr : empAccount.labelEn}</strong> ·{" "}
                <Bidi mono>{`${empAccount.maskedId} · ${empAccount.division}`}</Bidi>
              </div>
            </div>
            <button type="button" className="btn no-print" onClick={() => window.print()} data-testid="r02-print-statement-btn">
              {t("statement.printBtn")}
            </button>
          </div>

          <div className="grid-3">
            <div className="metric-box metric-box--primary">
              <div className="metric-box__label">{t("account.available")}</div>
              <div className="metric-box__value" data-testid="r02-available-balance">
                <Money piastres={empAccount.availablePiastres} />
              </div>
            </div>
            <div className="metric-box">
              <div className="metric-box__label">{t("account.booked")}</div>
              <div className="metric-box__value" data-testid="r02-booked-balance">
                <Money piastres={empAccount.bookedPiastres} />
              </div>
            </div>
            <div className="metric-box">
              <div className="metric-box__label">{t("account.reserved")}</div>
              <div className="metric-box__value" data-testid="r02-reserved-balance">
                <Money piastres={empAccount.reservedPiastres} />
              </div>
            </div>
          </div>

          <div className="cluster" style={{ fontSize: "0.8125rem" }}>
            <span>
              {t("account.freshness")}: <Bidi mono>{empAccount.asOfUtc}</Bidi>
            </span>
            <span>
              {t("statement.cutoff")}: <Bidi mono>{overview?.closeSnapshot.periodId ?? "CUTOFF-P3"}</Bidi>
            </span>
            <button type="button" className="btn no-print" onClick={() => setSortAsc((v) => !v)} data-testid="r02-sort-amount-btn">
              {t("statement.sortAmount")}
            </button>
          </div>

          <div className="table-wrap">
            <table className="ops-table" data-testid="r02-entries-table">
              <thead>
                <tr>
                  <th>{t("receipt.reference")}</th>
                  <th>{t("receipt.businessDate")}</th>
                  <th aria-sort={sortAsc ? "ascending" : "none"}>{t("receipt.amount")}</th>
                  <th>{t("statement.descriptionCol")}</th>
                </tr>
              </thead>
              <tbody>
                {empEntries.map((entry) => (
                  <tr key={entry.entryId} data-amount-piastres={entry.side === "D" ? `-${entry.amountPiastres}` : entry.amountPiastres}>
                    <td>
                      <Bidi mono>{entry.postingId}</Bidi>
                    </td>
                    <td>
                      <Bidi mono>{entry.businessDate}</Bidi>
                    </td>
                    <td>
                      <Money piastres={entry.side === "D" ? `-${entry.amountPiastres}` : entry.amountPiastres} />
                    </td>
                    <td>{locale === "ar" ? entry.descriptionAr : entry.descriptionEn}</td>
                  </tr>
                ))}
              </tbody>
              <tfoot>
                <tr>
                  <th colSpan={2}>{t("account.runningTotal")}</th>
                  <th colSpan={2} data-testid="r02-entries-net-total" data-piastres={netEntriesPiastres}>
                    <Money piastres={netEntriesPiastres} />
                  </th>
                </tr>
              </tfoot>
            </table>
          </div>
        </section>
      )}

      {/* R06 Dual-Book Financing */}
      {(qaMode || tab === "financing") && (
      <section className="card" aria-labelledby="r06-heading" data-testid="r06-financing-card">
        <h2 id="r06-heading" className="card__title">
          {t("r06.title")}
        </h2>
        <SectionIntro textKey="guide.personal.r06Intro" />
        <div className="grid-2">
          {convLoan && (
            <article className="metric-box" data-testid="r06-conv-panel">
              <h3>{locale === "ar" ? convLoan.titleAr : convLoan.titleEn}</h3>
              <p>{t("r06.convSummary")}</p>
              <div className="stack-sm">
                <div>
                  {t("r06.principalLabel")}: <Money piastres={convLoan.principalOrCostPiastres} />
                </div>
                <div>
                  {t("r06.accruedLabel")}: <Money piastres={convLoan.accruedOrProfitPiastres} />
                </div>
                <div data-testid="r06-conv-total">
                  {t("r06.totalObligationLabel")}: <Money piastres={convLoan.totalObligationPiastres} />
                </div>
                {convLoan.settlementQuote && (
                  <div className="alert alert--info alert--inline" data-testid="r06-conv-quote">
                    <Bidi mono>{convLoan.settlementQuote.quoteId}</Bidi>
                    <span>·</span>
                    <Money piastres={convLoan.settlementQuote.payoffPiastres} />
                  </div>
                )}
              </div>
              <button
                type="button"
                className="btn no-print"
                style={{ marginBlockStart: "0.5rem" }}
                onClick={() => void handleQuote(convLoan.contractId)}
                data-testid="r06-conv-quote-btn"
              >
                {t("r06.requestQuote")}
              </button>
            </article>
          )}

          {islMurabaha && (
            <article className="metric-box" data-testid="r06-isl-panel">
              <h3>{locale === "ar" ? islMurabaha.titleAr : islMurabaha.titleEn}</h3>
              <p>{t("r06.islSummary")}</p>
              <div className="stack-sm">
                <div>
                  {t("r06.assetCostLabel")}: <Money piastres={islMurabaha.remainingCostBasisPiastres} /> ({t("r06.possessionLabel")}:{" "}
                  <strong>{p3BoolLabel(locale, islMurabaha.possessionEvidenced)}</strong>)
                </div>
                <div>
                  {t("r06.deferredProfitLabel")}: <Money piastres={islMurabaha.deferredProfitRemainingPiastres} />
                </div>
                <div data-testid="r06-isl-gross">
                  {t("r06.grossOutstandingLabel")}: <Money piastres={islMurabaha.grossOutstandingPiastres} />
                </div>
                <div style={{ fontSize: "0.8125rem", color: "var(--brand-primary)" }}>{t("r06.rateShockInvariant")}</div>
                {islMurabaha.settlementQuote && (
                  <div className="alert alert--info alert--inline" data-testid="r06-isl-quote">
                    <Bidi mono>{islMurabaha.settlementQuote.quoteId}</Bidi>
                    <span>·</span>
                    <Money piastres={islMurabaha.settlementQuote.payoffPiastres} />
                  </div>
                )}
              </div>
              <button
                type="button"
                className="btn no-print"
                style={{ marginBlockStart: "0.5rem" }}
                onClick={() => void handleQuote(islMurabaha.contractId)}
                data-testid="r06-isl-quote-btn"
              >
                {t("r06.requestQuote")}
              </button>
            </article>
          )}
        </div>

        {islSchedule.length > 0 && (
          <div className="table-wrap" data-testid="r06-isl-schedule">
            <h3 style={{ margin: "0 0 0.4rem 0", fontSize: "0.95rem" }}>{t("r06.scheduleHeading")}</h3>
            <table className="ops-table">
              <thead>
                <tr>
                  <th>{t("table.installmentNo")}</th>
                  <th>{t("table.dueDate")}</th>
                  <th>{t("receipt.amount")}</th>
                  <th>{t("table.status")}</th>
                </tr>
              </thead>
              <tbody>
                {islSchedule.slice(0, 4).map((row) => (
                  <tr key={row.no}>
                    <td>
                      <Bidi mono>{`#${row.no} / ${islSchedule.length}`}</Bidi>
                    </td>
                    <td>
                      <Bidi mono>{row.dueDate}</Bidi>
                    </td>
                    <td>
                      <Money piastres={row.amountPiastres} />
                    </td>
                    <td>{p3StatusLabel(locale, row.paid ? "SETTLED" : "SCHEDULED")}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </section>
      )}

      {/* R03 Transfers */}
      {(qaMode || tab === "transfer") && (
      <section className="card no-print" aria-labelledby="r03-heading" data-testid="r03-transfer-card">
        <h2 id="r03-heading" className="card__title">
          {t("r03.title")}
        </h2>
        <SectionIntro textKey="guide.personal.r03Intro" />
        <div className="grid-2">
          <div className="field">
            <label className="field__label" htmlFor="r03-dest">
              {t("r03.destination")}
            </label>
            <input
              id="r03-dest"
              className="field__input"
              value={destinationAcct}
              onChange={(e) => setDestinationAcct(e.target.value)}
              data-testid="r03-dest-input"
            />
          </div>
          <AmountInput
            id="r03-amount"
            value={transferAmountRaw}
            onChange={(raw, res) => {
              setTransferAmountRaw(raw);
              setTransferPiastres(res.ok ? res.piastres : null);
            }}
            testId="r03-amount-input"
          />
        </div>
        <div className="cluster">
          <button
            type="button"
            className="btn btn--primary"
            disabled={!transferPiastres}
            onClick={() => void handleTransfer()}
            data-testid="r03-submit-btn"
          >
            {t("r03.transferBtn")}
          </button>
          {transferReceipt && transferReceipt.status !== "REVERSED" && (
            <button type="button" className="btn" onClick={() => void handleReverseLatest()} data-testid="r03-reverse-btn">
              {t("r03.reverseLastBtn")}
            </button>
          )}
        </div>
        {transferReceipt && <ReceiptPanel receipt={transferReceipt} testId="r03-receipt" />}
      </section>
      )}

      {/* R04 Bills & R05 Cards */}
      {(qaMode || tab === "bills") && (
      <div className="grid-2 no-print">
        <section className="card" aria-labelledby="r04-heading" data-testid="r04-bills-card">
          <h2 id="r04-heading" className="card__title">
            {t("r04.title")}
          </h2>
          <SectionIntro textKey="guide.personal.r04Intro" />
          {(overview?.bills ?? []).map((bill) => (
            <div key={bill.billId} className="metric-box">
              <div className="card__header">
                <span>
                  {locale === "ar" ? bill.supplierNameAr : bill.supplierNameEn} · <Bidi mono>{bill.billId}</Bidi>
                </span>
                <span className={`status-badge status-badge--${bill.status === "FAILED" ? "REJECTED" : "SETTLED"}`}>
                  {p3StatusLabel(locale, bill.status)}
                </span>
              </div>
              <div className="cluster">
                <Money piastres={bill.amountPiastres} />
                {bill.status === "SCHEDULED" && (
                  <>
                    <button type="button" className="btn" onClick={() => void handleBillAction("PAY_ONCE", bill.billId)} data-testid={`r04-pay-${bill.billId}`}>
                      {t("r04.payOnce")}
                    </button>
                    <button type="button" className="btn" onClick={() => void handleBillAction("CANCEL_FUTURE", bill.billId)} data-testid={`r04-cancel-${bill.billId}`}>
                      {t("r04.cancelFuture")}
                    </button>
                  </>
                )}
              </div>
            </div>
          ))}
        </section>

        <section className="card" aria-labelledby="r05-heading" data-testid="r05-card-panel">
          <h2 id="r05-heading" className="card__title">
            {t("r05.title")}
          </h2>
          <SectionIntro textKey="guide.personal.r05Intro" />
          {overview?.card && (
            <div className="stack-sm">
              <div>
                <Bidi mono>{overview.card.maskedPan}</Bidi> · {t("r05.frozenLabel")}:{" "}
                <strong data-testid="r05-frozen-state" data-frozen={String(overview.card.frozen)}>
                  {p3BoolLabel(locale, overview.card.frozen)}
                </strong>
              </div>
              <div>
                {t("r05.holdBreakdown")}: {t("r05.authorizedLabel")} <Money piastres={overview.card.authorizedPiastres} /> ·{" "}
                {t("r05.capturedLabel")} <Money piastres={overview.card.capturedPiastres} /> ·{" "}
                {t("r05.releasedLabel")} <Money piastres={overview.card.releasedPiastres} /> ·{" "}
                {t("r05.refundedLabel")} <Money piastres={overview.card.refundedPiastres} /> ·{" "}
                {t("r05.netLabel")}{" "}
                <strong data-testid="r05-net-debit">
                  <Money piastres={overview.card.netDebitPiastres} />
                </strong>
              </div>
              <div data-testid="r05-dispute-status">
                {t("r05.disputeLabel")}:{" "}
                <Bidi mono>{overview.card.disputeId ?? p3TranslateSafe(locale, "NONE")}</Bidi> (
                {p3StatusLabel(locale, overview.card.disputeStatus)})
              </div>
              <div className="cluster">
                <button type="button" className="btn" onClick={() => void handleCardAction("TOGGLE_FREEZE")} data-testid="r05-freeze-btn">
                  {t("r05.freezeToggle")}
                </button>
                <button type="button" className="btn" onClick={() => void handleCardAction("RAISE_DISPUTE")} data-testid="r05-dispute-btn">
                  {t("r05.disputeBtn")}
                </button>
              </div>
            </div>
          )}
        </section>
      </div>
      )}

      {/* R01 Open Account & R07 Complaints */}
      {(qaMode || tab === "services") && (
      <div className="grid-2 no-print">
        <section className="card" aria-labelledby="r01-heading" data-testid="r01-open-card">
          <h2 id="r01-heading" className="card__title">
            {t("r01.title")}
          </h2>
          <SectionIntro textKey="guide.personal.r01Intro" />
          <div className="field">
            <label className="field__label" htmlFor="r01-div">
              {t("w02.division")}
            </label>
            <select
              id="r01-div"
              className="field__select"
              value={newAcctDivision}
              onChange={(e) => setNewAcctDivision(e.target.value as "CONV" | "ISL")}
            >
              <option value="ISL">{t("w01.islCard")}</option>
              <option value="CONV">{t("w01.convCard")}</option>
            </select>
          </div>
          <label className="cluster" style={{ minHeight: "44px" }}>
            <input
              type="checkbox"
              aria-label={t("r01.submitBtn")}
              checked={consentChecked}
              onChange={(e) => setConsentChecked(e.target.checked)}
              data-testid="r01-consent-checkbox"
            />
            <span>{t("r01.submitBtn")}</span>
          </label>
          <button type="button" className="btn btn--primary" onClick={() => void handleOpenAccount()} data-testid="r01-submit-btn">
            {t("r01.submitBtn")}
          </button>
        </section>

        <section className="card" aria-labelledby="r07-heading" data-testid="r07-complaint-card">
          <h2 id="r07-heading" className="card__title">
            {t("r07.title")}
          </h2>
          <SectionIntro textKey="guide.personal.r07Intro" />
          <div className="field">
            <label className="field__label" htmlFor="r07-subject">
              {t("r07.subject")}
            </label>
            <input
              id="r07-subject"
              className="field__input"
              value={complaintText}
              onChange={(e) => setComplaintText(e.target.value)}
              data-testid="r07-subject-input"
            />
          </div>
          <button type="button" className="btn btn--primary" onClick={() => void handleLodgeComplaint()} data-testid="r07-submit-btn">
            {t("r07.submitComplaint")}
          </button>
          {(overview?.complaints ?? []).map((c) => (
            <div key={c.complaintId} className="metric-box" data-testid={`r07-item-${c.complaintId}`}>
              <div>
                <Bidi mono>{c.complaintId}</Bidi> ·{" "}
                <StatusChip status={c.status === "ESCALATED" || c.status === "OBJECTED_SECOND_REVIEW" ? "POSTED" : "PENDING"} />{" "}
                <Bidi>{`(${p3StatusLabel(locale, c.status)})`}</Bidi>
              </div>
              <div>{locale === "ar" ? c.customerSafeNoteAr : c.customerSafeNoteEn}</div>
              <div style={{ fontSize: "0.75rem" }}>
                {t("r07.slaLabel")}: <Bidi mono>{`${c.referenceSlaDays} / ${c.responseSlaDays} / ${c.objectionSlaDays}`}</Bidi>
              </div>
              {c.status !== "OBJECTED_SECOND_REVIEW" && c.status !== "ESCALATED" && (
                <button
                  type="button"
                  className="btn"
                  style={{ marginBlockStart: "0.4rem" }}
                  onClick={() => void handleEscalateComplaint(c.complaintId)}
                  data-testid={`r07-escalate-${c.complaintId}`}
                >
                  {t("r07.objectionBtn")}
                </button>
              )}
            </div>
          ))}
        </section>
      </div>
      )}
    </div>
  );
}

function p3TranslateSafe(locale: "en" | "ar", code: string): string {
  return p3StatusLabel(locale, code);
}
