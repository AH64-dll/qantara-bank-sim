package bank.bootstrap;

import bank.access.AccessDeniedException;
import bank.access.AccessRequest;
import bank.access.AccessService;
import bank.contracts.PaymentPosted;
import bank.payments.day.PaymentContext;
import bank.payments.day.PaymentException;
import bank.payments.day.PaymentModels.InstructionDetail;
import bank.payments.day.PaymentModels.InstructionKind;
import bank.payments.day.PaymentModels.PayrollItemView;
import bank.payments.day.PaymentService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import javax.sql.DataSource;

/**
 * Strictly scoped outbox projector for GET /v1/activity (SSE).
 * Every event is authorized live for the authenticated principal within its simulation run.
 * For multi-recipient payroll batches, each employee receives only their own posted item journalId,
 * never another employee's journal, the company batch total, internal transitions, or another run's events.
 */
public final class ActivityStreamService {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final long HEAD_CACHE_WINDOW_NS = 75_000_000L;

    public record ScopedEvent(long cursor, String eventType, String eventId, String payloadJson) {}

    /** Batch of authorized SSE events paired with the highest outbox sequence scanned and current stream head. */
    public record PollBatch(long nextCursor, long headSeq, List<ScopedEvent> events) {}

    private record CachedHead(long seq, long checkedAtNs) {}

    private record RawOutboxRow(
            long seq,
            UUID eventId,
            UUID aggregateId,
            String kind,
            long version,
            String payloadText,
            Instant occurred) {}

    private final DataSource dataSource;
    private final AccessService access;
    private final PaymentService payments;
    private final ClockService clock;
    private final ConcurrentHashMap<UUID, CachedHead> headCache = new ConcurrentHashMap<>();

    public ActivityStreamService(
            DataSource dataSource,
            AccessService access,
            PaymentService payments,
            ClockService clock) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.access = Objects.requireNonNull(access, "access");
        this.payments = Objects.requireNonNull(payments, "payments");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public long latestSeqCached(Connection conn, UUID runId) throws SQLException {
        long now = System.nanoTime();
        CachedHead cached = headCache.get(runId);
        if (cached != null && (now - cached.checkedAtNs()) < HEAD_CACHE_WINDOW_NS) {
            return cached.seq();
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT COALESCE(MAX(seq), 0) FROM integration.outbox WHERE run = ?")) {
            ps.setObject(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                long seq = rs.next() ? rs.getLong(1) : 0L;
                headCache.put(runId, new CachedHead(seq, now));
                return seq;
            }
        }
    }

    /** Invalidate per-run cached outbox head right after a local write commits so SSE wakes immediately. */
    public void invalidateHead(UUID runId) {
        if (runId != null) headCache.remove(runId);
    }

    public List<ScopedEvent> pollAuthorized(
            SessionStore.AuthenticatedActor principal,
            long afterSeq,
            int limit,
            UUID correlationId) throws SQLException {
        return pollAuthorizedWithCursor(principal, afterSeq, limit, correlationId).events();
    }

