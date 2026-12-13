package bank.access;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Append-only writer and reader for controls.audit_event.
 * Supports both in-transaction recording (for committed ALLOW events) and autonomous recording
 * (for DENY events that must persist even after a business transaction rolls back).
 */
public final class AuditRecorder {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String INSERT_SQL = """
            INSERT INTO controls.audit_event (
                run, id, actor, person, subject_ref, action, resource_type, resource,
                purpose, policy, outcome, reason_code, at, correlation, details
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb))
            """;

    private final ConnectionSupplier autonomousSupplier;

    public AuditRecorder() {
        this(null);
    }

    public AuditRecorder(ConnectionSupplier autonomousSupplier) {
        this.autonomousSupplier = autonomousSupplier;
    }

    /** Records an audit event on the caller's active transaction connection. */
    public UUID recordInTransaction(
            Connection conn,
            UUID runId,
            UUID actorId,
            UUID personId,
            String subjectRef,
            String action,
            String resourceType,
            UUID resourceId,
            String purpose,
            String policy,
            String outcome,
            String reasonCode,
            Instant at,
            UUID correlationId,
            Map<String, Object> details) throws SQLException {
        UUID auditId = UUID.randomUUID();
        String json = serializeSafeDetails(details);
        insertRow(conn, runId, auditId, actorId, personId, subjectRef, action,
                resourceType, resourceId, purpose, policy, outcome, reasonCode, at, correlationId, json);
        return auditId;
    }

    /**
     * Records a DENY audit event. When an autonomous ConnectionSupplier is configured,
     * commits immediately on a separate connection so denial evidence survives business rollback.
     * Falls back to the caller's connection only if no autonomous supplier was provided.
     */
    public UUID recordDenial(
            Connection fallbackConn,
            UUID runId,
            UUID actorId,
            UUID personId,
            String subjectRef,
            String action,
            String resourceType,
            UUID resourceId,
            String purpose,
            String policy,
            AccessDenialCode reasonCode,
            Instant at,
            UUID correlationId,
            Map<String, Object> details) throws SQLException {
        UUID auditId = UUID.randomUUID();
        String json = serializeSafeDetails(details);
        if (autonomousSupplier != null) {
            try (Connection auditConn = autonomousSupplier.get()) {
                boolean prevAuto = auditConn.getAutoCommit();
                auditConn.setAutoCommit(false);
                try {
                    insertRow(auditConn, runId, auditId, actorId, personId, subjectRef, action,
                            resourceType, resourceId, purpose, policy, "DENY", reasonCode.name(),
                            at, correlationId, json);
                    auditConn.commit();
                } catch (SQLException ex) {
                    try {
                        auditConn.rollback();
                    } catch (SQLException ignored) {
                        // best effort rollback on autonomous audit connection
                    }
                    throw ex;
                } finally {
                    try {
                        auditConn.setAutoCommit(prevAuto);
                    } catch (SQLException ignored) {
                        // closing anyway
                    }
                }
            }
            return auditId;
        }
        insertRow(fallbackConn, runId, auditId, actorId, personId, subjectRef, action,
                resourceType, resourceId, purpose, policy, "DENY", reasonCode.name(),
                at, correlationId, json);
        return auditId;
    }

    public List<AuditEventRecord> listByCorrelation(Connection conn, UUID runId, UUID correlationId)
            throws SQLException {
        String sql = """
                SELECT run, id, actor, person, subject_ref, action, resource_type, resource,
                       purpose, policy, outcome, reason_code, at, correlation, details::text
                FROM controls.audit_event
                WHERE run = ? AND correlation = ?
                ORDER BY at ASC, created_at ASC, id ASC
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, correlationId);
            return readAuditRows(ps);
        }
    }

    public List<AuditEventRecord> listByResource(
            Connection conn, UUID runId, String resourceType, UUID resourceId) throws SQLException {
        String sql = """
                SELECT run, id, actor, person, subject_ref, action, resource_type, resource,
                       purpose, policy, outcome, reason_code, at, correlation, details::text
                FROM controls.audit_event
                WHERE run = ? AND resource_type = ? AND resource = ?
                ORDER BY at ASC, created_at ASC, id ASC
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setString(2, resourceType);
            ps.setObject(3, resourceId);
            return readAuditRows(ps);
        }
    }

    private static List<AuditEventRecord> readAuditRows(PreparedStatement ps) throws SQLException {
        List<AuditEventRecord> rows = new ArrayList<>();
        try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                rows.add(new AuditEventRecord(
                        rs.getObject(1, UUID.class),
                        rs.getObject(2, UUID.class),
                        rs.getObject(3, UUID.class),
                        rs.getObject(4, UUID.class),
                        rs.getString(5),
                        rs.getString(6),
                        rs.getString(7),
                        rs.getObject(8, UUID.class).toString(),
                        rs.getString(9),
                        rs.getString(10),
                        rs.getString(11),
                        rs.getString(12),
                        rs.getTimestamp(13).toInstant(),
                        rs.getObject(14, UUID.class),
                        rs.getString(15)
                ));
            }
        }
        return rows;
    }

    private static void insertRow(
            Connection conn,
            UUID runId,
            UUID auditId,
            UUID actorId,
            UUID personId,
            String subjectRef,
            String action,
            String resourceType,
            UUID resourceId,
            String purpose,
            String policy,
            String outcome,
            String reasonCode,
            Instant at,
            UUID correlationId,
            String detailsJson) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(INSERT_SQL)) {
            ps.setObject(1, runId);
            ps.setObject(2, auditId);
            if (actorId != null) {
                ps.setObject(3, actorId);
            } else {
                ps.setNull(3, Types.OTHER);
            }
            if (personId != null) {
                ps.setObject(4, personId);
            } else {
                ps.setNull(4, Types.OTHER);
            }
            if (subjectRef != null) {
                ps.setString(5, subjectRef);
            } else {
                ps.setNull(5, Types.VARCHAR);
            }
            ps.setString(6, action);
            ps.setString(7, resourceType);
            ps.setObject(8, resourceId);
            ps.setString(9, purpose);
            ps.setString(10, policy);
            ps.setString(11, outcome);
            ps.setString(12, reasonCode);
            ps.setTimestamp(13, Timestamp.from(at));
            ps.setObject(14, correlationId);
            ps.setString(15, detailsJson);
            ps.executeUpdate();
        }
    }

    private static String serializeSafeDetails(Map<String, Object> details) {
        Map<String, Object> safe = AccessPolicy.redactDetails(details);
        try {
            return MAPPER.writeValueAsString(safe);
        } catch (JsonProcessingException e) {
            return "{}";
        }
    }
}
