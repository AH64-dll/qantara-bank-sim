import React, { useId } from "react";
import { formatPiastres, normalizeEgpInput, type MoneyNormalizationResult } from "@shared/money.js";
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
  return (
    <span className={`status-badge status-badge--${status}`} data-testid={testId}>
      {t(keyMap[status])}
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
            <Bidi mono>{receipt.division}</Bidi> · <Bidi mono>{receipt.policyVersion}</Bidi>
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
  onRetrySameKey,
  testId = "p3-reconnect-panel"
}: {
  clientInstructionId: string;
  idempotencyKey: string;
  onCheckStatus: () => void;
  onRetrySameKey?: () => void;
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
        {onRetrySameKey && (
          <button type="button" className="btn" onClick={onRetrySameKey} data-testid={`${testId}-retry-btn`}>
            {t("reconnect.retrySameKey")}
          </button>
        )}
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

  return (
    <div>
      <a className="skip-link" href="#main-content" data-testid="skip-link">
        {t("nav.skipToMain")}
      </a>

      <aside className="env-banner" aria-label={t("environment.simulated")} data-testid="environment-banner">
        <div className="env-banner__inner">
          <div className="env-banner__identity">
            <span className="env-banner__pill" data-testid="simulation-label">
              {t("environment.simulated")}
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
            <h1 data-testid="app-heading">{appTitle}</h1>
            <div className="shell-brand__sub">
              {t("brand.name")} · {t("brand.disclaimer")}
              {shellLabel ? ` · ${shellLabel}` : ""}
            </div>
          </div>

          <div className="cluster no-print">
            {session ? (
              <div className="cluster" data-testid="active-session-bar">
                <span>
                  {t("nav.signedInAs")}: <strong>{locale === "ar" ? session.displayNameAr : session.displayNameEn}</strong>{" "}
                  (<Bidi mono>{session.actorId}</Bidi> · <Bidi mono>{session.branchId}</Bidi>)
                </span>
                <button type="button" className="btn" onClick={() => void refreshState()} data-testid="sync-activity-btn">
                  {t("s03.reconnectSync")}
                </button>
                <button type="button" className="btn" onClick={() => void signOut()} data-testid="logout-btn">
                  {t("nav.logout")}
                </button>
              </div>
            ) : null}

            {personas && personas.length > 0 && (
              <div className="cluster">
                {personas.map((p) => (
                  <button
                    key={p.actorId}
                    type="button"
                    className={`btn ${session?.actorId === p.actorId ? "btn--active" : ""}`}
                    onClick={() => void signInAs(p.actorId)}
                    data-testid={`login-${p.actorId}`}
                  >
                    {locale === "ar" ? p.labelAr : p.labelEn}
                  </button>
                ))}
              </div>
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
        {children}
      </main>

      <footer className="shell-footer">
        <div className="eg10-box" data-testid="footer-eg10-notice">
          <strong>{t("receipt.eg10Title")}</strong>
          <span>{t("receipt.eg10Body")}</span>
        </div>
        <div>
          <Bidi mono>{t("environment.printHeader")}</Bidi>
        </div>
      </footer>
    </div>
  );
}
