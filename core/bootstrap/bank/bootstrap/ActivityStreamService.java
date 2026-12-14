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
import javax.sql.DataSource;

/**
 * Strictly scoped outbox projector for GET /v1/activity (SSE).
 * Every event is authorized live for the authenticated principal within its simulation run.
 * For multi-recipient payroll batches, each employee receives only their own posted item journalId,
 * never another employee's journal, the company batch total, internal transitions, or another run's events.
 */
public final class ActivityStreamService {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public record ScopedEvent(long cursor, String eventType, String eventId, String payloadJson) {}

    private final DataSource dataSource;
    private final AccessService access;
    private final PaymentService payments;
    private final ClockService clock;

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

    public List<ScopedEvent> pollAuthorized(
            SessionStore.AuthenticatedActor principal,
            long afterSeq,
            int limit,
            UUID correlationId) throws SQLException {
        List<ScopedEvent> out = new ArrayList<>();
        try (Connection conn = dataSource.getConnection()) {
            Instant asOf = clock.current(conn, principal.runId()).currentInstant();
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
                        UUID eventId = (UUID) rs.getObject(2);
                        UUID aggregateId = (UUID) rs.getObject(3);
                        String kind = rs.getString(4);
                        long version = rs.getLong(5);
                        String payloadText = rs.getString(6);
                        Instant occurred = rs.getTimestamp(7).toInstant();
                        projectRow(conn, principal, asOf, correlationId,
                                seq, eventId, aggregateId, kind, version, payloadText, occurred, out);
                    }
                }
            }
        }
        return out;
    }

    private void projectRow(
            Connection conn,
            SessionStore.AuthenticatedActor principal,
            Instant asOf,
            UUID correlationId,
            long seq,
            UUID outboxEventId,
            UUID aggregateId,
            String kind,
            long version,
            String payloadText,
            Instant occurred,
            List<ScopedEvent> out) {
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
                if (canViewPeriod(conn, principal, aggregateId, asOf, correlationId)) {
                    out.add(new ScopedEvent(seq, kind, outboxEventId.toString(), payloadText));
                }
            } else if ("cash.count.recorded.v1".equals(kind) || "cash.count.reviewed.v1".equals(kind)) {
                if (canViewCashCount(conn, principal, raw, asOf, correlationId)) {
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
            Connection conn, SessionStore.AuthenticatedActor principal, UUID periodId,
            Instant asOf, UUID correlationId) {
        for (String action : List.of(CloseOrchestrator.ACTION_VIEW_PERIOD, CloseOrchestrator.ACTION_CLOSE_PERIOD)) {
            try {
                access.authorize(conn, AccessRequest.of(
                        principal.runId(), principal.actorId(),
                        action, CloseOrchestrator.PURPOSE_FINANCE_CLOSE, principal.policy(),
                        "PERIOD", periodId, null, null, null, asOf, correlationId, false));
                return true;
            } catch (AccessDeniedException | SQLException ignored) {}
        }
        return false;
    }

    private boolean canViewCashCount(
            Connection conn, SessionStore.AuthenticatedActor principal, JsonNode raw,
            Instant asOf, UUID correlationId) {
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
