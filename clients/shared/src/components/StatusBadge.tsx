import { useI18n } from "../i18n.js";
import type { PaymentLifecycleState } from "../journeyState.js";
import type { TranslationKey } from "../catalog.js";
import { Icon, type IconName } from "./Icons.js";

export type ExtendedStatus = PaymentLifecycleState | "UNKNOWN";

const STATUS_META: Record<
  ExtendedStatus,
  { key: TranslationKey; icon: IconName }
> = {
  PENDING_APPROVAL: { key: "payment.pending", icon: "clock" },
  POSTED: { key: "payment.posted", icon: "check-circle" },
  PENDING_SETTLEMENT: { key: "payment.pendingSettlement", icon: "arrows-sync" },
  SETTLED: { key: "payment.settled", icon: "shield-check" },
  REJECTED: { key: "payment.rejected", icon: "x-octagon" },
  REVERSED: { key: "payment.reversed", icon: "undo-arrow" },
  UNKNOWN: { key: "payment.unknown", icon: "wifi-alert" }
};

export function StatusBadge({
  status,
  testId
}: {
  status: ExtendedStatus;
  testId?: string;
}) {
  const { t } = useI18n();
  const meta = STATUS_META[status];
  return (
    <span
      className={`status-badge status-badge--${status}`}
      data-status={status}
      data-testid={testId}
    >
      <Icon name={meta.icon} size={15} />
      <span>{t(meta.key)}</span>
    </span>
  );
}
