import React, { createContext, useCallback, useContext, useEffect, useMemo, useRef, useState } from "react";
import type { Locale } from "@shared/money.js";
import { p3Translate, type P3TranslationKey } from "./p3i18n.js";
import { p3Api, type ActorSession, type SnapshotOverview } from "./p3api.js";

export type TextScale = "standard" | "large";

interface P3ContextValue {
  locale: Locale;
  dir: "ltr" | "rtl";
  textScale: TextScale;
  announcement: string;
  session: ActorSession | null;
  overview: SnapshotOverview | null;
  authError: string | null;
  setLocale: (next: Locale) => void;
  toggleLocale: () => void;
  setTextScale: (scale: TextScale) => void;
  announce: (msg: string) => void;
  t: (key: P3TranslationKey) => string;
  refreshState: () => Promise<void>;
  signInAs: (actorId: string) => Promise<void>;
  signOut: () => Promise<void>;
}

const P3Context = createContext<P3ContextValue | null>(null);

function initialLocale(): Locale {
  if (typeof window === "undefined") return "en";
  return new URLSearchParams(window.location.search).get("lang") === "ar" ? "ar" : "en";
}

function initialTextScale(): TextScale {
  if (typeof window === "undefined") return "standard";
  return new URLSearchParams(window.location.search).get("scale") === "large" ? "large" : "standard";
}

export function P3Provider({ children }: { children: React.ReactNode }) {
  const [locale, setLocaleState] = useState<Locale>(initialLocale);
  const [textScale, setTextScaleState] = useState<TextScale>(initialTextScale);
  const [announcement, setAnnouncement] = useState<string>("");
  const [session, setSession] = useState<ActorSession | null>(null);
  const [overview, setOverview] = useState<SnapshotOverview | null>(null);
  const [authError, setAuthError] = useState<string | null>(null);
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
      const activeEl = document.activeElement instanceof HTMLElement ? document.activeElement : null;
      lastFocusedRef.current = activeEl;
      setLocaleState(next);
      setAnnouncement(
        next === "ar"
          ? "تم تبديل لغة الواجهة إلى العربية مع الحفاظ على المرجع والمبلغ والتركيز."
          : "Interface switched to English. Focus, amount, and instruction reference preserved."
      );
      queueMicrotask(() => {
        const target = lastFocusedRef.current;
        if (target && document.contains(target) && document.activeElement !== target) {
          target.focus({ preventScroll: true });
        }
      });
    },
    [locale]
  );

  const toggleLocale = useCallback(() => {
    setLocale(locale === "en" ? "ar" : "en");
  }, [locale, setLocale]);

  useEffect(() => {
    const onKeyDown = (event: KeyboardEvent) => {
      if (
        event.altKey &&
        !event.ctrlKey &&
        !event.metaKey &&
        !event.repeat &&
        (event.code === "KeyL" || event.key.toLowerCase() === "l")
      ) {
        event.preventDefault();
        toggleLocale();
      }
    };
    window.addEventListener("keydown", onKeyDown);
    return () => window.removeEventListener("keydown", onKeyDown);
  }, [toggleLocale]);

  const refreshState = useCallback(async () => {
    const [meRes, stateRes] = await Promise.all([p3Api.getMe(), p3Api.getState()]);
    if (meRes.ok && meRes.data) {
      setSession(meRes.data.session);
    } else {
      setSession(null);
    }
    if (stateRes.ok && stateRes.data) {
      setOverview(stateRes.data);
    }
  }, []);

  useEffect(() => {
    void refreshState();
  }, [refreshState]);

  const signInAs = useCallback(
    async (actorId: string) => {
      setAuthError(null);
      const res = await p3Api.login(actorId);
      if (res.ok && res.data) {
        setSession(res.data.session);
        await refreshState();
      } else {
        setAuthError(locale === "ar" ? (res.error?.messageAr ?? "فشل تسجيل الدخول") : (res.error?.messageEn ?? "Sign-in failed"));
      }
    },
    [locale, refreshState]
  );

  const signOut = useCallback(async () => {
    await p3Api.logout();
    setSession(null);
    setAuthError(null);
    await refreshState();
  }, [refreshState]);

  const t = useCallback((key: P3TranslationKey) => p3Translate(locale, key), [locale]);

  const value = useMemo<P3ContextValue>(
    () => ({
      locale,
      dir,
      textScale,
      announcement,
      session,
      overview,
      authError,
      setLocale,
      toggleLocale,
      setTextScale: setTextScaleState,
      announce: setAnnouncement,
      t,
      refreshState,
      signInAs,
      signOut
    }),
    [locale, dir, textScale, announcement, session, overview, authError, setLocale, toggleLocale, t, refreshState, signInAs, signOut]
  );

  return (
    <P3Context.Provider value={value}>
      {children}
      <div role="status" aria-live="polite" aria-atomic="true" className="sr-only" data-testid="live-announcer">
        {announcement}
      </div>
    </P3Context.Provider>
  );
}

export function useP3(): P3ContextValue {
  const ctx = useContext(P3Context);
  if (!ctx) throw new Error("useP3 must be used within P3Provider");
  return ctx;
}
