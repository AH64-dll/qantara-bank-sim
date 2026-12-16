import React, { useId } from "react";
import { formatPiastres, normalizeEgpInput, type MoneyNormalizationResult } from "@shared/money.js";
import { OfficialEmblem, useQaMode } from "./GuideKit.js";
import { useP3 } from "./P3Context.js";
import type { P3Receipt } from "./p3api.js";

export function Bidi({
  children,
  mono = false
}: {
  children: React.ReactNode;
  mono?: boolean;
}) {
  return (
    <bdi dir="ltr" className={`bidi-iso ${mono ? "mono" : ""}`}>
      {children}
    </bdi>
  );
}

export function Money({ piastres }: { piastres: string | bigint }) {
  const { locale, t } = useP3();
  const formatted = formatPiastres(piastres, locale, { showCurrency: false });
  return (
    <span>
      <Bidi mono>{formatted}</Bidi> <span>{t("account.currency")}</span>
    </span>
  );
}

export function P3Icon({ name }: { name: "flask" | "clock" | "check" | "shield" | "x" | "undo" | "alert" }) {
  const stroke = "currentColor";
  if (name === "flask") {
    return (
      <svg aria-hidden="true" width="15" height="15" viewBox="0 0 24 24" fill="none" stroke={stroke} strokeWidth="2.2">
        <path d="M9 3h6M10 3v5l-5 9a2 2 0 0 0 1.7 3h10.6a2 2 0 0 0 1.7-3l-5-9V3" />
      </svg>
    );
  }
  if (name === "clock") {
    return (
      <svg aria-hidden="true" width="14" height="14" viewBox="0 0 24 24" fill="none" stroke={stroke} strokeWidth="2.2">
        <circle cx="12" cy="12" r="9" />
        <path d="M12 7v5l3 2" />
      </svg>
    );
  }
  if (name === "check") {
    return (
      <svg aria-hidden="true" width="14" height="14" viewBox="0 0 24 24" fill="none" stroke={stroke} strokeWidth="2.2">
        <circle cx="12" cy="12" r="9" />
        <path d="m9 12 2 2 4-4" />
      </svg>
    );
  }
  if (name === "shield") {
    return (
      <svg aria-hidden="true" width="14" height="14" viewBox="0 0 24 24" fill="none" stroke={stroke} strokeWidth="2.2">
        <path d="M12 3 5 6v6c0 5 3.5 8 7 9 3.5-1 7-4 7-9V6l-7-3Z" />
        <path d="m9 12 2 2 4-4" />
      </svg>
    );
  }
  if (name === "undo") {
    return (
      <svg className="rtl-mirror" aria-hidden="true" width="14" height="14" viewBox="0 0 24 24" fill="none" stroke={stroke} strokeWidth="2.2">
        <path d="M9 14 4 9l5-5" />
        <path d="M4 9h10a6 6 0 0 1 0 12h-3" />
      </svg>
    );
  }
  if (name === "alert") {
    return (
      <svg aria-hidden="true" width="14" height="14" viewBox="0 0 24 24" fill="none" stroke={stroke} strokeWidth="2.2">
        <path d="M12 9v4M12 17h.01" />
        <path d="M10.3 3.9 2.5 17.3A2 2 0 0 0 4.2 20h15.6a2 2 0 0 0 1.7-2.7L13.7 3.9a2 2 0 0 0-3.4 0Z" />
      </svg>
    );
  }
  return (
    <svg aria-hidden="true" width="14" height="14" viewBox="0 0 24 24" fill="none" stroke={stroke} strokeWidth="2.2">
      <circle cx="12" cy="12" r="9" />
      <path d="m15 9-6 6M9 9l6 6" />
    </svg>
  );
}

export function StatusChip({
  status,
  testId
}: {
  status: P3Receipt["status"] | "PENDING";
  testId?: string;
}) {
  const { t } = useP3();
  const keyMap = {
    AWAITING_APPROVAL: "payment.pending",
    PENDING: "payment.pending",
    POSTED: "payment.posted",
    SETTLED: "payment.settled",
    REJECTED: "payment.rejected",
    REVERSED: "payment.reversed",
    UNKNOWN: "payment.unknown"
  } as const;
  const iconMap: Record<P3Receipt["status"] | "PENDING", "clock" | "check" | "shield" | "x" | "undo" | "alert"> = {
    AWAITING_APPROVAL: "clock",
    PENDING: "clock",
    POSTED: "check",
    SETTLED: "shield",
    REJECTED: "x",
    REVERSED: "undo",
    UNKNOWN: "alert"
  };
  return (
    <span className={`status-badge status-badge--${status}`} data-testid={testId}>
      <P3Icon name={iconMap[status]} />
      <span>{t(keyMap[status])}</span>
    </span>
  );
}

