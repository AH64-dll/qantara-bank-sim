package bank.accounting;

import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Canonical EGP simulation chart of accounts v1 derived from CHART.md.
 * Production code defines chart rules here and in ledger.chart_rule; never loads test fixtures.
 */
public final class ChartCatalog {

    public enum BookEligibility {
        C,
        I,
        B;

        public boolean allows(Book book) {
            return switch (this) {
                case C -> book == Book.CONV;
                case I -> book == Book.ISL;
                case B -> true;
            };
        }
    }

    public record ChartRule(
        String code,
        String name,
        Side normalSide,
        BookEligibility bookEligibility,
        GlClass glClass,
        RequiredDetailKind requiredDetailKind,
        String lineMapping
    ) {}

    public record GlAccount(
        UUID id,
        UUID run,
        String code,
        Book book,
        Side normalSide,
        GlClass glClass,
        String lineMapping,
        LocalDate activeFrom,
        LocalDate retired
    ) {}

    private static final Map<String, ChartRule> RULES = buildRules();

    private ChartCatalog() {}

    private static Map<String, ChartRule> buildRules() {
        List<ChartRule> list = List.of(
            new ChartRule("1010", "Vault cash", Side.D, BookEligibility.B, GlClass.ASSET, RequiredDetailKind.CASH_UNIT, "ASSETS.CASH.VAULT"),
            new ChartRule("1020", "Teller cash", Side.D, BookEligibility.B, GlClass.ASSET, RequiredDetailKind.CASH_UNIT, "ASSETS.CASH.TELLER"),
            new ChartRule("1030", "ATM cash", Side.D, BookEligibility.B, GlClass.ASSET, RequiredDetailKind.CASH_UNIT, "ASSETS.CASH.ATM"),
            new ChartRule("1040", "Cash in transit", Side.D, BookEligibility.B, GlClass.ASSET, RequiredDetailKind.EVIDENCE, "ASSETS.CASH.TRANSIT"),
            new ChartRule("1100", "Simulated central settlement balance", Side.D, BookEligibility.B, GlClass.ASSET, RequiredDetailKind.EVIDENCE, "ASSETS.SETTLEMENT.CENTRAL"),
            new ChartRule("1110", "Incoming clearing receivable", Side.D, BookEligibility.B, GlClass.ASSET, RequiredDetailKind.INSTRUCTION, "ASSETS.CLEARING.INCOMING"),
            new ChartRule("1120", "Due from other book", Side.D, BookEligibility.B, GlClass.ASSET, RequiredDetailKind.RECIPROCAL_PAIR, "ASSETS.INTERBOOK.DUE_FROM"),
            new ChartRule("1130", "Peer placement principal", Side.D, BookEligibility.C, GlClass.ASSET, RequiredDetailKind.EVIDENCE, "ASSETS.TREASURY.PLACEMENT"),
            new ChartRule("1140", "Securities at simulated cost", Side.D, BookEligibility.C, GlClass.ASSET, RequiredDetailKind.EVIDENCE, "ASSETS.TREASURY.SECURITIES"),
            new ChartRule("1150", "Treasury income accrued", Side.D, BookEligibility.C, GlClass.ASSET, RequiredDetailKind.EVIDENCE, "ASSETS.TREASURY.ACCRUED"),
            new ChartRule("1200", "Consumer loan principal", Side.D, BookEligibility.C, GlClass.ASSET, RequiredDetailKind.CONTRACT, "ASSETS.CREDIT.CONSUMER"),
            new ChartRule("1210", "Business loan principal", Side.D, BookEligibility.C, GlClass.ASSET, RequiredDetailKind.CONTRACT, "ASSETS.CREDIT.BUSINESS"),
            new ChartRule("1220", "Overdraft utilized", Side.D, BookEligibility.C, GlClass.ASSET, RequiredDetailKind.CONTRACT, "ASSETS.CREDIT.OVERDRAFT"),
            new ChartRule("1230", "Revolving card principal", Side.D, BookEligibility.C, GlClass.ASSET, RequiredDetailKind.CONTRACT, "ASSETS.CREDIT.CARD"),
            new ChartRule("1240", "Interest receivable", Side.D, BookEligibility.C, GlClass.ASSET, RequiredDetailKind.CONTRACT, "ASSETS.CREDIT.INTEREST_RECEIVABLE"),
            new ChartRule("1290", "Credit loss allowance", Side.C, BookEligibility.B, GlClass.CONTRA_ASSET, RequiredDetailKind.EVIDENCE, "ASSETS.CONTRA.ALLOWANCE"),
            new ChartRule("1300", "Goods held for Murabaha", Side.D, BookEligibility.I, GlClass.ASSET, RequiredDetailKind.ASSET, "ASSETS.ISLAMIC.INVENTORY"),
            new ChartRule("1310", "Gross sale receivable", Side.D, BookEligibility.I, GlClass.ASSET, RequiredDetailKind.CONTRACT, "ASSETS.ISLAMIC.RECEIVABLE"),
            new ChartRule("1320", "Deferred sale profit", Side.C, BookEligibility.I, GlClass.CONTRA_ASSET, RequiredDetailKind.CONTRACT, "ASSETS.CONTRA.DEFERRED_PROFIT"),
            new ChartRule("1400", "Equipment cost", Side.D, BookEligibility.B, GlClass.ASSET, RequiredDetailKind.ASSET, "ASSETS.FIXED.EQUIPMENT"),
            new ChartRule("1410", "Accumulated depreciation", Side.C, BookEligibility.B, GlClass.CONTRA_ASSET, RequiredDetailKind.ASSET, "ASSETS.CONTRA.DEPRECIATION"),
            new ChartRule("1500", "Confirmed recoverable difference", Side.D, BookEligibility.B, GlClass.ASSET, RequiredDetailKind.CASE, "ASSETS.OTHER.RECOVERABLE_DIFF"),
            new ChartRule("2010", "Current account deposits", Side.C, BookEligibility.B, GlClass.LIABILITY, RequiredDetailKind.ACCOUNT, "LIABILITIES.DEPOSITS.CURRENT"),
            new ChartRule("2020", "Savings deposits", Side.C, BookEligibility.C, GlClass.LIABILITY, RequiredDetailKind.ACCOUNT, "LIABILITIES.DEPOSITS.SAVINGS"),
            new ChartRule("2030", "Term deposits", Side.C, BookEligibility.C, GlClass.LIABILITY, RequiredDetailKind.CONTRACT, "LIABILITIES.DEPOSITS.TERM"),
            new ChartRule("2040", "Deposit interest payable", Side.C, BookEligibility.C, GlClass.LIABILITY, RequiredDetailKind.CONTRACT, "LIABILITIES.DEPOSITS.INTEREST_PAYABLE"),
            new ChartRule("2100", "Outgoing clearing payable", Side.C, BookEligibility.B, GlClass.LIABILITY, RequiredDetailKind.INSTRUCTION, "LIABILITIES.CLEARING.OUTGOING"),
            new ChartRule("2110", "Card clearing payable", Side.C, BookEligibility.B, GlClass.LIABILITY, RequiredDetailKind.INSTRUCTION, "LIABILITIES.CLEARING.CARD"),
            new ChartRule("2120", "Due to other book", Side.C, BookEligibility.B, GlClass.LIABILITY, RequiredDetailKind.RECIPROCAL_PAIR, "LIABILITIES.INTERBOOK.DUE_TO"),
            new ChartRule("2130", "Pending or unallocated incoming funds", Side.C, BookEligibility.B, GlClass.LIABILITY, RequiredDetailKind.INSTRUCTION_OR_CASE, "LIABILITIES.CLEARING.PENDING"),
            new ChartRule("2200", "Secured interbank borrowing", Side.C, BookEligibility.C, GlClass.LIABILITY, RequiredDetailKind.EVIDENCE, "LIABILITIES.FUNDING.BORROWING"),
            new ChartRule("2210", "Funding cost payable", Side.C, BookEligibility.C, GlClass.LIABILITY, RequiredDetailKind.EVIDENCE, "LIABILITIES.FUNDING.COST_PAYABLE"),
            new ChartRule("2300", "Operating payables", Side.C, BookEligibility.B, GlClass.LIABILITY, RequiredDetailKind.EVIDENCE, "LIABILITIES.OPERATING.PAYABLES"),
            new ChartRule("2310", "Simulated tax payable", Side.C, BookEligibility.B, GlClass.LIABILITY, RequiredDetailKind.EVIDENCE, "LIABILITIES.TAX.PAYABLE"),
            new ChartRule("3010", "Paid-in capital", Side.C, BookEligibility.B, GlClass.EQUITY, RequiredDetailKind.EVIDENCE, "EQUITY.CAPITAL"),
            new ChartRule("3020", "Retained earnings or deficit", Side.C, BookEligibility.B, GlClass.EQUITY, RequiredDetailKind.EVIDENCE, "EQUITY.RETAINED"),
            new ChartRule("3030", "Appropriated reserves", Side.C, BookEligibility.B, GlClass.EQUITY, RequiredDetailKind.EVIDENCE, "EQUITY.RESERVES"),
            new ChartRule("4010", "Credit interest income", Side.C, BookEligibility.C, GlClass.INCOME, RequiredDetailKind.CONTRACT, "INCOME.INTEREST.CREDIT"),
            new ChartRule("4020", "Treasury yield", Side.C, BookEligibility.C, GlClass.INCOME, RequiredDetailKind.EVIDENCE, "INCOME.TREASURY.YIELD"),
            new ChartRule("4030", "Earned sale profit", Side.C, BookEligibility.I, GlClass.INCOME, RequiredDetailKind.CONTRACT, "INCOME.ISLAMIC.SALE_PROFIT"),
            new ChartRule("4040", "Service fee income", Side.C, BookEligibility.B, GlClass.INCOME, RequiredDetailKind.EVIDENCE, "INCOME.FEES"),
            new ChartRule("4050", "Recovery income", Side.C, BookEligibility.B, GlClass.INCOME, RequiredDetailKind.EVIDENCE, "INCOME.RECOVERY"),
            new ChartRule("5010", "Deposit interest expense", Side.D, BookEligibility.C, GlClass.EXPENSE, RequiredDetailKind.CONTRACT, "EXPENSE.INTEREST.DEPOSIT"),
            new ChartRule("5020", "Wholesale funding expense", Side.D, BookEligibility.C, GlClass.EXPENSE, RequiredDetailKind.EVIDENCE, "EXPENSE.FUNDING"),
            new ChartRule("5030", "Credit loss expense", Side.D, BookEligibility.B, GlClass.EXPENSE, RequiredDetailKind.EVIDENCE, "EXPENSE.CREDIT_LOSS"),
            new ChartRule("5040", "Staff cost", Side.D, BookEligibility.B, GlClass.EXPENSE, RequiredDetailKind.EVIDENCE, "EXPENSE.STAFF"),
            new ChartRule("5050", "Operating cost", Side.D, BookEligibility.B, GlClass.EXPENSE, RequiredDetailKind.EVIDENCE, "EXPENSE.OPERATING"),
            new ChartRule("5060", "Depreciation", Side.D, BookEligibility.B, GlClass.EXPENSE, RequiredDetailKind.ASSET, "EXPENSE.DEPRECIATION"),
            new ChartRule("5070", "Simulated tax expense", Side.D, BookEligibility.B, GlClass.EXPENSE, RequiredDetailKind.EVIDENCE, "EXPENSE.TAX"),
            new ChartRule("5080", "Approved cash loss", Side.D, BookEligibility.B, GlClass.EXPENSE, RequiredDetailKind.CASE, "EXPENSE.CASH_LOSS")
        );
        Map<String, ChartRule> map = new LinkedHashMap<>();
        for (ChartRule rule : list) {
            map.put(rule.code(), rule);
        }
        return Collections.unmodifiableMap(map);
    }

