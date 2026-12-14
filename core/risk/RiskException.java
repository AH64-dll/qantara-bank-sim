package bank.risk;

import bank.access.AccessDeniedException;
import java.sql.SQLException;
import java.util.Objects;
import java.util.UUID;

public final class RiskException extends RuntimeException {

    private final RiskErrorCode code;
    private final UUID correlationId;
    private final String field;

    public RiskException(RiskErrorCode code, UUID correlationId, String field, String message) {
        super(message);
        this.code = Objects.requireNonNull(code, "code");
        this.correlationId = correlationId;
        this.field = field;
    }

    public RiskException(RiskErrorCode code, UUID correlationId, String field, String message, Throwable cause) {
        super(message, cause);
        this.code = Objects.requireNonNull(code, "code");
        this.correlationId = correlationId;
        this.field = field;
    }

    public RiskErrorCode code() {
        return code;
    }

    public UUID correlationId() {
        return correlationId;
    }

    public String field() {
        return field;
    }

    public static RiskException mapAccess(AccessDeniedException ex, UUID correlationId) {
        RiskErrorCode mapped = switch (ex.code()) {
            case AUDIT_INDEPENDENCE_VIOLATION, CONFLICT_OF_INTEREST -> RiskErrorCode.AUDITOR_INDEPENDENCE_VIOLATION;
            case QUORUM_NOT_MET -> RiskErrorCode.COMMITTEE_COMPLIANCE_FAILED;
            case INVALID_INPUT -> RiskErrorCode.INVALID_INPUT;
            default -> RiskErrorCode.UNAUTHORIZED;
        };
        return new RiskException(mapped, correlationId, ex.safeField(), ex.getMessage(), ex);
    }

    public static RiskException fromSql(SQLException ex, UUID correlationId, String op) {
        String msg = ex.getMessage() != null ? ex.getMessage() : op;
        RiskErrorCode code = RiskErrorCode.DATA_INTEGRITY;
        if (msg.contains("Executive personnel cannot suppress")) {
            code = RiskErrorCode.EXECUTIVE_SUPPRESSION_BLOCKED;
        } else if (msg.contains("Board limit")) {
            code = RiskErrorCode.BOARD_AUTHORITY_REQUIRED;
        } else if (msg.contains("3-year")) {
            code = RiskErrorCode.COMMITTEE_COMPLIANCE_FAILED;
        } else if (msg.contains("External auditor")) {
            code = RiskErrorCode.AUDITOR_INDEPENDENCE_VIOLATION;
        } else if (msg.contains("Retest snapshot") || msg.contains("verified retest")) {
            code = RiskErrorCode.RETEST_VERIFICATION_FAILED;
        }
        return new RiskException(code, correlationId, op, msg, ex);
    }
}
