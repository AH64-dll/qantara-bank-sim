import { useI18n } from "../i18n.js";
import { BidiText } from "./BidiText.js";
import { Icon } from "./Icons.js";
import { StatusBadge } from "./StatusBadge.js";

export function ErrorReconnectPanel({
  clientInstructionId,
  idempotencyKey,
  instructionId,
  submissionsSent,
  statusChecksSent,
  onRetrieveStatus,
  testId = "error-reconnect-panel"
}: {
  clientInstructionId: string;
  idempotencyKey: string;
  instructionId: string;
  submissionsSent: number;
  statusChecksSent: number;
  onRetrieveStatus: () => void;
  testId?: string;
}) {
  const { locale, t } = useI18n();

  return (
    <section
      role="alert"
      className="alert alert--warning"
      style={{ flexDirection: "column" }}
      data-testid={testId}
    >
      <div className="cluster" style={{ justifyContent: "space-between", width: "100%" }}>
        <div className="cluster">
          <Icon name="wifi-alert" size={20} />
          <strong>{t("reconnect.title")}</strong>
        </div>
        <StatusBadge status="UNKNOWN" testId={`${testId}-badge`} />
      </div>

      <p style={{ margin: 0 }}>{t("reconnect.explanation")}</p>
      <p style={{ margin: 0, fontWeight: 700 }}>{t("reconnect.neverResend")}</p>

      <div className="cluster" style={{ fontSize: "0.8125rem" }}>
        <span>
          {t("approval.clientInstructionId")}:{" "}
          <BidiText mono>{clientInstructionId}</BidiText>
        </span>
        <span>·</span>
        <span>
          {t("approval.idempotencyKey")}: <BidiText mono>{idempotencyKey}</BidiText>
        </span>
        <span>·</span>
        <span>
          {t("approval.instructionId")}: <BidiText mono>{instructionId}</BidiText>
        </span>
        <span>·</span>
        <span>
          {t("approval.submissionsRecorded")}: <strong data-testid={`${testId}-submissions`}>{submissionsSent}</strong>
        </span>
        <span>·</span>
        <span>
          {locale === "ar" ? "فحوص GET" : "GET checks"}: <strong data-testid={`${testId}-checks`}>{statusChecksSent}</strong>
        </span>
      </div>

      <div className="cluster no-print">
        <button
          type="button"
          className="btn btn--primary"
          onClick={onRetrieveStatus}
          data-testid={`${testId}-check-btn`}
        >
          <Icon name="arrows-sync" size={16} />
          <span>{t("reconnect.checkStatus")}</span>
        </button>
      </div>
    </section>
  );
}
