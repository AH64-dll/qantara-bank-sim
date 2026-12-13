import { useI18n } from "../i18n.js";
import type { PaymentLifecycleState } from "../journeyState.js";
import { StatusBadge } from "./StatusBadge.js";

const ALL_STATES: ReadonlyArray<{
  state: PaymentLifecycleState;
  descEn: string;
  descAr: string;
}> = [
  {
    state: "PENDING_APPROVAL",
    descEn: "Prepared; requires second authorized signatory before posting.",
    descAr: "تم الإعداد؛ يتطلب اعتماد مفوض ثانٍ قبل الترحيل."
  },
  {
    state: "POSTED",
    descEn: "Double-entry journal committed in synthetic ledger.",
    descAr: "تم ترحيل القيد المزدوج في دفتر المحاكاة."
  },
  {
    state: "PENDING_SETTLEMENT",
    descEn: "Reserved or submitted; awaiting simulated clearing confirmation.",
    descAr: "تم الحجز أو الإرسال؛ بانتظار تأكيد المقاصة التجريبية."
  },
  {
    state: "SETTLED",
    descEn: "Final simulated settlement reconciled with peer record.",
    descAr: "اكتملت التسوية التجريبية النهائية والمطابقة."
  },
  {
    state: "REJECTED",
    descEn: "Declined before posting; no funds moved.",
    descAr: "تم الرفض قبل الترحيل؛ لم تتحرك أي أموال."
  },
  {
    state: "REVERSED",
    descEn: "Original entry preserved with linked compensating reversal.",
    descAr: "تم الإبقاء على القيد الأصلي مع ربط قيد عكس تعويضي."
  }
];

export function StatusTimeline({
  currentState,
  testId = "status-timeline"
}: {
  currentState: PaymentLifecycleState;
  testId?: string;
}) {
  const { locale, t } = useI18n();

  return (
    <section className="card" aria-label={t("timeline.title")} data-testid={testId}>
      <h2 className="card__title" style={{ marginBlockEnd: "var(--space-3)" }}>
        {t("timeline.title")}
      </h2>
      <ol className="timeline">
        {ALL_STATES.map((item) => {
          const isCurrent = item.state === currentState;
          return (
            <li
              key={item.state}
              className={`timeline__step ${isCurrent ? "timeline__step--active" : ""}`}
              aria-current={isCurrent ? "step" : undefined}
              data-timeline-state={item.state}
            >
              <StatusBadge status={item.state} />
              <span style={{ fontSize: "0.8125rem", color: "var(--ink-secondary)" }}>
                {locale === "ar" ? item.descAr : item.descEn}
              </span>
            </li>
          );
        })}
      </ol>
    </section>
  );
}
