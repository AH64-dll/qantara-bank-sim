package bank.products.common;

import java.util.Objects;
import java.util.UUID;

public final class ProductException extends RuntimeException {
    private final ProductErrorCode code;
    private final UUID correlationId;
    private final String safeField;

    public ProductException(ProductErrorCode code, UUID correlationId, String safeField, String message) {
        super(message);
        this.code = Objects.requireNonNull(code, "code");
        this.correlationId = Objects.requireNonNull(correlationId, "correlationId");
        this.safeField = safeField;
    }

    public ProductException(ProductErrorCode code, UUID correlationId, String safeField, String message, Throwable cause) {
        super(message, cause);
        this.code = Objects.requireNonNull(code, "code");
        this.correlationId = Objects.requireNonNull(correlationId, "correlationId");
        this.safeField = safeField;
    }

    public ProductErrorCode code() {
        return code;
    }

    public UUID correlationId() {
        return correlationId;
    }

    public String safeField() {
        return safeField;
    }
}
