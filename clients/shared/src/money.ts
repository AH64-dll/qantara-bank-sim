import { MAX_PIASTRE_INT64, type Money } from "./contracts.js";

export type Locale = "en" | "ar";

export type MoneyErrorCode =
  | "empty"
  | "ambiguousSeparator"
  | "mixedScript"
  | "tooManyDecimals"
  | "nonPositive"
  | "invalidCharacters"
  | "overflow";

export type MoneyNormalizationSuccess = {
  ok: true;
  piastres: string;
  piastresBigInt: bigint;
  money: Money | null;
  script: "western" | "arabic-indic";
  canonicalDisplayEn: string;
  canonicalDisplayAr: string;
};

export type MoneyNormalizationFailure = {
  ok: false;
  errorCode: MoneyErrorCode;
};

export type MoneyNormalizationResult =
  | MoneyNormalizationSuccess
  | MoneyNormalizationFailure;

export interface NormalizeOptions {
  allowNegative?: boolean;
  allowZero?: boolean;
}

const ARABIC_DIGITS = "٠١٢٣٤٥٦٧٨٩";
const WESTERN_DIGIT_RE = /[0-9]/;
const ARABIC_DIGIT_RE = /[٠-٩]/;
const WESTERN_SEP_RE = /[,.]/;
const ARABIC_SEP_RE = /[٬٫]/;
const EDGE_TRIM_RE = /^[\s\u00A0\u200E\u200F\u061C]+|[\s\u00A0\u200E\u200F\u061C]+$/g;

function arabicToWesternDigits(input: string): string {
  let out = "";
  for (const ch of input) {
    const idx = ARABIC_DIGITS.indexOf(ch);
    out += idx >= 0 ? String(idx) : ch;
  }
  return out;
}

function westernToArabicDigits(input: string): string {
  let out = "";
  for (const ch of input) {
    const code = ch.charCodeAt(0);
    if (code >= 48 && code <= 57) {
      out += ARABIC_DIGITS[code - 48];
    } else {
      out += ch;
    }
  }
  return out;
}

function groupThousands(digits: string, separator: string): string {
  let result = "";
  let count = 0;
  for (let i = digits.length - 1; i >= 0; i -= 1) {
    if (count > 0 && count % 3 === 0) {
      result = separator + result;
    }
    result = digits[i] + result;
    count += 1;
  }
  return result;
}

export function formatPiastres(
  piastresInput: string | bigint,
  locale: Locale,
  options: { showCurrency?: boolean; arabicDigits?: boolean } = {}
): string {
  const showCurrency = options.showCurrency ?? true;
  const arabicDigits = options.arabicDigits ?? locale === "ar";
  const value = typeof piastresInput === "bigint" ? piastresInput : BigInt(piastresInput);
  const isNegative = value < 0n;
  const abs = isNegative ? -value : value;
  const pounds = (abs / 100n).toString();
  const rem = (abs % 100n).toString().padStart(2, "0");

  const thousandsSep = arabicDigits ? "٬" : ",";
  const decimalSep = arabicDigits ? "٫" : ".";
  const formattedWhole = groupThousands(
    arabicDigits ? westernToArabicDigits(pounds) : pounds,
    thousandsSep
  );
  const formattedFrac = arabicDigits ? westernToArabicDigits(rem) : rem;
  const signPrefix = isNegative ? "-" : "";
  const numeric = `${signPrefix}${formattedWhole}${decimalSep}${formattedFrac}`;

  if (!showCurrency) {
    return numeric;
  }
  return locale === "ar" ? `${numeric} ج.م` : `${numeric} EGP`;
}

export function sumPiastres(values: ReadonlyArray<string | bigint>): bigint {
  let total = 0n;
  for (const item of values) {
    total += typeof item === "bigint" ? item : BigInt(item);
  }
  return total;
}

