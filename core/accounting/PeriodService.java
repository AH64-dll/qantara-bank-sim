package bank.accounting;

import java.math.BigInteger;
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
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Transaction-participating period lifecycle, date roll, resumable close steps and dated sealing.
 * Date-close verification and digests are derived solely from immutable dated journals through
 * period cutoff plus permitted close adjustments, keeping live PositionService verification separate.
 */
public final class PeriodService {

    public static final String STEP_VERIFY_TRIAL_BALANCE = "VERIFY_TRIAL_BALANCE";
    public static final String STEP_RECONCILE_POSITIONS = "RECONCILE_POSITIONS";
    public static final String STEP_RECONCILE_RECIPROCALS = "RECONCILE_RECIPROCALS";
    public static final String STEP_SEAL_DIGEST = "SEAL_DIGEST";

    private static final String ELIGIBLE_JOURNAL_PREDICATE = """
        p.business_date <= ?
        AND (
            j.kind IN ('CLOSE_ADJUSTMENT', 'YEAR_CLOSE')
            OR (p.cutoff IS NOT NULL AND j.posted <= p.cutoff)
        )
        """;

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

        acquirePeriodLifecycleLock(conn, run);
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

        acquirePeriodLifecycleLock(conn, run);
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

        ensureNoPostCutoffNonAdjustmentsForPeriod(conn, run, closingPeriodId, current.businessDate(), cutoff);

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
     * Upserts a resumable close step checkpoint for (run, period, book, step) on a CLOSING period.
     * Rejected once the period is SEALED or while still OPEN.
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
        Objects.requireNonNull(step, "step");
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(checkpoint, "checkpoint");
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(correlation, "correlation");
        ChartCatalog.requireActiveTransaction(conn);

        PeriodRecord period = lockPeriodShare(conn, run, periodId);
        if (period.state() == PeriodState.SEALED) {
            throw new AccountingException(
                AccountingException.ErrorCode.PERIOD_CLOSED,
                "Cannot record close step for SEALED period " + periodId
            );
        }
        if (period.state() == PeriodState.OPEN) {
            throw new AccountingException(
                AccountingException.ErrorCode.INVALID_REQUEST,
                "Roll period " + periodId + " to CLOSING before recording close steps"
            );
        }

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
     * Executes resumable dated close steps for all active books and seals a CLOSING period once
     * dated trial balances, dated subledger positions, dated reciprocals and source sets verify.
     * Re-running on an already SEALED period re-verifies all immutable dated digests without
     * mutating ledger.period or ledger.close_step and remains stable under concurrent Day N+1 activity.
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
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(correlation, "correlation");
        ChartCatalog.requireActiveTransaction(conn);

        if (books.isEmpty()) {
            throw new AccountingException(
                AccountingException.ErrorCode.INVALID_REQUEST,
                "Close requires at least one book"
            );
        }
        EnumSet<Book> requestedBooks = EnumSet.noneOf(Book.class);
        for (Book book : books) {
            if (book == null) {
                throw new AccountingException(
                    AccountingException.ErrorCode.INVALID_REQUEST,
                    "Close books list must not contain null"
                );
            }
            requestedBooks.add(book);
        }

        acquirePeriodLifecycleLock(conn, run);

        PeriodRecord targetSnapshot = getPeriod(conn, run, periodId)
            .orElseThrow(() -> new AccountingException(AccountingException.ErrorCode.PERIOD_NOT_FOUND, "Unknown period " + periodId));

        // Lock all earlier periods in ascending business_date order and require every earlier period to be SEALED.
        verifyEarlierPeriodsSealed(conn, run, targetSnapshot.businessDate());

        // Acquire exclusive gate on target period (drains in-flight close adjustments; does not touch Day N+1).
        PeriodRecord period = lockPeriodExclusive(conn, run, periodId);
        if (period.state() == PeriodState.OPEN) {
            throw new AccountingException(
                AccountingException.ErrorCode.INVALID_REQUEST,
                "Roll period " + periodId + " to CLOSING before sealing"
            );
        }
        if (period.cutoff() == null) {
            throw new AccountingException(
                AccountingException.ErrorCode.INVALID_REQUEST,
                "Period " + periodId + " is missing cutoff timestamp"
            );
        }
        if (period.state() == PeriodState.CLOSING && sealedAt.isBefore(period.cutoff())) {
            throw new AccountingException(
                AccountingException.ErrorCode.INVALID_REQUEST,
                "sealedAt " + sealedAt + " cannot precede period cutoff " + period.cutoff()
            );
        }

