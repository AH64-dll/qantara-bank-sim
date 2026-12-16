package bank.bootstrap;

import bank.access.AccessDeniedException;
import bank.access.AccessRequest;
import bank.access.AccessService;
import bank.accounting.AccountingException;
import bank.accounting.Book;
import bank.accounting.MoneyMath;
import bank.accounting.PeriodRecord;
import bank.accounting.PeriodService;
import bank.accounting.PeriodState;
import bank.accounting.TrialBalance;
import bank.contracts.BookTotals;
import bank.contracts.CloseRequest;
import bank.contracts.CloseSnapshot;
import bank.contracts.CloseStatus;
import bank.integration.CommandStore;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.sql.DataSource;

/**
 * Durable dated-close orchestrator composing PeriodService, CommandStore, AccessService,
 * and deterministic Ed25519 snapshot signing across process restarts.
 */
public final class CloseOrchestrator implements AutoCloseable {
    public static final String ACTION_CLOSE_PERIOD = "CLOSE_PERIOD";
    public static final String ACTION_VIEW_PERIOD = "VIEW_PERIOD";
    public static final String ACTION_VIEW_SNAPSHOT = "VIEW_SNAPSHOT";
    public static final String PURPOSE_FINANCE_CLOSE = "FINANCE_CLOSE";

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final List<Book> ACTIVE_BOOKS = List.of(Book.CONV, Book.ISL);

    @FunctionalInterface
    public interface ActiveWriterCheck {
        void assertActive(UUID runId) throws SQLException;

        default void assertActiveInTx(Connection tx, UUID runId) throws SQLException {
            assertActive(runId);
        }
    }

    private final DataSource dataSource;
    private final AccessService access;
    private final CommandStore commandStore;
    private final ClockService clock;
    private final CloseSigner signer;
    private final boolean pauseAfterRoll;
    private final long sealDelayMs;
    private final ActiveWriterCheck activeWriterCheck;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    public CloseOrchestrator(
            DataSource dataSource,
            AccessService access,
            ClockService clock,
            CloseSigner signer,
            boolean pauseAfterRoll,
            long sealDelayMs) {
        this(dataSource, access, clock, signer, pauseAfterRoll, sealDelayMs, runId -> {});
    }

