import React, { useEffect, useState } from "react";
import { useP3 } from "./P3Context.js";
import type { P3TranslationKey } from "./p3i18n.js";

const QA_EVENT = "qantara-qa-mode-change";

export function isQaModeEnabled(): boolean {
  if (typeof window === "undefined") return false;
  if ((window as unknown as { __QANTARA_QA__?: boolean }).__QANTARA_QA__ === true) return true;
  if ((window as unknown as { __QANTARA_QA__?: boolean }).__QANTARA_QA__ === false) return false;
  const params = new URLSearchParams(window.location.search);
  return params.get("qa") === "1" || params.get("mode") === "qa";
}

export function setQaModeEnabled(enabled: boolean): void {
  if (typeof window === "undefined") return;
  (window as unknown as { __QANTARA_QA__?: boolean }).__QANTARA_QA__ = enabled;
  window.dispatchEvent(new CustomEvent(QA_EVENT, { detail: enabled }));
}

export function useQaMode(): [boolean, (next: boolean) => void] {
  const [qa, setQa] = useState<boolean>(() => isQaModeEnabled());
  useEffect(() => {
    const onChange = (e: Event) => {
      const detail = (e as CustomEvent<boolean>).detail;
      setQa(Boolean(detail));
    };
    window.addEventListener(QA_EVENT, onChange);
    return () => window.removeEventListener(QA_EVENT, onChange);
  }, []);
  return [qa, setQaModeEnabled];
}

export function OfficialEmblem({ size = 40 }: { size?: number }) {
  return (
    <span className="brand-crest" aria-hidden="true" style={{ width: size, height: size }}>
      <svg width={Math.round(size * 0.68)} height={Math.round(size * 0.68)} viewBox="0 0 32 32" fill="none">
        <rect x="3" y="25" width="26" height="3" rx="1.5" fill="#C5933A" />
        <path
          d="M5 23V16C5 9.925 9.925 5 16 5C22.075 5 27 9.925 27 16V23"
          stroke="#E5C787"
          strokeWidth="2.6"
          strokeLinecap="round"
        />
        <path
          d="M10.5 23V16.5C10.5 13.462 12.962 11 16 11C19.038 11 21.5 13.462 21.5 16.5V23"
          stroke="#C5933A"
          strokeWidth="2.2"
          strokeLinecap="round"
        />
        <circle cx="16" cy="7.5" r="1.8" fill="#FBF4E4" />
      </svg>
    </span>
  );
}

export interface GlossaryTermKey {
  termKey: P3TranslationKey;
  defKey: P3TranslationKey;
}

const DEFAULT_GLOSSARY_TERMS: ReadonlyArray<GlossaryTermKey> = [
  { termKey: "glossary.t1Name", defKey: "glossary.t1Def" },
  { termKey: "glossary.t2Name", defKey: "glossary.t2Def" },
  { termKey: "glossary.t3Name", defKey: "glossary.t3Def" },
  { termKey: "glossary.t4Name", defKey: "glossary.t4Def" },
  { termKey: "glossary.t5Name", defKey: "glossary.t5Def" },
  { termKey: "glossary.t6Name", defKey: "glossary.t6Def" },
  { termKey: "glossary.t7Name", defKey: "glossary.t7Def" },
  { termKey: "glossary.t8Name", defKey: "glossary.t8Def" }
];

export function ChannelGuideBanner({
  titleKey,
  summaryKey,
  stepKeys,
  glossaryTerms = DEFAULT_GLOSSARY_TERMS,
  testId
}: {
  titleKey: P3TranslationKey;
  summaryKey: P3TranslationKey;
  stepKeys: ReadonlyArray<P3TranslationKey>;
  glossaryTerms?: ReadonlyArray<GlossaryTermKey>;
  testId: string;
}) {
  const { locale, t } = useP3();
  return (
    <details className="guide-compact no-print" data-testid={testId}>
      <summary className="guide-compact__summary">
        <span>{locale === "ar" ? "دليل الاستخدام والمصطلحات" : "Quick Guide & Banking Glossary"}</span>
        <span className="guide-compact__hint">{t(titleKey)}</span>
      </summary>
      <div className="guide-compact__body">
        <p className="guide-banner__desc">{t(summaryKey)}</p>
        <div className="grid-2">
          <details className="guide-details" data-testid={`${testId}-steps`}>
            <summary>{t("guide.stepsTitle")}</summary>
            <ol className="guide-steps">
              {stepKeys.map((sk) => (
                <li key={sk}>{t(sk)}</li>
              ))}
            </ol>
          </details>

          <details className="guide-details" data-testid={`${testId}-glossary`}>
            <summary>{t("guide.glossaryTitle")}</summary>
            <div className="glossary-grid">
              {glossaryTerms.map((item) => (
                <article key={item.termKey} className="glossary-item">
                  <strong>{t(item.termKey)}</strong>
                  <span>{t(item.defKey)}</span>
                </article>
              ))}
            </div>
          </details>
        </div>
      </div>
    </details>
  );
}

export function WorkspaceTabs({
  tabs,
  activeId,
  onSelect,
  testId = "workspace-tabs"
}: {
  tabs: ReadonlyArray<{ id: string; label: string }>;
  activeId: string;
  onSelect: (id: string) => void;
  testId?: string;
}) {
  const { t } = useP3();
  return (
    <div className="workspace-tabs no-print" role="tablist" aria-label={t("guide.jumpLabel")} data-testid={testId}>
      {tabs.map((tab) => {
        const active = tab.id === activeId;
        return (
          <button
            key={tab.id}
            type="button"
            role="tab"
            aria-selected={active}
            className={`workspace-tab ${active ? "workspace-tab--active" : ""}`}
            onClick={() => onSelect(tab.id)}
            data-testid={`tab-${tab.id}`}
          >
            {tab.label}
          </button>
        );
      })}
    </div>
  );
}

export function QaOnlySection({
  titleEn,
  titleAr,
  children,
  testId = "qa-controls-section"
}: {
  titleEn: string;
  titleAr: string;
  children: React.ReactNode;
  testId?: string;
}) {
  const [qa] = useQaMode();
  const { locale } = useP3();
  if (!qa) return null;
  return (
    <section className="card card--qa no-print" data-testid={testId}>
      <div className="card__header">
        <h3 className="card__title" style={{ fontSize: "0.95rem" }}>
          {locale === "ar" ? titleAr : titleEn}
        </h3>
        <span className="status-badge status-badge--PENDING">QA</span>
      </div>
      {children}
    </section>
  );
}

function safeJumpHref(href: string): string {
  return href.startsWith("#") || (href.startsWith("/") && !href.startsWith("//")) ? href : "#";
}

export function SectionJumpBar({
  items,
  testId = "section-jump-bar"
}: {
  items: ReadonlyArray<{ href: string; label: string }>;
  testId?: string;
}) {
  const { t } = useP3();
  return (
    <nav className="jump-bar no-print" aria-label={t("guide.jumpLabel")} data-testid={testId}>
      {items.map((item) => {
        const target = safeJumpHref(item.href);
        return (
          <a key={target + item.label} className="jump-pill" href={target}>
            {item.label}
          </a>
        );
      })}
    </nav>
  );
}

export function SectionIntro({ textKey }: { textKey: P3TranslationKey }) {
  const { t } = useP3();
  return <p className="section-intro">{t(textKey)}</p>;
}
