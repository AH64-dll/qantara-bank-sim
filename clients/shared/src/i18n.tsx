import React, {
  createContext,
  useCallback,
  useContext,
  useEffect,
  useMemo,
  useRef,
  useState
} from "react";
import {
  applyCatalogUpdate,
  buildCorruptCatalogCandidate,
  createInitialCatalogStore,
  restorePreviousCatalog,
  translate,
  type CatalogStoreState,
  type TranslationKey
} from "./catalog.js";
import type { Locale } from "./money.js";

export type TextScale = "standard" | "large";

interface I18nContextValue {
  locale: Locale;
  dir: "ltr" | "rtl";
  textScale: TextScale;
  catalogStore: CatalogStoreState;
  announcement: string;
  setLocale: (next: Locale) => void;
  toggleLocale: () => void;
  setTextScale: (scale: TextScale) => void;
  injectCorruptCatalog: () => void;
  restoreCatalog: () => void;
  announce: (message: string) => void;
  t: (key: TranslationKey) => string;
}

const I18nContext = createContext<I18nContextValue | null>(null);

function getInitialLocale(): Locale {
  if (typeof window === "undefined") return "en";
  const params = new URLSearchParams(window.location.search);
  return params.get("lang") === "ar" ? "ar" : "en";
}

function getInitialTextScale(): TextScale {
  if (typeof window === "undefined") return "standard";
  const params = new URLSearchParams(window.location.search);
  return params.get("scale") === "large" ? "large" : "standard";
}

export function I18nProvider({ children }: { children: React.ReactNode }) {
  const [locale, setLocaleState] = useState<Locale>(getInitialLocale);
  const [textScale, setTextScaleState] = useState<TextScale>(getInitialTextScale);
  const [catalogStore, setCatalogStore] = useState<CatalogStoreState>(
    createInitialCatalogStore
  );
  const [announcement, setAnnouncement] = useState<string>("");
  const lastFocusedRef = useRef<HTMLElement | null>(null);

  const dir: "ltr" | "rtl" = locale === "ar" ? "rtl" : "ltr";

  useEffect(() => {
    document.documentElement.lang = locale === "ar" ? "ar-EG" : "en";
    document.documentElement.dir = dir;
    document.documentElement.dataset.textScale = textScale;
  }, [locale, dir, textScale]);

  const setLocale = useCallback(
    (next: Locale) => {
      if (next === locale) return;
      const activeEl =
        document.activeElement instanceof HTMLElement ? document.activeElement : null;
      lastFocusedRef.current = activeEl;

      setLocaleState(next);
      setAnnouncement(
        translate(catalogStore.active, next, "announce.localeChanged")
      );

      // Explicitly preserve focus on the active element across direction switch
      queueMicrotask(() => {
        const target = lastFocusedRef.current;
        if (target && document.contains(target) && document.activeElement !== target) {
          target.focus({ preventScroll: true });
        }
      });
    },
    [locale, catalogStore.active]
  );

  const toggleLocale = useCallback(() => {
    setLocale(locale === "en" ? "ar" : "en");
  }, [locale, setLocale]);

  // Alt+L keyboard shortcut lets a reviewer switch locale while focus remains inside an input
  useEffect(() => {
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.altKey && !event.ctrlKey && !event.metaKey && !event.repeat && (event.code === "KeyL" || event.key.toLowerCase() === "l")) {
        event.preventDefault();
        toggleLocale();
      }
    };
    window.addEventListener("keydown", onKeyDown);
    return () => window.removeEventListener("keydown", onKeyDown);
  }, [toggleLocale]);

  const setTextScale = useCallback((scale: TextScale) => {
    setTextScaleState(scale);
  }, []);

  const injectCorruptCatalog = useCallback(() => {
    const updated = applyCatalogUpdate(catalogStore, buildCorruptCatalogCandidate());
    setCatalogStore(updated);
    setAnnouncement(translate(updated.active, locale, "c02.catalogRejected"));
  }, [locale, catalogStore]);

  const restoreCatalog = useCallback(() => {
    const restored = restorePreviousCatalog(catalogStore);
    setCatalogStore(restored);
    setAnnouncement(translate(restored.active, locale, "announce.catalogRecovered"));
  }, [locale, catalogStore]);

  const announce = useCallback((message: string) => {
    setAnnouncement(message);
  }, []);

  const t = useCallback(
    (key: TranslationKey) => translate(catalogStore.active, locale, key),
    [catalogStore.active, locale]
  );

  const value = useMemo<I18nContextValue>(
    () => ({
      locale,
      dir,
      textScale,
      catalogStore,
      announcement,
      setLocale,
      toggleLocale,
      setTextScale,
      injectCorruptCatalog,
      restoreCatalog,
      announce,
      t
    }),
    [
      locale,
      dir,
      textScale,
      catalogStore,
      announcement,
      setLocale,
      toggleLocale,
      setTextScale,
      injectCorruptCatalog,
      restoreCatalog,
      announce,
      t
    ]
  );

  return (
    <I18nContext.Provider value={value}>
      {children}
      <div
        role="status"
        aria-live="polite"
        aria-atomic="true"
        className="sr-only"
        data-testid="live-announcer"
      >
        {announcement}
      </div>
    </I18nContext.Provider>
  );
}

export function useI18n(): I18nContextValue {
  const ctx = useContext(I18nContext);
  if (!ctx) {
    throw new Error("useI18n must be used inside I18nProvider");
  }
  return ctx;
}