    public CloseOrchestrator(
            DataSource dataSource,
            AccessService access,
            ClockService clock,
            CloseSigner signer,
            boolean pauseAfterRoll,
            long sealDelayMs,
            ActiveWriterCheck activeWriterCheck) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.access = Objects.requireNonNull(access, "access");
        this.commandStore = new CommandStore(dataSource);
        this.clock = Objects.requireNonNull(clock, "clock");
        this.signer = Objects.requireNonNull(signer, "signer");
        this.pauseAfterRoll = pauseAfterRoll;
        this.sealDelayMs = Math.max(0L, sealDelayMs);
        this.activeWriterCheck = activeWriterCheck != null ? activeWriterCheck : runId -> {};
    }

    /** Resume any durable ROLLED close jobs left over from a prior crash or restart. */
    public void resumePendingJobs() throws SQLException {
        if (pauseAfterRoll) {
            return;
        }
        List<UUID[]> pending = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT run, period FROM integration.close_job WHERE state = 'ROLLED' ORDER BY created_at ASC")) {
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    pending.add(new UUID[] { (UUID) rs.getObject(1), (UUID) rs.getObject(2) });
                }
            }
        }
        for (UUID[] pair : pending) {
            executor.submit(() -> {
                try {
                    sealPeriodJob(pair[0], pair[1]);
                } catch (Exception ex) {
                    System.err.println("Close resume failed for period " + pair[1] + ": " + ex.getMessage());
                }
            });
        }
    }

    public CloseStatus initiateClose(
            SessionStore.AuthenticatedActor principal,
            UUID periodId,
            String idempotencyKey,
            UUID correlationId,
            CloseRequest req) throws SQLException {
        Objects.requireNonNull(principal, "principal");
        Objects.requireNonNull(periodId, "periodId");
        Objects.requireNonNull(req, "req");
        if (req.clientInstructionId() == null || req.clientInstructionId().isBlank()
                || req.businessDate() == null || !req.businessDate().matches("^[0-9]{4}-[0-9]{2}-[0-9]{2}$")) {
            throw new IllegalArgumentException("INVALID_CLOSE_REQUEST");
        }
        LocalDate requestedDate = LocalDate.parse(req.businessDate());

        ObjectNode input = MAPPER.createObjectNode()
                .put("periodId", periodId.toString())
                .put("clientInstructionId", req.clientInstructionId())
                .put("businessDate", req.businessDate());

        CommandStore.Key key = new CommandStore.Key(
                principal.runId(), principal.actorId(), "bootstrap.period.close", idempotencyKey);

        CommandStore.Result res = commandStore.run(key, input,
                tx -> {
                    activeWriterCheck.assertActiveInTx(tx, principal.runId());
                    ClockService.RunClock now = clock.current(tx, principal.runId());
                    access.authorize(tx, AccessRequest.of(
                            principal.runId(), principal.actorId(),
                            ACTION_CLOSE_PERIOD, PURPOSE_FINANCE_CLOSE, principal.policy(),
                            "PERIOD", periodId, null, null, null, now.currentInstant(), correlationId, false));
                },
                tx -> {
                    activeWriterCheck.assertActiveInTx(tx, principal.runId());
                    ClockService.RunClock now = clock.current(tx, principal.runId());
                    PeriodRecord period = PeriodService.getPeriod(tx, principal.runId(), periodId)
                            .orElseThrow(() -> new AccountingException(
                                    AccountingException.ErrorCode.PERIOD_NOT_FOUND, "Unknown period"));
                    if (!period.businessDate().equals(requestedDate)) {
                        throw new AccountingException(
                                AccountingException.ErrorCode.INVALID_REQUEST,
                                "businessDate does not match period");
                    }

                    // Check if a job for this period already exists (idempotent by clientInstructionId).
                    Optional<CloseJobRow> existing = findCloseJob(tx, principal.runId(), periodId, true);
                    if (existing.isPresent()) {
                        CloseJobRow job = existing.get();
                        if (!job.clientInstructionId().equals(req.clientInstructionId())) {
                            throw new IllegalStateException("INTENT_CONFLICT");
                        }
                        int unresolved = countUnresolvedVariances(tx, principal.runId(), period.businessDate());
                        CloseStatus st = new CloseStatus(
                                period.id().toString(), period.businessDate().toString(),
                                period.state().name(), unresolved);
                        return new CommandStore.Result(202, MAPPER.valueToTree(st));
                    }

                    // Durable step 1: rollDate (migration 042 blocks rollover if any cash variance is unresolved).
                    Instant cutoff = now.currentInstant();
                    if (period.state() == PeriodState.OPEN) {
                        PeriodService.rollDate(
                                tx, principal.runId(), periodId, period.businessDate().plusDays(1),
                                cutoff, principal.actorId(), correlationId);
                    } else if (period.cutoff() != null) {
                        cutoff = period.cutoff();
                    }

                    String rollDigest = MoneyMath.sha256Hex("roll|" + principal.runId() + "|" + periodId + "|" + cutoff);
                    PeriodService.recordCloseStep(
                            tx, principal.runId(), periodId, Book.CONV, "ROLL_DATE",
                            "COMPLETED", "rolled:" + period.businessDate(),
                            rollDigest, principal.actorId(), correlationId);

                    try (PreparedStatement ps = tx.prepareStatement("""
                            INSERT INTO integration.close_job
                            (run, period, client_instruction_id, actor, correlation, business_date, cutoff, state)
                            VALUES (?, ?, ?, ?, ?, ?, ?, 'ROLLED')
                            """)) {
                        ps.setObject(1, principal.runId());
                        ps.setObject(2, periodId);
                        ps.setString(3, req.clientInstructionId());
                        ps.setObject(4, principal.actorId());
                        ps.setObject(5, correlationId);
                        ps.setDate(6, Date.valueOf(period.businessDate()));
                        ps.setTimestamp(7, Timestamp.from(cutoff));
                        ps.executeUpdate();
                    }

                    clock.advanceTo(tx, principal.runId(), cutoff.plusSeconds(1), period.businessDate().plusDays(1));
                    emitPeriodOutbox(tx, principal.runId(), periodId, "period.closing.v1", 1L,
                            period.businessDate(), cutoff, correlationId);

                    int unresolved = countUnresolvedVariances(tx, principal.runId(), period.businessDate());
                    CloseStatus st = new CloseStatus(
                            period.id().toString(), period.businessDate().toString(),
                            PeriodState.CLOSING.name(), unresolved);
                    return new CommandStore.Result(202, MAPPER.valueToTree(st));
                });

        CloseStatus status = MAPPER.convertValue(res.body(), CloseStatus.class);
        if (!pauseAfterRoll && !"SEALED".equals(status.state())) {
            executor.submit(() -> {
                try {
                    if (sealDelayMs > 0) Thread.sleep(sealDelayMs);
                    sealPeriodJob(principal.runId(), periodId);
                } catch (Exception ex) {
                    System.err.println("Async seal failed for period " + periodId + ": " + ex.getMessage());
                }
            });
        }
        return status;
    }

    /** Execute durable step 2 (reconcile, seal, sign canonical CloseSnapshot, persist immutably). */
    public CloseSnapshot sealPeriodJob(UUID runId, UUID periodId) throws SQLException, IOException, GeneralSecurityException {
        activeWriterCheck.assertActive(runId);
        try (Connection tx = dataSource.getConnection()) {
            tx.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            tx.setAutoCommit(false);
            try {
                activeWriterCheck.assertActiveInTx(tx, runId);
                CloseJobRow job = findCloseJob(tx, runId, periodId, true)
                        .orElseThrow(() -> new IllegalStateException("Close job not found for period " + periodId));

                Optional<CloseSnapshot> existing = loadSnapshot(tx, runId, periodId);
                if (existing.isPresent()) {
                    tx.commit();
                    return existing.get();
                }

                String policy = loadRunPolicy(tx, runId);
                PeriodRecord.CloseReport report = PeriodService.closeAndSealPeriod(
                        tx, runId, periodId, ACTIVE_BOOKS, job.cutoff(), job.actorId(), job.correlationId());

                List<TrialBalance> sorted = new ArrayList<>(report.trialBalances());
                sorted.sort(Comparator.comparing(tb -> tb.book().name()));
                List<BookTotals> totals = new ArrayList<>(sorted.size());
                for (TrialBalance tb : sorted) {
                    totals.add(new BookTotals(
                            tb.book().name(), "EGP",
                            tb.grossDebits().toString(), tb.grossCredits().toString()));
                }

                CloseSnapshot snapshot = signer.sign(
                        runId.toString(),
                        periodId.toString(),
                        job.businessDate().toString(),
                        1L,
                        job.cutoff().toString(),
                        policy,
                        report.consolidatedDigest(),
                        totals);
                String payloadDigest = CloseSigner.snapshotDigestHex(snapshot);

                try (PreparedStatement ps = tx.prepareStatement("""
                        INSERT INTO reporting.close_snapshot
                        (run, period, revision, business_date, cutoff, policy, source_digest,
                         totals, signer_id, key_id, public_key_der, signature, payload_digest, sealed_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?, ?)
                        ON CONFLICT (run, period, revision) DO NOTHING
                        """)) {
                    ps.setObject(1, runId);
                    ps.setObject(2, periodId);
                    ps.setInt(3, 1);
                    ps.setDate(4, Date.valueOf(job.businessDate()));
                    ps.setTimestamp(5, Timestamp.from(job.cutoff()));
                    ps.setString(6, policy);
                    ps.setString(7, snapshot.sourceDigest());
                    ps.setString(8, MAPPER.writeValueAsString(totals));
                    ps.setString(9, snapshot.signerId());
                    ps.setString(10, snapshot.keyId());
                    ps.setBytes(11, signer.publicKeyDer());
                    ps.setString(12, snapshot.signature());
                    ps.setString(13, payloadDigest);
                    ps.setTimestamp(14, Timestamp.from(job.cutoff()));
                    ps.executeUpdate();
                }

                try (PreparedStatement ps = tx.prepareStatement("""
                        UPDATE integration.close_job
                        SET state = 'SEALED', updated_at = now()
                        WHERE run = ? AND period = ?
                        """)) {
                    ps.setObject(1, runId);
                    ps.setObject(2, periodId);
                    ps.executeUpdate();
                }

                emitPeriodOutbox(tx, runId, periodId, "period.sealed.v1", 2L,
                        job.businessDate(), job.cutoff(), job.correlationId());
                tx.commit();
                return snapshot;
            } catch (SQLException | IOException | GeneralSecurityException | RuntimeException ex) {
                try { tx.rollback(); } catch (SQLException suppressed) { ex.addSuppressed(suppressed); }
                throw ex;
            }
        }
    }

    public CloseStatus getPeriodStatus(
            SessionStore.AuthenticatedActor principal, UUID periodId, UUID correlationId) throws SQLException {
        try (Connection conn = dataSource.getConnection()) {
            ClockService.RunClock now = clock.current(conn, principal.runId());
            authorizeReadPeriod(conn, principal, periodId, now.currentInstant(), correlationId);
            PeriodRecord period = PeriodService.getPeriod(conn, principal.runId(), periodId)
                    .orElseThrow(() -> new AccountingException(
                            AccountingException.ErrorCode.PERIOD_NOT_FOUND, "Unknown period"));
            int unresolved = countUnresolvedVariances(conn, principal.runId(), period.businessDate());
            return new CloseStatus(
                    period.id().toString(), period.businessDate().toString(),
                    period.state().name(), unresolved);
        }
    }

    public Optional<CloseSnapshot> getSnapshot(
            SessionStore.AuthenticatedActor principal, UUID periodId, UUID correlationId) throws SQLException, IOException {
        try (Connection conn = dataSource.getConnection()) {
            ClockService.RunClock now = clock.current(conn, principal.runId());
            authorizeReadSnapshot(conn, principal, periodId, now.currentInstant(), correlationId);
            return loadSnapshot(conn, principal.runId(), periodId);
        }
    }

    private void authorizeReadPeriod(
            Connection conn, SessionStore.AuthenticatedActor principal, UUID periodId,
            Instant asOf, UUID correlationId) throws SQLException {
        try {
            access.authorize(conn, AccessRequest.of(
                    principal.runId(), principal.actorId(),
                    ACTION_VIEW_PERIOD, PURPOSE_FINANCE_CLOSE, principal.policy(),
                    "PERIOD", periodId, null, null, null, asOf, correlationId, false));
        } catch (AccessDeniedException first) {
            access.authorize(conn, AccessRequest.of(
                    principal.runId(), principal.actorId(),
                    ACTION_CLOSE_PERIOD, PURPOSE_FINANCE_CLOSE, principal.policy(),
                    "PERIOD", periodId, null, null, null, asOf, correlationId, false));
        }
    }

    private void authorizeReadSnapshot(
            Connection conn, SessionStore.AuthenticatedActor principal, UUID periodId,
            Instant asOf, UUID correlationId) throws SQLException {
        try {
            access.authorize(conn, AccessRequest.of(
                    principal.runId(), principal.actorId(),
                    ACTION_VIEW_SNAPSHOT, PURPOSE_FINANCE_CLOSE, principal.policy(),
                    "PERIOD", periodId, null, null, null, asOf, correlationId, false));
        } catch (AccessDeniedException first) {
            authorizeReadPeriod(conn, principal, periodId, asOf, correlationId);
        }
    }

    private record CloseJobRow(
            UUID runId, UUID periodId, String clientInstructionId, UUID actorId,
            UUID correlationId, LocalDate businessDate, Instant cutoff, String state) {}

    private Optional<CloseJobRow> findCloseJob(Connection conn, UUID runId, UUID periodId, boolean forUpdate)
            throws SQLException {
        String sql = """
                SELECT run, period, client_instruction_id, actor, correlation, business_date, cutoff, state
                FROM integration.close_job
                WHERE run = ? AND period = ?
                """ + (forUpdate ? " FOR UPDATE" : "");
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, periodId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return Optional.empty();
                return Optional.of(new CloseJobRow(
                        (UUID) rs.getObject(1), (UUID) rs.getObject(2), rs.getString(3),
                        (UUID) rs.getObject(4), (UUID) rs.getObject(5),
                        rs.getDate(6).toLocalDate(), rs.getTimestamp(7).toInstant(), rs.getString(8)));
            }
        }
    }

    private Optional<CloseSnapshot> loadSnapshot(Connection conn, UUID runId, UUID periodId)
            throws SQLException, IOException {
        String sql = """
                SELECT business_date, revision, cutoff, policy, source_digest,
                       totals::text, signer_id, key_id, signature
                FROM reporting.close_snapshot
                WHERE run = ? AND period = ?
                ORDER BY revision DESC LIMIT 1
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, periodId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return Optional.empty();
                List<BookTotals> totals = MAPPER.readValue(rs.getString(6), new TypeReference<>() {});
                return Optional.of(new CloseSnapshot(
                        runId.toString(), periodId.toString(), rs.getDate(1).toLocalDate().toString(),
                        rs.getInt(2), rs.getTimestamp(3).toInstant().toString(),
                        rs.getString(4), rs.getString(5), totals,
                        rs.getString(7), rs.getString(8), rs.getString(9)));
            }
        }
    }

    private int countUnresolvedVariances(Connection conn, UUID runId, LocalDate businessDate) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT count(*) FROM payments.cash_count
                WHERE run = ? AND business_date = ? AND status = 'VARIANCE_OPEN'
                """)) {
            ps.setObject(1, runId);
            ps.setDate(2, Date.valueOf(businessDate));
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    private String loadRunPolicy(Connection conn, UUID runId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT policy FROM integration.run WHERE id = ?")) {
            ps.setObject(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) throw new IllegalStateException("Unknown run " + runId);
                return rs.getString(1);
            }
        }
    }

    private void emitPeriodOutbox(
            Connection tx, UUID runId, UUID periodId, String kind, long version,
            LocalDate businessDate, Instant occurredAt, UUID correlationId) throws SQLException {
        UUID eventId = UUID.nameUUIDFromBytes((runId + ":" + periodId + ":" + version + ":" + kind)
                .getBytes(StandardCharsets.UTF_8));
        ObjectNode payload = MAPPER.createObjectNode()
                .put("eventId", eventId.toString())
                .put("type", kind)
                .put("simulationId", runId.toString())
                .put("aggregateId", periodId.toString())
                .put("version", version)
                .put("correlationId", correlationId.toString())
                .put("occurredAt", occurredAt.toString())
                .put("businessDate", businessDate.toString());
        try (PreparedStatement ps = tx.prepareStatement("""
                INSERT INTO integration.outbox (run, id, aggregate, kind, aggregate_version, payload, occurred)
                VALUES (?, ?, ?, ?, ?, ?::jsonb, ?)
                ON CONFLICT (run, aggregate, aggregate_version, kind) DO NOTHING
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, eventId);
            ps.setObject(3, periodId);
            ps.setString(4, kind);
            ps.setLong(5, version);
            ps.setString(6, payload.toString());
            ps.setTimestamp(7, Timestamp.from(occurredAt));
            ps.executeUpdate();
        }
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }
}
