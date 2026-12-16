import { useState } from "react";
import { I18nProvider, useI18n } from "./i18n.js";
import { createInitialPayrollReviewState, type PayrollReviewState } from "./journeyState.js";
import { EnvironmentBanner } from "./components/EnvironmentBanner.js";
import { C02PayrollAndS02Review } from "./journeys/C02PayrollAndS02Review.js";
import { DesignSystemGallery } from "./journeys/DesignSystemGallery.js";
import { E12FinanceReconciliation } from "./journeys/E12FinanceReconciliation.js";
import { S01EntryWorkspace } from "./journeys/S01EntryWorkspace.js";
import { S03InboxKiosk } from "./journeys/S03InboxKiosk.js";
import { T01TellerWorkstation } from "./journeys/T01TellerWorkstation.js";
import type { TranslationKey } from "./catalog.js";

export type JourneyId = "s01" | "c02" | "s03" | "t01" | "e12" | "gallery";

const VALID_JOURNEYS: ReadonlySet<string> = new Set([
  "s01",
  "c02",
  "s03",
  "t01",
  "e12",
  "gallery"
]);

function getInitialJourney(): JourneyId {
  if (typeof window === "undefined") return "c02";
  const params = new URLSearchParams(window.location.search);
  const view = params.get("view");
  if (view && VALID_JOURNEYS.has(view)) {
    return view as JourneyId;
  }
  return "c02";
}

const NAV_ITEMS: ReadonlyArray<{ id: JourneyId; key: TranslationKey }> = [
  { id: "s01", key: "nav.s01" },
  { id: "c02", key: "nav.c02" },
  { id: "s03", key: "nav.s03" },
  { id: "t01", key: "nav.t01" },
  { id: "e12", key: "nav.e12" },
  { id: "gallery", key: "nav.gallery" }
];

function Shell() {
  const { t } = useI18n();
  const [activeJourney, setActiveJourney] = useState<JourneyId>(getInitialJourney);
  const [payrollReview, setPayrollReview] = useState<PayrollReviewState>(
    createInitialPayrollReviewState
  );

  return (
    <>
      <a href="#main-content" className="skip-link">
        {t("controls.skipToMain")}
      </a>

      <EnvironmentBanner />

      <header className="app-header">
        <div className="app-header__inner">
          <div className="brand-mark">
            <div className="brand-mark__emblem" aria-hidden="true">
              <svg width="26" height="26" viewBox="0 0 32 32" fill="none">
                <rect x="3" y="25" width="26" height="3" rx="1.5" fill="#C5933A" />
                <path d="M5 23V16C5 9.925 9.925 5 16 5C22.075 5 27 9.925 27 16V23" stroke="#E5C787" strokeWidth="2.6" strokeLinecap="round" />
                <path d="M10.5 23V16.5C10.5 13.462 12.962 11 16 11C19.038 11 21.5 13.462 21.5 16.5V23" stroke="#C5933A" strokeWidth="2.2" strokeLinecap="round" />
                <circle cx="16" cy="7.5" r="1.8" fill="#FBF4E4" />
              </svg>
            </div>
            <div>
              <div className="brand-mark__title" data-testid="brand-name">
                {t("brand.name")}
              </div>
              <p className="brand-mark__subtitle">{t("brand.subtitle")}</p>
            </div>
          </div>
          <div className="app-header__meta">
            {t("environment.policyBadge")}
          </div>
        </div>
      </header>

      <nav className="shell-nav no-print" aria-label={t("nav.label")}>
        <ul className="shell-nav__list">
          {NAV_ITEMS.map((item) => (
            <li key={item.id}>
              <button
                type="button"
                className="shell-nav__btn"
                aria-current={activeJourney === item.id ? "page" : undefined}
                onClick={() => setActiveJourney(item.id)}
                data-testid={`nav-${item.id}`}
              >
                {t(item.key)}
              </button>
            </li>
          ))}
        </ul>
      </nav>

      <main id="main-content" className="app-main" tabIndex={-1}>
        {activeJourney === "s01" && <S01EntryWorkspace onNavigate={setActiveJourney} />}
        {activeJourney === "c02" && (
          <C02PayrollAndS02Review review={payrollReview} setReview={setPayrollReview} />
        )}
        {activeJourney === "s03" && <S03InboxKiosk />}
        {activeJourney === "t01" && <T01TellerWorkstation />}
        {activeJourney === "e12" && <E12FinanceReconciliation />}
        {activeJourney === "gallery" && <DesignSystemGallery />}
      </main>
    </>
  );
}

export function App() {
  return (
    <I18nProvider>
      <Shell />
    </I18nProvider>
  );
}

export default App;
