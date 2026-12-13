package bank.payments.day;

import bank.access.AccessPolicy;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Explicit trusted synthetic execution context passed into every {@link PaymentService} call.
 * Carries simulation run, authenticated actor, synthetic clock instant, idempotency request key,
 * correlation ID and governing policy version (default ORG-1).
 */
public record PaymentContext(
        UUID runId,
        UUID actorId,
        Instant asOf,
        String requestKey,
        UUID correlationId,
        String policy) {

    public PaymentContext {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(asOf, "asOf");
        Objects.requireNonNull(correlationId, "correlationId");
        if (policy == null || policy.isBlank()) {
            throw new IllegalArgumentException("policy must be non-blank");
        }
    }

    public static PaymentContext of(UUID runId, UUID actorId, Instant asOf, String requestKey) {
        return new PaymentContext(runId, actorId, asOf, requestKey, UUID.randomUUID(), AccessPolicy.POLICY_ORG_1);
    }

    public static PaymentContext of(
            UUID runId, UUID actorId, Instant asOf, String requestKey, UUID correlationId) {
        return new PaymentContext(runId, actorId, asOf, requestKey, correlationId, AccessPolicy.POLICY_ORG_1);
    }

    public static PaymentContext readOnly(UUID runId, UUID actorId, Instant asOf) {
        return new PaymentContext(runId, actorId, asOf, null, UUID.randomUUID(), AccessPolicy.POLICY_ORG_1);
    }

    public static PaymentContext readOnly(UUID runId, UUID actorId, Instant asOf, UUID correlationId) {
        return new PaymentContext(runId, actorId, asOf, null, correlationId, AccessPolicy.POLICY_ORG_1);
    }

    public String requireRequestKey() {
        if (requestKey == null || !requestKey.matches("[a-zA-Z0-9._:-]{1,128}")) {
            throw new PaymentException(
                    PaymentErrorCode.INVALID_INPUT,
                    correlationId,
                    "requestKey",
                    "Valid requestKey header/value is required for mutating commands");
        }
        return requestKey;
    }
}
