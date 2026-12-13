import { useState } from "react";
import fixtures from "../../../../design/fixtures/f5-fixtures.json" with { type: "json" };
import { useI18n } from "../i18n.js";
import { BidiText } from "../components/BidiText.js";
import { Icon } from "../components/Icons.js";
import { StatusBadge } from "../components/StatusBadge.js";
import type { JourneyId } from "../App.js";

type Step = 1 | 2 | 3 | 4;

interface RoleOption {
  id: string;
  actorId: string;
  org: string;
  labelEn: string;
  labelAr: string;
  pendingTasks: number;
  targetJourney: JourneyId;
}

const ROLES: ReadonlyArray<RoleOption> = [
  {
    id: "corp-signatory",
    actorId: "sig-nile-02",
    org: "ORG-1 / CO-NILE-EAST",
    labelEn: "Corporate Authorized Signatory (Dual-Control)",
    labelAr: "مفوّض اعتماد الشركات (رقابة ثنائية)",
    pendingTasks: 2,
    targetJourney: "c02"
  },
  {
    id: "branch-teller",
    actorId: "teller-b-01",
    org: "ORG-1 / BRANCH-B",
    labelEn: "Branch B Teller Workstation",
    labelAr: "صراف فرع ب",
    pendingTasks: 1,
    targetJourney: "t01"
  },
  {
    id: "finance-controller",
    actorId: "fin-ctrl-01",
    org: "ORG-1 / HQ-FINANCE",
    labelEn: "Finance Daily Close Controller",
    labelAr: "مراقب الإغلاق المالي اليومي",
    pendingTasks: 3,
    targetJourney: "e12"
  }
];

