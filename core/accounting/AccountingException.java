package bank.accounting;

import java.sql.SQLException;
import java.util.Objects;

public final class AccountingException extends RuntimeException {

    public enum ErrorCode {
        TRANSACTION_REQUIRED(false),
        INVALID_AMOUNT(false),
        INVALID_CURRENCY(false),
        INVALID_REQUEST(false),
        UNBALANCED_BOOK(false),
        CHART_INELIGIBLE(false),
        MISSING_SUBSIDIARY_DETAIL(false),
        RECIPROCAL_MISMATCH(false),
        PERIOD_NOT_FOUND(false),
        PERIOD_CLOSED(false),
        POSITION_NOT_FOUND(false),
        INSUFFICIENT_FUNDS(false),
        OVERDRAFT_EXCEEDED(false),
        HOLD_NOT_FOUND(false),
        HOLD_NOT_ACTIVE(false),
        HOLD_EXCEEDED(false),
        HOLD_EXPIRED(false),
        REVERSAL_EXCEEDED(false),
        EFFECT_CONFLICT(false),
        IMMUTABLE_LEDGER(false),
        SERIALIZATION_FAILURE(true),
        DATABASE_ERROR(false);

        private final boolean retryable;

        ErrorCode(boolean retryable) {
            this.retryable = retryable;
        }

        public boolean isRetryable() {
            return retryable;
        }
    }

    private final ErrorCode errorCode;

    public AccountingException(ErrorCode errorCode, String message) {
        super(Objects.requireNonNull(message, "message"));
        this.errorCode = Objects.requireNonNull(errorCode, "errorCode");
    }

    public AccountingException(ErrorCode errorCode, String message, Throwable cause) {
        super(Objects.requireNonNull(message, "message"), cause);
        this.errorCode = Objects.requireNonNull(errorCode, "errorCode");
    }

    public ErrorCode errorCode() {
        return errorCode;
    }

    public boolean isRetryable() {
        return errorCode.isRetryable();
    }

    public static AccountingException fromSql(SQLException ex, String context) {
        String state = ex.getSQLState();
        if ("40001".equals(state) || "40P01".equals(state)) {
            return new AccountingException(
                ErrorCode.SERIALIZATION_FAILURE,
                context + ": serialization or deadlock conflict; retry with original key",
                ex
            );
        }
        String msg = ex.getMessage() == null ? "" : ex.getMessage();
        if ("55000".equals(state)) {
            if (msg.contains("SEALED") || msg.contains("CLOSING")) {
                return new AccountingException(ErrorCode.PERIOD_CLOSED, context + ": period is closed", ex);
            }
            if (msg.contains("Terminal hold")) {
                return new AccountingException(ErrorCode.HOLD_NOT_ACTIVE, context + ": hold is not active", ex);
            }
            return new AccountingException(ErrorCode.IMMUTABLE_LEDGER, context + ": ledger record is immutable", ex);
        }
        if ("23514".equals(state)) {
            if (msg.contains("unbalanced")) {
                return new AccountingException(ErrorCode.UNBALANCED_BOOK, context + ": unbalanced book", ex);
            }
            if (msg.contains("missing required subsidiary")) {
                return new AccountingException(ErrorCode.MISSING_SUBSIDIARY_DETAIL, context + ": missing subsidiary detail", ex);
            }
            if (msg.contains("reciprocal pair")) {
                return new AccountingException(ErrorCode.RECIPROCAL_MISMATCH, context + ": reciprocal pair mismatch", ex);
            }
            if (msg.contains("Cumulative reversals")) {
                return new AccountingException(ErrorCode.REVERSAL_EXCEEDED, context + ": reversal exceeds original", ex);
            }
            if (msg.contains("not eligible") || msg.contains("Unlisted GL") || msg.contains("not active")) {
                return new AccountingException(ErrorCode.CHART_INELIGIBLE, context + ": chart eligibility violated", ex);
            }
        }
        return new AccountingException(ErrorCode.DATABASE_ERROR, context + ": database constraint or execution error (" + state + ")", ex);
    }
}
