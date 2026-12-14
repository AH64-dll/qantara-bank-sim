import catalogData from "./p3catalog.json" with { type: "json" };
import type { Locale } from "../../../shared/src/money.js";

export type P3TranslationKey = keyof typeof catalogData.locales.en;

export interface P3Catalog {
  catalogVersion: string;
  policy: string;
  chart: string;
  locales: {
    en: Record<string, string>;
    ar: Record<string, string>;
  };
}

export const P3_CATALOG: P3Catalog = catalogData;

export function verifyCatalogParity(): { ok: boolean; missingInAr: string[]; missingInEn: string[] } {
  const enKeys = new Set(Object.keys(P3_CATALOG.locales.en));
  const arKeys = new Set(Object.keys(P3_CATALOG.locales.ar));
  const missingInAr = [...enKeys].filter((k) => !arKeys.has(k) || !P3_CATALOG.locales.ar[k]?.trim());
  const missingInEn = [...arKeys].filter((k) => !enKeys.has(k) || !P3_CATALOG.locales.en[k]?.trim());
  return {
    ok: missingInAr.length === 0 && missingInEn.length === 0,
    missingInAr,
    missingInEn
  };
}

export function p3Translate(locale: Locale, key: P3TranslationKey): string {
  return P3_CATALOG.locales[locale][key] ?? P3_CATALOG.locales.en[key] ?? key;
}

export function p3StatusLabel(locale: Locale, code: string): string {
  const candidate = `status.${code}`;
  if (candidate in P3_CATALOG.locales.en) {
    return P3_CATALOG.locales[locale][candidate] ?? P3_CATALOG.locales.en[candidate];
  }
  return code;
}

export function p3BoolLabel(locale: Locale, val: boolean): string {
  return p3Translate(locale, val ? "common.yes" : "common.no");
}
