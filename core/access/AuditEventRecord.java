package bank.access;

import java.time.Instant;
import java.util.UUID;

/** Persisted controls.audit_event row. */
public record AuditEventRecord(
        UUID runId,
        UUID id,
        UUID actorId,
        UUID personId,
        String subjectRef,
        String action,
        String resourceType,
        String resourceId,
        String purpose,
        String policy,
        String outcome,
        String reasonCode,
        Instant at,
        UUID correlationId,
        String detailsJson) {}
