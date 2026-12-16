import catalog from "./catalog.json" with { type: "json" };
import type { Locale } from "../../shared/src/money.js";

export type OversightKey = keyof typeof catalog.locales.en;

export function verifyCatalogParity(): { ok: boolean; missingInAr: string[]; missingInEn: string[] } {
  const en = Object.keys(catalog.locales.en);
  const ar = Object.keys(catalog.locales.ar);
  const enSet = new Set(en);
  const arSet = new Set(ar);
  const missingInAr = en.filter((k) => !arSet.has(k) || !(catalog.locales.ar as Record<string, string>)[k]?.trim());
  const missingInEn = ar.filter((k) => !enSet.has(k) || !(catalog.locales.en as Record<string, string>)[k]?.trim());
  return { ok: missingInAr.length === 0 && missingInEn.length === 0, missingInAr, missingInEn };
}

export function tOversight(locale: Locale, key: OversightKey): string {
  const pack = catalog.locales[locale] as Record<string, string>;
  const fallback = catalog.locales.en as Record<string, string>;
  return pack[key] ?? fallback[key] ?? key;
}

export function formatPiastresEgp(raw: string | undefined | null, locale: Locale): string {
  const val = BigInt((raw ?? "0").replace(/[^0-9-]/g, "") || "0");
  const neg = val < 0n;
  const abs = neg ? -val : val;
  const whole = abs / 100n;
  const frac = (abs % 100n).toString().padStart(2, "0");
  const formatted = `${neg ? "-" : ""}${whole.toLocaleString("en-US")}.${frac} ${locale === "ar" ? "ج.م" : "EGP"}`;
  return formatted;
}
