package bank.accounting;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Transaction-participating period lifecycle, date roll, resumable close steps and sealing.
 */
public final class PeriodService {

    public static final String STEP_VERIFY_TRIAL_BALANCE = "VERIFY_TRIAL_BALANCE";
    public static final String STEP_RECONCILE_POSITIONS = "RECONCILE_POSITIONS";
    public static final String STEP_RECONCILE_RECIPROCALS = "RECONCILE_RECIPROCALS";
    public static final String STEP_SEAL_DIGEST = "SEAL_DIGEST";

    private PeriodService() {}

    public static UUID deterministicPeriodId(UUID run, LocalDate businessDate) {
        String key = "period:" + run + ":" + businessDate;
        return UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8));
    }

    public static PeriodRecord openInitialPeriod(
        Connection conn,
        UUID run,
        LocalDate businessDate,
        UUID actor,
        UUID correlation
    ) {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(run, "run");
        Objects.requireNonNull(businessDate, "businessDate");
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(correlation, "correlation");
        ChartCatalog.requireActiveTransaction(conn);

        UUID id = deterministicPeriodId(run, businessDate);
        String sql = """
            INSERT INTO ledger.period (run, id, business_date, state, actor, correlation)
            VALUES (?, ?, ?, 'OPEN', ?, ?)
            ON CONFLICT (run, business_date) DO NOTHING
            """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, run);
            ps.setObject(2, id);
            ps.setDate(3, Date.valueOf(businessDate));
            ps.setObject(4, actor);
            ps.setObject(5, correlation);
            ps.executeUpdate();
            return getPeriodByDate(conn, run, businessDate)
                .orElseThrow(() -> new AccountingException(AccountingException.ErrorCode.PERIOD_NOT_FOUND, "Period not created"));
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "openInitialPeriod");
        }
    }

    public static Optional<PeriodRecord> getOpenPeriod(Connection conn, UUID run) {
        String sql = """
            SELECT id, run, business_date, state, cutoff, sealed, version
            FROM ledger.period
            WHERE run = ? AND state = 'OPEN'
            """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, run);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapPeriod(rs)) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "getOpenPeriod");
        }
    }

    public static Optional<PeriodRecord> getPeriod(Connection conn, UUID run, UUID periodId) {
        String sql = """
            SELECT id, run, business_date, state, cutoff, sealed, version
            FROM ledger.period
            WHERE run = ? AND id = ?
            """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, run);
            ps.setObject(2, periodId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapPeriod(rs)) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "getPeriod");
        }
    }

    public static Optional<PeriodRecord> getPeriodByDate(Connection conn, UUID run, LocalDate businessDate) {
        String sql = """
            SELECT id, run, business_date, state, cutoff, sealed, version
            FROM ledger.period
            WHERE run = ? AND business_date = ?
            """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, run);
            ps.setDate(2, Date.valueOf(businessDate));
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapPeriod(rs)) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "getPeriodByDate");
        }
    }

    /**
     * Acquires the exclusive period gate (FOR UPDATE), drains in-flight writers holding FOR SHARE,
     * freezes ordinary postings on the current OPEN period (OPEN -> CLOSING), and opens nextBusinessDate.
     */
    public static PeriodRecord.RollResult rollDate(
        Connection conn,
        UUID run,
        UUID closingPeriodId,
        LocalDate nextBusinessDate,
        Instant cutoff,
        UUID actor,
        UUID correlation
    ) {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(run, "run");
        Objects.requireNonNull(closingPeriodId, "closingPeriodId");
        Objects.requireNonNull(nextBusinessDate, "nextBusinessDate");
        Objects.requireNonNull(cutoff, "cutoff");
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(correlation, "correlation");
        ChartCatalog.requireActiveTransaction(conn);

        PeriodRecord current = lockPeriodExclusive(conn, run, closingPeriodId);
        if (!nextBusinessDate.isAfter(current.businessDate())) {
            throw new AccountingException(
                AccountingException.ErrorCode.INVALID_REQUEST,
                "nextBusinessDate must be after closing period date " + current.businessDate()
            );
        }
        if (current.state() != PeriodState.OPEN) {
            throw new AccountingException(
                AccountingException.ErrorCode.PERIOD_CLOSED,
                "Period " + closingPeriodId + " is in state " + current.state() + " and cannot roll"
            );
        }

        String closeSql = """
            UPDATE ledger.period
            SET state = 'CLOSING', cutoff = ?, version = version + 1, updated_at = now(), actor = ?, correlation = ?
            WHERE run = ? AND id = ?
            RETURNING id, run, business_date, state, cutoff, sealed, version
            """;
        PeriodRecord closing;
        try (PreparedStatement ps = conn.prepareStatement(closeSql)) {
            ps.setTimestamp(1, Timestamp.from(cutoff));
            ps.setObject(2, actor);
            ps.setObject(3, correlation);
            ps.setObject(4, run);
            ps.setObject(5, closingPeriodId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                closing = mapPeriod(rs);
            }
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "rollDate.close");
        }

        UUID nextId = deterministicPeriodId(run, nextBusinessDate);
        String openSql = """
            INSERT INTO ledger.period (run, id, business_date, state, actor, correlation)
            VALUES (?, ?, ?, 'OPEN', ?, ?)
            RETURNING id, run, business_date, state, cutoff, sealed, version
            """;
        PeriodRecord nextOpen;
        try (PreparedStatement ps = conn.prepareStatement(openSql)) {
            ps.setObject(1, run);
            ps.setObject(2, nextId);
            ps.setDate(3, Date.valueOf(nextBusinessDate));
            ps.setObject(4, actor);
            ps.setObject(5, correlation);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                nextOpen = mapPeriod(rs);
            }
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "rollDate.openNext");
        }

        return new PeriodRecord.RollResult(closing, nextOpen);
    }

    /**
     * Upserts a resumable close step checkpoint for (run, period, book, step).
     */
    public static PeriodRecord.CloseStepRecord recordCloseStep(
        Connection conn,
        UUID run,
        UUID periodId,
        Book book,
        String step,
        String state,
        String checkpoint,
        String digest,
        UUID actor,
        UUID correlation
    ) {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(run, "run");
        Objects.requireNonNull(periodId, "periodId");
        Objects.requireNonNull(book, "book");
        ChartCatalog.requireActiveTransaction(conn);

        UUID id = UUID.nameUUIDFromBytes(("close_step:" + run + ":" + periodId + ":" + book + ":" + step).getBytes(StandardCharsets.UTF_8));
        String sql = """
            INSERT INTO ledger.close_step
                (run, id, period, step, book, state, checkpoint, digest, actor, correlation)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (run, period, book, step) DO UPDATE
            SET state = EXCLUDED.state,
                checkpoint = EXCLUDED.checkpoint,
                digest = EXCLUDED.digest,
                version = ledger.close_step.version + 1,
                updated_at = now(),
                actor = EXCLUDED.actor,
                correlation = EXCLUDED.correlation
            RETURNING id, run, period, book, step, state, checkpoint, digest, version
            """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, run);
            ps.setObject(2, id);
            ps.setObject(3, periodId);
            ps.setString(4, step);
            ps.setString(5, book.name());
            ps.setString(6, state);
            ps.setString(7, checkpoint);
            ps.setString(8, digest);
            ps.setObject(9, actor);
            ps.setObject(10, correlation);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return mapCloseStep(rs);
            }
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "recordCloseStep");
        }
    }

    public static Optional<PeriodRecord.CloseStepRecord> getCloseStep(
        Connection conn,
        UUID run,
        UUID periodId,
        Book book,
        String step
    ) {
        String sql = """
            SELECT id, run, period, book, step, state, checkpoint, digest, version
            FROM ledger.close_step
            WHERE run = ? AND period = ? AND book = ? AND step = ?
            """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, run);
            ps.setObject(2, periodId);
            ps.setString(3, book.name());
            ps.setString(4, step);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapCloseStep(rs)) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "getCloseStep");
        }
    }

    public static List<PeriodRecord.CloseStepRecord> listCloseSteps(Connection conn, UUID run, UUID periodId) {
        String sql = """
            SELECT id, run, period, book, step, state, checkpoint, digest, version
            FROM ledger.close_step
            WHERE run = ? AND period = ?
            ORDER BY book, step
            """;
        List<PeriodRecord.CloseStepRecord> result = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, run);
            ps.setObject(2, periodId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.add(mapCloseStep(rs));
                }
            }
            return result;
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "listCloseSteps");
        }
    }

    /**
     * Executes resumable close steps for each book (skipping already COMPLETED checkpoints unless re-verified)
     * and seals a CLOSING period once trial balances, positions and reciprocals reconcile.
     */
    public static PeriodRecord.CloseReport closeAndSealPeriod(
        Connection conn,
        UUID run,
        UUID periodId,
        List<Book> books,
        Instant sealedAt,
        UUID actor,
        UUID correlation
    ) {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(run, "run");
        Objects.requireNonNull(periodId, "periodId");
        Objects.requireNonNull(books, "books");
        Objects.requireNonNull(sealedAt, "sealedAt");
        ChartCatalog.requireActiveTransaction(conn);

        PeriodRecord period = lockPeriodExclusive(conn, run, periodId);
        if (period.state() == PeriodState.OPEN) {
            throw new AccountingException(
                AccountingException.ErrorCode.INVALID_REQUEST,
                "Roll period " + periodId + " to CLOSING before sealing"
            );
        }

        List<TrialBalance> trialBalances = new ArrayList<>();
        List<PeriodRecord.CloseStepRecord> steps = new ArrayList<>();
        StringBuilder consolidated = new StringBuilder();
        consolidated.append("seal|").append(run).append('|').append(period.businessDate());

        for (Book book : books) {
            TrialBalance tb = LedgerService.trialBalance(conn, run, book, period.businessDate());
            if (!tb.isBalanced()) {
                throw new AccountingException(
                    AccountingException.ErrorCode.UNBALANCED_BOOK,
                    "Trial balance unbalanced in book " + book + ": D=" + tb.grossDebits() + " C=" + tb.grossCredits()
                );
            }
            trialBalances.add(tb);
            consolidated.append('|').append(book.name()).append('=').append(tb.digest());

            steps.add(ensureStepCompleted(
                conn, run, periodId, book, STEP_VERIFY_TRIAL_BALANCE,
                "through:" + period.businessDate(), tb.digest(), actor, correlation
            ));

            RebuildReport rebuild = PositionService.verifyPositions(conn, run);
            if (!rebuild.isClean()) {
                throw new AccountingException(
                    AccountingException.ErrorCode.DATABASE_ERROR,
                    "Position reconciliation drift detected before close: " + rebuild.driftedAccounts() + " accounts"
                );
            }
            String posDigest = MoneyMath.sha256Hex("positions|" + run + "|" + book + "|" + rebuild.accountsChecked());
            steps.add(ensureStepCompleted(
                conn, run, periodId, book, STEP_RECONCILE_POSITIONS,
                "accounts:" + rebuild.accountsChecked(), posDigest, actor, correlation
            ));

            String recDigest = LedgerService.reciprocalReconciliationDigest(conn, run, period.businessDate());
            steps.add(ensureStepCompleted(
                conn, run, periodId, book, STEP_RECONCILE_RECIPROCALS,
                "through:" + period.businessDate(), recDigest, actor, correlation
            ));

            String sealStepDigest = MoneyMath.sha256Hex(tb.digest() + "|" + posDigest + "|" + recDigest);
            steps.add(ensureStepCompleted(
                conn, run, periodId, book, STEP_SEAL_DIGEST,
                "sealed:" + period.businessDate(), sealStepDigest, actor, correlation
            ));
        }

        String consolidatedDigest = MoneyMath.sha256Hex(consolidated.toString());

        PeriodRecord sealedPeriod;
        if (period.state() == PeriodState.SEALED) {
            sealedPeriod = period;
        } else {
            String sealSql = """
                UPDATE ledger.period
                SET state = 'SEALED', sealed = ?, version = version + 1, updated_at = now(), actor = ?, correlation = ?
                WHERE run = ? AND id = ?
                RETURNING id, run, business_date, state, cutoff, sealed, version
                """;
            try (PreparedStatement ps = conn.prepareStatement(sealSql)) {
                ps.setTimestamp(1, Timestamp.from(sealedAt));
                ps.setObject(2, actor);
                ps.setObject(3, correlation);
                ps.setObject(4, run);
                ps.setObject(5, periodId);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    sealedPeriod = mapPeriod(rs);
                }
            } catch (SQLException ex) {
                throw AccountingException.fromSql(ex, "closeAndSealPeriod.seal");
            }
        }

        return new PeriodRecord.CloseReport(sealedPeriod, steps, trialBalances, consolidatedDigest);
    }

    private static PeriodRecord.CloseStepRecord ensureStepCompleted(
        Connection conn,
        UUID run,
        UUID periodId,
        Book book,
        String step,
        String checkpoint,
        String digest,
        UUID actor,
        UUID correlation
    ) {
        Optional<PeriodRecord.CloseStepRecord> existing = getCloseStep(conn, run, periodId, book, step);
        if (existing.isPresent() && "COMPLETED".equals(existing.get().state())) {
            if (!digest.equals(existing.get().digest())) {
                throw new AccountingException(
                    AccountingException.ErrorCode.EFFECT_CONFLICT,
                    "Close step " + step + " digest mismatch on restart for book " + book
                );
            }
            return existing.get();
        }
        return recordCloseStep(conn, run, periodId, book, step, "COMPLETED", checkpoint, digest, actor, correlation);
    }

    static PeriodRecord lockPeriodShare(Connection conn, UUID run, UUID periodId) {
        String sql = """
            SELECT id, run, business_date, state, cutoff, sealed, version
            FROM ledger.period
            WHERE run = ? AND id = ?
            FOR SHARE
            """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, run);
            ps.setObject(2, periodId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new AccountingException(AccountingException.ErrorCode.PERIOD_NOT_FOUND, "Unknown period " + periodId);
                }
                return mapPeriod(rs);
            }
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "lockPeriodShare");
        }
    }

    static PeriodRecord lockPeriodExclusive(Connection conn, UUID run, UUID periodId) {
        String sql = """
            SELECT id, run, business_date, state, cutoff, sealed, version
            FROM ledger.period
            WHERE run = ? AND id = ?
            FOR UPDATE
            """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, run);
            ps.setObject(2, periodId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new AccountingException(AccountingException.ErrorCode.PERIOD_NOT_FOUND, "Unknown period " + periodId);
                }
                return mapPeriod(rs);
            }
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "lockPeriodExclusive");
        }
    }

    private static PeriodRecord mapPeriod(ResultSet rs) throws SQLException {
        Timestamp cutoff = rs.getTimestamp("cutoff");
        Timestamp sealed = rs.getTimestamp("sealed");
        return new PeriodRecord(
            rs.getObject("id", UUID.class),
            rs.getObject("run", UUID.class),
            rs.getDate("business_date").toLocalDate(),
            PeriodState.valueOf(rs.getString("state")),
            cutoff == null ? null : cutoff.toInstant(),
            sealed == null ? null : sealed.toInstant(),
            rs.getLong("version")
        );
    }

    private static PeriodRecord.CloseStepRecord mapCloseStep(ResultSet rs) throws SQLException {
        return new PeriodRecord.CloseStepRecord(
            rs.getObject("id", UUID.class),
            rs.getObject("run", UUID.class),
            rs.getObject("period", UUID.class),
            Book.valueOf(rs.getString("book")),
            rs.getString("step"),
            rs.getString("state"),
            rs.getString("checkpoint"),
            rs.getString("digest"),
            rs.getLong("version")
        );
    }
}
