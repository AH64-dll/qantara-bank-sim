import { useCallback, useEffect, useState } from "react";
import { P3Provider, useP3 } from "@web-apps/P3Context.js";
import { p3Api, type P3Receipt } from "@web-apps/p3api.js";
import { ChannelGuideBanner, SectionIntro } from "@web-apps/GuideKit.js";
import { AmountInput, Bidi, Money, P3Shell, ReceiptPanel } from "@web-apps/P3Shell.js";
import "@web-apps/styles.css";
import "./styles.css";

function getIdleTimeoutMs(): number {
  if (typeof window === "undefined") return 60_000;
  const raw = Number(new URLSearchParams(window.location.search).get("timeoutMs") ?? "60000");
  return Number.isFinite(raw) && raw >= 300 ? raw : 60_000;
}

function KioskContent() {
  const { locale, session, overview, t, setLocale, signInAs, signOut, refreshState, announce } = useP3();
  const [stage, setStage] = useState<"IDLE" | "ACTIVE">("IDLE");
  const [balanceVisible, setBalanceVisible] = useState(false);
  const [amountRaw, setAmountRaw] = useState("500.00");
  const [amountPiastres, setAmountPiastres] = useState<string | null>("50000");
  const [receipt, setReceipt] = useState<P3Receipt | null>(null);
  const [investigationCase, setInvestigationCase] = useState<string | null>(null);
  const [kioskError, setKioskError] = useState<string | null>(null);
  const [clearedReason, setClearedReason] = useState<"NONE" | "EXIT" | "TIMEOUT">("NONE");
  const [lastActivityTick, setLastActivityTick] = useState(0);
  const [withdrawSeq, setWithdrawSeq] = useState(1);

  const timeoutMs = getIdleTimeoutMs();

  const clearKioskSession = useCallback(
    async (reason: "EXIT" | "TIMEOUT") => {
      setStage("IDLE");
      setBalanceVisible(false);
      setReceipt(null);
      setInvestigationCase(null);
      setKioskError(null);
      setAmountRaw("500.00");
      setAmountPiastres("50000");
      try {
        window.localStorage.clear();
        window.sessionStorage.clear();
      } catch {
        // Ignore storage unavailable errors
      }
      await signOut();
      setClearedReason(reason);
      announce(t("kiosk.exitClear"));
    },
    [announce, signOut, t]
  );

  useEffect(() => {
    if (stage !== "ACTIVE" || !session) return;
    const timer = window.setTimeout(() => {
      void clearKioskSession("TIMEOUT");
    }, timeoutMs);
    return () => window.clearTimeout(timer);
  }, [stage, session, lastActivityTick, timeoutMs, clearKioskSession]);

  const touchActivity = () => setLastActivityTick((v) => v + 1);

  const handleStartCardSession = async () => {
    setClearedReason("NONE");
    setKioskError(null);
    await signInAs("emp-01");
    setStage("ACTIVE");
    touchActivity();
  };

  const handleWithdraw = async (uncertainDispense: boolean) => {
    if (!amountPiastres) return;
    touchActivity();
    setKioskError(null);
    const seq = withdrawSeq;
    setWithdrawSeq((s) => s + 1);
    const cli = `cli-kiosk-${uncertainDispense ? "uncertain" : "wd"}-${seq}`;
    const res = await p3Api.kioskWithdraw(
      {
        amountPiastres,
        uncertainDispense,
        clientInstructionId: cli
      },
      `idem-${cli}`
    );
    if (res.ok && res.data) {
      if (res.data.receipt) setReceipt(res.data.receipt);
      if (res.data.investigationCaseId) setInvestigationCase(res.data.investigationCaseId);
      await refreshState();
      setBalanceVisible(true);
    } else {
      setKioskError(locale === "ar" ? (res.error?.messageAr ?? "فشل السحب") : (res.error?.messageEn ?? "Withdrawal failed"));
    }
  };

  const empAcct = session ? overview?.positions["acct-emp-01"] : null;
  const atm = session ? overview?.atm : null;

  return (
    <div className="kiosk-shell" data-testid="kiosk-app">
      <P3Shell appTitle={t("kiosk.title")} shellLabel={`ATM-B-01 · 1024x768 · timeout=${timeoutMs}ms`}>
        <ChannelGuideBanner
          titleKey="guide.kiosk.title"
          summaryKey="guide.kiosk.summary"
          stepKeys={["guide.kiosk.s1", "guide.kiosk.s2", "guide.kiosk.s3"]}
          testId="kiosk-guide-banner"
        />
        {stage === "IDLE" || !session ? (
          <section className="card stack-md" aria-labelledby="kiosk-idle-heading" data-testid="kiosk-idle-screen">
            <h2 id="kiosk-idle-heading" className="card__title">
              {t("kiosk.chooseLang")}
            </h2>
            <SectionIntro textKey="guide.kiosk.intro" />

            {clearedReason !== "NONE" && (
              <div className="alert alert--info" data-testid="kiosk-cleared-banner">
                {locale === "ar"
                  ? `تم مسح بيانات الجلسة السابقة بالكامل (${clearedReason}).`
                  : `Prior session state completely cleared (${clearedReason}). Ready for next user.`}
              </div>
            )}

            <div className="cluster">
              <button
                type="button"
                className={`btn ${locale === "en" ? "btn--primary" : ""}`}
                onClick={() => setLocale("en")}
                data-testid="kiosk-lang-en"
              >
                English (LTR)
              </button>
              <button
                type="button"
                className={`btn ${locale === "ar" ? "btn--primary" : ""}`}
                onClick={() => setLocale("ar")}
                data-testid="kiosk-lang-ar"
              >
                العربية (RTL)
              </button>
            </div>

            <div>
              <button
                type="button"
                className="btn btn--primary"
                onClick={() => void handleStartCardSession()}
                data-testid="kiosk-insert-card-btn"
              >
                {t("kiosk.insertCard")}
              </button>
            </div>
          </section>
        ) : (
          <div className="stack-md" data-testid="kiosk-active-session">
            <section className="card">
              <div className="card__header">
                <h2 className="card__title">
                  ATM <Bidi mono>{atm?.atmId ?? "ATM-B-01"}</Bidi> · <Bidi mono>SIM-CARD-EMP-01</Bidi>
                </h2>
                <button
                  type="button"
                  className="btn btn--danger no-print"
                  onClick={() => void clearKioskSession("EXIT")}
                  data-testid="kiosk-exit-btn"
                >
                  {t("kiosk.exitClear")}
                </button>
              </div>
              <SectionIntro textKey="guide.kiosk.intro" />

              {kioskError && (
                <div role="alert" className="alert alert--danger" data-testid="kiosk-error">
                  {kioskError}
                </div>
              )}

              {investigationCase && (
                <div role="alert" className="alert alert--warning" data-testid="kiosk-investigation-alert">
                  <Bidi mono>{investigationCase}</Bidi> — {t("reconnect.title")}
                </div>
              )}

              <div className="kiosk-grid">
                {balanceVisible && empAcct && (
                  <div className="metric-box metric-box--primary" data-testid="kiosk-account-balance-box">
                    <div className="metric-box__label">{t("account.available")}</div>
                    <div className="metric-box__value" data-testid="kiosk-account-balance">
                      <Money piastres={empAcct.availablePiastres} />
                    </div>
                  </div>
                )}

                {atm && (
                  <div className="metric-box" data-testid="kiosk-cassette-box">
                    <div className="metric-box__label">{t("kiosk.cassetteRemaining")}</div>
                    <div className="metric-box__value" data-testid="kiosk-cassette-balance">
                      <Money piastres={atm.cassettePiastres} />
                    </div>
                  </div>
                )}
              </div>

              <div className="no-print">
                <AmountInput
                  id="kiosk-withdraw-amount"
                  value={amountRaw}
                  onChange={(raw, res) => {
                    touchActivity();
                    setAmountRaw(raw);
                    setAmountPiastres(res.ok ? res.piastres : null);
                  }}
                  testId="kiosk-amount-input"
                />
              </div>

              <div className="cluster no-print">
                <button
                  type="button"
                  className="btn"
                  onClick={() => {
                    touchActivity();
                    setBalanceVisible(true);
                  }}
                  data-testid="kiosk-check-balance-btn"
                >
                  {t("kiosk.checkBalance")}
                </button>
                <button
                  type="button"
                  className="btn btn--primary"
                  disabled={!amountPiastres}
                  onClick={() => void handleWithdraw(false)}
                  data-testid="kiosk-withdraw-btn"
                >
                  {t("kiosk.withdraw500")}
                </button>
                <button
                  type="button"
                  className="btn"
                  disabled={!amountPiastres}
                  onClick={() => void handleWithdraw(true)}
                  data-testid="kiosk-uncertain-btn"
                >
                  {t("kiosk.uncertainTest")}
                </button>
              </div>
            </section>

            {receipt && <ReceiptPanel receipt={receipt} testId="kiosk-receipt" />}
          </div>
        )}
      </P3Shell>
    </div>
  );
}

export default function KioskApp() {
  return (
    <P3Provider>
      <KioskContent />
    </P3Provider>
  );
}