        // Enforce full coverage of all active books (active GL chart, dated lines, or recorded close steps).
        EnumSet<Book> activeBooks = findActiveBooks(conn, run, periodId, period.businessDate());
        if (!requestedBooks.containsAll(activeBooks)) {
            EnumSet<Book> missing = EnumSet.copyOf(activeBooks);
            missing.removeAll(requestedBooks);
            throw new AccountingException(
                AccountingException.ErrorCode.INVALID_REQUEST,
                "Close for period " + period.businessDate() + " must cover all active books "
                    + activeBooks + "; missing " + missing
            );
        }

        // Ensure no ordinary/reversal journal through this business date violates its period cutoff.
        ensureAllJournalsThroughDateEligible(conn, run, period.businessDate());

        // Dated cross-book reciprocal reconciliation (eligible journals only; never reads mutable pair state).
        DatedReciprocalResult recip = reconcileDatedReciprocals(conn, run, period.businessDate());

        List<TrialBalance> trialBalances = new ArrayList<>();
        List<PeriodRecord.CloseStepRecord> steps = new ArrayList<>();
        StringBuilder consolidated = new StringBuilder();
        consolidated.append("seal|").append(run)
            .append('|').append(period.id())
            .append('|').append(period.businessDate())
            .append('|').append(period.cutoff());

        for (Book book : requestedBooks) {
            TrialBalance tb = datedTrialBalance(conn, run, book, period.businessDate());
            if (!tb.isBalanced()) {
                throw new AccountingException(
                    AccountingException.ErrorCode.UNBALANCED_BOOK,
                    "Trial balance unbalanced in book " + book + ": D=" + tb.grossDebits() + " C=" + tb.grossCredits()
                );
            }
            trialBalances.add(tb);

            steps.add(ensureStepCompleted(
                conn, period, book, STEP_VERIFY_TRIAL_BALANCE,
                "through:" + period.businessDate(), tb.digest(), actor, correlation
            ));

            DatedPositionResult pos = reconcileDatedPositions(conn, run, book, period.businessDate(), tb);
            steps.add(ensureStepCompleted(
                conn, period, book, STEP_RECONCILE_POSITIONS,
                pos.checkpoint(), pos.digest(), actor, correlation
            ));

            steps.add(ensureStepCompleted(
                conn, period, book, STEP_RECONCILE_RECIPROCALS,
                "through:" + period.businessDate() + ":pairs=" + recip.pairCount(), recip.digest(), actor, correlation
            ));

            DatedSourceSet sourceSet = datedSourceSet(conn, run, book, period.businessDate());
            String sealStepDigest = MoneyMath.sha256Hex(
                "seal_step|" + run + "|" + period.id() + "|" + period.businessDate() + "|" + period.cutoff()
                    + "|" + book.name() + "|" + tb.digest() + "|" + pos.digest() + "|" + recip.digest()
                    + "|" + sourceSet.digest()
            );
            steps.add(ensureStepCompleted(
                conn, period, book, STEP_SEAL_DIGEST,
                "sealed:" + period.businessDate() + ":journals=" + sourceSet.journalCount(),
                sealStepDigest, actor, correlation
            ));

            consolidated.append('|').append(book.name()).append('=').append(sealStepDigest);
        }

        String consolidatedDigest = MoneyMath.sha256Hex(consolidated.toString());

        PeriodRecord sealedPeriod;
        if (period.state() == PeriodState.SEALED) {
            ensureNoIncompleteCloseSteps(conn, run, periodId, period.businessDate());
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

        return new PeriodRecord.CloseReport(sealedPeriod, List.copyOf(steps), List.copyOf(trialBalances), consolidatedDigest);
    }

