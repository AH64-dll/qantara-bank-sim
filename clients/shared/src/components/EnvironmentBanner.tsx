import { useI18n } from "../i18n.js";
import { BidiText } from "./BidiText.js";
import { Icon } from "./Icons.js";

export function EnvironmentBanner() {
  const { locale, textScale, catalogStore, toggleLocale, setTextScale, t } = useI18n();

  return (
    <aside
      className="env-banner"
      aria-label={t("environment.simulated")}
      data-testid="environment-banner"
    >
      <div className="env-banner__inner">
        <div className="env-banner__identity">
          <span className="env-banner__pill" data-testid="simulation-label">
            <Icon name="simulation-flask" size={15} />
            <span>{t("environment.simulated")}</span>
          </span>
          <span className="env-banner__env-name" data-testid="environment-name">
            <BidiText mono>{t("environment.name")}</BidiText>
          </span>
          <span style={{ fontSize: "0.8125rem", fontWeight: 600 }}>
            {t("controls.catalogVersion")}:{" "}
            <BidiText mono>v{catalogStore.active.catalogVersion}</BidiText>
          </span>
        </div>

        <div className="env-banner__controls no-print">
          <button
            type="button"
            className="btn btn--sm"
            onClick={() => setTextScale(textScale === "standard" ? "large" : "standard")}
            aria-pressed={textScale === "large"}
            data-testid="text-scale-toggle"
          >
            {textScale === "large"
              ? t("controls.textSizeStandard")
              : t("controls.textSizeLarge")}
          </button>

          <button
            type="button"
            className="btn btn--sm btn--primary"
            onMouseDown={(event) => {
              if (document.activeElement?.matches("input, textarea, [contenteditable=true]")) {
                event.preventDefault();
              }
            }}
            onClick={toggleLocale}
            aria-label={t("controls.languageLabel")}
            data-testid="locale-toggle"
          >
            {locale === "en"
              ? t("controls.switchToArabic")
              : t("controls.switchToEnglish")}
          </button>
        </div>
      </div>
    </aside>
  );
}