    /**
     * Scans outbox rows after {@code afterSeq}, advancing {@code nextCursor} across filtered rows
     * so streams never stall behind other customers' activity, and releasing the read connection
     * before per-event authorization calls.
     */
    public PollBatch pollAuthorizedWithCursor(
            SessionStore.AuthenticatedActor principal,
            long afterSeq,
            int limit,
            UUID correlationId) throws SQLException {
        long head;
        Instant asOf;
        long maxSeq = afterSeq;
        List<RawOutboxRow> rows = new ArrayList<>();
        try (Connection conn = dataSource.getConnection()) {
            head = latestSeqCached(conn, principal.runId());
            if (head <= afterSeq) {
                return new PollBatch(afterSeq, head, List.of());
            }
            asOf = clock.current(conn, principal.runId()).currentInstant();
            String sql = """
                    SELECT seq, id, aggregate, kind, aggregate_version, payload::text, occurred
                    FROM integration.outbox
                    WHERE run = ? AND seq > ?
                    ORDER BY seq ASC
                    LIMIT ?
                    """;
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setObject(1, principal.runId());
                ps.setLong(2, afterSeq);
                ps.setInt(3, Math.min(Math.max(limit, 1), 100));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        long seq = rs.getLong(1);
                        maxSeq = Math.max(maxSeq, seq);
                        rows.add(new RawOutboxRow(
                                seq,
                                (UUID) rs.getObject(2),
                                (UUID) rs.getObject(3),
                                rs.getString(4),
                                rs.getLong(5),
                                rs.getString(6),
                                rs.getTimestamp(7).toInstant()));
                    }
                }
            }
        }
        List<ScopedEvent> out = new ArrayList<>();
        for (RawOutboxRow row : rows) {
            projectRow(principal, asOf, correlationId, row, out);
        }
        return new PollBatch(maxSeq, head, out);
    }

    private void projectRow(
            SessionStore.AuthenticatedActor principal,
            Instant asOf,
            UUID correlationId,
            RawOutboxRow row,
            List<ScopedEvent> out) {
        long seq = row.seq();
        UUID outboxEventId = row.eventId();
        UUID aggregateId = row.aggregateId();
        String kind = row.kind();
        long version = row.version();
        String payloadText = row.payloadText();
        Instant occurred = row.occurred();
        try {
            JsonNode raw = MAPPER.readTree(payloadText);
            if ("payment.posted.v1".equals(kind)) {
                PaymentContext ctx = PaymentContext.readOnly(principal.runId(), principal.actorId(), asOf);
                InstructionDetail detail = payments.getInstructionDetail(ctx, aggregateId);
                if (detail.kind() == InstructionKind.PAYROLL) {
                    // Project strictly per authorized posted item so a recipient NEVER sees another employee's journal.
                    String corr = raw.path("correlationId").asText(correlationId.toString());
                    String bdate = raw.path("businessDate").asText("");
                    String occ = raw.path("occurredAt").asText(occurred.toString());
                    List<PayrollItemView> postedItems = detail.payrollItems().stream()
                            .filter(it -> "POSTED".equals(it.state()) && it.journalId() != null)
                            .toList();
                    for (PayrollItemView item : postedItems) {
                        UUID scopedId = postedItems.size() == 1
                                && item.journalId().toString().equals(raw.path("postingId").asText(""))
                                ? outboxEventId
                                : UUID.nameUUIDFromBytes((outboxEventId + ":" + item.journalId())
                                        .getBytes(StandardCharsets.UTF_8));
                        PaymentPosted ev = new PaymentPosted(
                                scopedId.toString(),
                                "payment.posted.v1",
                                principal.runId().toString(),
                                aggregateId.toString(),
                                version,
                                corr,
                                item.journalId().toString(),
                                occ,
                                bdate);
                        out.add(new ScopedEvent(seq, "payment.posted.v1", scopedId.toString(),
                                MAPPER.writeValueAsString(ev)));
                    }
                } else {
                    out.add(new ScopedEvent(seq, "payment.posted.v1", outboxEventId.toString(), payloadText));
                }
            } else if ("payment.submitted.v1".equals(kind)
                    || "payment.rejected.v1".equals(kind)
                    || "payment.approval_recorded.v1".equals(kind)) {
                PaymentContext ctx = PaymentContext.readOnly(principal.runId(), principal.actorId(), asOf);
                InstructionDetail detail = payments.getInstructionDetail(ctx, aggregateId);
                // Customer recipients have empty transitions list; never leak internal transitions or unposted drafts.
                if (!detail.transitions().isEmpty()) {
                    ObjectNode safe = MAPPER.createObjectNode()
                            .put("eventId", outboxEventId.toString())
                            .put("type", kind)
                            .put("simulationId", principal.runId().toString())
                            .put("aggregateId", aggregateId.toString())
                            .put("version", version)
                            .put("state", detail.state().name())
                            .put("revision", detail.currentRevision())
                            .put("occurredAt", occurred.toString());
                    out.add(new ScopedEvent(seq, kind, outboxEventId.toString(), safe.toString()));
                }
            } else if ("period.closing.v1".equals(kind) || "period.sealed.v1".equals(kind)) {
                if (canViewPeriod(principal, aggregateId, asOf, correlationId)) {
                    out.add(new ScopedEvent(seq, kind, outboxEventId.toString(), payloadText));
                }
            } else if ("cash.count.recorded.v1".equals(kind) || "cash.count.reviewed.v1".equals(kind)) {
                if (canViewCashCount(principal, raw, asOf)) {
                    // Review notes are never in outbox payload; still emit only safe metadata.
                    ObjectNode safe = MAPPER.createObjectNode()
                            .put("eventId", outboxEventId.toString())
                            .put("type", kind)
                            .put("simulationId", principal.runId().toString())
                            .put("aggregateId", aggregateId.toString())
                            .put("version", version)
                            .put("status", raw.path("status").asText(""))
                            .put("variancePiastres", raw.path("variancePiastres").asText("0"))
                            .put("occurredAt", occurred.toString());
                    out.add(new ScopedEvent(seq, kind, outboxEventId.toString(), safe.toString()));
                }
            }
        } catch (PaymentException | AccessDeniedException denied) {
            // Default deny: silently omit unauthorized events from this principal's stream.
        } catch (Exception ignored) {
            // Fail closed on any malformed/unexpected event row.
        }
    }

    private boolean canViewPeriod(
            SessionStore.AuthenticatedActor principal, UUID periodId,
            Instant asOf, UUID correlationId) {
        try (Connection conn = dataSource.getConnection()) {
            for (String action : List.of(CloseOrchestrator.ACTION_VIEW_PERIOD, CloseOrchestrator.ACTION_CLOSE_PERIOD)) {
                try {
                    access.authorize(conn, AccessRequest.of(
                            principal.runId(), principal.actorId(),
                            action, CloseOrchestrator.PURPOSE_FINANCE_CLOSE, principal.policy(),
                            "PERIOD", periodId, null, null, null, asOf, correlationId, false));
                    return true;
                } catch (AccessDeniedException ignored) {}
            }
        } catch (SQLException ignored) {}
        return false;
    }

    private boolean canViewCashCount(
            SessionStore.AuthenticatedActor principal, JsonNode raw, Instant asOf) {
        String unitIdText = raw.path("cashUnitId").asText("");
        if (unitIdText.isBlank()) return false;
        try {
            UUID unitId = UUID.fromString(unitIdText);
            PaymentContext ctx = PaymentContext.readOnly(principal.runId(), principal.actorId(), asOf);
            payments.getCashUnit(ctx, unitId);
            return true;
        } catch (RuntimeException denied) {
            return false;
        }
    }
}
