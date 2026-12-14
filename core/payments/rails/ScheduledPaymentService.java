package bank.payments.rails;

import bank.access.AccessService;
import bank.accounting.AccountingException;
import bank.accounting.Book;
import bank.accounting.JournalKind;
import bank.accounting.LedgerService;
import bank.accounting.LineDetailRef;
import bank.accounting.PeriodRecord;
import bank.accounting.PeriodService;
import bank.accounting.PostingLine;
import bank.accounting.PostingRequest;
import bank.accounting.PostingResult;
import bank.accounting.ReciprocalPairRecord;
import bank.accounting.Side;
import bank.payments.rails.RailsAuthorization.AccountInfo;
import bank.payments.rails.RailsAuthorization.OwnerInfo;
import bank.payments.rails.RailsModels.PaymentRail;
import bank.payments.rails.RailsModels.RailsContext;
import bank.payments.rails.RailsModels.ScheduleCadence;
import bank.payments.rails.RailsModels.ScheduleKind;
import bank.payments.rails.RailsModels.ScheduleOccurrenceView;
import bank.payments.rails.RailsModels.ScheduleView;
import bank.payments.rails.RailsModels.SettlementAttemptView;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * PY03 Scheduled payments and bills (Book B: CONV & ISL, posting rules J02-J04).
 * Enforces unique occurrence per (run, schedule, scheduled_date) and allows cancelling
 * future occurrences without undoing an already settled/posted bill.
 */
public final class ScheduledPaymentService {

    private final RailsAuthorization auth;
    private final PeerRailService peerRailService;

    public ScheduledPaymentService(AccessService accessService, PeerRailService peerRailService) {
        this.auth = new RailsAuthorization(Objects.requireNonNull(accessService, "accessService"));
        this.peerRailService = Objects.requireNonNull(peerRailService, "peerRailService");
    }

