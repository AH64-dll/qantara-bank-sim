import { useId } from "react";
import { useI18n } from "../i18n.js";
import {
  normalizeEgpInput,
  type MoneyErrorCode,
  type MoneyNormalizationResult,
  type NormalizeOptions
} from "../money.js";
import type { TranslationKey } from "../catalog.js";
import { BidiText } from "./BidiText.js";
import { Icon } from "./Icons.js";

const ERROR_KEYS: Record<MoneyErrorCode, TranslationKey> = {
  empty: "amount.err.empty",
  ambiguousSeparator: "amount.err.ambiguousSeparator",
  mixedScript: "amount.err.mixedScript",
  tooManyDecimals: "amount.err.tooManyDecimals",
  nonPositive: "amount.err.nonPositive",
  invalidCharacters: "amount.err.invalidCharacters",
  overflow: "amount.err.overflow"
};

export function AmountField({
  id,
  label,
  value,
  onChange,
  options,
  testId = "amount-input"
}: {
  id?: string;
  label?: string;
  value: string;
  onChange: (nextValue: string, result: MoneyNormalizationResult) => void;
  options?: NormalizeOptions;
  testId?: string;
}) {
  const autoId = useId();
  const inputId = id ?? autoId;
  const helperId = `${inputId}-helper`;
  const errorId = `${inputId}-error`;
  const { locale, t } = useI18n();

  const result = normalizeEgpInput(value, options);

  return (
    <div className="field">
      <label className="field__label" htmlFor={inputId}>
        {label ?? t("amount.label")}
      </label>

      <div
        className={`field__input-wrap ${!result.ok ? "field__input-wrap--error" : ""}`}
      >
        <span className="field__currency" aria-hidden="true">
          <BidiText>{t("account.currencyCode")}</BidiText>
        </span>
        <input
          id={inputId}
          type="text"
          dir="ltr"
          inputMode="decimal"
          autoComplete="off"
          className="field__input"
          value={value}
          placeholder={t("amount.placeholder")}
          aria-invalid={!result.ok}
          aria-describedby={result.ok ? helperId : `${errorId} ${helperId}`}
          data-testid={testId}
          onChange={(e) => {
            const next = e.target.value;
            onChange(next, normalizeEgpInput(next, options));
          }}
        />
      </div>

      <p id={helperId} className="field__helper">
        {t("amount.helper")}
      </p>

      {result.ok ? (
        <div
          className="field__normalized"
          data-testid={`${testId}-normalized`}
          data-piastres={result.piastres}
        >
          <Icon name="check-circle" size={16} />
          <span>{t("amount.normalizedLabel")}:</span>
          <BidiText mono>
            <strong>{result.piastres}</strong>
          </BidiText>
          <span>{t("amount.piastresUnit")}</span>
          <span>·</span>
          <BidiText>
            {locale === "ar" ? result.canonicalDisplayAr : result.canonicalDisplayEn}
          </BidiText>
        </div>
      ) : (
        <div
          id={errorId}
          role="alert"
          className="field__error"
          data-testid={`${testId}-error`}
          data-error-code={result.errorCode}
        >
          <Icon name="x-octagon" size={16} />
          <span>{t(ERROR_KEYS[result.errorCode])}</span>
        </div>
      )}
    </div>
  );
}
