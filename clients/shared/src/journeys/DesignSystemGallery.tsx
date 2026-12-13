import { useState } from "react";
import fixtures from "../../../../design/fixtures/f5-fixtures.json" with { type: "json" };
import { useI18n } from "../i18n.js";
import { normalizeEgpInput } from "../money.js";
import { AmountField } from "../components/AmountField.js";
import { BidiText, MoneyText } from "../components/BidiText.js";
import { ErrorReconnectPanel } from "../components/ErrorReconnectPanel.js";
import { Icon } from "../components/Icons.js";
import { OperationsTable } from "../components/OperationsTable.js";
import { StatusBadge } from "../components/StatusBadge.js";
import { StatusTimeline } from "../components/StatusTimeline.js";

export function DesignSystemGallery() {
  const { t } = useI18n();
  const [invalidSample, setInvalidSample] = useState("1,234,50");

  const normEn = normalizeEgpInput("1,234.50");
  const normAr = normalizeEgpInput("١٬٢٣٤٫٥٠");

  return (
    <div className="stack-md" data-testid="journey-gallery">
      <div className="journey-header">
        <div>
          <h1>{t("gallery.title")}</h1>
          <p>{t("gallery.subtitle")}</p>
        </div>
      </div>

      {/* All 6 payment lifecycle states */}
      <StatusTimeline currentState="SETTLED" testId="gallery-timeline" />

      {/* Required interaction states: empty, loading, denied, invalid, disconnected, completed */}
      <section className="stack-md" aria-label={t("gallery.statesHeading")}>
        <h2 className="card__title">{t("gallery.statesHeading")}</h2>

        <div className="grid-2">
          <div className="card stack-sm" data-testid="state-empty">
            <h3 className="card__title">{t("gallery.state.empty")}</h3>
            <OperationsTable rows={[]} testId="gallery-empty-table" />
          </div>

          <div className="card stack-sm" data-testid="state-loading">
            <h3 className="card__title">{t("gallery.state.loading")}</h3>
            <OperationsTable rows={[]} loading testId="gallery-loading-table" />
          </div>

          <div className="card stack-sm" data-testid="state-denied">
            <h3 className="card__title">{t("gallery.state.denied")}</h3>
            <div role="alert" className="alert alert--danger">
              <Icon name="x-octagon" size={20} />
              <div>
                <strong>
                  <BidiText mono>403 SELF_APPROVAL</BidiText>
                </strong>
                <div>{t("payment.selfApproval")}</div>
              </div>
            </div>
          </div>

          <div className="card stack-sm" data-testid="state-invalid">
            <h3 className="card__title">{t("gallery.state.invalid")}</h3>
            <AmountField
              id="gallery-invalid-amount"
              value={invalidSample}
              onChange={(val) => setInvalidSample(val)}
              testId="gallery-invalid-input"
            />
          </div>

          <div className="card stack-sm" data-testid="state-disconnected">
            <h3 className="card__title">{t("gallery.state.disconnected")}</h3>
            <ErrorReconnectPanel
              clientInstructionId={fixtures.payrollContractFixture.clientInstructionId}
              idempotencyKey={fixtures.payrollContractFixture.idempotencyKey}
              instructionId={fixtures.payrollContractFixture.instructionId}
              submissionsSent={1}
              statusChecksSent={0}
              onRetrieveStatus={() => {}}
              testId="gallery-reconnect"
            />
          </div>

          <div className="card stack-sm" data-testid="state-completed">
            <h3 className="card__title">{t("gallery.state.completed")}</h3>
            <div className="alert alert--success">
              <Icon name="shield-check" size={20} />
              <div className="stack-sm">
                <StatusBadge status="SETTLED" />
                <div>
                  <BidiText mono>post-19 · pay-42</BidiText> ·{" "}
                  <MoneyText piastres="300000" />
                </div>
              </div>
            </div>
          </div>
        </div>
      </section>

      {/* Bilingual & Bidi stress fixtures */}
      <section className="card stack-md" aria-label={t("gallery.edgeCasesHeading")}>
        <h2 className="card__title">{t("gallery.edgeCasesHeading")}</h2>
        <dl className="kv-grid">
          <div className="kv-item">
            <dt>{t("gallery.longArabicName")}</dt>
            <dd data-testid="stress-long-arabic">
              {fixtures.stressCases.longArabicCompanyName}
            </dd>
          </div>
          <div className="kv-item">
            <dt>{t("gallery.mixedScriptRef")}</dt>
            <dd data-testid="stress-mixed-ref">
              <BidiText dir="ltr" mono>
                {fixtures.stressCases.mixedScriptReference}
              </BidiText>
            </dd>
          </div>
          <div className="kv-item">
            <dt>{t("gallery.negativeAmount")}</dt>
            <dd data-testid="stress-negative-amount">
              <MoneyText piastres={fixtures.stressCases.negativeEquityPiastres} mono />
            </dd>
          </div>
          <div className="kv-item">
            <dt>{t("gallery.normalizationCheck")}</dt>
            <dd data-testid="stress-normalization">
              <BidiText mono>
                1,234.50 =&gt; {normEn.ok ? normEn.piastres : "ERR"} · ١٬٢٣٤٫٥٠ =&gt;{" "}
                {normAr.ok ? normAr.piastres : "ERR"}
              </BidiText>
            </dd>
          </div>
        </dl>
      </section>
    </div>
  );
}
