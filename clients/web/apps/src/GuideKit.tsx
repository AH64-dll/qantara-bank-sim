import { useP3 } from "./P3Context.js";
import type { P3TranslationKey } from "./p3i18n.js";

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
  const { t } = useP3();
  return (
    <section className="guide-banner no-print" aria-label={t(titleKey)} data-testid={testId}>
      <div className="guide-banner__head">
        <h2 className="guide-banner__title">{t(titleKey)}</h2>
        <span className="guide-banner__badge">{t("guide.officialBadge")}</span>
      </div>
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
