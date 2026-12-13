import { useI18n } from "../i18n.js";
import { matchesSubmission, type PayrollReviewState, type ReviewActorId } from "../journeyState.js";
import { BidiText, MoneyText } from "./BidiText.js";
import { Icon } from "./Icons.js";
import { StatusBadge } from "./StatusBadge.js";

export function ApprovalPanel({
  review,
  onActorChange,
  onApprove,
  onReject,
  onNoteChange,
  onSimulateRevisionBump
}: {
  review: PayrollReviewState;
  onActorChange: (actor: ReviewActorId) => void;
  onApprove: () => void;
  onReject: () => void;
  onNoteChange: (note: string) => void;
  onSimulateRevisionBump?: () => void;
}) {
  const { locale, t } = useI18n();
  const isSelfApprover = review.activeActorId === review.preparerActorId;

  return (
    <section
      className="card stack-md"
      aria-labelledby="approval-panel-heading"
      data-testid="approval-panel"
    >
      <div className="card__header" style={{ marginBlockEnd: 0 }}>
        <div>
          <h2 id="approval-panel-heading" className="card__title">
            {t("payment.review")} — {t("approval.title")}
          </h2>
          <div style={{ fontSize: "0.8125rem", color: "var(--ink-muted)" }}>
            {t("approval.submissionsRecorded")}:{" "}
            <strong data-testid="submissions-count">{review.submissionsSent}</strong>
          </div>
        </div>
        <StatusBadge
          status={review.disconnectedUncertain ? "UNKNOWN" : review.state}
          testId="approval-status-badge"
        />
      </div>

      <dl className="kv-grid">
        <div className="kv-item">
          <dt>{t("approval.source")}</dt>
          <dd>
            <BidiText mono>{review.debitAccountMasked}</BidiText>
          </dd>
        </div>
        <div className="kv-item">
          <dt>{t("approval.destination")}</dt>
          <dd>
            <BidiText mono>{review.creditAccountMasked}</BidiText>
          </dd>
        </div>
        <div className="kv-item">
          <dt>{t("approval.beneficiary")}</dt>
          <dd>{locale === "ar" ? review.beneficiaryAr : review.beneficiaryEn}</dd>
        </div>
        <div className="kv-item">
          <dt>{t("approval.amount")}</dt>
          <dd data-testid="review-amount" data-piastres={review.normalizedPiastres}>
            <MoneyText piastres={review.normalizedPiastres} />
          </dd>
        </div>
        <div className="kv-item">
          <dt>{t("approval.fees")}</dt>
          <dd>
            <MoneyText piastres={review.feesPiastres} />
          </dd>
        </div>
        <div className="kv-item">
          <dt>{t("approval.effectiveDate")}</dt>
          <dd>
            <BidiText mono>{review.businessDate}</BidiText>
          </dd>
        </div>
        <div className="kv-item">
          <dt>{t("approval.division")}</dt>
          <dd>
            {review.division === "CONV"
              ? t("approval.division.conv")
              : t("approval.division.islamic")}
          </dd>
        </div>
        <div className="kv-item">
          <dt>{t("approval.revision")}</dt>
          <dd>
            {locale === "ar" ? "مراجعة" : "rev"}{" "}
            <BidiText mono>
              {review.viewedRevision} / {review.revision}
            </BidiText>
          </dd>
        </div>
        <div className="kv-item">
          <dt>{t("approval.requiredApprovals")}</dt>
          <dd>
            1 / 1 ({locale === "ar" ? "رقابة ثنائية" : "dual-control"} ≠{" "}
            <BidiText mono>{review.preparerActorId}</BidiText>)
          </dd>
        </div>
        <div className="kv-item">
          <dt>{t("approval.clientInstructionId")}</dt>
          <dd data-testid="review-client-instruction-id">
            <BidiText mono>{review.clientInstructionId}</BidiText>
          </dd>
        </div>
        <div className="kv-item">
          <dt>{t("approval.idempotencyKey")}</dt>
          <dd data-testid="review-idempotency-key">
            <BidiText mono>{review.idempotencyKey}</BidiText>
          </dd>
        </div>
        <div className="kv-item">
          <dt>{t("approval.instructionId")}</dt>
          <dd data-testid="review-instruction-id">
            <BidiText mono>{review.instructionId}</BidiText>
          </dd>
        </div>
      </dl>

      <div className="field">
        <label className="field__label" htmlFor="reviewer-decision-note">
          {t("approval.noteLabel")}
        </label>
        <input
          id="reviewer-decision-note"
          disabled={review.state !== "PENDING_APPROVAL"}
          type="text"
          className="field__text-input"
          value={review.decisionNote}
          placeholder={t("approval.notePlaceholder")}
          onChange={(e) => onNoteChange(e.target.value)}
          data-testid="review-note-input"
        />
      </div>

      {review.lastError && (
        <div
          role="alert"
          className="alert alert--danger"
          data-testid="approval-error-alert"
          data-error-code={review.lastError.code}
        >
          <Icon name="x-octagon" size={20} />
          <div>
            <strong>
              <BidiText mono>{review.lastError.code}</BidiText>
            </strong>
            <div>
              {review.lastError.code === "SELF_APPROVAL"
                ? t("payment.selfApproval")
                : review.lastError.code === "STALE_REVISION"
                  ? t("payment.staleRevision")
                  : t("payment.insufficientFunds")}
            </div>
            <div style={{ fontSize: "0.75rem", marginBlockStart: "0.25rem" }}>
              <BidiText mono>{review.lastError.correlationId}</BidiText>
            </div>
          </div>
        </div>
      )}

      <div className="cluster no-print">
        <span style={{ fontSize: "0.875rem", fontWeight: 700 }}>
          <Icon name="lock-shield" size={15} /> {t("approval.activeActor")}:{" "}
          <BidiText mono>{review.activeActorId}</BidiText>
        </span>

        {isSelfApprover ? (
          <button
            type="button"
            className="btn btn--sm"
            onClick={() => onActorChange("sig-nile-02")}
            data-testid="switch-to-signatory"
          >
            {t("approval.switchToSignatory")}
          </button>
        ) : (
          <button
            type="button"
            className="btn btn--sm"
            onClick={() => onActorChange("prep-nile-01")}
            data-testid="switch-to-preparer"
          >
            {t("approval.switchToPreparer")}
          </button>
        )}

        {onSimulateRevisionBump && (
          <button
            type="button"
            className="btn btn--sm"
            onClick={onSimulateRevisionBump}
            disabled={review.state !== "PENDING_APPROVAL"}
            data-testid="bump-revision"
          >
            {t("approval.editRevision")}
          </button>
        )}
      </div>

      <div className="cluster no-print">
        <button
          type="button"
          className="btn btn--primary"
          onClick={onApprove}
          disabled={review.state !== "PENDING_APPROVAL" || review.disconnectedUncertain || !matchesSubmission(review)}
          data-testid="approve-btn"
        >
          <Icon name="check-circle" size={16} />
          <span>{t("approval.approve")}</span>
        </button>

        <button
          type="button"
          className="btn btn--danger"
          onClick={onReject}
          disabled={review.state !== "PENDING_APPROVAL" || review.disconnectedUncertain || !matchesSubmission(review)}
          data-testid="reject-btn"
        >
          <Icon name="x-octagon" size={16} />
          <span>{t("approval.reject")}</span>
        </button>
      </div>
    </section>
  );
}
