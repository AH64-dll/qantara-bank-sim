package bank.access;

import java.util.Objects;
import java.util.UUID;

/**
 * Domain exception thrown when an access check, mandate verification, or governance invariant fails.
 * Carries only safe fields suitable for mapping to bank.contracts.ApiError.
 */
public final class AccessDeniedException extends RuntimeException {
    private final AccessDenialCode code;
    private final UUID correlationId;
    private final String safeField;

    public AccessDeniedException(AccessDenialCode code, UUID correlationId, String safeField, String message) {
        super(message);
        this.code = Objects.requireNonNull(code, "code");
        this.correlationId = Objects.requireNonNull(correlationId, "correlationId");
        this.safeField = safeField;
    }

    public AccessDenialCode code() {
        return code;
    }

    public UUID correlationId() {
        return correlationId;
    }

    public String safeField() {
        return safeField;
    }
}
