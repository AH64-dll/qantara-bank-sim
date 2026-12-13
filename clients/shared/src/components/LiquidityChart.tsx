import { useI18n } from "../i18n.js";
import { MoneyText } from "./BidiText.js";

export interface ChartPoint {
  hourCairo: string;
  branchACashPiastres: string;
  branchBCashPiastres: string;
  settledVolumePiastres: string;
}

export function LiquidityChart({
  series,
  testId = "tablet-liquidity-chart"
}: {
  series: ReadonlyArray<ChartPoint>;
  testId?: string;
}) {
  const { locale, t } = useI18n();
  const maxVal = 2000000; // 20,000.00 EGP in piastres
  const chartW = 720;
  const chartH = 260;
  const padL = 78;
  const padR = 24;
  const padT = 26;
  const padB = 44;
  const plotW = chartW - padL - padR;
  const plotH = chartH - padT - padB;
  const slotW = plotW / Math.max(series.length, 1);

  const yPos = (piastresStr: string) => {
    const val = Number(piastresStr);
    return padT + plotH - (val / maxVal) * plotH;
  };

  const linePath = series
    .map((pt, idx) => {
      const x = padL + idx * slotW + slotW / 2;
      const y = yPos(pt.settledVolumePiastres);
      return `${idx === 0 ? "M" : "L"} ${x.toFixed(1)} ${y.toFixed(1)}`;
    })
    .join(" ");

  return (
    <section className="card" aria-labelledby="liquidity-chart-title" data-testid={testId}>
      <div className="card__header">
        <div>
          <h2 id="liquidity-chart-title" className="card__title">
            {t("e12.chartTitle")}
          </h2>
          <p style={{ margin: 0, fontSize: "0.8125rem", color: "var(--ink-muted)" }}>
            {t("e12.chartSubtitle")}
          </p>
        </div>
      </div>

      {/* Accessible legend with distinct patterns + shapes (never color alone) */}
      <div className="cluster" style={{ marginBlockEnd: "var(--space-3)", fontSize: "0.8125rem" }}>
        <span className="cluster">
          <svg width="16" height="12" aria-hidden="true">
            <rect width="16" height="12" fill="#0D4A52" rx="2" />
          </svg>
          <span>{locale === "ar" ? "نقدية فرع أ (شريط مصمت)" : "Branch A cash (solid bar)"}</span>
        </span>
        <span className="cluster">
          <svg width="16" height="12" aria-hidden="true">
            <defs>
              <pattern id="legend-hatch" width="4" height="4" patternUnits="userSpaceOnUse" patternTransform="rotate(45)">
                <line x1="0" y1="0" x2="0" y2="4" stroke="#9A5B13" strokeWidth="2" />
              </pattern>
            </defs>
            <rect width="16" height="12" fill="#FDF3E3" stroke="#9A5B13" strokeWidth="1.5" rx="2" />
            <rect width="16" height="12" fill="url(#legend-hatch)" rx="2" />
          </svg>
          <span>{locale === "ar" ? "نقدية فرع ب (شريط مخطط)" : "Branch B cash (hatched bar)"}</span>
        </span>
        <span className="cluster">
          <svg width="20" height="12" aria-hidden="true">
            <line x1="0" y1="6" x2="20" y2="6" stroke="#1E3A8A" strokeWidth="2.5" strokeDasharray="4 2" />
            <circle cx="10" cy="6" r="3.5" fill="#FFFFFF" stroke="#1E3A8A" strokeWidth="2" />
          </svg>
          <span>
            {locale === "ar"
              ? "حجم التسوية التراكمي (خط متقطع + دائرة)"
              : "Cumulative settled volume (dashed line + circle)"}
          </span>
        </span>
      </div>

      {/* Chart keeps explicit LTR time axis per DESIGN_SYSTEM.md ("Keep time axes and numeric meaning explicit") */}
      <div dir="ltr" style={{ width: "100%", overflowX: "auto" }}>
        <svg
          viewBox={`0 0 ${chartW} ${chartH}`}
          role="img"
          aria-label={t("e12.chartTitle")}
          style={{ width: "100%", height: "auto", minWidth: "520px", display: "block" }}
        >
          <defs>
            <pattern
              id="branchB-hatch"
              width="6"
              height="6"
              patternUnits="userSpaceOnUse"
              patternTransform="rotate(45)"
            >
              <rect width="6" height="6" fill="#FDF3E3" />
              <line x1="0" y1="0" x2="0" y2="6" stroke="#9A5B13" strokeWidth="2.2" />
            </pattern>
          </defs>

          {[0, 500000, 1000000, 1500000, 2000000].map((tick) => {
            const y = yPos(String(tick));
            return (
              <g key={tick}>
                <line
                  x1={padL}
                  y1={y}
                  x2={chartW - padR}
                  y2={y}
                  stroke="#D8D2C5"
                  strokeDasharray={tick === 0 ? undefined : "3 3"}
                />
                <text
                  x={padL - 8}
                  y={y + 4}
                  textAnchor="end"
                  fontSize="11"
                  fill="#334A50"
                  fontFamily="var(--font-mono)"
                >
                  {(tick / 100).toLocaleString("en-US")}
                </text>
              </g>
            );
          })}

          <text
            x={16}
            y={padT - 8}
            fontSize="11"
            fontWeight="700"
            fill="#102125"
            fontFamily="var(--font-mono)"
          >
            {locale === "ar" ? "ج.م" : "EGP"}
          </text>

          {series.map((pt, idx) => {
            const cx = padL + idx * slotW + slotW / 2;
            const yA = yPos(pt.branchACashPiastres);
            const hA = padT + plotH - yA;
            const yB = yPos(pt.branchBCashPiastres);
            const hB = padT + plotH - yB;
            return (
              <g key={pt.hourCairo}>
                <rect
                  x={cx - 26}
                  y={yA}
                  width={24}
                  height={Math.max(hA, 0)}
                  fill="#0D4A52"
                  rx="2"
                />
                <rect
                  x={cx + 2}
                  y={yB}
                  width={24}
                  height={Math.max(hB, 0)}
                  fill="url(#branchB-hatch)"
                  stroke="#9A5B13"
                  strokeWidth="1.5"
                  rx="2"
                />
                <text
                  x={cx}
                  y={chartH - 18}
                  textAnchor="middle"
                  fontSize="11"
                  fontWeight="700"
                  fill="#102125"
                  fontFamily="var(--font-mono)"
                >
                  {pt.hourCairo}
                </text>
                <text
                  x={cx}
                  y={chartH - 5}
                  textAnchor="middle"
                  fontSize="9.5"
                  fill="#4F656B"
                >
                  {locale === "ar" ? "القاهرة" : "Cairo"}
                </text>
              </g>
            );
          })}

          <path
            d={linePath}
            fill="none"
            stroke="#1E3A8A"
            strokeWidth="2.5"
            strokeDasharray="6 3"
          />

          {series.map((pt, idx) => {
            const cx = padL + idx * slotW + slotW / 2;
            const cy = yPos(pt.settledVolumePiastres);
            return (
              <g key={`${pt.hourCairo}-dot`}>
                <circle
                  cx={cx}
                  cy={cy}
                  r="4.5"
                  fill="#FFFFFF"
                  stroke="#1E3A8A"
                  strokeWidth="2.2"
                />
                <text
                  x={cx}
                  y={cy - 9}
                  textAnchor="middle"
                  fontSize="10"
                  fontWeight="700"
                  fill="#1E3A8A"
                  fontFamily="var(--font-mono)"
                >
                  {(Number(pt.settledVolumePiastres) / 100).toLocaleString("en-US", {
                    minimumFractionDigits: Number(pt.settledVolumePiastres) % 100 === 0 ? 0 : 2,
                    maximumFractionDigits: 2
                  })}
                </text>
              </g>
            );
          })}
        </svg>
      </div>

      {/* Explicit tabular mirror for screen readers and narrow displays */}
      <div className="cluster" style={{ marginBlockStart: "var(--space-3)", fontSize: "0.8125rem", color: "var(--ink-secondary)" }}>
        <span>
          {locale === "ar" ? "الساعة ١٥:٠٠ بتوقيت القاهرة · فرع أ:" : "15:00 Cairo · Branch A:"}{" "}
          <MoneyText piastres={series[series.length - 1]?.branchACashPiastres ?? "0"} mono />
        </span>
        <span>·</span>
        <span>
          {locale === "ar" ? "فرع ب:" : "Branch B:"}{" "}
          <MoneyText piastres={series[series.length - 1]?.branchBCashPiastres ?? "0"} mono />
        </span>
      </div>
    </section>
  );
}
