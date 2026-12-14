package bank.payments.rails;

import java.util.Objects;
import java.util.UUID;

public final class RailsException extends RuntimeException {
    private final RailsErrorCode code;
    private final UUID correlationId;
    private final String safeField;

    public RailsException(RailsErrorCode code, UUID correlationId, String safeField, String message) {
        super(message);
        this.code = Objects.requireNonNull(code, "code");
        this.correlationId = Objects.requireNonNull(correlationId, "correlationId");
        this.safeField = safeField;
    }

    public RailsException(RailsErrorCode code, UUID correlationId, String safeField, String message, Throwable cause) {
        super(message, cause);
        this.code = Objects.requireNonNull(code, "code");
        this.correlationId = Objects.requireNonNull(correlationId, "correlationId");
        this.safeField = safeField;
    }

    public RailsErrorCode code() {
        return code;
    }

    public UUID correlationId() {
        return correlationId;
    }

    public String safeField() {
        return safeField;
    }
}