    public ScheduleView createInternalSchedule(
            Connection conn,
            RailsContext ctx,
            String clientScheduleId,
            UUID sourceAccountId,
            UUID targetAccountId,
            long amountPiastres,
            ScheduleCadence cadence,
            LocalDate startDate,
            LocalDate endDate) throws SQLException {
        validateScheduleInputs(ctx, clientScheduleId, amountPiastres, cadence, startDate, endDate);
        Objects.requireNonNull(targetAccountId, "targetAccountId");
        if (sourceAccountId.equals(targetAccountId)) {
            throw new RailsException(RailsErrorCode.INVALID_INPUT, ctx.correlationId(), "targetAccountId",
                    "Source and target accounts must differ");
        }
        AccountInfo src = auth.requireActiveAccount(conn, ctx.runId(), sourceAccountId, ctx.correlationId(), "sourceAccountId");
        auth.requireActiveAccount(conn, ctx.runId(), targetAccountId, ctx.correlationId(), "targetAccountId");
        auth.requireGrant(conn, ctx, RailsAuthorization.ACTION_CREATE_SCHEDULE, RailsAuthorization.PURPOSE_CUSTOMER_PAYMENTS,
                "ACCOUNT", src.id(), src.branchId(), src.book(), amountPiastres);

        Optional<ScheduleView> existing = findScheduleByClientId(conn, ctx.runId(), sourceAccountId, clientScheduleId);
        if (existing.isPresent()) {
            ScheduleView s = existing.get();
            if (s.kind() == ScheduleKind.INTERNAL_TRANSFER && targetAccountId.equals(s.targetAccountId())
                    && s.amountPiastres() == amountPiastres && s.cadence() == cadence
                    && s.startDate().equals(startDate) && Objects.equals(s.endDate(), endDate)) {
                return s;
            }
            throw new RailsException(RailsErrorCode.CONFLICT, ctx.correlationId(), "clientScheduleId",
                    "Schedule ID already exists with different terms");
        }

        UUID scheduleId = UUID.nameUUIDFromBytes(("sched:" + ctx.runId() + ":" + sourceAccountId + ":" + clientScheduleId)
                .getBytes(StandardCharsets.UTF_8));
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO payments.schedule (
                    run, id, client_schedule_id, kind, source_account, source_book, target_account,
                    amount, currency, cadence, start_date, end_date, status, actor, correlation
                ) VALUES (?, ?, ?, 'INTERNAL_TRANSFER', ?, ?, ?, ?, 'EGP', ?, ?, ?, 'ACTIVE', ?, ?)
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, scheduleId);
            ps.setString(3, clientScheduleId);
            ps.setObject(4, src.id());
            ps.setString(5, src.book().name());
            ps.setObject(6, targetAccountId);
            ps.setLong(7, amountPiastres);
            ps.setString(8, cadence.name());
            ps.setDate(9, Date.valueOf(startDate));
            ps.setDate(10, endDate == null ? null : Date.valueOf(endDate));
            ps.setObject(11, ctx.actorId());
            ps.setObject(12, ctx.correlationId());
            ps.executeUpdate();
        }
        return requireSchedule(conn, ctx.runId(), scheduleId, ctx.correlationId());
    }

    public ScheduleView createExternalBillSchedule(
            Connection conn,
            RailsContext ctx,
            String clientScheduleId,
            UUID sourceAccountId,
            String billerCode,
            String billerRef,
            String peerCode,
            PaymentRail rail,
            long amountPiastres,
            ScheduleCadence cadence,
            LocalDate startDate,
            LocalDate endDate) throws SQLException {
        validateScheduleInputs(ctx, clientScheduleId, amountPiastres, cadence, startDate, endDate);
        Objects.requireNonNull(rail, "rail");
        if (billerCode == null || billerCode.isBlank() || billerRef == null || billerRef.isBlank()
                || peerCode == null || peerCode.isBlank()) {
            throw new RailsException(RailsErrorCode.INVALID_INPUT, ctx.correlationId(), "billerCode",
                    "billerCode, billerRef and peerCode are required for external bill schedules");
        }
        AccountInfo src = auth.requireActiveAccount(conn, ctx.runId(), sourceAccountId, ctx.correlationId(), "sourceAccountId");
        auth.requireGrant(conn, ctx, RailsAuthorization.ACTION_CREATE_SCHEDULE, RailsAuthorization.PURPOSE_CUSTOMER_PAYMENTS,
                "ACCOUNT", src.id(), src.branchId(), src.book(), amountPiastres);

        Optional<ScheduleView> existing = findScheduleByClientId(conn, ctx.runId(), sourceAccountId, clientScheduleId);
        if (existing.isPresent()) {
            ScheduleView s = existing.get();
            if (s.kind() == ScheduleKind.EXTERNAL_BILL && billerCode.equals(s.billerCode())
                    && billerRef.equals(s.billerRef()) && peerCode.equals(s.peerCode())
                    && s.rail() == rail && s.amountPiastres() == amountPiastres && s.cadence() == cadence
                    && s.startDate().equals(startDate) && Objects.equals(s.endDate(), endDate)) {
                return s;
            }
            throw new RailsException(RailsErrorCode.CONFLICT, ctx.correlationId(), "clientScheduleId",
                    "Schedule ID already exists with different bill terms");
        }

        UUID scheduleId = UUID.nameUUIDFromBytes(("sched:" + ctx.runId() + ":" + sourceAccountId + ":" + clientScheduleId)
                .getBytes(StandardCharsets.UTF_8));
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO payments.schedule (
                    run, id, client_schedule_id, kind, source_account, source_book,
                    biller_code, biller_ref, peer_code, rail,
                    amount, currency, cadence, start_date, end_date, status, actor, correlation
                ) VALUES (?, ?, ?, 'EXTERNAL_BILL', ?, ?, ?, ?, ?, ?, ?, 'EGP', ?, ?, ?, 'ACTIVE', ?, ?)
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, scheduleId);
            ps.setString(3, clientScheduleId);
            ps.setObject(4, src.id());
            ps.setString(5, src.book().name());
            ps.setString(6, billerCode);
            ps.setString(7, billerRef);
            ps.setString(8, peerCode);
            ps.setString(9, rail.name());
            ps.setLong(10, amountPiastres);
            ps.setString(11, cadence.name());
            ps.setDate(12, Date.valueOf(startDate));
            ps.setDate(13, endDate == null ? null : Date.valueOf(endDate));
            ps.setObject(14, ctx.actorId());
            ps.setObject(15, ctx.correlationId());
            ps.executeUpdate();
        }
        return requireSchedule(conn, ctx.runId(), scheduleId, ctx.correlationId());
    }

    /**
     * Executes a single scheduled occurrence on {@code scheduledDate}.
     * Unique per (run, scheduleId, scheduledDate): replaying the same occurrence returns
     * the existing occurrence with idempotentReplay=true and zero duplicate ledger postings.
     */
    public ScheduleOccurrenceView executeOccurrence(
            Connection conn,
            RailsContext ctx,
            UUID scheduleId,
            LocalDate scheduledDate,
            String adapterForExternalBill) throws SQLException {
        Objects.requireNonNull(scheduledDate, "scheduledDate");
        ScheduleView sched = lockSchedule(conn, ctx.runId(), scheduleId, ctx.correlationId());
        AccountInfo src = auth.requireActiveAccount(conn, ctx.runId(), sched.sourceAccountId(), ctx.correlationId(), "sourceAccountId");
        var grantDecision = auth.requireGrant(conn, ctx, RailsAuthorization.ACTION_EXECUTE_SCHEDULE, RailsAuthorization.PURPOSE_PAYMENT_OPS,
                "ACCOUNT", src.id(), src.branchId(), src.book(), sched.amountPiastres());

        // Check if this occurrence already exists (unique per schedule + scheduledDate).
        Optional<ScheduleOccurrenceView> existing = findOccurrence(conn, ctx.runId(), scheduleId, scheduledDate);
        if (existing.isPresent()) {
            ScheduleOccurrenceView occ = existing.get();
            if ("POSTED".equals(occ.state()) || "SETTLED".equals(occ.state())) {
                return new ScheduleOccurrenceView(occ.id(), occ.runId(), occ.scheduleId(), occ.scheduledDate(),
                        occ.state(), occ.instructionId(), occ.journalId(), occ.executedAt(), true);
            }
            if ("CANCELLED".equals(occ.state())) {
                throw new RailsException(RailsErrorCode.INVALID_STATE, ctx.correlationId(), "scheduledDate",
                        "Scheduled occurrence for " + scheduledDate + " was cancelled");
            }
        }

        if (!"ACTIVE".equals(sched.status())) {
            throw new RailsException(RailsErrorCode.INVALID_STATE, ctx.correlationId(), "scheduleId",
                    "Schedule is " + sched.status() + " and cannot execute future occurrences");
        }
        if (scheduledDate.isBefore(sched.startDate())
                || (sched.endDate() != null && scheduledDate.isAfter(sched.endDate()))) {
            throw new RailsException(RailsErrorCode.INVALID_INPUT, ctx.correlationId(), "scheduledDate",
                    "scheduledDate is outside schedule active date range");
        }
        if (!matchesCadence(sched.startDate(), sched.cadence(), scheduledDate)) {
            throw new RailsException(RailsErrorCode.INVALID_INPUT, ctx.correlationId(), "scheduledDate",
                    "scheduledDate " + scheduledDate + " does not align with cadence " + sched.cadence()
                            + " starting " + sched.startDate());
        }
        auth.reserveDailyCapIfPresent(conn, ctx, grantDecision,
                RailsAuthorization.ACTION_EXECUTE_SCHEDULE, RailsAuthorization.PURPOSE_PAYMENT_OPS, sched.amountPiastres());

        UUID occId = existing.map(ScheduleOccurrenceView::id).orElseGet(() ->
                UUID.nameUUIDFromBytes(("sched-occ:" + ctx.runId() + ":" + scheduleId + ":" + scheduledDate)
                        .getBytes(StandardCharsets.UTF_8)));
        UUID instructionId;
        UUID journalId;
        String occState;

        if (sched.kind() == ScheduleKind.EXTERNAL_BILL) {
            String extRef = "PY03:" + scheduleId + ":" + scheduledDate;
            SettlementAttemptView att = peerRailService.submitOutgoing(
                    conn, ctx, sched.sourceAccountId(), sched.rail(), adapterForExternalBill,
                    sched.peerCode(), extRef, sched.amountPiastres(), null, null);
            instructionId = att.instructionId();
            journalId = att.clearingJournalId();
            occState = "POSTED";
        } else {
            AccountInfo tgt = auth.requireActiveAccount(conn, ctx.runId(), sched.targetAccountId(), ctx.correlationId(), "targetAccountId");
            PeriodRecord period = PeriodService.getOpenPeriod(conn, ctx.runId())
                    .orElseThrow(() -> new RailsException(RailsErrorCode.PERIOD_NOT_OPEN, ctx.correlationId(),
                            "period", "No OPEN ledger period"));
            OwnerInfo owner = auth.requireActiveOwner(conn, ctx.runId(), src.id(), ctx.asOf(), ctx.correlationId());
            instructionId = UUID.nameUUIDFromBytes(("py03-inst:" + ctx.runId() + ":" + scheduleId + ":" + scheduledDate)
                    .getBytes(StandardCharsets.UTF_8));
            UUID revisionId = UUID.nameUUIDFromBytes(("py03-rev:" + ctx.runId() + ":" + scheduleId + ":" + scheduledDate)
                    .getBytes(StandardCharsets.UTF_8));
            String hash = RailsAuthorization.sha256Hex("py03-int|" + scheduleId + "|" + scheduledDate + "|" + sched.amountPiastres());

            RailsAuthorization.insertInstructionAndRevision(
                    conn, ctx.runId(), instructionId, revisionId, "TRANSFER", owner,
                    "PY03:" + scheduleId + ":" + scheduledDate, hash, "APPROVED", null,
                    src.id(), tgt.id(), null, src.branchId(), sched.amountPiastres(),
                    ctx.policy(), "PY03 scheduled transfer " + scheduledDate,
                    ctx.asOf(), ctx.actorId(), ctx.correlationId());

            List<PostingLine> lines;
            String rule;
            if (src.book() == tgt.book()) {
                rule = "J02";
                lines = List.of(
                        PostingLine.forAccount("2010", src.book(), src.branchId(), src.id(), Side.D, sched.amountPiastres()),
                        PostingLine.forAccount("2010", tgt.book(), tgt.branchId(), tgt.id(), Side.C, sched.amountPiastres())
                );
            } else {
                rule = "J03";
                UUID pairId = UUID.nameUUIDFromBytes(("py03-pair:" + ctx.runId() + ":" + scheduleId + ":" + scheduledDate)
                        .getBytes(StandardCharsets.UTF_8));
                ReciprocalPairRecord pair = LedgerService.createReciprocalPair(
                        conn, ctx.runId(), pairId, instructionId, src.book(), tgt.book(), sched.amountPiastres(),
                        null, ctx.actorId(), ctx.correlationId());
                lines = List.of(
                        PostingLine.forAccount("2010", src.book(), src.branchId(), src.id(), Side.D, sched.amountPiastres()),
                        PostingLine.forGl("2120", src.book(), src.branchId(), Side.C, sched.amountPiastres(), LineDetailRef.pair(pair.id())),
                        PostingLine.forGl("1120", tgt.book(), tgt.branchId(), Side.D, sched.amountPiastres(), LineDetailRef.pair(pair.id())),
                        PostingLine.forAccount("2010", tgt.book(), tgt.branchId(), tgt.id(), Side.C, sched.amountPiastres())
                );
            }
            PostingRequest req = new PostingRequest(
                    ctx.runId(),
                    "py03:exec:" + scheduleId + ":" + scheduledDate,
                    JournalKind.ORDINARY,
                    rule,
                    period.id(),
                    revisionId,
                    null,
                    scheduledDate,
                    ctx.asOf(),
                    "PY03:" + sched.clientScheduleId() + ":" + scheduledDate,
                    "EGP",
                    ctx.actorId(),
                    ctx.correlationId(),
                    lines);
            PostingResult posted;
            try {
                posted = LedgerService.post(conn, req);
            } catch (AccountingException ex) {
                throw CardService.mapAccountingException(ex, ctx.correlationId());
            }
            journalId = posted.journalId();
            occState = "SETTLED";
            RailsAuthorization.transitionInstructionState(conn, ctx.runId(), instructionId,
                    "APPROVED", "POSTED", journalId, "PY03 scheduled internal transfer posted",
                    ctx.asOf(), ctx.actorId(), ctx.correlationId());
        }

        if (existing.isPresent()) {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE payments.schedule_occurrence
                    SET state = ?, instruction = ?, journal = ?, executed_at = ?,
                        version = version + 1, updated_at = now(), actor = ?, correlation = ?
                    WHERE run = ? AND id = ?
                    """)) {
                ps.setString(1, occState);
                ps.setObject(2, instructionId);
                ps.setObject(3, journalId);
                ps.setTimestamp(4, Timestamp.from(ctx.asOf()));
                ps.setObject(5, ctx.actorId());
                ps.setObject(6, ctx.correlationId());
                ps.setObject(7, ctx.runId());
                ps.setObject(8, occId);
                ps.executeUpdate();
            }
        } else {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO payments.schedule_occurrence (
                        run, id, schedule, scheduled_date, state, instruction, journal, executed_at, actor, correlation
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """)) {
                ps.setObject(1, ctx.runId());
                ps.setObject(2, occId);
                ps.setObject(3, scheduleId);
                ps.setDate(4, Date.valueOf(scheduledDate));
                ps.setString(5, occState);
                ps.setObject(6, instructionId);
                ps.setObject(7, journalId);
                ps.setTimestamp(8, Timestamp.from(ctx.asOf()));
                ps.setObject(9, ctx.actorId());
                ps.setObject(10, ctx.correlationId());
                ps.executeUpdate();
            }
        }
        return findOccurrence(conn, ctx.runId(), scheduleId, scheduledDate).orElseThrow();
    }

    static boolean matchesCadence(LocalDate startDate, ScheduleCadence cadence, LocalDate candidate) {
        if (candidate.isBefore(startDate)) {
            return false;
        }
        return switch (cadence) {
            case ONCE -> candidate.equals(startDate);
            case DAILY -> true;
            case WEEKLY -> ChronoUnit.DAYS.between(startDate, candidate) % 7 == 0;
            case MONTHLY -> {
                long months = ChronoUnit.MONTHS.between(startDate.withDayOfMonth(1), candidate.withDayOfMonth(1));
                yield months >= 0 && candidate.equals(startDate.plusMonths(months));
            }
        };
    }

    /**
     * Cancels a schedule and any unexecuted/future occurrences strictly without altering
     * or undoing any already POSTED or SETTLED bill occurrence.
     */
    public ScheduleView cancelSchedule(
            Connection conn, RailsContext ctx, UUID scheduleId, List<LocalDate> futureDatesToMarkCancelled)
            throws SQLException {
        ScheduleView sched = lockSchedule(conn, ctx.runId(), scheduleId, ctx.correlationId());
        AccountInfo src = auth.requireAccountById(conn, ctx.runId(), sched.sourceAccountId(), ctx.correlationId(), "sourceAccountId");
        auth.requireGrant(conn, ctx, RailsAuthorization.ACTION_CANCEL_SCHEDULE, RailsAuthorization.PURPOSE_CUSTOMER_PAYMENTS,
                "ACCOUNT", src.id(), src.branchId(), src.book(), null);

        if (!"CANCELLED".equals(sched.status())) {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE payments.schedule
                    SET status = 'CANCELLED', cancelled_at = ?, version = version + 1,
                        updated_at = now(), actor = ?, correlation = ?
                    WHERE run = ? AND id = ?
                    """)) {
                ps.setTimestamp(1, Timestamp.from(ctx.asOf()));
                ps.setObject(2, ctx.actorId());
                ps.setObject(3, ctx.correlationId());
                ps.setObject(4, ctx.runId());
                ps.setObject(5, scheduleId);
                ps.executeUpdate();
            }
        }

        // Cancel any PENDING occurrences; never touch POSTED or SETTLED rows.
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE payments.schedule_occurrence
                SET state = 'CANCELLED', version = version + 1, updated_at = now(), actor = ?, correlation = ?
                WHERE run = ? AND schedule = ? AND state = 'PENDING'
                """)) {
            ps.setObject(1, ctx.actorId());
            ps.setObject(2, ctx.correlationId());
            ps.setObject(3, ctx.runId());
            ps.setObject(4, scheduleId);
            ps.executeUpdate();
        }

        if (futureDatesToMarkCancelled != null) {
            for (LocalDate futureDate : futureDatesToMarkCancelled) {
                Optional<ScheduleOccurrenceView> existing = findOccurrence(conn, ctx.runId(), scheduleId, futureDate);
                if (existing.isEmpty()) {
                    UUID occId = UUID.nameUUIDFromBytes(("sched-occ:" + ctx.runId() + ":" + scheduleId + ":" + futureDate)
                            .getBytes(StandardCharsets.UTF_8));
                    try (PreparedStatement ps = conn.prepareStatement("""
                            INSERT INTO payments.schedule_occurrence (
                                run, id, schedule, scheduled_date, state, actor, correlation
                            ) VALUES (?, ?, ?, ?, 'CANCELLED', ?, ?)
                            """)) {
                        ps.setObject(1, ctx.runId());
                        ps.setObject(2, occId);
                        ps.setObject(3, scheduleId);
                        ps.setDate(4, Date.valueOf(futureDate));
                        ps.setObject(5, ctx.actorId());
                        ps.setObject(6, ctx.correlationId());
                        ps.executeUpdate();
                    }
                }
            }
        }
        return requireSchedule(conn, ctx.runId(), scheduleId, ctx.correlationId());
    }

    public Optional<ScheduleOccurrenceView> findOccurrence(
            Connection conn, UUID runId, UUID scheduleId, LocalDate scheduledDate) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, run, schedule, scheduled_date, state, instruction, journal, executed_at
                FROM payments.schedule_occurrence
                WHERE run = ? AND schedule = ? AND scheduled_date = ?
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, scheduleId);
            ps.setDate(3, Date.valueOf(scheduledDate));
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                Timestamp exec = rs.getTimestamp("executed_at");
                return Optional.of(new ScheduleOccurrenceView(
                        rs.getObject("id", UUID.class),
                        rs.getObject("run", UUID.class),
                        rs.getObject("schedule", UUID.class),
                        rs.getDate("scheduled_date").toLocalDate(),
                        rs.getString("state"),
                        rs.getObject("instruction", UUID.class),
                        rs.getObject("journal", UUID.class),
                        exec == null ? null : exec.toInstant(),
                        false));
            }
        }
    }

    private void validateScheduleInputs(
            RailsContext ctx, String clientScheduleId, long amountPiastres,
            ScheduleCadence cadence, LocalDate startDate, LocalDate endDate) {
        if (clientScheduleId == null || clientScheduleId.isBlank() || amountPiastres <= 0
                || cadence == null || startDate == null) {
            throw new RailsException(RailsErrorCode.INVALID_INPUT, ctx.correlationId(), "schedule",
                    "clientScheduleId, positive amount, cadence and startDate are required");
        }
        if (endDate != null && endDate.isBefore(startDate)) {
            throw new RailsException(RailsErrorCode.INVALID_INPUT, ctx.correlationId(), "endDate",
                    "endDate cannot precede startDate");
        }
    }

    private Optional<ScheduleView> findScheduleByClientId(
            Connection conn, UUID runId, UUID sourceAccountId, String clientScheduleId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, run, client_schedule_id, kind, source_account, source_book, target_account,
                       biller_code, biller_ref, peer_code, rail, amount, currency, cadence,
                       start_date, end_date, status, cancelled_at, version
                FROM payments.schedule
                WHERE run = ? AND source_account = ? AND client_schedule_id = ?
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, sourceAccountId);
            ps.setString(3, clientScheduleId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapSchedule(rs)) : Optional.empty();
            }
        }
    }

    private ScheduleView requireSchedule(Connection conn, UUID runId, UUID id, UUID correlationId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, run, client_schedule_id, kind, source_account, source_book, target_account,
                       biller_code, biller_ref, peer_code, rail, amount, currency, cadence,
                       start_date, end_date, status, cancelled_at, version
                FROM payments.schedule WHERE run = ? AND id = ?
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new RailsException(RailsErrorCode.NOT_FOUND, correlationId, "scheduleId", "Schedule not found");
                }
                return mapSchedule(rs);
            }
        }
    }

    private ScheduleView lockSchedule(Connection conn, UUID runId, UUID id, UUID correlationId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, run, client_schedule_id, kind, source_account, source_book, target_account,
                       biller_code, biller_ref, peer_code, rail, amount, currency, cadence,
                       start_date, end_date, status, cancelled_at, version
                FROM payments.schedule WHERE run = ? AND id = ? FOR UPDATE
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new RailsException(RailsErrorCode.NOT_FOUND, correlationId, "scheduleId", "Schedule not found");
                }
                return mapSchedule(rs);
            }
        }
    }

    private static ScheduleView mapSchedule(ResultSet rs) throws SQLException {
        Date end = rs.getDate("end_date");
        Timestamp cancelled = rs.getTimestamp("cancelled_at");
        String railStr = rs.getString("rail");
        return new ScheduleView(
                rs.getObject("id", UUID.class),
                rs.getObject("run", UUID.class),
                rs.getString("client_schedule_id"),
                ScheduleKind.valueOf(rs.getString("kind")),
                rs.getObject("source_account", UUID.class),
                Book.valueOf(rs.getString("source_book")),
                rs.getObject("target_account", UUID.class),
                rs.getString("biller_code"),
                rs.getString("biller_ref"),
                rs.getString("peer_code"),
                railStr == null ? null : PaymentRail.valueOf(railStr),
                rs.getLong("amount"),
                rs.getString("currency"),
                ScheduleCadence.valueOf(rs.getString("cadence")),
                rs.getDate("start_date").toLocalDate(),
                end == null ? null : end.toLocalDate(),
                rs.getString("status"),
                cancelled == null ? null : cancelled.toInstant(),
                rs.getLong("version"));
    }
}