export function S01EntryWorkspace({
  onNavigate
}: {
  onNavigate: (journey: JourneyId) => void;
}) {
  const { locale, setLocale, t } = useI18n();
  const [step, setStep] = useState<Step>(1);
  const [selectedRoleId, setSelectedRoleId] = useState<string>(ROLES[0].id);

  const selectedRole = ROLES.find((r) => r.id === selectedRoleId) ?? ROLES[0];

  return (
    <div className="stack-md" data-testid="journey-s01">
      <div className="journey-header">
        <div>
          <h1>{t("s01.title")}</h1>
          <p>{t("s01.subtitle")}</p>
        </div>
        <span className="status-badge status-badge--POSTED">
          <Icon name="lock-shield" size={14} />
          <span>{t("environment.policyBadge")}</span>
        </span>
      </div>

      {/* Ordered journey step indicator */}
      <ol
        className="cluster"
        style={{ listStyle: "none", padding: 0, margin: 0 }}
        aria-label={t("s01.title")}
      >
        {(
          [
            [1, t("s01.step1")],
            [2, t("s01.step2")],
            [3, t("s01.step3")],
            [4, t("s01.step4")]
          ] as const
        ).map(([num, label]) => (
          <li key={num}>
            <button
              type="button"
              className={`btn btn--sm ${step === num ? "btn--primary" : ""}`}
              aria-current={step === num ? "step" : undefined}
              onClick={() => setStep(num)}
            >
              {label}
            </button>
          </li>
        ))}
      </ol>

      <div className="grid-2">
        <section className="card stack-md">
          <h2 className="card__title">
            {step === 1 && t("s01.step1")}
            {step === 2 && t("s01.step2")}
            {step === 3 && t("s01.step3")}
            {step === 4 && t("s01.step4")}
          </h2>

          {step === 1 && (
            <>
              <div className="alert alert--info">
                <Icon name="simulation-flask" size={18} />
                <div>
                  <strong>{t("environment.simulated")}</strong>
                  <div style={{ fontSize: "0.875rem" }}>{t("s01.testCredentialsNote")}</div>
                </div>
              </div>
              <div className="cluster">
                <button
                  type="button"
                  className={`btn ${locale === "en" ? "btn--primary" : ""}`}
                  onClick={() => setLocale("en")}
                  data-testid="s01-lang-en"
                >
                  English (LTR)
                </button>
                <button
                  type="button"
                  className={`btn ${locale === "ar" ? "btn--primary" : ""}`}
                  onClick={() => setLocale("ar")}
                  data-testid="s01-lang-ar"
                >
                  العربية المصرية (RTL)
                </button>
              </div>
              <div>
                <button
                  type="button"
                  className="btn btn--primary"
                  onClick={() => setStep(2)}
                  data-testid="s01-continue-signin"
                >
                  <span>{t("s01.signIn")}</span>
                  <Icon name="arrow-forward" size={16} />
                </button>
              </div>
            </>
          )}

          {step === 2 && (
            <>
              <dl className="kv-grid">
                <div className="kv-item">
                  <dt>{locale === "ar" ? "مزود الهوية الاصطناعي" : "Synthetic Identity Provider"}</dt>
                  <dd>
                    <BidiText mono>sim-keycloak.local / realm:bank-org1</BidiText>
                  </dd>
                </div>
                <div className="kv-item">
                  <dt>{locale === "ar" ? "المستخدم الرئيسي التجريبي" : "Test Principal"}</dt>
                  <dd>
                    <BidiText mono>principal-synthetic-nile-02</BidiText>
                  </dd>
                </div>
              </dl>
              <div className="cluster">
                <button type="button" className="btn" onClick={() => setStep(1)}>
                  <Icon name="arrow-back" size={16} />
                  <span>{t("s01.step1")}</span>
                </button>
                <button
                  type="button"
                  className="btn btn--primary"
                  onClick={() => setStep(3)}
                  data-testid="s01-confirm-identity"
                >
                  <span>{t("s01.step3")}</span>
                  <Icon name="arrow-forward" size={16} />
                </button>
              </div>
            </>
          )}

          {step === 3 && (
            <>
              <fieldset style={{ border: 0, padding: 0, margin: 0 }} className="stack-sm">
                <legend className="field__label">{t("s01.context")}</legend>
                {ROLES.map((role) => (
                  <label
                    key={role.id}
                    className="kv-item"
                    style={{ display: "flex", alignItems: "center", gap: "0.75rem", cursor: "pointer" }}
                  >
                    <input
                      type="radio"
                      name="s01-role"
                      checked={selectedRoleId === role.id}
                      onChange={() => setSelectedRoleId(role.id)}
                    />
                    <div>
                      <div style={{ fontWeight: 700 }}>
                        {locale === "ar" ? role.labelAr : role.labelEn}
                      </div>
                      <div style={{ fontSize: "0.8125rem", color: "var(--ink-muted)" }}>
                        <BidiText mono>
                          {role.org} · {role.actorId}
                        </BidiText>
                      </div>
                    </div>
                  </label>
                ))}
              </fieldset>
              <div>
                <button
                  type="button"
                  className="btn btn--primary"
                  onClick={() => setStep(4)}
                  data-testid="s01-enter-workspace"
                >
                  <span>{t("s01.selectRole")}</span>
                  <Icon name="arrow-forward" size={16} />
                </button>
              </div>
            </>
          )}

          {step === 4 && (
            <>
              <dl className="kv-grid">
                <div className="kv-item">
                  <dt>{t("s01.context")}</dt>
                  <dd>
                    <BidiText mono>{selectedRole.org}</BidiText>
                  </dd>
                </div>
                <div className="kv-item">
                  <dt>{t("s01.pendingCount")}</dt>
                  <dd>
                    <strong>{selectedRole.pendingTasks}</strong>
                  </dd>
                </div>
                <div className="kv-item">
                  <dt>{t("s01.lastUpdate")}</dt>
                  <dd>
                    <BidiText mono>{fixtures.asOfUtc}</BidiText>
                  </dd>
                </div>
              </dl>
              <div className="cluster">
                <button
                  type="button"
                  className="btn btn--primary"
                  onClick={() => onNavigate(selectedRole.targetJourney)}
                  data-testid="s01-open-assigned-task"
                >
                  <span>{t("payment.review")}</span>
                  <Icon name="arrow-forward" size={16} />
                </button>
                <button type="button" className="btn" onClick={() => setStep(1)}>
                  {t("s01.signOut")}
                </button>
              </div>
            </>
          )}
        </section>

        <section className="card stack-md">
          <h2 className="card__title">{t("s01.pendingCount")}</h2>
          <div className="kv-item stack-sm">
            <div className="cluster" style={{ justifyContent: "space-between" }}>
              <strong>
                <BidiText mono>pay-42</BidiText> ·{" "}
                {locale === "ar" ? "دفعة رواتب تجريبية" : "Synthetic Payroll Batch"}
              </strong>
              <StatusBadge status="PENDING_APPROVAL" />
            </div>
            <div style={{ fontSize: "0.875rem", color: "var(--ink-secondary)" }}>
              {locale === "ar"
                ? fixtures.stressCases.longArabicCompanyName
                : fixtures.stressCases.longEnglishCompanyName}
            </div>
            <div className="cluster">
              <button
                type="button"
                className="btn btn--sm btn--primary"
                onClick={() => onNavigate("c02")}
              >
                {t("nav.c02")}
              </button>
              <button
                type="button"
                className="btn btn--sm"
                onClick={() => onNavigate("e12")}
              >
                {t("nav.e12")}
              </button>
            </div>
          </div>
        </section>
      </div>
    </div>
  );
}
