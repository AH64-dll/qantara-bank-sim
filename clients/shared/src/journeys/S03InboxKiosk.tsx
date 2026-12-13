import { useState } from "react";
import fixtures from "../../../../design/fixtures/f5-fixtures.json" with { type: "json" };
import { useI18n } from "../i18n.js";
import {
  clearKioskSession,
  createActiveKioskSession,
  executeKioskWithdrawal,
  type KioskSessionState
} from "../journeyState.js";
import { formatPiastres } from "../money.js";
import { BidiText } from "../components/BidiText.js";
import { Icon } from "../components/Icons.js";
import { StatusBadge } from "../components/StatusBadge.js";

export function S03InboxKiosk() {
  const { locale, t } = useI18n();
  const [missedFetched, setMissedFetched] = useState(false);
  const [restrictedAttempted, setRestrictedAttempted] = useState(false);
  const [kiosk, setKiosk] = useState<KioskSessionState>(createActiveKioskSession);

  return (
    <div className="stack-md" data-testid="journey-s03">
      <div className="journey-header">
        <div>
          <h1>{t("s03.title")}</h1>
          <p>{t("s03.subtitle")}</p>
        </div>
      </div>

      <div className="grid-2">
        {/* Authorized Inbox & Reconnect */}
        <section className="card stack-md" aria-label={t("s03.inboxTitle")}>
          <div className="card__header" style={{ marginBlockEnd: 0 }}>
            <h2 className="card__title">{t("s03.inboxTitle")}</h2>
            <StatusBadge status={missedFetched ? "SETTLED" : "PENDING_APPROVAL"} />
          </div>

          <div className="kv-item stack-sm">
            <div className="cluster" style={{ justifyContent: "space-between" }}>
              <strong>
                <BidiText mono>{fixtures.stressCases.mixedScriptReference}</BidiText>
              </strong>
              <StatusBadge status="POSTED" />
            </div>
            <div style={{ fontSize: "0.8125rem", color: "var(--ink-secondary)" }}>
              {locale === "ar"
                ? "تم ترحيل دفعة الرواتب بمبلغ ٣٬٠٠٠٫٠٠ ج.م (الحدث evt-31)."
                : "Payroll posted for 3,000.00 EGP (event evt-31 · post-19)."}
            </div>
          </div>

          {missedFetched && (
            <div className="alert alert--success" data-testid="s03-reconnected">
              <Icon name="check-circle" size={18} />
              <div>
                <strong>
                  {locale === "ar"
                    ? "تم استرجاع الأنشطة الفائتة وتحديث الأرصدة المعتمدة"
                    : "Missed SSE activity fetched and positions refreshed"}
                </strong>
                <div style={{ fontSize: "0.8125rem" }}>
                  <BidiText mono>cursor=evt-32 · version=3 · {fixtures.asOfUtc}</BidiText>
                </div>
              </div>
            </div>
          )}

          {restrictedAttempted && (
            <div role="alert" className="alert alert--danger" data-testid="s03-restricted-denied">
              <Icon name="lock-shield" size={18} />
              <span>{t("s03.restrictedDenied")}</span>
            </div>
          )}

          <div className="cluster no-print">
            <button
              type="button"
              className="btn btn--primary"
              onClick={() => setMissedFetched(true)}
              data-testid="s03-reconnect-btn"
            >
              <Icon name="arrows-sync" size={16} />
              <span>{t("s03.reconnectFetch")}</span>
            </button>

            <button
              type="button"
              className="btn btn--danger"
              onClick={() => setRestrictedAttempted(true)}
              data-testid="s03-restricted-btn"
            >
              <Icon name="lock-shield" size={16} />
              <span>{t("s03.openRestricted")}</span>
            </button>
          </div>
        </section>

        {/* Shared-Device Kiosk / ATM Simulator Timeout Fixture */}
        <section
          className="card stack-md"
          aria-label={t("s03.kioskTitle")}
          data-testid="kiosk-panel"
        >
          <div className="card__header" style={{ marginBlockEnd: 0 }}>
            <h2 className="card__title">{t("s03.kioskTitle")}</h2>
            <span className="status-badge status-badge--PENDING_SETTLEMENT">
              <Icon name="clock" size={14} />
              <span>
                {t("s03.kioskCountdown")}: <BidiText mono>{kiosk.secondsRemaining}s</BidiText>
              </span>
            </span>
          </div>

          {kiosk.active ? (
            <div className="stack-md" data-testid="kiosk-private-content">
              <dl className="kv-grid">
                <div className="kv-item">
                  <dt>{t("s03.kioskActive")}</dt>
                  <dd data-testid="kiosk-customer-name">
                    {locale === "ar" ? kiosk.customerNameAr : kiosk.customerNameEn}
                  </dd>
                </div>
                <div className="kv-item">
                  <dt>{t("approval.source")}</dt>
                  <dd data-testid="kiosk-account-id">
                    <BidiText mono>{kiosk.maskedAccount}</BidiText>
                  </dd>
                </div>
                <div className="kv-item">
                  <dt>{t("account.available")}</dt>
                  <dd data-testid="kiosk-balance">
                    <BidiText dir="ltr">
                      <strong>{formatPiastres(kiosk.availablePiastres ?? "0", locale)}</strong>
                    </BidiText>
                  </dd>
                </div>
                <div className="kv-item">
                  <dt>{locale === "ar" ? "نقدية الصراف الآلي (فرع ب)" : "ATM Cash Cassette (Branch B)"}</dt>
                  <dd>
                    <BidiText dir="ltr">{formatPiastres(kiosk.atmCashPiastres, locale)}</BidiText>
                  </dd>
                </div>
              </dl>

              {kiosk.lastReceiptRef && (
                <div className="alert alert--success" data-testid="kiosk-receipt-alert">
                  <Icon name="check-circle" size={18} />
                  <span>
                    {locale === "ar" ? "مرجع إيصال الصرف: " : "Dispense receipt ref: "}
                    <BidiText mono>{kiosk.lastReceiptRef}</BidiText>
                  </span>
                </div>
              )}

              <div className="cluster no-print">
                <button
                  type="button"
                  className="btn btn--primary"
                  onClick={() => setKiosk((prev) => executeKioskWithdrawal(prev))}
                  data-testid="kiosk-withdraw-btn"
                >
                  {t("s03.kioskWithdraw")}
                </button>
                <button
                  type="button"
                  className="btn btn--danger"
                  onClick={() => setKiosk((prev) => clearKioskSession(prev))}
                  data-testid="kiosk-timeout-btn"
                >
                  <Icon name="clock" size={16} />
                  <span>{t("s03.kioskTriggerTimeout")}</span>
                </button>
              </div>
            </div>
          ) : (
            <div className="stack-md" data-testid="kiosk-cleared-state">
              <div className="alert alert--info" role="status">
                <Icon name="shield-check" size={20} />
                <div>
                  <strong>{t("s03.kioskClearedTitle")}</strong>
                  <p style={{ margin: "0.25rem 0 0 0" }}>{t("s03.kioskClearedBody")}</p>
                  {kiosk.clearedAtUtc && (
                    <div style={{ fontSize: "0.75rem", marginBlockStart: "0.25rem" }}>
                      <BidiText mono>{kiosk.clearedAtUtc}</BidiText>
                    </div>
                  )}
                </div>
              </div>
              <div className="no-print">
                <button
                  type="button"
                  className="btn btn--primary"
                  onClick={() => setKiosk(createActiveKioskSession())}
                  data-testid="kiosk-restart-btn"
                >
                  {t("s03.kioskStartNew")}
                </button>
              </div>
            </div>
          )}
        </section>
      </div>
    </div>
  );
}