    /**
     * Computes exact dated trial balance for a single book from eligible journals through throughDate
     * (ordinary/reversal through each period's cutoff plus permitted close/year-close adjustments).
     */
    static TrialBalance datedTrialBalance(Connection conn, UUID run, Book book, LocalDate throughDate) {
        String sql = """
            SELECT
                g.code,
                r.name,
                g.normal_side,
                g.class,
                COALESCE(SUM(CASE WHEN l.side = 'D' THEN l.amount::numeric ELSE 0 END), 0) AS total_d,
                COALESCE(SUM(CASE WHEN l.side = 'C' THEN l.amount::numeric ELSE 0 END), 0) AS total_c
            FROM ledger.line l
            JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
            JOIN ledger.chart_rule r ON r.code = g.code
            JOIN ledger.journal j ON j.run = l.run AND j.id = l.journal
            JOIN ledger.period p ON p.run = j.run AND p.id = j.period
            WHERE l.run = ?
              AND l.book = ?
              AND\s""" + ELIGIBLE_JOURNAL_PREDICATE + """
            GROUP BY g.code, r.name, g.normal_side, g.class
            ORDER BY g.code ASC
            """;
        List<TrialBalance.Line> lines = new ArrayList<>();
        BigInteger grossD = BigInteger.ZERO;
        BigInteger grossC = BigInteger.ZERO;
        StringBuilder digestInput = new StringBuilder();
        digestInput.append("tb|").append(run).append('|').append(book.name()).append('|').append(throughDate);

        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, run);
            ps.setString(2, book.name());
            ps.setDate(3, Date.valueOf(throughDate));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String code = rs.getString("code");
                    String name = rs.getString("name");
                    Side normalSide = Side.valueOf(rs.getString("normal_side"));
                    GlClass glClass = GlClass.valueOf(rs.getString("class"));
                    BigInteger d = rs.getBigDecimal("total_d").toBigIntegerExact();
                    BigInteger c = rs.getBigDecimal("total_c").toBigIntegerExact();
                    BigInteger net = normalSide == Side.D ? d.subtract(c) : c.subtract(d);
                    grossD = grossD.add(d);
                    grossC = grossC.add(c);
                    lines.add(new TrialBalance.Line(code, name, normalSide, glClass, d, c, net));
                    digestInput.append('\n').append(code).append('|').append(d).append('|').append(c);
                }
            }
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "datedTrialBalance");
        }

        digestInput.append("\nTOTAL|").append(grossD).append('|').append(grossC);
        return new TrialBalance(run, book, throughDate, List.copyOf(lines), grossD, grossC, MoneyMath.sha256Hex(digestInput.toString()));
    }

    /**
     * Reconciles dated customer deposit accounts (2010/2020), overdraft facilities (1220) and
     * cash units (1010/1020/1030) against the dated trial balance using only eligible journals
     * through throughDate, never touching live accounts.position or accounts.hold.
     */
    private static DatedPositionResult reconcileDatedPositions(
        Connection conn,
        UUID run,
        Book book,
        LocalDate throughDate,
        TrialBalance tb
    ) {
        StringBuilder digestInput = new StringBuilder();
        digestInput.append("dated_positions|").append(run).append('|').append(book.name()).append('|').append(throughDate);

        // 1. Dated account subledger (deposit GL 2010/2020 and per-account sequences).
        String accountSql = """
            SELECT
                l.account,
                COALESCE(SUM(CASE WHEN g.code IN ('2010', '2020') AND l.side = 'C' THEN l.amount::numeric
                                  WHEN g.code IN ('2010', '2020') AND l.side = 'D' THEN -l.amount::numeric
                                  ELSE 0 END), 0) AS net_booked,
                COALESCE(SUM(CASE WHEN l.side = 'D' THEN l.amount::numeric ELSE 0 END), 0) AS total_d,
                COALESCE(SUM(CASE WHEN l.side = 'C' THEN l.amount::numeric ELSE 0 END), 0) AS total_c,
                COUNT(*) AS line_count,
                MAX(l.account_seq) AS max_seq
            FROM ledger.line l
            JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
            JOIN ledger.journal j ON j.run = l.run AND j.id = l.journal
            JOIN ledger.period p ON p.run = j.run AND p.id = j.period
            WHERE l.run = ?
              AND l.book = ?
              AND l.account IS NOT NULL
              AND\s""" + ELIGIBLE_JOURNAL_PREDICATE + """
            GROUP BY l.account
            ORDER BY l.account ASC
            """;
        int accountCount = 0;
        BigInteger sumBooked = BigInteger.ZERO;
        try (PreparedStatement ps = conn.prepareStatement(accountSql)) {
            ps.setObject(1, run);
            ps.setString(2, book.name());
            ps.setDate(3, Date.valueOf(throughDate));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    UUID accountId = rs.getObject("account", UUID.class);
                    BigInteger netBooked = rs.getBigDecimal("net_booked").toBigIntegerExact();
                    BigInteger totalD = rs.getBigDecimal("total_d").toBigIntegerExact();
                    BigInteger totalC = rs.getBigDecimal("total_c").toBigIntegerExact();
                    long lineCount = rs.getLong("line_count");
                    int maxSeq = rs.getInt("max_seq");
                    accountCount++;
                    sumBooked = sumBooked.add(netBooked);
                    digestInput.append("\nACCT|").append(accountId)
                        .append('|').append(netBooked)
                        .append('|').append(totalD)
                        .append('|').append(totalC)
                        .append('|').append(lineCount)
                        .append('|').append(maxSeq);
                }
            }
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "reconcileDatedPositions.accounts");
        }

        BigInteger tbDeposits = trialBalanceNet(tb, "2010").add(trialBalanceNet(tb, "2020"));
        if (!sumBooked.equals(tbDeposits)) {
            throw new AccountingException(
                AccountingException.ErrorCode.DATABASE_ERROR,
                "Dated deposit subledger drift in book " + book + " through " + throughDate
                    + ": subledger=" + sumBooked + " vs TB(2010+2020)=" + tbDeposits
            );
        }

        // 2. Dated overdraft utilization subledger (GL 1220 grouped by facility contract).
        String facilitySql = """
            SELECT
                d.contract AS facility,
                COALESCE(SUM(CASE WHEN l.side = 'D' THEN l.amount::numeric ELSE -l.amount::numeric END), 0) AS utilized
            FROM ledger.line l
            JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
            JOIN ledger.line_detail d ON d.run = l.run AND d.journal = l.journal AND d.seq = l.seq AND d.contract IS NOT NULL
            JOIN ledger.journal j ON j.run = l.run AND j.id = l.journal
            JOIN ledger.period p ON p.run = j.run AND p.id = j.period
            WHERE l.run = ?
              AND l.book = ?
              AND g.code = '1220'
              AND\s""" + ELIGIBLE_JOURNAL_PREDICATE + """
            GROUP BY d.contract
            ORDER BY d.contract ASC
            """;
        int facilityCount = 0;
        BigInteger sumOverdraft = BigInteger.ZERO;
        try (PreparedStatement ps = conn.prepareStatement(facilitySql)) {
            ps.setObject(1, run);
            ps.setString(2, book.name());
            ps.setDate(3, Date.valueOf(throughDate));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    UUID facilityId = rs.getObject("facility", UUID.class);
                    BigInteger utilized = rs.getBigDecimal("utilized").toBigIntegerExact();
                    if (utilized.signum() < 0) {
                        throw new AccountingException(
                            AccountingException.ErrorCode.OVERDRAFT_EXCEEDED,
                            "Negative dated GL 1220 utilization for facility " + facilityId + " through " + throughDate
                        );
                    }
                    facilityCount++;
                    sumOverdraft = sumOverdraft.add(utilized);
                    digestInput.append("\nFACILITY|").append(facilityId).append('|').append(utilized);
                }
            }
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "reconcileDatedPositions.facilities");
        }

        BigInteger tbOverdraft = trialBalanceNet(tb, "1220");
        if (!sumOverdraft.equals(tbOverdraft)) {
            throw new AccountingException(
                AccountingException.ErrorCode.DATABASE_ERROR,
                "Dated overdraft subledger drift in book " + book + " through " + throughDate
                    + ": subledger=" + sumOverdraft + " vs TB(1220)=" + tbOverdraft
            );
        }

        // 3. Dated cash unit subledger (GL 1010/1020/1030).
        String cashSql = """
            SELECT
                l.cash_unit,
                COALESCE(SUM(CASE WHEN l.side = 'D' THEN l.amount::numeric ELSE -l.amount::numeric END), 0) AS net_debit
            FROM ledger.line l
            JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
            JOIN ledger.journal j ON j.run = l.run AND j.id = l.journal
            JOIN ledger.period p ON p.run = j.run AND p.id = j.period
            WHERE l.run = ?
              AND l.book = ?
              AND g.code IN ('1010', '1020', '1030')
              AND l.cash_unit IS NOT NULL
              AND\s""" + ELIGIBLE_JOURNAL_PREDICATE + """
            GROUP BY l.cash_unit
            ORDER BY l.cash_unit ASC
            """;
        int cashUnitCount = 0;
        BigInteger sumCash = BigInteger.ZERO;
        try (PreparedStatement ps = conn.prepareStatement(cashSql)) {
            ps.setObject(1, run);
            ps.setString(2, book.name());
            ps.setDate(3, Date.valueOf(throughDate));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    UUID cashUnitId = rs.getObject("cash_unit", UUID.class);
                    BigInteger netDebit = rs.getBigDecimal("net_debit").toBigIntegerExact();
                    cashUnitCount++;
                    sumCash = sumCash.add(netDebit);
                    digestInput.append("\nCASH|").append(cashUnitId).append('|').append(netDebit);
                }
            }
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "reconcileDatedPositions.cashUnits");
        }

        BigInteger tbCash = trialBalanceNet(tb, "1010")
            .add(trialBalanceNet(tb, "1020"))
            .add(trialBalanceNet(tb, "1030"));
        if (!sumCash.equals(tbCash)) {
            throw new AccountingException(
                AccountingException.ErrorCode.DATABASE_ERROR,
                "Dated cash unit subledger drift in book " + book + " through " + throughDate
                    + ": subledger=" + sumCash + " vs TB(1010+1020+1030)=" + tbCash
            );
        }

        digestInput.append("\nTOTAL|accts=").append(accountCount)
            .append("|booked=").append(sumBooked)
            .append("|facilities=").append(facilityCount)
            .append("|overdraft=").append(sumOverdraft)
            .append("|cash_units=").append(cashUnitCount)
            .append("|cash=").append(sumCash);

        String checkpoint = "dated:" + throughDate
            + ":accounts=" + accountCount
            + ":facilities=" + facilityCount
            + ":cash_units=" + cashUnitCount;
        return new DatedPositionResult(checkpoint, MoneyMath.sha256Hex(digestInput.toString()));
    }

    private static DatedReciprocalResult reconcileDatedReciprocals(Connection conn, UUID run, LocalDate throughDate) {
        String bookSql = """
            SELECT
                g.code,
                l.book,
                COALESCE(SUM(CASE WHEN l.side = 'D' THEN l.amount::numeric ELSE -l.amount::numeric END), 0) AS net_debit
            FROM ledger.line l
            JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
            JOIN ledger.journal j ON j.run = l.run AND j.id = l.journal
            JOIN ledger.period p ON p.run = j.run AND p.id = j.period
            WHERE l.run = ?
              AND g.code IN ('1120', '2120')
              AND\s""" + ELIGIBLE_JOURNAL_PREDICATE + """
            GROUP BY g.code, l.book
            ORDER BY g.code ASC, l.book ASC
            """;
        BigInteger total1120NetDebit = BigInteger.ZERO;
        BigInteger total2120NetCredit = BigInteger.ZERO;
        StringBuilder sb = new StringBuilder("dated_recip|").append(run).append('|').append(throughDate);

        try (PreparedStatement ps = conn.prepareStatement(bookSql)) {
            ps.setObject(1, run);
            ps.setDate(2, Date.valueOf(throughDate));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String code = rs.getString("code");
                    String book = rs.getString("book");
                    BigInteger netDebit = rs.getBigDecimal("net_debit").toBigIntegerExact();
                    if ("1120".equals(code)) {
                        total1120NetDebit = total1120NetDebit.add(netDebit);
                    } else {
                        total2120NetCredit = total2120NetCredit.add(netDebit.negate());
                    }
                    sb.append("\nBOOK|").append(code).append(':').append(book).append('=').append(netDebit);
                }
            }
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "reconcileDatedReciprocals.book");
        }

        if (!total1120NetDebit.equals(total2120NetCredit)) {
            throw new AccountingException(
                AccountingException.ErrorCode.RECIPROCAL_MISMATCH,
                "Unmatched dated reciprocal balances across books through " + throughDate
                    + ": 1120=" + total1120NetDebit + " vs 2120=" + total2120NetCredit
            );
        }

        // Per-pair dated reconciliation (never reads mutable ledger.reciprocal_pair.state).
        String pairSql = """
            SELECT
                d.pair,
                rp.source_book,
                rp.destination_book,
                COALESCE(SUM(CASE WHEN g.code = '1120' AND l.book = rp.destination_book
                                  THEN (CASE WHEN l.side = 'D' THEN l.amount::numeric ELSE -l.amount::numeric END)
                                  ELSE 0 END), 0) AS net_1120_debit,
                COALESCE(SUM(CASE WHEN g.code = '2120' AND l.book = rp.source_book
                                  THEN (CASE WHEN l.side = 'C' THEN l.amount::numeric ELSE -l.amount::numeric END)
                                  ELSE 0 END), 0) AS net_2120_credit
            FROM ledger.line l
            JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
            JOIN ledger.line_detail d ON d.run = l.run AND d.journal = l.journal AND d.seq = l.seq AND d.pair IS NOT NULL
            JOIN ledger.reciprocal_pair rp ON rp.run = d.run AND rp.id = d.pair
            JOIN ledger.journal j ON j.run = l.run AND j.id = l.journal
            JOIN ledger.period p ON p.run = j.run AND p.id = j.period
            WHERE l.run = ?
              AND g.code IN ('1120', '2120')
              AND\s""" + ELIGIBLE_JOURNAL_PREDICATE + """
            GROUP BY d.pair, rp.source_book, rp.destination_book
            ORDER BY d.pair ASC
            """;
        int pairCount = 0;
        BigInteger pairSum1120 = BigInteger.ZERO;
        BigInteger pairSum2120 = BigInteger.ZERO;
        try (PreparedStatement ps = conn.prepareStatement(pairSql)) {
            ps.setObject(1, run);
            ps.setDate(2, Date.valueOf(throughDate));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    UUID pairId = rs.getObject("pair", UUID.class);
                    String srcBook = rs.getString("source_book");
                    String dstBook = rs.getString("destination_book");
                    BigInteger net1120 = rs.getBigDecimal("net_1120_debit").toBigIntegerExact();
                    BigInteger net2120 = rs.getBigDecimal("net_2120_credit").toBigIntegerExact();
                    if (!net1120.equals(net2120)) {
                        throw new AccountingException(
                            AccountingException.ErrorCode.RECIPROCAL_MISMATCH,
                            "Dated reciprocal pair " + pairId + " mismatched through " + throughDate
                                + ": 1120=" + net1120 + " vs 2120=" + net2120
                        );
                    }
                    pairCount++;
                    pairSum1120 = pairSum1120.add(net1120);
                    pairSum2120 = pairSum2120.add(net2120);
                    sb.append("\nPAIR|").append(pairId)
                        .append('|').append(srcBook).append("->").append(dstBook)
                        .append('|').append(net1120);
                }
            }
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "reconcileDatedReciprocals.pair");
        }

        if (!pairSum1120.equals(total1120NetDebit) || !pairSum2120.equals(total2120NetCredit)) {
            throw new AccountingException(
                AccountingException.ErrorCode.RECIPROCAL_MISMATCH,
                "Dated reciprocal pair totals do not match GL 1120/2120 totals through " + throughDate
            );
        }

        sb.append("\nTOTAL|pairs=").append(pairCount)
            .append("|1120=").append(total1120NetDebit)
            .append("|2120=").append(total2120NetCredit);
        return new DatedReciprocalResult(pairCount, MoneyMath.sha256Hex(sb.toString()));
    }

    private static DatedSourceSet datedSourceSet(Connection conn, UUID run, Book book, LocalDate throughDate) {
        String sql = """
            SELECT
                j.id,
                j.period,
                p.business_date,
                j.kind,
                j.effect,
                j.payload_digest,
                j.posted,
                COUNT(l.seq) AS line_count,
                COALESCE(SUM(CASE WHEN l.side = 'D' THEN l.amount::numeric ELSE 0 END), 0) AS debits,
                COALESCE(SUM(CASE WHEN l.side = 'C' THEN l.amount::numeric ELSE 0 END), 0) AS credits
            FROM ledger.journal j
            JOIN ledger.period p ON p.run = j.run AND p.id = j.period
            JOIN ledger.line l ON l.run = j.run AND l.journal = j.id
            WHERE j.run = ?
              AND l.book = ?
              AND\s""" + ELIGIBLE_JOURNAL_PREDICATE + """
            GROUP BY j.id, j.period, p.business_date, j.kind, j.effect, j.payload_digest, j.posted
            ORDER BY p.business_date ASC, j.posted ASC, j.id ASC
            """;
        StringBuilder sb = new StringBuilder("source_set|")
            .append(run).append('|').append(book.name()).append('|').append(throughDate);
        int journalCount = 0;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, run);
            ps.setString(2, book.name());
            ps.setDate(3, Date.valueOf(throughDate));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    UUID journalId = rs.getObject("id", UUID.class);
                    UUID jPeriodId = rs.getObject("period", UUID.class);
                    LocalDate bizDate = rs.getDate("business_date").toLocalDate();
                    String kind = rs.getString("kind");
                    String effect = rs.getString("effect");
                    String payloadDigest = rs.getString("payload_digest");
                    Instant posted = rs.getTimestamp("posted").toInstant();
                    long lineCount = rs.getLong("line_count");
                    BigInteger debits = rs.getBigDecimal("debits").toBigIntegerExact();
                    BigInteger credits = rs.getBigDecimal("credits").toBigIntegerExact();
                    if (!debits.equals(credits)) {
                        throw new AccountingException(
                            AccountingException.ErrorCode.UNBALANCED_BOOK,
                            "Journal " + journalId + " unbalanced in book " + book + ": D=" + debits + " C=" + credits
                        );
                    }
                    journalCount++;
                    sb.append('\n').append(journalId)
                        .append('|').append(jPeriodId)
                        .append('|').append(bizDate)
                        .append('|').append(kind)
                        .append('|').append(effect)
                        .append('|').append(payloadDigest)
                        .append('|').append(posted)
                        .append('|').append(lineCount)
                        .append('|').append(debits)
                        .append('|').append(credits);
                }
            }
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "datedSourceSet");
        }
        sb.append("\nCOUNT|").append(journalCount);
        return new DatedSourceSet(journalCount, MoneyMath.sha256Hex(sb.toString()));
    }

    private static EnumSet<Book> findActiveBooks(Connection conn, UUID run, UUID periodId, LocalDate businessDate) {
        String sql = """
            SELECT DISTINCT book
            FROM (
                SELECT g.book
                FROM ledger.gl_account g
                WHERE g.run = ?
                  AND g.active_from <= ?
                  AND (g.retired IS NULL OR g.retired >= ?)
                UNION
                SELECT l.book
                FROM ledger.line l
                JOIN ledger.journal j ON j.run = l.run AND j.id = l.journal
                JOIN ledger.period p ON p.run = j.run AND p.id = j.period
                WHERE l.run = ?
                  AND p.business_date <= ?
                UNION
                SELECT cs.book
                FROM ledger.close_step cs
                WHERE cs.run = ?
                  AND cs.period = ?
            ) active_books
            ORDER BY book ASC
            """;
        EnumSet<Book> result = EnumSet.noneOf(Book.class);
        Date sqlDate = Date.valueOf(businessDate);
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, run);
            ps.setDate(2, sqlDate);
            ps.setDate(3, sqlDate);
            ps.setObject(4, run);
            ps.setDate(5, sqlDate);
            ps.setObject(6, run);
            ps.setObject(7, periodId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.add(Book.valueOf(rs.getString("book")));
                }
            }
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "findActiveBooks");
        }
        return result;
    }

    private static void verifyEarlierPeriodsSealed(Connection conn, UUID run, LocalDate businessDate) {
        String sql = """
            SELECT id, business_date, state
            FROM ledger.period
            WHERE run = ? AND business_date < ?
            ORDER BY business_date ASC
            FOR SHARE
            """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, run);
            ps.setDate(2, Date.valueOf(businessDate));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    PeriodState state = PeriodState.valueOf(rs.getString("state"));
                    if (state != PeriodState.SEALED) {
                        LocalDate earlierDate = rs.getDate("business_date").toLocalDate();
                        throw new AccountingException(
                            AccountingException.ErrorCode.INVALID_REQUEST,
                            "Cannot seal period " + businessDate + " while earlier period "
                                + earlierDate + " is " + state
                        );
                    }
                }
            }
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "verifyEarlierPeriodsSealed");
        }
    }

    private static void ensureNoPostCutoffNonAdjustmentsForPeriod(
        Connection conn,
        UUID run,
        UUID periodId,
        LocalDate businessDate,
        Instant cutoff
    ) {
        String sql = """
            SELECT id, kind, posted
            FROM ledger.journal
            WHERE run = ?
              AND period = ?
              AND kind NOT IN ('CLOSE_ADJUSTMENT', 'YEAR_CLOSE')
              AND posted > ?
            LIMIT 1
            """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, run);
            ps.setObject(2, periodId);
            ps.setTimestamp(3, Timestamp.from(cutoff));
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    throw new AccountingException(
                        AccountingException.ErrorCode.INVALID_REQUEST,
                        "Cutoff " + cutoff + " precedes posted " + rs.getString("kind")
                            + " journal " + rs.getObject("id", UUID.class)
                            + " in period " + businessDate
                    );
                }
            }
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "ensureNoPostCutoffNonAdjustmentsForPeriod");
        }
    }

    private static void ensureAllJournalsThroughDateEligible(Connection conn, UUID run, LocalDate throughDate) {
        String sql = """
            SELECT j.id, j.kind, j.posted, p.business_date, p.cutoff
            FROM ledger.journal j
            JOIN ledger.period p ON p.run = j.run AND p.id = j.period
            WHERE j.run = ?
              AND p.business_date <= ?
              AND j.kind NOT IN ('CLOSE_ADJUSTMENT', 'YEAR_CLOSE')
              AND (p.cutoff IS NULL OR j.posted > p.cutoff)
            LIMIT 1
            """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, run);
            ps.setDate(2, Date.valueOf(throughDate));
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    throw new AccountingException(
                        AccountingException.ErrorCode.INVALID_REQUEST,
                        "Ineligible post-cutoff " + rs.getString("kind") + " journal "
                            + rs.getObject("id", UUID.class) + " in period "
                            + rs.getDate("business_date").toLocalDate()
                    );
                }
            }
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "ensureAllJournalsThroughDateEligible");
        }
    }

    private static void ensureNoIncompleteCloseSteps(Connection conn, UUID run, UUID periodId, LocalDate businessDate) {
        String sql = """
            SELECT book, step, state
            FROM ledger.close_step
            WHERE run = ? AND period = ? AND state <> 'COMPLETED'
            LIMIT 1
            """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, run);
            ps.setObject(2, periodId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    throw new AccountingException(
                        AccountingException.ErrorCode.EFFECT_CONFLICT,
                        "Sealed period " + businessDate + " has incomplete close step "
                            + rs.getString("step") + " for book " + rs.getString("book")
                    );
                }
            }
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "ensureNoIncompleteCloseSteps");
        }
    }

    private static PeriodRecord.CloseStepRecord ensureStepCompleted(
        Connection conn,
        PeriodRecord period,
        Book book,
        String step,
        String checkpoint,
        String digest,
        UUID actor,
        UUID correlation
    ) {
        Optional<PeriodRecord.CloseStepRecord> existing = getCloseStep(conn, period.run(), period.id(), book, step);
        if (period.state() == PeriodState.SEALED) {
            if (existing.isEmpty() || !"COMPLETED".equals(existing.get().state())) {
                throw new AccountingException(
                    AccountingException.ErrorCode.EFFECT_CONFLICT,
                    "Sealed period " + period.businessDate() + " is missing completed close step "
                        + step + " for book " + book
                );
            }
            if (!digest.equals(existing.get().digest())) {
                throw new AccountingException(
                    AccountingException.ErrorCode.EFFECT_CONFLICT,
                    "Sealed period " + period.businessDate() + " close step " + step
                        + " digest mismatch on retry for book " + book
                );
            }
            return existing.get();
        }
        if (existing.isPresent() && "COMPLETED".equals(existing.get().state())) {
            if (!digest.equals(existing.get().digest())) {
                throw new AccountingException(
                    AccountingException.ErrorCode.EFFECT_CONFLICT,
                    "Close step " + step + " digest mismatch on restart for book " + book
                );
            }
            return existing.get();
        }
        return recordCloseStep(conn, period.run(), period.id(), book, step, "COMPLETED", checkpoint, digest, actor, correlation);
    }

    private static BigInteger trialBalanceNet(TrialBalance tb, String glCode) {
        TrialBalance.Line line = tb.byCode(glCode);
        return line == null ? BigInteger.ZERO : line.netNormalBalance();
    }

    private static void acquirePeriodLifecycleLock(Connection conn, UUID run) {
        String sql = "SELECT pg_advisory_xact_lock(hashtextextended(?, 0))";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, "period-lifecycle:" + run);
            ps.execute();
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "acquirePeriodLifecycleLock");
        }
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

    private record DatedPositionResult(String checkpoint, String digest) {}

    private record DatedReciprocalResult(int pairCount, String digest) {}

    private record DatedSourceSet(int journalCount, String digest) {}
}
