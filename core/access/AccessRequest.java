package bank.access;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Scoped authorization request evaluated against live PostgreSQL grants, conflicts and time boundaries.
 */
public record AccessRequest(
        UUID runId,
        UUID actorId,
        String action,
        String purpose,
        String policy,
        String resourceType,
        UUID resourceId,
        UUID branchId,
        Book book,
        Long amountPiastres,
        Instant asOf,
        UUID correlationId,
        boolean requireLimit,
        UUID auditedCompanyId) {

    public AccessRequest {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(actorId, "actorId");
        requireNonBlank(action, "action");
        requireNonBlank(purpose, "purpose");
        requireNonBlank(policy, "policy");
        requireNonBlank(resourceType, "resourceType");
        Objects.requireNonNull(resourceId, "resourceId");
        Objects.requireNonNull(asOf, "asOf");
        Objects.requireNonNull(correlationId, "correlationId");
        if (amountPiastres != null && amountPiastres < 0) {
            throw new IllegalArgumentException("amountPiastres must be nonnegative");
        }
    }

    public static AccessRequest of(
            UUID runId,
            UUID actorId,
            String action,
            String purpose,
            String policy,
            String resourceType,
            UUID resourceId,
            UUID branchId,
            Book book,
            Long amountPiastres,
            Instant asOf,
            UUID correlationId,
            boolean requireLimit) {
        return new AccessRequest(
                runId, actorId, action, purpose, policy, resourceType, resourceId,
                branchId, book, amountPiastres, asOf, correlationId, requireLimit, null);
    }

    private static void requireNonBlank(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must be non-blank");
        }
    }
}