export function AmountInput({
  id,
  label,
  value,
  onChange,
  testId = "amount-input"
}: {
  id?: string;
  label?: string;
  value: string;
  onChange: (raw: string, normalized: MoneyNormalizationResult) => void;
  testId?: string;
}) {
  const autoId = useId();
  const inputId = id ?? autoId;
  const { locale, t } = useP3();
  const result = normalizeEgpInput(value);

  return (
    <div className="field">
      <label className="field__label" htmlFor={inputId}>
        {label ?? t("amount.label")}
      </label>
      <input
        id={inputId}
        type="text"
        dir="ltr"
        inputMode="decimal"
        className="field__input"
        value={value}
        aria-invalid={!result.ok}
        data-testid={testId}
        onChange={(e) => onChange(e.target.value, normalizeEgpInput(e.target.value))}
      />
      <p className="field__helper">{t("amount.helper")}</p>
      {result.ok ? (
        <div className="field__ok" data-testid={`${testId}-normalized`} data-piastres={result.piastres}>
          {t("amount.normalized")}: <Bidi mono>{result.piastres}</Bidi> {t("amount.piastresUnit")} ·{" "}
          <Bidi>{locale === "ar" ? result.canonicalDisplayAr : result.canonicalDisplayEn}</Bidi>
        </div>
      ) : (
        <div role="alert" className="field__error" data-testid={`${testId}-error`} data-error-code={result.errorCode}>
          {t(`amount.err.${result.errorCode}`)}
        </div>
      )}
    </div>
  );
}

export function ReceiptPanel({
  receipt,
  testId = "p3-receipt"
}: {
  receipt: P3Receipt;
  testId?: string;
}) {
  const { t } = useP3();
  return (
    <article className="receipt-card" aria-label={t("receipt.title")} data-testid={testId}>
      <div className="receipt-card__sim-strip" data-testid={`${testId}-sim-strip`}>
        <span>{t("environment.printHeader")}</span>
        <Bidi mono>{t("environment.name")}</Bidi>
      </div>
      <div className="card__header">
        <h2 className="card__title">{t("receipt.title")}</h2>
        <div className="cluster">
          <StatusChip status={receipt.status} testId={`${testId}-status`} />
          <button
            type="button"
            className="btn no-print"
            onClick={() => window.print()}
            data-testid={`${testId}-print-btn`}
          >
            {t("receipt.printBtn")}
          </button>
        </div>
      </div>
      <dl className="kv-grid">
        <div className="kv-item">
          <dt>{t("receipt.reference")}</dt>
          <dd data-testid={`${testId}-posting-ref`}>
            <Bidi mono>{receipt.postingReference}</Bidi>
          </dd>
        </div>
        <div className="kv-item">
          <dt>{t("receipt.instructionRef")}</dt>
          <dd data-testid={`${testId}-instruction-ref`}>
            <Bidi mono>{receipt.instructionReference}</Bidi>
          </dd>
        </div>
        <div className="kv-item">
          <dt>{t("receipt.clientRef")}</dt>
          <dd data-testid={`${testId}-client-ref`}>
            <Bidi mono>{receipt.clientInstructionId}</Bidi>
          </dd>
        </div>
        <div className="kv-item">
          <dt>{t("receipt.amount")}</dt>
          <dd data-testid={`${testId}-amount`}>
            <Money piastres={receipt.amountPiastres} />
          </dd>
        </div>
        <div className="kv-item">
          <dt>{t("receipt.timestamp")}</dt>
          <dd>
            <Bidi mono>{receipt.timestampUtc}</Bidi>
          </dd>
        </div>
        <div className="kv-item">
          <dt>{t("receipt.businessDate")}</dt>
          <dd data-testid={`${testId}-business-date`}>
            <Bidi mono>{receipt.businessDate}</Bidi>
          </dd>
        </div>
        <div className="kv-item">
          <dt>{t("receipt.division")}</dt>
          <dd>
            <Bidi mono>{`${receipt.division} · ${receipt.policyVersion}`}</Bidi>
          </dd>
        </div>
        <div className="kv-item">
          <dt>{t("receipt.debitMasked")}</dt>
          <dd>
            <Bidi mono>{receipt.debitPartyMasked}</Bidi>
          </dd>
        </div>
        <div className="kv-item">
          <dt>{t("receipt.creditMasked")}</dt>
          <dd>
            <Bidi mono>{receipt.creditPartyMasked}</Bidi>
          </dd>
        </div>
      </dl>
      {receipt.note && (
        <div className="kv-item">
          <dt>{t("c02.noteLabel")}</dt>
          <dd data-testid={`${testId}-note`}>{receipt.note}</dd>
        </div>
      )}
      <div className="eg10-box" data-testid={`${testId}-eg10`}>
        <strong>{t("receipt.eg10Title")}</strong>
        <span>{t("receipt.eg10Body")}</span>
      </div>
    </article>
  );
}

