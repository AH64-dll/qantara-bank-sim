import catalog from "./catalog.json" with { type: "json" };
import type { Locale } from "../../shared/src/money.js";

export type ControllerKey = keyof typeof catalog.locales.en;

export const SCALE_PROFILES = {
  Small: { branches: 5, customers: 10_000, employees: 200 },
  Medium: { branches: 50, customers: 500_000, employees: 2_500 },
  "Egypt-Large": { branches: 500, customers: 10_000_000, employees: 20_000 }
} as const;

export type ScaleProfileKey = keyof typeof SCALE_PROFILES;

export function verifyCatalogParity(): { ok: boolean; missingInAr: string[]; missingInEn: string[] } {
  const en = Object.keys(catalog.locales.en);
  const ar = Object.keys(catalog.locales.ar);
  const enSet = new Set(en);
  const arSet = new Set(ar);
  const missingInAr = en.filter((k) => !arSet.has(k) || !(catalog.locales.ar as Record<string, string>)[k]?.trim());
  const missingInEn = ar.filter((k) => !enSet.has(k) || !(catalog.locales.en as Record<string, string>)[k]?.trim());
  return { ok: missingInAr.length === 0 && missingInEn.length === 0, missingInAr, missingInEn };
}

export function tController(locale: Locale, key: ControllerKey): string {
  const pack = catalog.locales[locale] as Record<string, string>;
  const fallback = catalog.locales.en as Record<string, string>;
  return pack[key] ?? fallback[key] ?? key;
}

export function estimateBytes(branches: number, customers: number): number {
  return Math.max(0, customers) * 2048 + Math.max(0, branches) * 4096;
}
