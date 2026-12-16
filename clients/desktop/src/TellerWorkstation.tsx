import { useState } from "react";
import { useP3 } from "@web-apps/P3Context.js";
import { p3BoolLabel } from "@web-apps/p3i18n.js";
import { p3Api, type P3Receipt } from "@web-apps/p3api.js";
import { ChannelGuideBanner, SectionIntro } from "@web-apps/GuideKit.js";
import { AmountInput, Bidi, Money, ReceiptPanel } from "@web-apps/P3Shell.js";

export function TellerWorkstation() {
  const { locale, session, overview, t, signInAs, refreshState, announce } = useP3();
  const [selectedTill, setSelectedTill] = useState("TILL-A-01");
  const [targetAccountId, setTargetAccountId] = useState("acct-corp-01");
  const [amountRaw, setAmountRaw] = useState("10,000.00");
  const [amountPiastres, setAmountPiastres] = useState<string | null>("1000000");
  const [closeCountRaw, setCloseCountRaw] = useState("4,450.00");
  const [closeCountPiastres, setCloseCountPiastres] = useState<string | null>("445000");
  const [receipt, setReceipt] = useState<P3Receipt | null>(null);
  const [tellerAlert, setTellerAlert] = useState<string | null>(null);
  const [opCounter, setOpCounter] = useState(1);

  if (!session) {
    return (
      <div className="stack-md">
        <ChannelGuideBanner
          titleKey="guide.teller.title"
          summaryKey="guide.teller.summary"
          stepKeys={["guide.teller.s1", "guide.teller.s2", "guide.teller.s3"]}
          testId="teller-guide-banner"
        />
        <section className="card" data-testid="teller-signin-prompt">
          <h2 className="card__title">{t("s01.signInHeading")}</h2>
          <SectionIntro textKey="guide.teller.summary" />
          <div className="cluster">
            <button
              type="button"
              className="btn btn--primary"
              onClick={() => {
                setSelectedTill("TILL-A-01");
                setTargetAccountId("acct-corp-01");
                void signInAs("teller-a");
              }}
              data-testid="teller-signin-a"
            >
              {locale === "ar" ? "دخول صراف فرع أ (teller-a)" : "Sign in Teller Branch A (teller-a)"}
            </button>
            <button
              type="button"
              className="btn"
              onClick={() => {
                setSelectedTill("TILL-B-01");
                setTargetAccountId("acct-emp-01");
                setAmountRaw("500.00");
                setAmountPiastres("50000");
                void signInAs("teller-b");
              }}
              data-testid="teller-signin-b"
            >
              {locale === "ar" ? "دخول صراف فرع ب (teller-b)" : "Sign in Teller Branch B (teller-b)"}
            </button>
          </div>
        </section>
      </div>
    );
  }

  const till = overview?.tills[selectedTill];

  const runTellerOp = async (
    action: "OPEN_SHIFT" | "DEPOSIT" | "WITHDRAW" | "CLOSE_COUNT",
    piastres?: string | null
  ) => {
    setTellerAlert(null);
    const seq = opCounter;
    setOpCounter((c) => c + 1);
    const res = await p3Api.tellerAction(
      {
        action,
        tillId: selectedTill,
        accountId: targetAccountId,
        amountPiastres: piastres ?? undefined
      },
      `idem-teller-${selectedTill}-${action}-${seq}`
    );
    if (res.ok && res.data) {
      if (res.data.receipt) setReceipt(res.data.receipt);
      await refreshState();
      if (res.data.till.shortageCaseId) {
        const msg = `${t("branch.b02CaseLabel")} ${res.data.till.shortageCaseId} · ${t("teller.shortageVariance")}: ${res.data.till.shortagePiastres}`;
        setTellerAlert(msg);
        announce(msg);
      }
    } else {
      const msg = `${res.error?.code ?? "DENIED"} (${res.status}) · ${locale === "ar" ? res.error?.messageAr : res.error?.messageEn}`;
      setTellerAlert(msg);
      announce(msg);
    }
  };

  return (
    <div className="stack-md" data-testid="teller-workstation">
      <ChannelGuideBanner
        titleKey="guide.teller.title"
        summaryKey="guide.teller.summary"
        stepKeys={["guide.teller.s1", "guide.teller.s2", "guide.teller.s3"]}
        testId="teller-guide-banner"
      />
      {tellerAlert && (
        <div role="alert" className="alert alert--warning" data-testid="teller-alert">
          {tellerAlert}
        </div>
      )}

      <section className="card" aria-labelledby="t01-heading">
        <h2 id="t01-heading" className="card__title">
          {t("teller.title")}
        </h2>
        <SectionIntro textKey="guide.teller.intro" />

        <div className="grid-2 no-print">
          <div className="field">
            <label className="field__label" htmlFor="teller-till-select">
              {t("teller.tillLabel")}
            </label>
            <select
              id="teller-till-select"
              className="field__select"
              value={selectedTill}
              onChange={(e) => setSelectedTill(e.target.value)}
              data-testid="teller-till-select"
            >
              <option value="TILL-A-01">{t("teller.tillAOption")}</option>
              <option value="TILL-B-01">{t("teller.tillBOption")}</option>
            </select>
          </div>
          <div className="field">
            <label className="field__label" htmlFor="teller-acct-select">
              {t("teller.accountLabel")}
            </label>
            <select
              id="teller-acct-select"
              className="field__select"
              value={targetAccountId}
              onChange={(e) => setTargetAccountId(e.target.value)}
              data-testid="teller-account-select"
            >
              <option value="acct-corp-01">{t("teller.corpOption")}</option>
              <option value="acct-emp-01">{t("teller.empOption")}</option>
            </select>
          </div>
        </div>

        {till && (
          <div className="grid-3">
            <div className="metric-box metric-box--primary">
              <div className="metric-box__label">
                {t("teller.tillBalance")} <Bidi mono>{`(${till.tillId})`}</Bidi>
              </div>
              <div className="metric-box__value" data-testid="teller-till-balance">
                <Money piastres={till.currentBalancePiastres} />
              </div>
            </div>
            <div className="metric-box">
              <div className="metric-box__label">{t("teller.shiftStatus")}</div>
              <div className="metric-box__value" data-testid="teller-shift-open">
                {p3BoolLabel(locale, till.shiftOpen)}
              </div>
            </div>
            <div className="metric-box">
              <div className="metric-box__label">{t("teller.shortageVariance")}</div>
              <div className="metric-box__value" data-testid="teller-shortage-val">
                <Money piastres={till.shortagePiastres} />
              </div>
            </div>
          </div>
        )}

        <div className="grid-2 no-print">
          <AmountInput
            id="teller-txn-amount"
            value={amountRaw}
            onChange={(raw, res) => {
              setAmountRaw(raw);
              setAmountPiastres(res.ok ? res.piastres : null);
            }}
            testId="teller-amount-input"
          />
          <AmountInput
            id="teller-close-amount"
            label={t("teller.closeCountBtn")}
            value={closeCountRaw}
            onChange={(raw, res) => {
              setCloseCountRaw(raw);
              setCloseCountPiastres(res.ok ? res.piastres : null);
            }}
            testId="teller-close-count-input"
          />
        </div>

        <div className="cluster no-print">
          <button type="button" className="btn" onClick={() => void runTellerOp("OPEN_SHIFT")} data-testid="teller-open-shift-btn">
            {t("teller.shiftOpen")}
          </button>
          <button
            type="button"
            className="btn btn--primary"
            disabled={!amountPiastres}
            onClick={() => void runTellerOp("DEPOSIT", amountPiastres)}
            data-testid="teller-deposit-btn"
          >
            {t("teller.depositBtn")}
          </button>
          <button
            type="button"
            className="btn btn--primary"
            disabled={!amountPiastres}
            onClick={() => void runTellerOp("WITHDRAW", amountPiastres)}
            data-testid="teller-withdraw-btn"
          >
            {t("teller.withdrawBtn")}
          </button>
          <button
            type="button"
            className="btn btn--danger"
            disabled={!closeCountPiastres}
            onClick={() => void runTellerOp("CLOSE_COUNT", closeCountPiastres)}
            data-testid="teller-close-count-btn"
          >
            {t("teller.closeCountBtn")}
          </button>
        </div>
      </section>

      {receipt && <ReceiptPanel receipt={receipt} testId="teller-receipt" />}
    </div>
  );
}