    public static Map<String, ChartRule> rules() {
        return RULES;
    }

    public static ChartRule requireRule(String code, Book book) {
        ChartRule rule = RULES.get(code);
        if (rule == null) {
            throw new AccountingException(
                AccountingException.ErrorCode.CHART_INELIGIBLE,
                "Unlisted GL code: " + code
            );
        }
        if (!rule.bookEligibility().allows(book)) {
            throw new AccountingException(
                AccountingException.ErrorCode.CHART_INELIGIBLE,
                "GL code " + code + " is not eligible for book " + book
            );
        }
        return rule;
    }

    /**
     * Deterministic UUID per (run, code, book, activeFrom) so chart seeding is idempotent across restarts.
     */
    public static UUID deterministicGlId(UUID run, String code, Book book, LocalDate activeFrom) {
        String key = "gl:" + run + ":" + code + ":" + book.name() + ":" + activeFrom;
        return UUID.nameUUIDFromBytes(key.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    /**
     * Idempotently seeds all eligible EGP v1 chart leaves for both CONV and ISL books inside caller's transaction.
     */
    public static int seedChart(Connection conn, UUID run, LocalDate activeFrom, UUID actor, UUID correlation) {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(run, "run");
        Objects.requireNonNull(activeFrom, "activeFrom");
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(correlation, "correlation");
        requireActiveTransaction(conn);

        String sql = """
            INSERT INTO ledger.gl_account
                (run, id, code, book, normal_side, class, line_mapping, active_from, actor, correlation)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (run, code, book, active_from) DO NOTHING
            """;
        int inserted = 0;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (ChartRule rule : RULES.values()) {
                for (Book book : Book.values()) {
                    if (!rule.bookEligibility().allows(book)) {
                        continue;
                    }
                    ps.setObject(1, run);
                    ps.setObject(2, deterministicGlId(run, rule.code(), book, activeFrom));
                    ps.setString(3, rule.code());
                    ps.setString(4, book.name());
                    ps.setString(5, rule.normalSide().name());
                    ps.setString(6, rule.glClass().name());
                    ps.setString(7, rule.lineMapping());
                    ps.setDate(8, Date.valueOf(activeFrom));
                    ps.setObject(9, actor);
                    ps.setObject(10, correlation);
                    inserted += ps.executeUpdate();
                }
            }
            return inserted;
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "seedChart");
        }
    }

