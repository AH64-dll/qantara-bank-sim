import React from "react";
import { useI18n } from "../i18n.js";
import { formatPiastres } from "../money.js";

export function BidiText({
  children,
  dir = "ltr",
  mono = false,
  className = ""
}: {
  children: React.ReactNode;
  dir?: "ltr" | "rtl" | "auto";
  mono?: boolean;
  className?: string;
}) {
  const classes = ["bidi-iso", mono ? "mono" : "", className]
    .filter(Boolean)
    .join(" ");
  return (
    <bdi dir={dir} className={classes}>
      {children}
    </bdi>
  );
}

export function MoneyText({
  piastres,
  mono = false
}: {
  piastres: string | bigint;
  mono?: boolean;
}) {
  const { locale, t } = useI18n();
  const numeric = formatPiastres(piastres, locale, { showCurrency: false });
  return (
    <span className={`money-text ${mono ? "mono" : ""}`}>
      <bdi dir="ltr" className="bidi-iso">
        {numeric}
      </bdi>{" "}
      <span className="money-text__currency">{t("account.currencyCode")}</span>
    </span>
  );
}
