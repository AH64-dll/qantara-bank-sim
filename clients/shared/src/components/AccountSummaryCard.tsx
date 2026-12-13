import type { Position } from "../contracts.js";
import { useI18n } from "../i18n.js";
import { BidiText, MoneyText } from "./BidiText.js";
import { Icon } from "./Icons.js";

export function AccountSummaryCard({
  accountLabelEn,
  accountLabelAr,
  maskedId,
  businessDate,
  position,
  testId
}: {
  accountLabelEn: string;
  accountLabelAr: string;
  maskedId: string;
  businessDate: string;
  position: Position;
  testId?: string;
}) {
  const { locale, t } = useI18n();
  const isNegative = BigInt(position.available) < 0n || BigInt(position.booked) < 0n;

  return (
    <section className="card" aria-label={locale === "ar" ? accountLabelAr : accountLabelEn} data-testid={testId}>
      <div className="card__header">
        <div>
          <h2 className="card__title">
            {locale === "ar" ? accountLabelAr : accountLabelEn}
          </h2>
          <div style={{ fontSize: "0.8125rem", color: "var(--ink-muted)" }}>
            <BidiText mono>{maskedId}</BidiText> · {t("account.version")}{" "}
            <BidiText mono>v{position.version}</BidiText>
          </div>
        </div>
        {isNegative && (
          <span className="status-badge status-badge--REJECTED">
            <Icon name="x-octagon" size={14} />
            <span>{t("account.negativeWarning")}</span>
          </span>
        )}
      </div>

      <div className="grid-3">
        <div className={`metric-box ${isNegative ? "metric-box--negative" : "metric-box--primary"}`}>
          <div className="metric-box__label">{t("account.available")}</div>
          <div className="metric-box__value" data-testid={testId ? `${testId}-available` : undefined}>
            <MoneyText piastres={position.available} />
          </div>
        </div>

        <div className={`metric-box ${isNegative ? "metric-box--negative" : ""}`}>
          <div className="metric-box__label">{t("account.booked")}</div>
          <div className="metric-box__value">
            <MoneyText piastres={position.booked} />
          </div>
        </div>

        <div className="metric-box">
          <div className="metric-box__label">{t("account.reserved")}</div>
          <div className="metric-box__value">
            <MoneyText piastres={position.reserved} />
          </div>
        </div>
      </div>

      <div
        className="cluster"
        style={{
          marginBlockStart: "var(--space-3)",
          fontSize: "0.8125rem",
          color: "var(--ink-muted)"
        }}
      >
        <span>
          {t("account.freshness")}: <BidiText mono>{position.asOf}</BidiText>
        </span>
        <span>·</span>
        <span>
          {t("account.businessDate")}: <BidiText mono>{businessDate}</BidiText>
        </span>
      </div>
    </section>
  );
}