export function normalizeEgpInput(
  raw: string,
  options: NormalizeOptions = {}
): MoneyNormalizationResult {
  const allowNegative = options.allowNegative ?? false;
  const allowZero = options.allowZero ?? false;

  const trimmed = raw.replace(EDGE_TRIM_RE, "");
  if (trimmed.length === 0) {
    return { ok: false, errorCode: "empty" };
  }

  let body = trimmed;
  let isNegative = false;
  if (body.startsWith("-") || body.startsWith("−")) {
    isNegative = true;
    body = body.slice(1);
    if (body.length === 0) {
      return { ok: false, errorCode: "invalidCharacters" };
    }
  } else if (body.startsWith("+")) {
    return { ok: false, errorCode: "invalidCharacters" };
  }

  const hasWesternDigit = WESTERN_DIGIT_RE.test(body);
  const hasArabicDigit = ARABIC_DIGIT_RE.test(body);
  const hasWesternSep = WESTERN_SEP_RE.test(body);
  const hasArabicSep = ARABIC_SEP_RE.test(body);

  if (hasWesternDigit && hasArabicDigit) {
    return { ok: false, errorCode: "mixedScript" };
  }
  if (hasWesternSep && hasArabicSep) {
    return { ok: false, errorCode: "mixedScript" };
  }
  if (!hasWesternDigit && !hasArabicDigit) {
    return { ok: false, errorCode: "invalidCharacters" };
  }

  const script: "western" | "arabic-indic" = hasArabicDigit ? "arabic-indic" : "western";
  if (script === "arabic-indic" && hasWesternSep) {
    return { ok: false, errorCode: "mixedScript" };
  }
  if (script === "western" && hasArabicSep) {
    return { ok: false, errorCode: "mixedScript" };
  }

  const allowedPattern =
    script === "arabic-indic" ? /^[٠-٩٬٫]+$/ : /^[0-9,.]+$/;
  if (!allowedPattern.test(body)) {
    return { ok: false, errorCode: "invalidCharacters" };
  }

  const thousandsSep = script === "arabic-indic" ? "٬" : ",";
  const decimalSep = script === "arabic-indic" ? "٫" : ".";

  const decimalParts = body.split(decimalSep);
  if (decimalParts.length > 2) {
    return { ok: false, errorCode: "ambiguousSeparator" };
  }

  const integerRaw = decimalParts[0];
  const fractionRaw = decimalParts.length === 2 ? decimalParts[1] : null;

  if (integerRaw.length === 0) {
    return { ok: false, errorCode: "ambiguousSeparator" };
  }

  if (fractionRaw !== null) {
    if (fractionRaw.includes(thousandsSep)) {
      return { ok: false, errorCode: "ambiguousSeparator" };
    }
    if (fractionRaw.length === 0) {
      return { ok: false, errorCode: "ambiguousSeparator" };
    }
    if (fractionRaw.length > 2) {
      return { ok: false, errorCode: "tooManyDecimals" };
    }
  }

  if (integerRaw.includes(thousandsSep)) {
    const groups = integerRaw.split(thousandsSep);
    if (/^[0٠]/.test(groups[0]) || groups[0].length < 1 || groups[0].length > 3) {
      return { ok: false, errorCode: "ambiguousSeparator" };
    }
    for (let i = 1; i < groups.length; i += 1) {
      if (groups[i].length !== 3) {
        return { ok: false, errorCode: "ambiguousSeparator" };
      }
    }
  }

  const cleanInteger = arabicToWesternDigits(integerRaw.replaceAll(thousandsSep, ""));
  const cleanFraction =
    fractionRaw === null
      ? "00"
      : arabicToWesternDigits(fractionRaw).padEnd(2, "0");

  const magnitude = BigInt(cleanInteger) * 100n + BigInt(cleanFraction);
  if (magnitude > MAX_PIASTRE_INT64) {
    return { ok: false, errorCode: "overflow" };
  }

  if (isNegative && !allowNegative) {
    return { ok: false, errorCode: "nonPositive" };
  }
  if (magnitude === 0n && !allowZero) {
    return { ok: false, errorCode: "nonPositive" };
  }

  const signed = isNegative && magnitude > 0n ? -magnitude : magnitude;
  const piastres = signed.toString();
  const money: Money | null =
    signed > 0n ? { currency: "EGP", piastres } : null;

  return {
    ok: true,
    piastres,
    piastresBigInt: signed,
    money,
    script,
    canonicalDisplayEn: formatPiastres(signed, "en", { showCurrency: true, arabicDigits: false }),
    canonicalDisplayAr: formatPiastres(signed, "ar", { showCurrency: true, arabicDigits: true })
  };
}
