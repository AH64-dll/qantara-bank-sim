import { useState } from "react";
import fixtures from "../../../../design/fixtures/f5-fixtures.json" with { type: "json" };
import { useI18n } from "../i18n.js";
import { BidiText, MoneyText } from "../components/BidiText.js";
import { AccountSummaryCard } from "../components/AccountSummaryCard.js";
import { Icon } from "../components/Icons.js";
import { LiquidityChart } from "../components/LiquidityChart.js";
import { OperationsTable, type OperationRow } from "../components/OperationsTable.js";
import { StatusBadge } from "../components/StatusBadge.js";

export function E12FinanceReconciliation() {
  const { locale, t } = useI18n();
  const [hasUnresolvedBreak, setHasUnresolvedBreak] = useState<boolean>(false);
  const [closedSnapshot, setClosedSnapshot] = useState<boolean>(false);

  const m2 = fixtures.milestone2BalancesPiastres;
  const rows = fixtures.reconciliationRows as ReadonlyArray<OperationRow>;

  const insolvencyPosition = {
    booked: fixtures.stressCases.negativeEquityPiastres,
    available: fixtures.stressCases.negativeEquityPiastres,
    reserved: "0",
    currency: "EGP" as const,
    version: 4,
    asOf: fixtures.asOfUtc
  };

  return (
    <div className="stack-md" data-testid="journey-e12">
      <div className="journey-header">
        <div>
          <h1>{t("e12.title")}</h1>
          <p>{t("e12.subtitle")}</p>
        </div>
        <button
          type="button"
          className="btn no-print"
          onClick={() => window.print()}
          data-testid="e12-print-statement"
        >
          <Icon name="printer" size={16} />
          <span>{t("controls.print")}</span>
        </button>
      </div>

      {/* Milestone 2 Trial Balance Summary */}
      <section className="card stack-md" aria-label={t("e12.trialBalance")}>
        <div className="card__header" style={{ marginBlockEnd: 0 }}>
          <h2 className="card__title">{t("e12.trialBalance")}</h2>
          <StatusBadge status={hasUnresolvedBreak ? "REJECTED" : closedSnapshot ? "SETTLED" : "POSTED"} />
        </div>

        <div className="grid-3">
          <div className="metric-box metric-box--primary">
            <div className="metric-box__label">{t("e12.totalCash")}</div>
            <div className="metric-box__value" data-testid="e12-total-cash">
              <MoneyText piastres={m2.totalClosingCash} />
            </div>
          </div>
          <div className="metric-box">
            <div className="metric-box__label">{t("e12.customerDeposits")}</div>
            <div className="metric-box__value">
              <MoneyText piastres={m2.totalDeposits} />
            </div>
          </div>
          <div className="metric-box">
            <div className="metric-box__label">{t("e12.openingCapital")}</div>
            <div className="metric-box__value">
              <MoneyText piastres={m2.openingCapital} />
            </div>
          </div>
        </div>

        {hasUnresolvedBreak ? (
          <div role="alert" className="alert alert--danger" data-testid="e12-break-alert">
            <Icon name="x-octagon" size={18} />
            <span>{t("e12.unresolvedBreak")}</span>
          </div>
        ) : (
          <div className="alert alert--success">
            <Icon name="shield-check" size={18} />
            <span>{closedSnapshot ? t("e12.closeConfirmed") : t("e12.balanced")}</span>
          </div>
        )}

        <div className="cluster no-print">
          <button
            type="button"
            className="btn btn--primary"
            disabled={hasUnresolvedBreak}
            onClick={() => setClosedSnapshot(true)}
            data-testid="e12-close-btn"
          >
            {t("e12.closeDay")}
          </button>
          <button
            type="button"
            className="btn"
            onClick={() => {
              setHasUnresolvedBreak((prev) => !prev);
              setClosedSnapshot(false);
            }}
            data-testid="e12-toggle-break"
          >
            {t("e12.toggleBreak")}
          </button>
        </div>
      </section>

      {/* Dense Desktop Operations Table */}
      <section className="card stack-md">
        <OperationsTable rows={rows} testId="e12-ops-table" />
      </section>

      {/* Tablet Chart Fixture */}
      <LiquidityChart series={fixtures.tabletChartSeries} testId="e12-tablet-chart" />

      {/* Negative Equity Fixture + Printable Statement */}
      <div className="grid-2">
        <AccountSummaryCard
          accountLabelEn="Insolvency Stress Equity Case (Negative Amount Fixture)"
          accountLabelAr="نموذج إجهاد الإعسار (حقوق ملكية سالبة تجريبية)"
          maskedId="EQ-STRESS-••••-09"
          businessDate={fixtures.businessDate}
          position={insolvencyPosition}
          testId="e12-negative-equity"
        />

        <article className="receipt-card" data-testid="e12-printable-statement">
          <div className="receipt-card__sim-strip">
            <span>{t("environment.printHeader")}</span>
            <BidiText mono>{fixtures.statementFixture.upperBound}</BidiText>
          </div>
          <h2 className="card__title" style={{ marginBlockEnd: "var(--space-2)" }}>
            {t("e12.statementTitle")}
          </h2>
          <p style={{ margin: "0 0 var(--space-3) 0", fontSize: "0.8125rem", color: "var(--ink-muted)" }}>
            {t("e12.cutoff")}: <BidiText mono>{fixtures.statementFixture.upperBound}</BidiText> ·{" "}
            {t("account.businessDate")}: <BidiText mono>{fixtures.businessDate}</BidiText>
          </p>
          <div className="table-wrap">
            <table className="ops-table">
              <thead>
                <tr>
                  <th>{t("table.col.reference")}</th>
                  <th>{locale === "ar" ? "مدين/دائن" : "D/C"}</th>
                  <th>{t("table.col.businessDate")}</th>
                  <th className="ops-table__num">{t("table.col.amount")}</th>
                </tr>
              </thead>
              <tbody>
                {fixtures.statementFixture.entries.map((entry) => (
                  <tr key={entry.entryId}>
                    <td>
                      <BidiText mono>{entry.entryId} · {entry.postingId}</BidiText>
                    </td>
                    <td>
                      <BidiText mono>{entry.side}</BidiText>
                    </td>
                    <td className="ops-table__date">
                      <BidiText mono>{entry.businessDate}</BidiText>
                    </td>
                    <td className="ops-table__num">
                      <MoneyText piastres={entry.amount.piastres} mono />
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
          <div className="eg10-box">
            <strong>{t("receipt.eg10Title")}</strong>
            <span>{t("receipt.eg10Body")}</span>
          </div>
        </article>
      </div>
    </div>
  );
}
