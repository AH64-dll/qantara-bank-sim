import { useI18n } from "../i18n.js";
import type { PaymentLifecycleState } from "../journeyState.js";
import { BidiText, MoneyText } from "./BidiText.js";
import { Icon } from "./Icons.js";
import { StatusBadge } from "./StatusBadge.js";

export interface ReceiptData {
  postingReference: string;
  instructionReference: string;
  clientReference: string;
  timestampUtc: string;
  businessDate: string;
  amountPiastres: string;
  status: PaymentLifecycleState;
  debitPartyMasked: string;
  creditPartyMasked: string;
  note?: string;
}

export function ReceiptCard({
  receipt,
  testId = "receipt-card"
}: {
  receipt: ReceiptData;
  testId?: string;
}) {
  const { t } = useI18n();

  return (
    <article className="receipt-card" aria-label={t("receipt.title")} data-testid={testId}>
      <div className="receipt-card__sim-strip" data-testid={`${testId}-sim-strip`}>
        <span>{t("environment.printHeader")}</span>
        <BidiText mono>{t("environment.name")}</BidiText>
      </div>

      <div className="card__header">
        <div>
          <h2 className="card__title">{t("receipt.title")}</h2>
          <div style={{ fontSize: "0.8125rem", color: "var(--ink-muted)" }}>
            {t("brand.name")} · {t("environment.simulated")}
          </div>
        </div>
        <div className="cluster">
          <StatusBadge status={receipt.status} />
          <button
            type="button"
            className="btn btn--sm no-print"
            onClick={() => window.print()}
            data-testid={`${testId}-print-btn`}
          >
            <Icon name="printer" size={15} />
            <span>{t("controls.print")}</span>
          </button>
        </div>
      </div>

      <dl className="kv-grid">
        <div className="kv-item">
          <dt>{t("receipt.reference")}</dt>
          <dd data-testid={`${testId}-posting-ref`}>
            <BidiText mono>{receipt.postingReference}</BidiText>
          </dd>
        </div>
        <div className="kv-item">
          <dt>{t("receipt.instructionRef")}</dt>
          <dd>
            <BidiText mono>{receipt.instructionReference}</BidiText>
          </dd>
        </div>
        <div className="kv-item">
          <dt>{t("receipt.clientRef")}</dt>
          <dd>
            <BidiText mono>{receipt.clientReference}</BidiText>
          </dd>
        </div>
        <div className="kv-item">
          <dt>{t("receipt.amount")}</dt>
          <dd>
            <strong>
              <MoneyText piastres={receipt.amountPiastres} />
            </strong>
          </dd>
        </div>
        <div className="kv-item">
          <dt>{t("receipt.timestampUtc")}</dt>
          <dd>
            <BidiText mono>{receipt.timestampUtc}</BidiText>
          </dd>
        </div>
        <div className="kv-item">
          <dt>{t("receipt.businessDate")}</dt>
          <dd>
            <BidiText mono>{receipt.businessDate}</BidiText>
          </dd>
        </div>
        <div className="kv-item">
          <dt>{t("receipt.debitParty")}</dt>
          <dd>
            <BidiText mono>{receipt.debitPartyMasked}</BidiText>
          </dd>
        </div>
        <div className="kv-item">
          <dt>{t("receipt.creditParty")}</dt>
          <dd>
            <BidiText mono>{receipt.creditPartyMasked}</BidiText>
          </dd>
        </div>
      </dl>

      <div className="eg10-box" data-testid={`${testId}-eg10`}>
        <strong>{t("receipt.eg10Title")}</strong>
        <span>{t("receipt.eg10Body")}</span>
      </div>
    </article>
  );
}