export function ReconnectPanel({
  clientInstructionId,
  idempotencyKey,
  onCheckStatus,
  testId = "p3-reconnect-panel"
}: {
  clientInstructionId: string;
  idempotencyKey: string;
  onCheckStatus: () => void;
  testId?: string;
}) {
  const { t } = useP3();
  return (
    <section role="alert" className="alert alert--warning" data-testid={testId}>
      <div className="card__header">
        <strong>{t("reconnect.title")}</strong>
        <StatusChip status="UNKNOWN" testId={`${testId}-status`} />
      </div>
      <p style={{ margin: 0 }}>{t("reconnect.explanation")}</p>
      <div className="cluster" style={{ fontSize: "0.8125rem" }}>
        <span>
          {t("reconnect.clientInstructionId")}: <Bidi mono>{clientInstructionId}</Bidi>
        </span>
        <span>
          {t("reconnect.idempotencyKey")}: <Bidi mono>{idempotencyKey}</Bidi>
        </span>
      </div>
      <div className="cluster no-print">
        <button type="button" className="btn btn--primary" onClick={onCheckStatus} data-testid={`${testId}-check-btn`}>
          {t("reconnect.checkStatus")}
        </button>
      </div>
    </section>
  );
}

export function P3Shell({
  appTitle,
  shellLabel,
  navItems,
  activeNav,
  onSelectNav,
  personas,
  children
}: {
  appTitle: string;
  shellLabel?: string;
  navItems?: Array<{ id: string; label: string }>;
  activeNav?: string;
  onSelectNav?: (id: string) => void;
  personas?: Array<{ actorId: string; labelEn: string; labelAr: string }>;
  children: React.ReactNode;
}) {
  const { locale, textScale, session, overview, authError, toggleLocale, setTextScale, signInAs, signOut, refreshState, t } =
    useP3();
  const [qaMode, setQaMode] = useQaMode();

  return (
    <div>
      <a className="skip-link" href="#main-content" data-testid="skip-link">
        {t("nav.skipToMain")}
      </a>

      <aside className="env-banner" aria-label={t("environment.simulated")} data-testid="environment-banner">
        <div className="env-banner__inner">
          <div className="env-banner__identity">
            <span className="env-banner__pill" data-testid="simulation-label">
              <P3Icon name="flask" />
              <span>{t("environment.simulated")}</span>
            </span>
            <Bidi mono>{t("environment.name")}</Bidi>
            {overview && (
              <span>
                {t("s01.businessDate")}: <Bidi mono>{overview.businessDate}</Bidi>
              </span>
            )}
          </div>
          <div className="env-banner__controls no-print">
            <button
              type="button"
              className="btn"
              onClick={() => setTextScale(textScale === "standard" ? "large" : "standard")}
              aria-pressed={textScale === "large"}
              data-testid="scale-toggle"
            >
              {textScale === "large" ? t("nav.textStandard") : t("nav.textLarge")}
            </button>
            <button
              type="button"
              className="btn btn--primary"
              onMouseDown={(event) => {
                if (document.activeElement?.matches("input, textarea, select")) {
                  event.preventDefault();
                }
              }}
              onClick={toggleLocale}
              aria-label={t("nav.languageLabel")}
              data-testid="locale-toggle"
            >
              {locale === "en" ? t("nav.switchToArabic") : t("nav.switchToEnglish")}
            </button>
          </div>
        </div>
      </aside>

      <header className="shell-header">
        <div className="shell-header__inner">
          <div className="shell-brand">
            <OfficialEmblem size={42} />
            <div className="shell-brand__text">
              <h1 data-testid="app-heading">{appTitle}</h1>
              <div className="shell-brand__sub">
                {t("brand.name")} · {t("brand.disclaimer")}
                {shellLabel ? ` · ${shellLabel}` : ""}
              </div>
            </div>
          </div>

          <div className="cluster no-print">
            {session ? (
              <div className="cluster" data-testid="active-session-bar">
                <span>
                  {t("nav.signedInAs")}: <strong>{locale === "ar" ? session.displayNameAr : session.displayNameEn}</strong>{" "}
                  <Bidi mono>{`(${session.actorId} · ${session.branchId})`}</Bidi>
                </span>
                {overview && (
                  <span className="status-badge status-badge--PENDING" data-testid="s01-assigned-pill">
                    {t("s01.pendingCount")}: <Bidi mono>{String(overview.assignedTaskCount)}</Bidi> ·{" "}
                    {t("s01.lastUpdate")}: <Bidi mono>{overview.lastUpdatedUtc}</Bidi>
                  </span>
                )}
                <button type="button" className="btn" onClick={() => void refreshState()} data-testid="sync-activity-btn">
                  {t("s03.reconnectSync")}
                </button>
                <button type="button" className="btn" onClick={() => void signOut()} data-testid="logout-btn">
                  {t("nav.logout")}
                </button>
              </div>
            ) : null}

            {personas && personas.length > 0 && (
              <details className="role-menu" open={qaMode} data-testid="role-switcher-menu">
                <summary className="btn role-menu__trigger">
                  {locale === "ar" ? "تبديل الحساب" : "Switch Account"}
                </summary>
                <div className="role-menu__list">
                  {personas.map((p) => (
                    <button
                      key={p.actorId}
                      type="button"
                      className={`btn role-menu__item ${session?.actorId === p.actorId ? "btn--active" : ""}`}
                      onClick={() => void signInAs(p.actorId)}
                      data-testid={`login-${p.actorId}`}
                    >
                      {locale === "ar" ? p.labelAr : p.labelEn}
                    </button>
                  ))}
                </div>
              </details>
            )}
          </div>
        </div>
        {authError && (
          <div role="alert" className="alert alert--danger" style={{ maxWidth: 1280, margin: "0.5rem auto 0" }}>
            {authError}
          </div>
        )}
      </header>

      {navItems && navItems.length > 0 && onSelectNav && (
        <nav className="shell-nav no-print" aria-label={appTitle}>
          <div className="shell-nav__inner">
            {navItems.map((item) => (
              <button
                key={item.id}
                type="button"
                className={`btn ${activeNav === item.id ? "btn--active" : ""}`}
                aria-current={activeNav === item.id ? "page" : undefined}
                onClick={() => onSelectNav(item.id)}
                data-testid={`nav-${item.id}`}
              >
                {item.label}
              </button>
            ))}
          </div>
        </nav>
      )}

      <main id="main-content" tabIndex={-1} className="main-wrap">
        {session && overview && overview.activity.length > 0 && (
          <details className="activity-compact no-print" data-testid="s03-activity-inbox">
            <summary className="activity-compact__summary">
              <span>{t("s03.inboxTitle")}</span>
              <span className="status-badge status-badge--POSTED">
                <P3Icon name="check" />
                <span>{overview.activity.length}</span>
              </span>
            </summary>
            <div className="cluster" style={{ fontSize: "0.8125rem", marginTop: "0.6rem" }}>
              {overview.activity.slice(-3).map((ev) => (
                <span key={ev.eventId} className="metric-box" style={{ padding: "0.4rem 0.65rem" }}>
                  <Bidi mono>{ev.eventId}</Bidi> · {locale === "ar" ? ev.summaryAr : ev.summaryEn}
                </span>
              ))}
            </div>
          </details>
        )}
        {children}
      </main>

      <footer className="shell-footer">
        <div className="eg10-box" data-testid="footer-eg10-notice">
          <strong>{t("receipt.eg10Title")}</strong>
          <span>{t("receipt.eg10Body")}</span>
        </div>
        <div className="shell-footer__meta">
          <Bidi mono>{t("environment.printHeader")}</Bidi>
          <button
            type="button"
            className="btn btn--subtle no-print"
            onClick={() => setQaMode(!qaMode)}
            aria-pressed={qaMode}
            data-testid="qa-mode-toggle"
          >
            {qaMode
              ? locale === "ar"
                ? "إخفاء أدوات الاختبار (QA)"
                : "Hide QA Tools"
              : locale === "ar"
                ? "أدوات الاختبار والمحاكاة (QA)"
                : "QA & Simulation Tools"}
          </button>
        </div>
      </footer>
    </div>
  );
}
