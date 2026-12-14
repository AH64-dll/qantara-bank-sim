package bank.treasury;

import bank.access.AccessDenialCode;
import bank.access.AccessDeniedException;
import bank.accounting.AccountingException;
import java.sql.SQLException;
import java.util.Objects;
import java.util.UUID;

public final class TreasuryException extends RuntimeException {

    private final TreasuryErrorCode code;
    private final UUID correlationId;
    private final String field;

    public TreasuryException(TreasuryErrorCode code, UUID correlationId, String field, String message) {
        super(message);
        this.code = Objects.requireNonNull(code, "code");
        this.correlationId = correlationId;
        this.field = field;
    }

    public TreasuryException(TreasuryErrorCode code, UUID correlationId, String field, String message, Throwable cause) {
        super(message, cause);
        this.code = Objects.requireNonNull(code, "code");
        this.correlationId = correlationId;
        this.field = field;
    }

    public TreasuryErrorCode code() {
        return code;
    }

    public UUID correlationId() {
        return correlationId;
    }

    public String field() {
        return field;
    }

    public static TreasuryException mapAccess(AccessDeniedException ex, UUID correlationId) {
        TreasuryErrorCode mapped = switch (ex.code()) {
            case CONFLICT_OF_INTEREST, SELF_APPROVAL, AUDIT_INDEPENDENCE_VIOLATION -> TreasuryErrorCode.CONFLICT_OF_INTEREST;
            case INVALID_INPUT -> TreasuryErrorCode.INVALID_INPUT;
            default -> TreasuryErrorCode.UNAUTHORIZED;
        };
        return new TreasuryException(mapped, correlationId, ex.safeField(), ex.getMessage(), ex);
    }

    public static TreasuryException mapAccounting(AccountingException ex, UUID correlationId) {
        TreasuryErrorCode mapped = switch (ex.errorCode()) {
            case PERIOD_NOT_FOUND, PERIOD_CLOSED -> TreasuryErrorCode.PERIOD_NOT_OPEN;
            case CHART_INELIGIBLE -> TreasuryErrorCode.BOOK_INELIGIBLE;
            case EFFECT_CONFLICT -> TreasuryErrorCode.DUPLICATE_CONFLICT;
            case INVALID_REQUEST, UNBALANCED_BOOK, MISSING_SUBSIDIARY_DETAIL -> TreasuryErrorCode.INVALID_INPUT;
            default -> TreasuryErrorCode.DATA_INTEGRITY;
        };
        return new TreasuryException(mapped, correlationId, "accounting", ex.getMessage(), ex);
    }

    public static TreasuryException fromSql(SQLException ex, UUID correlationId, String op) {
        String state = ex.getSQLState();
        TreasuryErrorCode code = "23514".equals(state) || "23505".equals(state) || "55000".equals(state)
                ? TreasuryErrorCode.DATA_INTEGRITY
                : TreasuryErrorCode.DATA_INTEGRITY;
        String msg = ex.getMessage() != null ? ex.getMessage() : op;
        if (msg.contains("Cannot unlock collateral pledge")) {
            code = TreasuryErrorCode.COLLATERAL_STILL_ENCUMBERED;
        } else if (msg.contains("must be AVAILABLE")) {
            code = TreasuryErrorCode.ASSET_NOT_AVAILABLE;
        }
        return new TreasuryException(code, correlationId, op, msg, ex);
    }
}
