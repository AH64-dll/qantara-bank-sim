import React, { useMemo, useRef, useState } from "react";
import { useI18n } from "../i18n.js";
import type { PaymentLifecycleState } from "../journeyState.js";
import { sumPiastres } from "../money.js";
import { BidiText, MoneyText } from "./BidiText.js";
import { StatusBadge } from "./StatusBadge.js";

export interface OperationRow {
  id: string;
  reference: string;
  accountEn: string;
  accountAr: string;
  division: "CONV" | "ISL";
  status: PaymentLifecycleState;
  businessDate: string;
  piastres: string;
}

type SortField = "amount" | "reference";
type SortDir = "asc" | "desc";

export function OperationsTable({
  rows,
  loading = false,
  testId = "operations-table",
  onSelectRow
}: {
  rows: ReadonlyArray<OperationRow>;
  loading?: boolean;
  testId?: string;
  onSelectRow?: (row: OperationRow) => void;
}) {
  const { locale, t } = useI18n();
  const [query, setQuery] = useState("");
  const [divisionFilter, setDivisionFilter] = useState<"ALL" | "CONV" | "ISL">("ALL");
  const [sortField, setSortField] = useState<SortField>("amount");
  const [sortDir, setSortDir] = useState<SortDir>("desc");
  const [selectedIndex, setSelectedIndex] = useState<number>(0);
  const rowRefs = useRef<Array<HTMLTableRowElement | null>>([]);

  const filteredAndSorted = useMemo(() => {
    const normalizedQuery = query.trim().toLowerCase();
    const filtered = rows.filter((row) => {
      if (divisionFilter !== "ALL" && row.division !== divisionFilter) return false;
      if (!normalizedQuery) return true;
      return (
        row.reference.toLowerCase().includes(normalizedQuery) ||
        row.accountEn.toLowerCase().includes(normalizedQuery) ||
        row.accountAr.toLowerCase().includes(normalizedQuery) ||
        row.id.toLowerCase().includes(normalizedQuery)
      );
    });

    return [...filtered].sort((a, b) => {
      let cmp = 0;
      if (sortField === "amount") {
        const av = BigInt(a.piastres);
        const bv = BigInt(b.piastres);
        cmp = av < bv ? -1 : av > bv ? 1 : 0;
      } else {
        cmp = a.reference.localeCompare(b.reference);
      }
      return sortDir === "asc" ? cmp : -cmp;
    });
  }, [rows, query, divisionFilter, sortField, sortDir]);

  const visibleTotal = useMemo(
    () => sumPiastres(filteredAndSorted.map((r) => r.piastres)),
    [filteredAndSorted]
  );

  const toggleSort = (field: SortField) => {
    if (sortField === field) {
      setSortDir((prev) => (prev === "asc" ? "desc" : "asc"));
    } else {
      setSortField(field);
      setSortDir("desc");
    }
  };

  const focusRow = (idx: number) => {
    const bounded = Math.max(0, Math.min(idx, filteredAndSorted.length - 1));
    setSelectedIndex(bounded);
    rowRefs.current[bounded]?.focus();
  };

  const handleRowKeyDown = (
    event: React.KeyboardEvent<HTMLTableRowElement>,
    idx: number,
    row: OperationRow
  ) => {
    if (event.key === "ArrowDown") {
      event.preventDefault();
      focusRow(idx + 1);
    } else if (event.key === "ArrowUp") {
      event.preventDefault();
      focusRow(idx - 1);
    } else if (event.key === "Home") {
      event.preventDefault();
      focusRow(0);
    } else if (event.key === "End") {
      event.preventDefault();
      focusRow(filteredAndSorted.length - 1);
    } else if (event.key === "Enter" || event.key === " ") {
      event.preventDefault();
      setSelectedIndex(idx);
      onSelectRow?.(row);
    }
  };

  return (
    <div className="stack-md" data-testid={testId}>
      <div className="cluster no-print" style={{ justifyContent: "space-between" }}>
        <div className="cluster" style={{ flex: "1 1 280px" }}>
          <label className="sr-only" htmlFor={`${testId}-search`}>
            {t("table.searchLabel")}
          </label>
          <input
            id={`${testId}-search`}
            type="search"
            className="field__text-input"
            style={{ maxWidth: "360px" }}
            placeholder={t("table.searchPlaceholder")}
            value={query}
            onChange={(e) => {
              setQuery(e.target.value);
              setSelectedIndex(0);
            }}
            data-testid={`${testId}-search`}
          />
          <select
            aria-label={t("approval.division")}
            className="field__select"
            style={{ width: "auto" }}
            value={divisionFilter}
            onChange={(e) => setDivisionFilter(e.target.value as "ALL" | "CONV" | "ISL")}
            data-testid={`${testId}-division`}
          >
            <option value="ALL">{locale === "ar" ? "الكل (CONV + ISL)" : "ALL (CONV + ISL)"}</option>
            <option value="CONV">CONV</option>
            <option value="ISL">ISL</option>
          </select>
        </div>

        <span style={{ fontSize: "0.8125rem", color: "var(--ink-muted)" }}>
          {t("table.keyboardHint")}
        </span>
      </div>

      {loading ? (
        <div className="card card--subtle stack-sm" role="status" aria-live="polite" data-testid={`${testId}-loading`}>
          <strong style={{ fontSize: "0.875rem" }}>{t("table.loading")}</strong>
          <div className="skeleton-bar" style={{ width: "100%" }} />
          <div className="skeleton-bar" style={{ width: "86%" }} />
          <div className="skeleton-bar" style={{ width: "72%" }} />
        </div>
      ) : (
        <div className="table-wrap">
          <table className="ops-table" role="grid" aria-label={t("e12.title")}>
            <thead>
              <tr>
                <th
                  aria-sort={
                    sortField === "reference"
                      ? sortDir === "asc"
                        ? "ascending"
                        : "descending"
                      : "none"
                  }
                >
                  <button
                    type="button"
                    className="sort-btn"
                    onClick={() => toggleSort("reference")}
                    data-testid={`${testId}-sort-ref`}
                  >
                    <span>{t("table.col.reference")}</span>
                    <span aria-hidden="true">
                      {sortField === "reference" ? (sortDir === "asc" ? "▲" : "▼") : "⇅"}
                    </span>
                  </button>
                </th>
                <th>{t("table.col.account")}</th>
                <th>{t("table.col.division")}</th>
                <th>{t("table.col.status")}</th>
                <th>{t("table.col.businessDate")}</th>
                <th
                  className="ops-table__num"
                  aria-sort={
                    sortField === "amount"
                      ? sortDir === "asc"
                        ? "ascending"
                        : "descending"
                      : "none"
                  }
                >
                  <button
                    type="button"
                    className="sort-btn"
                    onClick={() => toggleSort("amount")}
                    data-testid={`${testId}-sort-amount`}
                  >
                    <span>{t("table.col.amount")}</span>
                    <span aria-hidden="true">
                      {sortField === "amount" ? (sortDir === "asc" ? "▲" : "▼") : "⇅"}
                    </span>
                  </button>
                </th>
              </tr>
            </thead>
            <tbody>
              {filteredAndSorted.length === 0 ? (
                <tr>
                  <td colSpan={6} data-testid={`${testId}-empty`}>
                    {t("table.empty")}
                  </td>
                </tr>
              ) : (
                filteredAndSorted.map((row, idx) => {
                  const isSelected = idx === selectedIndex;
                  return (
                    <tr
                      key={row.id}
                      ref={(el) => {
                        rowRefs.current[idx] = el;
                      }}
                      tabIndex={isSelected ? 0 : -1}
                      aria-selected={isSelected}
                      data-testid={`${testId}-row`}
                      data-row-id={row.id}
                      data-piastres={row.piastres}
                      onClick={() => {
                        setSelectedIndex(idx);
                        onSelectRow?.(row);
                      }}
                      onKeyDown={(e) => handleRowKeyDown(e, idx, row)}
                    >
                      <td>
                        <BidiText mono dir="ltr">
                          {row.reference}
                        </BidiText>
                      </td>
                      <td>{locale === "ar" ? row.accountAr : row.accountEn}</td>
                      <td>
                        <BidiText mono>{row.division}</BidiText>
                      </td>
                      <td>
                        <StatusBadge status={row.status} />
                      </td>
                      <td className="ops-table__date">
                        <BidiText mono>{row.businessDate}</BidiText>
                      </td>
                      <td className="ops-table__num">
                        <MoneyText piastres={row.piastres} mono />
                      </td>
                    </tr>
                  );
                })
              )}
            </tbody>
            <tfoot>
              <tr>
                <td colSpan={5}>
                  {t("table.totalLabel")} ({filteredAndSorted.length} {t("table.rowCount")})
                </td>
                <td
                  className="ops-table__num"
                  data-testid={`${testId}-total`}
                  data-total-piastres={visibleTotal.toString()}
                >
                  <MoneyText piastres={visibleTotal} mono />
                </td>
              </tr>
            </tfoot>
          </table>
        </div>
      )}
    </div>
  );
}
