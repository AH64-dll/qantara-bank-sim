package bank.accounts;

import bank.contracts.ApiError;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Domain runtime exception for D1 account, template and party invariants.
 * Carries only safe fields suitable for mapping to API v1 ApiError.
 */
public final class AccountException extends RuntimeException {

    private final AccountErrorCode code;
    private final UUID correlationId;
    private final String safeField;

    public AccountException(AccountErrorCode code, UUID correlationId, String safeField, String message) {
        super(Objects.requireNonNull(message, "message"));
        this.code = Objects.requireNonNull(code, "code");
        this.correlationId = Objects.requireNonNull(correlationId, "correlationId");
        this.safeField = safeField;
    }

    public AccountException(
            AccountErrorCode code,
            UUID correlationId,
            String safeField,
            String message,
            Throwable cause) {
        super(Objects.requireNonNull(message, "message"), cause);
        this.code = Objects.requireNonNull(code, "code");
        this.correlationId = Objects.requireNonNull(correlationId, "correlationId");
        this.safeField = safeField;
    }

    public AccountErrorCode code() {
        return code;
    }

    public UUID correlationId() {
        return correlationId;
    }

    public String safeField() {
        return safeField;
    }

    public boolean isRetryable() {
        return code.isRetryable();
    }

    public ApiError toApiError() {
        List<String> fields = (safeField == null || safeField.isBlank()) ? List.of() : List.of(safeField);
        return new ApiError(code.name(), correlationId.toString(), code.isRetryable(), fields);
    }

    public static AccountException fromSql(SQLException ex, UUID correlationId, String context) {
        String state = ex.getSQLState();
        String msg = ex.getMessage() == null ? "" : ex.getMessage();
        if ("40001".equals(state) || "40P01".equals(state)) {
            return new AccountException(
                    AccountErrorCode.SERIALIZATION_FAILURE,
                    correlationId,
                    "transaction",
                    context + ": serialization or deadlock conflict; retry with original key",
                    ex);
        }
        if ("23505".equals(state)) {
            if (msg.contains("account_run_reference") || msg.contains("reference")) {
                return new AccountException(
                        AccountErrorCode.DUPLICATE_ACCOUNT_REFERENCE,
                        correlationId,
                        "reference",
                        context + ": account reference already exists in run",
                        ex);
            }
            if (msg.contains("template_version")) {
                return new AccountException(
                        AccountErrorCode.DUPLICATE_TEMPLATE_VERSION,
                        correlationId,
                        "template",
                        context + ": template version already exists in run",
                        ex);
            }
            if (msg.contains("party_link")) {
                return new AccountException(
                        AccountErrorCode.INVALID_PARTY_LINK,
                        correlationId,
                        "partyLink",
                        context + ": duplicate active party link",
                        ex);
            }
        }
        if ("55000".equals(state)) {
            if (msg.contains("Closed account")) {
                return new AccountException(
                        AccountErrorCode.ACCOUNT_CLOSED,
                        correlationId,
                        "account",
                        context + ": closed account cannot be modified",
                        ex);
            }
            if (msg.contains("immutable") || msg.contains("append-only") || msg.contains("Terminal template")) {
                return new AccountException(
                        AccountErrorCode.TEMPLATE_IMMUTABLE,
                        correlationId,
                        "record",
                        context + ": immutable record cannot be modified",
                        ex);
            }
        }
        if ("23514".equals(state)) {
            if (msg.contains("non-zero position")) {
                return new AccountException(
                        AccountErrorCode.NON_ZERO_BALANCE,
                        correlationId,
                        "position",
                        context + ": account has non-zero balance or utilization",
                        ex);
            }
            if (msg.contains("active holds")) {
                return new AccountException(
                        AccountErrorCode.ACTIVE_HOLDS_EXIST,
                        correlationId,
                        "holds",
                        context + ": active holds block account closure",
                        ex);
            }
            if (msg.contains("unresolved claims")) {
                return new AccountException(
                        AccountErrorCode.UNRESOLVED_CLAIMS_EXIST,
                        correlationId,
                        "claims",
                        context + ": unresolved claims block account closure",
                        ex);
            }
            if (msg.contains("cannot be retired")) {
                return new AccountException(
                        AccountErrorCode.TEMPLATE_IN_USE,
                        correlationId,
                        "template",
                        context + ": template still referenced by non-closed accounts",
                        ex);
            }
        }
        return new AccountException(
                AccountErrorCode.DATABASE_ERROR,
                correlationId,
                "database",
                context + ": database error (" + state + ")",
                ex);
    }
}
