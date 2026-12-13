package bank.accounting;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Account position management, cursor statement reads, and independent journal-based position rebuild.
 */
public final class PositionService {

    private PositionService() {}

    /**
     * Creates a zero-balance position for an account inside caller's transaction (idempotent if identical).
     */
    public static AccountPosition createPosition(
        Connection conn,
        UUID run,
        UUID accountId,
        Book book,
        long overdraftLimit,
        UUID facilityId,
        UUID actor,
        UUID correlation
    ) {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(run, "run");
        Objects.requireNonNull(accountId, "accountId");
        Objects.requireNonNull(book, "book");
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(correlation, "correlation");
        ChartCatalog.requireActiveTransaction(conn);
        MoneyMath.requireNonNegative(overdraftLimit, "overdraftLimit");
        if (overdraftLimit > 0L && facilityId == null) {
            throw new AccountingException(
                AccountingException.ErrorCode.INVALID_REQUEST,
                "Positive overdraftLimit requires a linked facilityId"
            );
        }
        if (overdraftLimit > 0L && book != Book.CONV) {
            throw new AccountingException(
                AccountingException.ErrorCode.CHART_INELIGIBLE,
                "Overdraft facility (GL 1220) is only eligible in CONV book"
            );
        }

        String sql = """
            INSERT INTO accounts.position
                (run, account, book, currency, booked, reserved, overdraft_limit, overdraft_utilized, facility, last_seq, actor, correlation)
            VALUES (?, ?, ?, 'EGP', 0, 0, ?, 0, ?, 0, ?, ?)
            ON CONFLICT (run, account) DO NOTHING
            """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, run);
            ps.setObject(2, accountId);
            ps.setString(3, book.name());
            ps.setLong(4, overdraftLimit);
            ps.setObject(5, facilityId);
            ps.setObject(6, actor);
            ps.setObject(7, correlation);
            ps.executeUpdate();
            AccountPosition pos = getPosition(conn, run, accountId)
                .orElseThrow(() -> new AccountingException(AccountingException.ErrorCode.POSITION_NOT_FOUND, "Position missing after insert"));
            if (pos.book() != book) {
                throw new AccountingException(AccountingException.ErrorCode.EFFECT_CONFLICT, "Position exists with different book");
            }
            return pos;
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "createPosition");
        }
    }

    public static AccountPosition updateOverdraftFacility(
        Connection conn,
        UUID run,
        UUID accountId,
        long overdraftLimit,
        UUID facilityId,
        UUID actor,
        UUID correlation
    ) {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(run, "run");
        Objects.requireNonNull(accountId, "accountId");
        ChartCatalog.requireActiveTransaction(conn);
        MoneyMath.requireNonNegative(overdraftLimit, "overdraftLimit");
        if (overdraftLimit > 0L && facilityId == null) {
            throw new AccountingException(
                AccountingException.ErrorCode.INVALID_REQUEST,
                "Positive overdraftLimit requires a linked facilityId"
            );
        }

        Map<UUID, AccountPosition> locked = lockPositionsInOrder(conn, run, List.of(accountId));
        AccountPosition current = locked.get(accountId);
        if (current == null) {
            throw new AccountingException(AccountingException.ErrorCode.POSITION_NOT_FOUND, "Unknown account position " + accountId);
        }
        if (overdraftLimit > 0L && current.book() != Book.CONV) {
            throw new AccountingException(
                AccountingException.ErrorCode.CHART_INELIGIBLE,
                "Overdraft facility (GL 1220) is only eligible in CONV book"
            );
        }
        if (current.overdraftUtilized() > overdraftLimit) {
            throw new AccountingException(
                AccountingException.ErrorCode.OVERDRAFT_EXCEEDED,
                "Cannot lower overdraft limit below currently utilized GL 1220 balance"
            );
        }
        long newUnused = MoneyMath.subtractExact(overdraftLimit, current.overdraftUtilized(), "unused");
        long newAvail = MoneyMath.addExact(
            MoneyMath.subtractExact(current.booked(), current.reserved(), "booked - reserved"),
            newUnused,
            "available"
        );
        if (newAvail < 0L) {
            throw new AccountingException(
                AccountingException.ErrorCode.INSUFFICIENT_FUNDS,
                "Cannot lower overdraft limit below active holds"
            );
        }

        String sql = """
            UPDATE accounts.position
            SET overdraft_limit = ?, facility = ?, version = version + 1, updated_at = now(), actor = ?, correlation = ?
            WHERE run = ? AND account = ?
            RETURNING run, account, book, currency, booked, reserved, overdraft_limit, overdraft_utilized, facility, last_seq, version, updated_at
            """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, overdraftLimit);
            ps.setObject(2, facilityId);
            ps.setObject(3, actor);
            ps.setObject(4, correlation);
            ps.setObject(5, run);
            ps.setObject(6, accountId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return mapPosition(rs);
            }
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "updateOverdraftFacility");
        }
    }

    public static Optional<AccountPosition> getPosition(Connection conn, UUID run, UUID accountId) {
        String sql = """
            SELECT run, account, book, currency, booked, reserved, overdraft_limit, overdraft_utilized, facility, last_seq, version, updated_at
            FROM accounts.position
            WHERE run = ? AND account = ?
            """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, run);
            ps.setObject(2, accountId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapPosition(rs)) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "getPosition");
        }
    }

    /**
     * Cursor-paginated account statement entries ordered by monotonic account_seq (API.md).
     */
    public static List<AccountEntry> getAccountEntries(
        Connection conn,
        UUID run,
        UUID accountId,
        int afterSeq,
        int limit
    ) {
        if (afterSeq < 0 || limit <= 0) {
            throw new AccountingException(AccountingException.ErrorCode.INVALID_REQUEST, "Invalid pagination parameters");
        }
        String sql = """
            SELECT l.journal, l.seq, l.account_seq, g.code, l.book, l.side, l.amount,
                   p.business_date, j.value_date, j.posted, j.effect, j.source_ref
            FROM ledger.line l
            JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
            JOIN ledger.journal j ON j.run = l.run AND j.id = l.journal
            JOIN ledger.period p ON p.run = j.run AND p.id = j.period
            WHERE l.run = ? AND l.account = ? AND l.account_seq > ?
            ORDER BY l.account_seq ASC
            LIMIT ?
            """;
        List<AccountEntry> entries = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, run);
            ps.setObject(2, accountId);
            ps.setInt(3, afterSeq);
            ps.setInt(4, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    entries.add(new AccountEntry(
                        rs.getObject("journal", UUID.class),
                        rs.getInt("seq"),
                        rs.getInt("account_seq"),
                        rs.getString("code"),
                        Book.valueOf(rs.getString("book")),
                        Side.valueOf(rs.getString("side")),
                        rs.getLong("amount"),
                        rs.getDate("business_date").toLocalDate(),
                        rs.getDate("value_date").toLocalDate(),
                        rs.getTimestamp("posted").toInstant(),
                        rs.getString("effect"),
                        rs.getString("source_ref")
                    ));
                }
            }
            return entries;
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "getAccountEntries");
        }
    }

    /**
     * Independently computes expected booked (GL 2010/2020), reserved (active holds),
     * overdraft_utilized (GL 1220 by facility), and last_seq from immutable ledger history
     * and compares against accounts.position without mutating rows.
     */
    public static RebuildReport verifyPositions(Connection conn, UUID run) {
        return evaluatePositions(conn, run, false, null, null);
    }

    /**
     * Independently rebuilds accounts.position from immutable ledger.line + active accounts.hold
     * inside caller's transaction, returning any drift that was detected and repaired.
     */
    public static RebuildReport rebuildPositions(
        Connection conn,
        UUID run,
        UUID actor,
        UUID correlation
    ) {
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(correlation, "correlation");
        ChartCatalog.requireActiveTransaction(conn);
        return evaluatePositions(conn, run, true, actor, correlation);
    }

    private static RebuildReport evaluatePositions(
        Connection conn,
        UUID run,
        boolean repair,
        UUID actor,
        UUID correlation
    ) {
        String selectPositions = """
            SELECT run, account, book, currency, booked, reserved, overdraft_limit, overdraft_utilized, facility, last_seq, version, updated_at
            FROM accounts.position
            WHERE run = ?
            ORDER BY account ASC
            """ + (repair ? " FOR UPDATE" : "");

        List<AccountPosition> positions = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(selectPositions)) {
            ps.setObject(1, run);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    positions.add(mapPosition(rs));
                }
            }
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "evaluatePositions.selectPositions");
        }

        // 1. Recompute booked deposits (GL 2010/2020) and max account_seq from ledger.line
        Map<UUID, Long> expectedBooked = new LinkedHashMap<>();
        Map<UUID, Integer> expectedLastSeq = new LinkedHashMap<>();
        String depositSql = """
            SELECT
                l.account,
                COALESCE(SUM(CASE WHEN g.code IN ('2010', '2020') AND l.side = 'C' THEN l.amount
                                  WHEN g.code IN ('2010', '2020') AND l.side = 'D' THEN -l.amount
                                  ELSE 0 END), 0) AS net_booked,
                COALESCE(MAX(l.account_seq), 0) AS max_seq
            FROM ledger.line l
            JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
            WHERE l.run = ? AND l.account IS NOT NULL
            GROUP BY l.account
            """;
        try (PreparedStatement ps = conn.prepareStatement(depositSql)) {
            ps.setObject(1, run);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    UUID acct = rs.getObject("account", UUID.class);
                    expectedBooked.put(acct, rs.getBigDecimal("net_booked").longValueExact());
                    expectedLastSeq.put(acct, rs.getInt("max_seq"));
                }
            }
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "evaluatePositions.deposits");
        }

        // 2. Recompute active hold reservations from accounts.hold
        Map<UUID, Long> expectedReserved = new LinkedHashMap<>();
        String holdSql = """
            SELECT account, COALESCE(SUM(original - captured - released), 0) AS total_reserved
            FROM accounts.hold
            WHERE run = ? AND state = 'ACTIVE'
            GROUP BY account
            """;
        try (PreparedStatement ps = conn.prepareStatement(holdSql)) {
            ps.setObject(1, run);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    expectedReserved.put(
                        rs.getObject("account", UUID.class),
                        rs.getBigDecimal("total_reserved").longValueExact()
                    );
                }
            }
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "evaluatePositions.holds");
        }

        // 3. Recompute overdraft utilization from GL 1220 grouped by facility contract
        Map<UUID, Long> expectedOverdraftByFacility = new LinkedHashMap<>();
        String odSql = """
            SELECT
                d.contract AS facility,
                COALESCE(SUM(CASE WHEN l.side = 'D' THEN l.amount ELSE -l.amount END), 0) AS utilized
            FROM ledger.line l
            JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
            JOIN ledger.line_detail d ON d.run = l.run AND d.journal = l.journal AND d.seq = l.seq AND d.contract IS NOT NULL
            WHERE l.run = ? AND g.code = '1220'
            GROUP BY d.contract
            """;
        try (PreparedStatement ps = conn.prepareStatement(odSql)) {
            ps.setObject(1, run);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    expectedOverdraftByFacility.put(
                        rs.getObject("facility", UUID.class),
                        rs.getBigDecimal("utilized").longValueExact()
                    );
                }
            }
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "evaluatePositions.overdraft");
        }

        List<RebuildReport.Drift> drifts = new ArrayList<>();
        String repairSql = """
            UPDATE accounts.position
            SET booked = ?, reserved = ?, overdraft_utilized = ?, last_seq = ?,
                version = version + 1, updated_at = now(), actor = ?, correlation = ?
            WHERE run = ? AND account = ?
            """;
        try (PreparedStatement repairPs = repair ? conn.prepareStatement(repairSql) : null) {
            for (AccountPosition pos : positions) {
                long expBooked = expectedBooked.getOrDefault(pos.accountId(), 0L);
                long expReserved = expectedReserved.getOrDefault(pos.accountId(), 0L);
                long expOverdraft = pos.facilityId() == null
                    ? 0L
                    : expectedOverdraftByFacility.getOrDefault(pos.facilityId(), 0L);
                int expLastSeq = expectedLastSeq.getOrDefault(pos.accountId(), 0);

                if (expBooked != pos.booked()
                    || expReserved != pos.reserved()
                    || expOverdraft != pos.overdraftUtilized()
                    || expLastSeq != pos.lastSeq()) {
                    drifts.add(new RebuildReport.Drift(
                        pos.accountId(),
                        expBooked, pos.booked(),
                        expReserved, pos.reserved(),
                        expOverdraft, pos.overdraftUtilized(),
                        expLastSeq, pos.lastSeq()
                    ));
                    if (repair) {
                        repairPs.setLong(1, expBooked);
                        repairPs.setLong(2, expReserved);
                        repairPs.setLong(3, expOverdraft);
                        repairPs.setInt(4, expLastSeq);
                        repairPs.setObject(5, actor);
                        repairPs.setObject(6, correlation);
                        repairPs.setObject(7, run);
                        repairPs.setObject(8, pos.accountId());
                        repairPs.executeUpdate();
                    }
                }
            }
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "evaluatePositions.repair");
        }

        return new RebuildReport(run, positions.size(), drifts.size(), List.copyOf(drifts), repair && !drifts.isEmpty());
    }

    /**
     * Locks accounts.position rows in strict ascending account UUID order (DATABASE.md Write Protocol).
     */
    static Map<UUID, AccountPosition> lockPositionsInOrder(Connection conn, UUID run, Collection<UUID> accountIds) {
        if (accountIds == null || accountIds.isEmpty()) {
            return new LinkedHashMap<>();
        }
        TreeSet<UUID> sorted = new TreeSet<>((a, b) -> a.toString().compareTo(b.toString()));
        sorted.addAll(accountIds);
        UUID[] idArray = sorted.toArray(UUID[]::new);

        String sql = """
            SELECT run, account, book, currency, booked, reserved, overdraft_limit, overdraft_utilized, facility, last_seq, version, updated_at
            FROM accounts.position
            WHERE run = ? AND account = ANY(?)
            ORDER BY account ASC
            FOR UPDATE
            """;
        Map<UUID, AccountPosition> locked = new LinkedHashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, run);
            Array pgArray = conn.createArrayOf("uuid", idArray);
            try {
                ps.setArray(2, pgArray);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        AccountPosition pos = mapPosition(rs);
                        locked.put(pos.accountId(), pos);
                    }
                }
            } finally {
                pgArray.free();
            }
            return locked;
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "lockPositionsInOrder");
        }
    }

    static Map<UUID, UUID> findAccountsByFacilities(Connection conn, UUID run, Collection<UUID> facilityIds) {
        if (facilityIds == null || facilityIds.isEmpty()) {
            return Map.of();
        }
        UUID[] arr = facilityIds.toArray(UUID[]::new);
        String sql = """
            SELECT facility, account
            FROM accounts.position
            WHERE run = ? AND facility = ANY(?)
            """;
        Map<UUID, UUID> result = new LinkedHashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, run);
            Array pgArray = conn.createArrayOf("uuid", arr);
            try {
                ps.setArray(2, pgArray);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        result.put(rs.getObject("facility", UUID.class), rs.getObject("account", UUID.class));
                    }
                }
            } finally {
                pgArray.free();
            }
            return result;
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "findAccountsByFacilities");
        }
    }

    static AccountPosition mapPosition(ResultSet rs) throws SQLException {
        Timestamp updated = rs.getTimestamp("updated_at");
        return new AccountPosition(
            rs.getObject("run", UUID.class),
            rs.getObject("account", UUID.class),
            Book.valueOf(rs.getString("book")),
            rs.getString("currency"),
            rs.getLong("booked"),
            rs.getLong("reserved"),
            rs.getLong("overdraft_limit"),
            rs.getLong("overdraft_utilized"),
            rs.getObject("facility", UUID.class),
            rs.getInt("last_seq"),
            rs.getLong("version"),
            updated == null ? null : updated.toInstant()
        );
    }
}
