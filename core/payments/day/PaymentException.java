package bank.payments.day;

import bank.access.AccessDenialCode;
import bank.access.AccessDeniedException;
import bank.accounting.AccountingException;
import bank.contracts.ApiError;
import bank.integration.CommandStore;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Safe domain exception for D1 payments with stable error code, HTTP status, retryability,
 * safe field references and optional underlying F2/F3 codes. Never exposes raw SQL internals in {@link #toApiError()}.
 */
public final class PaymentException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final PaymentErrorCode code;
    private final UUID correlationId;
    private final List<String> fields;
    private final AccessDenialCode accessDenialCode;
    private final AccountingException.ErrorCode accountingErrorCode;

    public PaymentException(PaymentErrorCode code, UUID correlationId, String field, String message) {
        this(code, correlationId, field == null ? List.of() : List.of(field), message, null, null, null);
    }

    public PaymentException(PaymentErrorCode code, UUID correlationId, List<String> fields, String message) {
        this(code, correlationId, fields, message, null, null, null);
    }

    public PaymentException(
            PaymentErrorCode code,
            UUID correlationId,
            List<String> fields,
            String message,
            Throwable cause,
            AccessDenialCode accessDenialCode,
            AccountingException.ErrorCode accountingErrorCode) {
        super(Objects.requireNonNull(message, "message"), cause);
        this.code = Objects.requireNonNull(code, "code");
        this.correlationId = Objects.requireNonNull(correlationId, "correlationId");
        this.fields = fields == null ? List.of() : List.copyOf(fields);
        this.accessDenialCode = accessDenialCode;
        this.accountingErrorCode = accountingErrorCode;
    }

    public PaymentErrorCode code() {
        return code;
    }

    public int httpStatus() {
        return code.httpStatus();
    }

    public boolean isRetryable() {
        return code.isRetryable();
    }

    public UUID correlationId() {
        return correlationId;
    }

    public List<String> fields() {
        return fields;
    }

    public Optional<AccessDenialCode> accessDenialCode() {
        return Optional.ofNullable(accessDenialCode);
    }

    public Optional<AccountingException.ErrorCode> accountingErrorCode() {
        return Optional.ofNullable(accountingErrorCode);
    }

    public ApiError toApiError() {
        return new ApiError(code.name(), correlationId.toString(), code.isRetryable(), fields);
    }

    static PaymentException fromAccess(AccessDeniedException ex, UUID fallbackCorrelation) {
        UUID corr = ex.correlationId() != null ? ex.correlationId() : fallbackCorrelation;
        PaymentErrorCode mapped = switch (ex.code()) {
            case UNAUTHENTICATED -> PaymentErrorCode.UNAUTHENTICATED;
            case SELF_APPROVAL -> PaymentErrorCode.SELF_APPROVAL;
            case CONFLICT_OF_INTEREST, AUDIT_INDEPENDENCE_VIOLATION -> PaymentErrorCode.CONFLICT_OF_INTEREST;
            case STALE_REVISION -> PaymentErrorCode.STALE_REVISION;
            case DUPLICATE_APPROVAL -> PaymentErrorCode.DUPLICATE_APPROVAL;
            case DAILY_CAP_EXCEEDED -> PaymentErrorCode.DAILY_CAP_EXCEEDED;
            case LIMIT_EXCEEDED, MISSING_LIMIT -> PaymentErrorCode.LIMIT_EXCEEDED;
            case BOOK_MISMATCH -> PaymentErrorCode.BOOK_MISMATCH;
            case INVALID_INPUT -> PaymentErrorCode.INVALID_INPUT;
            default -> PaymentErrorCode.FORBIDDEN;
        };
        List<String> safeFields = ex.safeField() == null || ex.safeField().isBlank()
                ? List.of()
                : List.of(ex.safeField());
        return new PaymentException(mapped, corr, safeFields, ex.getMessage(), ex, ex.code(), null);
    }

    static PaymentException fromAccounting(AccountingException ex, UUID correlationId) {
        PaymentErrorCode mapped = switch (ex.errorCode()) {
            case INVALID_AMOUNT -> PaymentErrorCode.INVALID_AMOUNT;
            case INVALID_CURRENCY -> PaymentErrorCode.INVALID_CURRENCY;
            case INVALID_REQUEST, CHART_INELIGIBLE, MISSING_SUBSIDIARY_DETAIL, RECIPROCAL_MISMATCH, UNBALANCED_BOOK ->
                    PaymentErrorCode.INVALID_INPUT;
            case PERIOD_NOT_FOUND, POSITION_NOT_FOUND, HOLD_NOT_FOUND -> PaymentErrorCode.NOT_FOUND;
            case PERIOD_CLOSED -> PaymentErrorCode.PERIOD_CLOSED;
            case INSUFFICIENT_FUNDS, OVERDRAFT_EXCEEDED -> PaymentErrorCode.INSUFFICIENT_FUNDS;
            case HOLD_NOT_ACTIVE -> PaymentErrorCode.HOLD_NOT_ACTIVE;
            case HOLD_EXPIRED -> PaymentErrorCode.HOLD_EXPIRED;
            case HOLD_EXCEEDED -> PaymentErrorCode.HOLD_EXCEEDED;
            case REVERSAL_EXCEEDED -> PaymentErrorCode.REVERSAL_EXCEEDED;
            case EFFECT_CONFLICT -> PaymentErrorCode.EFFECT_CONFLICT;
            case SERIALIZATION_FAILURE -> PaymentErrorCode.CONCURRENCY_CONFLICT;
            case TRANSACTION_REQUIRED, IMMUTABLE_LEDGER, DATABASE_ERROR -> PaymentErrorCode.WRITER_UNAVAILABLE;
        };
        return new PaymentException(mapped, correlationId, List.of(), ex.getMessage(), ex, null, ex.errorCode());
    }

    static PaymentException fromKeyReused(CommandStore.KeyReused ex, UUID correlationId) {
        return new PaymentException(
                PaymentErrorCode.KEY_REUSED,
                correlationId,
                List.of("requestKey"),
                "Request key was already used with a different economic payload",
                ex,
                null,
                null);
    }

    static PaymentException fromSql(SQLException ex, UUID correlationId, String operation) {
        String state = ex.getSQLState();
        if ("40001".equals(state) || "40P01".equals(state)) {
            return new PaymentException(
                    PaymentErrorCode.CONCURRENCY_CONFLICT,
                    correlationId,
                    List.of(),
                    operation + ": concurrent write conflict; retry with original requestKey",
                    ex,
                    null,
                    null);
        }
        if ("23505".equals(state)) {
            return new PaymentException(
                    PaymentErrorCode.INTENT_CONFLICT,
                    correlationId,
                    List.of(),
                    operation + ": duplicate unique business key",
                    ex,
                    null,
                    null);
        }
        if ("23514".equals(state)) {
            String msg = ex.getMessage() == null ? "" : ex.getMessage();
            if (msg.contains("balance cannot be negative")) {
                return new PaymentException(
                        PaymentErrorCode.INSUFFICIENT_CASH,
                        correlationId,
                        List.of("cashUnitId"),
                        "Insufficient physical cash in cash unit",
                        ex,
                        null,
                        null);
            }
            if (msg.contains("Illegal payment state transition")) {
                return new PaymentException(
                        PaymentErrorCode.ILLEGAL_STATE,
                        correlationId,
                        List.of("state"),
                        "Illegal payment instruction state transition",
                        ex,
                        null,
                        null);
            }
            return new PaymentException(
                    PaymentErrorCode.INVALID_INPUT,
                    correlationId,
                    List.of(),
                    operation + ": business constraint violation",
                    ex,
                    null,
                    null);
        }
        if ("55000".equals(state)) {
            return new PaymentException(
                    PaymentErrorCode.ILLEGAL_STATE,
                    correlationId,
                    List.of(),
                    operation + ": immutable or terminal record cannot be modified",
                    ex,
                    null,
                    null);
        }
        return new PaymentException(
                PaymentErrorCode.WRITER_UNAVAILABLE,
                correlationId,
                List.of(),
                operation + ": database execution failure",
                ex,
                null,
                null);
    }
}
