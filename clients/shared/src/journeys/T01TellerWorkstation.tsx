import { useState } from "react";
import fixtures from "../../../../design/fixtures/f5-fixtures.json" with { type: "json" };
import { useI18n } from "../i18n.js";
import { normalizeEgpInput } from "../money.js";
import { AmountField } from "../components/AmountField.js";
import { MoneyText } from "../components/BidiText.js";
import { Icon } from "../components/Icons.js";
import { ReceiptCard } from "../components/ReceiptCard.js";

export function T01TellerWorkstation() {
  const { locale, t } = useI18n();
  const [branchACash, setBranchACash] = useState<bigint>(1000000n);
  const [branchBCash, setBranchBCash] = useState<bigint>(450000n);
  const [closingCountInput, setClosingCountInput] = useState<string>("4,500.00");
  const [verifiedDelta, setVerifiedDelta] = useState<bigint | null>(null);
  const [lastTxRef, setLastTxRef] = useState<string>("WDR-B-0050");
  const [lastTxAmount, setLastTxAmount] = useState<string>("50000");

  const parsedCount = normalizeEgpInput(closingCountInput, { allowZero: true });

  const handleReconcile = () => {
    if (!parsedCount.ok) return;
    setVerifiedDelta(parsedCount.piastresBigInt - branchBCash);
  };

  return (
    <div className="stack-md" data-testid="journey-t01">
      <div className="journey-header">
        <div>
          <h1>{t("t01.title")}</h1>
          <p>{t("t01.subtitle")}</p>
        </div>
      </div>

      <div className="grid-2">
        <section className="card stack-md">
          <h2 className="card__title">{t("t01.shiftStatus")}</h2>

          <div className="grid-2">
            <div className="metric-box">
              <div className="metric-box__label">
                {locale === "ar" ? "صندوق فرع أ (النقدية الدفترية)" : "Branch A Till (Ledger Cash)"}
              </div>
              <div className="metric-box__value" data-testid="t01-branch-a-cash">
                <MoneyText piastres={branchACash} />
              </div>
            </div>

            <div className="metric-box metric-box--primary">
              <div className="metric-box__label">
                {locale === "ar" ? "صندوق فرع ب (النقدية الدفترية)" : "Branch B Till (Ledger Cash)"}
              </div>
              <div className="metric-box__value" data-testid="t01-branch-b-cash">
                <MoneyText piastres={branchBCash} />
              </div>
            </div>
          </div>

          <div className="cluster no-print">
            <button
              type="button"
              className="btn btn--sm"
              onClick={() => {
                setBranchACash((prev) => prev + 1000000n);
                setLastTxRef("DEP-A-0011");
                setLastTxAmount("1000000");
              }}
              data-testid="t01-deposit-btn"
            >
              {t("t01.depositAction")}
            </button>
            <button
              type="button"
              className="btn btn--sm"
              onClick={() => {
                if (branchBCash >= 50000n) {
                  setBranchBCash((prev) => prev - 50000n);
                  setLastTxRef("WDR-B-0051");
                  setLastTxAmount("50000");
                }
              }}
              data-testid="t01-withdraw-btn"
            >
              {t("t01.withdrawAction")}
            </button>
          </div>

          <AmountField
            id="t01-closing-count"
            label={t("t01.closingCountLabel")}
            value={closingCountInput}
            onChange={(val) => setClosingCountInput(val)}
            options={{ allowZero: true }}
            testId="t01-count"
          />

          <div className="cluster no-print">
            <button
              type="button"
              className="btn btn--primary"
              disabled={!parsedCount.ok}
              onClick={handleReconcile}
              data-testid="t01-reconcile-btn"
            >
              {t("t01.reconcileTill")}
            </button>
            <button
              type="button"
              className="btn btn--danger"
              onClick={() => {
                setClosingCountInput("4,450.00");
                setVerifiedDelta(445000n - branchBCash);
              }}
              data-testid="t01-shortage-btn"
            >
              {t("t01.loadShortage")}
            </button>
          </div>

          {verifiedDelta !== null && (
            <div
              role="alert"
              className={`alert ${verifiedDelta === 0n ? "alert--success" : "alert--danger"}`}
              data-testid="t01-variance-result"
              data-delta-piastres={verifiedDelta.toString()}
            >
              <Icon name={verifiedDelta === 0n ? "check-circle" : "x-octagon"} size={18} />
              <div>
                <strong>
                  {verifiedDelta === 0n
                    ? t("t01.varianceBalanced")
                    : t("t01.varianceShortage")}
                </strong>
                <div style={{ fontSize: "0.875rem", marginBlockStart: "0.25rem" }}>
                  {locale === "ar" ? "الفرق:" : "Delta:"} <MoneyText piastres={verifiedDelta} mono />
                </div>
              </div>
            </div>
          )}
        </section>

        <ReceiptCard
          receipt={{
            postingReference: lastTxRef,
            instructionReference: "teller-shift-b-01",
            clientReference: "till-b-2026-03-01",
            timestampUtc: fixtures.asOfUtc,
            businessDate: fixtures.businessDate,
            amountPiastres: lastTxAmount,
            status: "POSTED",
            debitPartyMasked: "TILL-B-••••-02",
            creditPartyMasked: "EMP-••••-812"
          }}
          testId="t01-receipt"
        />
      </div>
    </div>
  );
}
