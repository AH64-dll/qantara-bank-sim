package bank.reporting;

import bank.accounting.Book;
import bank.reporting.ReportingModels.StatementKind;
import bank.reporting.ReportingModels.StatementVersionView;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Independent financial statement verifier (EG06).
 * Cross-checks statement balances directly from dated ledger.line rows up to frozen cutoff
 * without relying on mutable account positions, and verifies report_source reconciliation.
 */
public final class StatementVerifier {

    private StatementVerifier() {}

    public record ComputedBookSummary(
            String bookLabel,
            long totalAssets,
            long totalLiabilities,
            long statedEquity,
            long totalIncome,
            long totalExpense,
            long netIncome,
            long eliminatedReciprocal) {
        public long comprehensiveEquity() {
            return statedEquity + netIncome;
        }

        public boolean isAccountingIdentityBalanced() {
            return totalAssets == (totalLiabilities + statedEquity + netIncome);
        }
    }

    public static ComputedBookSummary recomputeFromLedgerLines(
            Connection conn,
            UUID runId,
            String bookLabel,
            LocalDate asOfDate,
            Instant cutoff) throws SQLException {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(bookLabel, "bookLabel");
        Objects.requireNonNull(asOfDate, "asOfDate");
        Objects.requireNonNull(cutoff, "cutoff");

        long totalAssets = 0L;
        long totalLiabilities = 0L;
        long statedEquity = 0L;
        long totalIncome = 0L;
        long totalExpense = 0L;
        long net1120 = 0L;
        long net2120 = 0L;

        String sql = """
                SELECT g.code, g.class,
                       COALESCE(SUM(CASE WHEN l.side = 'D' THEN l.amount ELSE 0 END), 0) AS deb,
                       COALESCE(SUM(CASE WHEN l.side = 'C' THEN l.amount ELSE 0 END), 0) AS cred
                FROM ledger.line l
                JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
                JOIN ledger.journal j ON j.run = l.run AND j.id = l.journal
                JOIN ledger.period p ON p.run = j.run AND p.id = j.period
                WHERE l.run = ?
                  AND p.business_date <= ?
                  AND (j.kind IN ('CLOSE_ADJUSTMENT', 'YEAR_CLOSE') OR j.posted <= ?)
                  AND (? = 'CONSOLIDATED' OR l.book = ?)
                GROUP BY g.code, g.class
                ORDER BY g.code ASC
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setDate(2, Date.valueOf(asOfDate));
            ps.setTimestamp(3, Timestamp.from(cutoff));
            ps.setString(4, bookLabel);
            ps.setString(5, bookLabel);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String code = rs.getString("code");
                    String cls = rs.getString("class");
                    long deb = rs.getLong("deb");
                    long cred = rs.getLong("cred");
                    long netDebit = deb - cred;
                    long netCredit = cred - deb;

                    switch (cls) {
                        case "ASSET", "CONTRA_ASSET" -> {
                            totalAssets += netDebit;
                            if ("1120".equals(code)) {
                                net1120 += netDebit;
                            }
                        }
                        case "LIABILITY" -> {
                            totalLiabilities += netCredit;
                            if ("2120".equals(code)) {
                                net2120 += netCredit;
                            }
                        }
                        case "EQUITY" -> statedEquity += netCredit;
                        case "INCOME" -> totalIncome += netCredit;
                        case "EXPENSE" -> totalExpense += netDebit;
                        default -> throw new IllegalStateException("Unexpected GL class: " + cls);
                    }
                }
            }
        }

        long eliminated = 0L;
        if ("CONSOLIDATED".equals(bookLabel)) {
            eliminated = Math.min(Math.max(0L, net1120), Math.max(0L, net2120));
            totalAssets -= eliminated;
            totalLiabilities -= eliminated;
        }
        return new ComputedBookSummary(
                bookLabel, totalAssets, totalLiabilities, statedEquity,
                totalIncome, totalExpense, totalIncome - totalExpense, eliminated);
    }

    /**
     * Verifies that stored statement_version rows match direct ledger.line recomputation,
     * balance sheet identity holds, and reporting.report_source rows reconcile 100% with each statement.
     */
    public static void verifySnapshotIntegrity(
            Connection conn,
            UUID runId,
            UUID snapshotId,
            LocalDate asOfDate,
            Instant cutoff,
            List<StatementVersionView> statements,
            UUID correlationId) throws SQLException {
        for (StatementVersionView stmt : statements) {
            if (stmt.statementKind() != StatementKind.BALANCE_SHEET && stmt.statementKind() != StatementKind.INCOME_STATEMENT) {
                continue;
            }
            ComputedBookSummary expected = recomputeFromLedgerLines(conn, runId, stmt.bookLabel(), asOfDate, cutoff);
            if (!expected.isAccountingIdentityBalanced()) {
                throw new ReportingException(ReportingErrorCode.SNAPSHOT_VERIFICATION_FAILED, correlationId, "identity",
                        "Out-of-balance accounting equation for book " + stmt.bookLabel());
            }
            if (stmt.totalAssetsPiastres() != expected.totalAssets()
                    || stmt.totalLiabilitiesPiastres() != expected.totalLiabilities()
                    || stmt.totalEquityPiastres() != expected.comprehensiveEquity()
                    || stmt.totalIncomePiastres() != expected.totalIncome()
                    || stmt.totalExpensePiastres() != expected.totalExpense()
                    || stmt.netIncomePiastres() != expected.netIncome()
                    || stmt.eliminatedReciprocalPiastres() != expected.eliminatedReciprocal()) {
                throw new ReportingException(ReportingErrorCode.SNAPSHOT_VERIFICATION_FAILED, correlationId, "statement",
                        "Stored statement mismatch vs dated ledger recomputation for " + stmt.statementKind() + "/" + stmt.bookLabel());
            }

            // Reconcile report_source provenance sum for this statement_version.
            long srcAssets = 0L;
            long srcLiab = 0L;
            long srcEquity = 0L;
            long srcIncome = 0L;
            long srcExpense = 0L;
            Map<String, String> classByGl = loadGlClasses(conn, runId);

            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT gl, debit_amount, credit_amount, eliminated
                    FROM reporting.report_source
                    WHERE run = ? AND snapshot = ? AND statement = ?
                    """)) {
                ps.setObject(1, runId);
                ps.setObject(2, snapshotId);
                ps.setObject(3, stmt.id());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String gl = rs.getString("gl");
                        long deb = rs.getLong("debit_amount");
                        long cred = rs.getLong("credit_amount");
                        String cls = classByGl.get(gl);
                        if (cls == null) {
                            continue;
                        }
                        switch (cls) {
                            case "ASSET", "CONTRA_ASSET" -> srcAssets += (deb - cred);
                            case "LIABILITY" -> srcLiab += (cred - deb);
                            case "EQUITY" -> srcEquity += (cred - deb);
                            case "INCOME" -> srcIncome += (cred - deb);
                            case "EXPENSE" -> srcExpense += (deb - cred);
                            default -> {}
                        }
                    }
                }
            }
            long srcNetIncome = srcIncome - srcExpense;
            if (srcAssets != stmt.totalAssetsPiastres() || srcLiab != stmt.totalLiabilitiesPiastres()
                    || (srcEquity + srcNetIncome) != stmt.totalEquityPiastres()) {
                throw new ReportingException(ReportingErrorCode.SNAPSHOT_VERIFICATION_FAILED, correlationId, "reportSource",
                        "Report source rows do not reconcile to statement " + stmt.id());
            }
        }
    }

    private static Map<String, String> loadGlClasses(Connection conn, UUID runId) throws SQLException {
        Map<String, String> map = new LinkedHashMap<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT DISTINCT code, class FROM ledger.gl_account WHERE run = ?
                """)) {
            ps.setObject(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    map.put(rs.getString(1), rs.getString(2));
                }
            }
        }
        return map;
    }
}
