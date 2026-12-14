package bank.reporting;

import bank.access.AccessDeniedException;
import bank.accounting.AccountingException;
import java.sql.SQLException;
import java.util.Objects;
import java.util.UUID;

public final class ReportingException extends RuntimeException {

    private final ReportingErrorCode code;
    private final UUID correlationId;
    private final String field;

    public ReportingException(ReportingErrorCode code, UUID correlationId, String field, String message) {
        super(message);
        this.code = Objects.requireNonNull(code, "code");
        this.correlationId = correlationId;
        this.field = field;
    }

    public ReportingException(ReportingErrorCode code, UUID correlationId, String field, String message, Throwable cause) {
        super(message, cause);
        this.code = Objects.requireNonNull(code, "code");
        this.correlationId = correlationId;
        this.field = field;
    }

    public ReportingErrorCode code() {
        return code;
    }

    public UUID correlationId() {
        return correlationId;
    }

    public String field() {
        return field;
    }

    public static ReportingException mapAccess(AccessDeniedException ex, UUID correlationId) {
        ReportingErrorCode mapped = switch (ex.code()) {
            case CONFLICT_OF_INTEREST, SELF_APPROVAL, AUDIT_INDEPENDENCE_VIOLATION -> ReportingErrorCode.CONFLICT_OF_INTEREST;
            case INVALID_INPUT -> ReportingErrorCode.INVALID_INPUT;
            default -> ReportingErrorCode.UNAUTHORIZED;
        };
        return new ReportingException(mapped, correlationId, ex.safeField(), ex.getMessage(), ex);
    }

    public static ReportingException mapAccounting(AccountingException ex, UUID correlationId) {
        ReportingErrorCode mapped = switch (ex.errorCode()) {
            case PERIOD_CLOSED, PERIOD_NOT_FOUND -> ReportingErrorCode.PERIOD_NOT_OPEN_OR_CLOSING;
            case UNBALANCED_BOOK -> ReportingErrorCode.UNBALANCED_ADJUSTMENT;
            default -> ReportingErrorCode.DATA_INTEGRITY;
        };
        return new ReportingException(mapped, correlationId, "accounting", ex.getMessage(), ex);
    }

    public static ReportingException fromSql(SQLException ex, UUID correlationId, String op) {
        String msg = ex.getMessage() != null ? ex.getMessage() : op;
        ReportingErrorCode code = ReportingErrorCode.DATA_INTEGRITY;
        if (msg.contains("customer deposit liabilities")) {
            code = ReportingErrorCode.DEPOSIT_GL_FORBIDDEN;
        } else if (msg.contains("maker cannot approve")) {
            code = ReportingErrorCode.CONFLICT_OF_INTEREST;
        }
        return new ReportingException(code, correlationId, op, msg, ex);
    }
}
