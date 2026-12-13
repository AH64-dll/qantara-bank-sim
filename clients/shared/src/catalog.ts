import catalogV1 from "../../../design/i18n/catalog.v1.json" with { type: "json" };
import catalogV0 from "../../../design/i18n/catalog.v0.json" with { type: "json" };
import type { Locale } from "./money.js";

export type TranslationKey = keyof typeof catalogV1.locales.en;

export interface CatalogBundle {
  catalogVersion: string;
  schemaVersion: string;
  policy: string;
  chart: string;
  humanReviewRequired: boolean;
  reviewNotice: string;
  locales: {
    en: Record<string, string>;
    ar: Record<string, string>;
  };
}

export const REQUIRED_SAMPLE_COPY: ReadonlyArray<{
  key: TranslationKey;
  en: string;
  ar: string;
}> = [
  {
    key: "environment.simulated",
    en: "Simulation · No real funds",
    ar: "محاكاة · لا تُستخدم أموال حقيقية"
  },
  {
    key: "account.available",
    en: "Available balance",
    ar: "الرصيد المتاح"
  },
  {
    key: "payment.pending",
    en: "Awaiting approval",
    ar: "بانتظار الموافقة"
  },
  {
    key: "payment.review",
    en: "Review transfer",
    ar: "مراجعة التحويل"
  },
  {
    key: "payment.unknown",
    en: "Checking transfer status",
    ar: "جارٍ التحقق من حالة التحويل"
  },
  {
    key: "payment.selfApproval",
    en: "Another authorized person must approve this payment.",
    ar: "يجب أن يعتمد هذه الدفعة شخص آخر مخوّل بذلك."
  }
];

export const PRIMARY_CATALOG: CatalogBundle = catalogV1;
export const PREVIOUS_BASELINE_CATALOG: CatalogBundle = {
  ...catalogV0,
  locales: {
    en: { ...catalogV1.locales.en, ...catalogV0.locales.en },
    ar: { ...catalogV1.locales.ar, ...catalogV0.locales.ar }
  }
};

export interface CatalogValidationResult {
  valid: boolean;
  missingEnKeys: string[];
  missingArKeys: string[];
  mismatchedRequiredCopy: string[];
}

export function validateCatalog(candidate: unknown): CatalogValidationResult {
  const expectedKeys = Object.keys(catalogV1.locales.en);
  if (!candidate || typeof candidate !== "object") {
    return {
      valid: false,
      missingEnKeys: expectedKeys,
      missingArKeys: expectedKeys,
      mismatchedRequiredCopy: REQUIRED_SAMPLE_COPY.map((item) => item.key)
    };
  }
  const bundle = candidate as Partial<CatalogBundle>;
  const en = bundle.locales?.en ?? {};
  const ar = bundle.locales?.ar ?? {};

  const missingEnKeys = expectedKeys.filter(
    (key) => typeof en[key] !== "string" || en[key].trim().length === 0
  );
  const missingArKeys = expectedKeys.filter(
    (key) => typeof ar[key] !== "string" || ar[key].trim().length === 0
  );
  const mismatchedRequiredCopy = REQUIRED_SAMPLE_COPY.filter(
    (item) => en[item.key] !== item.en || ar[item.key] !== item.ar
  ).map((item) => item.key);

  return {
    valid:
      typeof bundle.catalogVersion === "string" &&
      bundle.catalogVersion.length > 0 &&
      missingEnKeys.length === 0 &&
      missingArKeys.length === 0 &&
      mismatchedRequiredCopy.length === 0,
    missingEnKeys,
    missingArKeys,
    mismatchedRequiredCopy
  };
}

export interface CatalogStoreState {
  active: CatalogBundle;
  previous: CatalogBundle;
  recoveredFromError: boolean;
  lastError: string | null;
}

export function createInitialCatalogStore(): CatalogStoreState {
  return {
    active: PRIMARY_CATALOG,
    previous: PREVIOUS_BASELINE_CATALOG,
    recoveredFromError: false,
    lastError: null
  };
}

export function applyCatalogUpdate(
  store: CatalogStoreState,
  candidate: unknown
): CatalogStoreState {
  const check = validateCatalog(candidate);
  if (!check.valid) {
    return {
      active: store.previous,
      previous: store.previous,
      recoveredFromError: true,
      lastError: `Catalog rejected (missing EN: ${check.missingEnKeys.length}, missing AR: ${check.missingArKeys.length}, required mismatches: ${check.mismatchedRequiredCopy.length}). Restored v${store.previous.catalogVersion}.`
    };
  }
  return {
    active: candidate as CatalogBundle,
    previous: store.active,
    recoveredFromError: false,
    lastError: null
  };
}

export function restorePreviousCatalog(store: CatalogStoreState): CatalogStoreState {
  return {
    active: store.previous,
    previous: store.previous,
    recoveredFromError: true,
    lastError: null
  };
}

export function translate(
  bundle: CatalogBundle,
  locale: Locale,
  key: TranslationKey
): string {
  const entry = bundle.locales[locale]?.[key];
  if (typeof entry === "string" && entry.length > 0) {
    return entry;
  }
  return PRIMARY_CATALOG.locales[locale][key] ?? key;
}

export function buildCorruptCatalogCandidate(): unknown {
  return {
    catalogVersion: "1.1.0-corrupt",
    schemaVersion: "1",
    policy: "ORG-1",
    chart: "EGP-1",
    humanReviewRequired: true,
    reviewNotice: "Corrupt candidate missing mandatory Arabic and simulation keys",
    locales: {
      en: {
        "environment.simulated": ""
      },
      ar: {}
    }
  };
}