    public static Optional<GlAccount> findActiveGlAccount(
        Connection conn,
        UUID run,
        String code,
        Book book,
        LocalDate onDate
    ) {
        String sql = """
            SELECT id, code, book, normal_side, class, line_mapping, active_from, retired
            FROM ledger.gl_account
            WHERE run = ? AND code = ? AND book = ?
              AND active_from <= ?
              AND (retired IS NULL OR retired >= ?)
            """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, run);
            ps.setString(2, code);
            ps.setString(3, book.name());
            Date sqlDate = Date.valueOf(onDate);
            ps.setDate(4, sqlDate);
            ps.setDate(5, sqlDate);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                Date retired = rs.getDate("retired");
                return Optional.of(new GlAccount(
                    rs.getObject("id", UUID.class),
                    run,
                    rs.getString("code"),
                    Book.valueOf(rs.getString("book")),
                    Side.valueOf(rs.getString("normal_side")),
                    GlClass.valueOf(rs.getString("class")),
                    rs.getString("line_mapping"),
                    rs.getDate("active_from").toLocalDate(),
                    retired == null ? null : retired.toLocalDate()
                ));
            }
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "findActiveGlAccount");
        }
    }

    static void requireActiveTransaction(Connection conn) {
        try {
            if (conn.getAutoCommit()) {
                throw new AccountingException(
                    AccountingException.ErrorCode.TRANSACTION_REQUIRED,
                    "Accounting writes require an explicit caller transaction (autoCommit=false)"
                );
            }
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "checkTransaction");
        }
    }
}
