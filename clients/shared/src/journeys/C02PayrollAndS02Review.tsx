import React from "react";
import fixtures from "../../../../design/fixtures/f5-fixtures.json" with { type: "json" };
import { useI18n } from "../i18n.js";
import {
  companyOpening,
  matchesSubmission,
  decidePayrollApproval,
  retrieveUncertainStatus,
  submitPayrollDraft,
  type PayrollReviewState
} from "../journeyState.js";
import { normalizeEgpInput } from "../money.js";
import { AccountSummaryCard } from "../components/AccountSummaryCard.js";
import { AmountField } from "../components/AmountField.js";
import { ApprovalPanel } from "../components/ApprovalPanel.js";
import { BidiText } from "../components/BidiText.js";
import { ErrorReconnectPanel } from "../components/ErrorReconnectPanel.js";
import { Icon } from "../components/Icons.js";
import { ReceiptCard } from "../components/ReceiptCard.js";
import { StatusTimeline } from "../components/StatusTimeline.js";

export function C02PayrollAndS02Review({
  review,
  setReview
}: {
  review: PayrollReviewState;
  setReview: React.Dispatch<React.SetStateAction<PayrollReviewState>>;
}) {
  const { locale, catalogStore, injectCorruptCatalog, restoreCatalog, t } = useI18n();
  const parsedDraft = normalizeEgpInput(review.amountInput);

  const amount = BigInt(review.normalizedPiastres);
  const booked = companyOpening - (review.state === "POSTED" ? amount : 0n);
  const reserved = review.state === "PENDING_APPROVAL" ? amount : 0n;
  const companyPosition = {
    booked: booked.toString(),
    available: (booked - reserved).toString(),
    reserved: reserved.toString(),
    currency: "EGP" as const,
    version: review.state === "POSTED" ? 3 : 2,
    asOf: fixtures.asOfUtc
  };

  return (
    <div className="stack-md" data-testid="journey-c02">
      <div className="journey-header">
        <div>
          <h1>{t("c02.title")}</h1>
          <p>{t("c02.subtitle")}</p>
        </div>
        <div style={{ fontSize: "0.8125rem", color: "var(--ink-muted)" }}>
          <BidiText mono>
            {review.clientInstructionId} · {review.instructionId}
          </BidiText>
        </div>
      </div>

      <AccountSummaryCard
        accountLabelEn={fixtures.stressCases.longEnglishCompanyName}
        accountLabelAr={fixtures.stressCases.longArabicCompanyName}
        maskedId={review.debitAccountMasked}
        businessDate={fixtures.businessDate}
        position={companyPosition}
        testId="c02-account-summary"
      />

      <div className="grid-2">
        {/* Payroll entry & normalization form */}
        <section className="card stack-md" aria-label={t("c02.title")}>
          <h2 className="card__title">
            {locale === "ar" ? "إدخال مبلغ الرواتب والتوحيد الدقيق" : "Payroll Amount Entry & Normalization"}
          </h2>

          <fieldset className="payroll-draft stack-md" disabled={review.state !== "PENDING_APPROVAL"}>
            <AmountField
              id="c02-amount-input"
              value={review.amountInput}
              onChange={(nextVal) =>
                setReview((prev) => ({
                  ...prev,
                  amountInput: nextVal
                }))
              }
              testId="c02-amount"
            />

            {!matchesSubmission(review) && <p role="status">{t("c02.unsaved")}</p>}
            <div className="cluster no-print">
              <button
                type="button"
                className="btn btn--sm"
                data-testid="load-sample-en"
                onClick={() =>
                  setReview((prev) => ({
                    ...prev,
                    amountInput: "1,234.50"
                  }))
                }
              >
                {t("c02.sample1234")}
              </button>

              <button
                type="button"
                className="btn btn--sm"
                data-testid="load-sample-ar"
                onClick={() =>
                  setReview((prev) => ({
                    ...prev,
                    amountInput: "١٬٢٣٤٫٥٠"
                  }))
                }
              >
                {t("c02.sample1234Ar")}
              </button>

              <button
                type="button"
                className="btn btn--sm"
                data-testid="load-sample-3000"
                onClick={() =>
                  setReview((prev) => ({
                    ...prev,
                    amountInput: "3,000.00"
                  }))
                }
              >
                {t("c02.sample3000")}
              </button>

              <button
                type="button"
                className="btn btn--sm btn--danger"
                data-testid="load-sample-ambiguous"
                onClick={() =>
                  setReview((prev) => ({
                    ...prev,
                    amountInput: "1,234,50"
                  }))
                }
              >
                {t("c02.sampleAmbiguous")}
              </button>
            </div>
          </fieldset>

          <div className="cluster no-print">
            <button
              type="button"
              className="btn btn--primary"
              disabled={!parsedDraft.ok || matchesSubmission(review) || review.disconnectedUncertain ||
                review.state !== "PENDING_APPROVAL" || review.activeActorId !== review.preparerActorId}
              onClick={() => setReview((prev) => submitPayrollDraft(prev))}
              data-testid="c02-submit-btn"
            >
              <Icon name="arrow-forward" size={16} />
              <span>{t("c02.submitBatch")}</span>
            </button>

            <button
              type="button"
              className="btn"
              onClick={() =>
                setReview((prev) => ({ ...prev, disconnectedUncertain: true }))
              }
              disabled={review.state !== "PENDING_APPROVAL"}
              data-testid="c02-disconnect-btn"
            >
              <Icon name="wifi-alert" size={16} />
              <span>{t("c02.simulateDisconnect")}</span>
            </button>
          </div>

          {/* F5 Catalog rollback recovery drill */}
          <div className="kv-item stack-sm" data-testid="catalog-recovery-box">
            <strong>{t("c02.recoveryHeading")}</strong>
            <div style={{ fontSize: "0.8125rem", color: "var(--ink-secondary)" }}>
              {catalogStore.recoveredFromError
                ? t("c02.catalogStatusRecovered")
                : t("c02.catalogStatusHealthy")}{" "}
              (<BidiText mono>v{catalogStore.active.catalogVersion}</BidiText>)
            </div>
            {catalogStore.lastError && (
              <div
                style={{ fontSize: "0.75rem", color: "var(--status-unknown-ink)" }}
                data-testid="catalog-recovery-detail"
              >
                {t("c02.catalogRejected")}
              </div>
            )}
            <div className="cluster no-print">
              <button
                type="button"
                className="btn btn--sm"
                onClick={injectCorruptCatalog}
                data-testid="inject-corrupt-catalog"
              >
                {t("c02.injectBrokenCatalog")}
              </button>
              <button
                type="button"
                className="btn btn--sm"
                onClick={restoreCatalog}
                data-testid="restore-catalog"
              >
                {t("c02.restoreCatalog")}
              </button>
            </div>
          </div>
        </section>

        {/* S02 Review & Authorize panel */}
        <ApprovalPanel
          review={review}
          onActorChange={(actor) =>
            setReview((prev) => ({ ...prev, activeActorId: actor, lastError: null }))
          }
          onApprove={() => setReview((prev) => decidePayrollApproval(prev, "APPROVE"))}
          onReject={() => setReview((prev) => decidePayrollApproval(prev, "REJECT"))}
          onNoteChange={(note) => setReview((prev) => ({ ...prev, decisionNote: note }))}
          onSimulateRevisionBump={() =>
            setReview((prev) => ({ ...prev, revision: prev.revision + 1 }))
          }
        />
      </div>

      {review.disconnectedUncertain && (
        <ErrorReconnectPanel
          clientInstructionId={review.clientInstructionId}
          idempotencyKey={review.idempotencyKey}
          instructionId={review.instructionId}
          submissionsSent={review.submissionsSent}
          statusChecksSent={review.statusChecksSent}
          onRetrieveStatus={() => setReview((prev) => retrieveUncertainStatus(prev))}
        />
      )}

      <StatusTimeline currentState={review.state} />

      <ReceiptCard
        receipt={{
          postingReference: review.postingId ?? "PENDING-POSTING",
          instructionReference: review.instructionId,
          clientReference: review.clientInstructionId,
          timestampUtc: fixtures.asOfUtc,
          businessDate: review.businessDate,
          amountPiastres: review.normalizedPiastres,
          status: review.state,
          debitPartyMasked: review.debitAccountMasked,
          creditPartyMasked: review.creditAccountMasked
        }}
        testId="c02-receipt"
      />
    </div>
  );
}
