package bank.payments.day;

/**
 * Stable machine-readable D1 payment error codes aligned with API.md and bank.contracts.ApiError.
 */
public enum PaymentErrorCode {
    INVALID_INPUT(400, false),
    INVALID_AMOUNT(400, false),
    INVALID_CURRENCY(400, false),
    UNAUTHENTICATED(401, false),
    FORBIDDEN(403, false),
    SELF_APPROVAL(403, false),
    CONFLICT_OF_INTEREST(403, false),
    NOT_FOUND(404, false),
    KEY_REUSED(409, false),
    INTENT_CONFLICT(409, false),
    STALE_REVISION(409, false),
    DUPLICATE_APPROVAL(409, false),
    ILLEGAL_STATE(409, false),
    HOLD_NOT_ACTIVE(409, false),
    HOLD_EXPIRED(409, false),
    PERIOD_CLOSED(409, false),
    EFFECT_CONFLICT(409, false),
    CONCURRENCY_CONFLICT(409, true),
    INSUFFICIENT_FUNDS(422, false),
    INSUFFICIENT_CASH(422, false),
    DAILY_CAP_EXCEEDED(422, false),
    LIMIT_EXCEEDED(422, false),
    HOLD_EXCEEDED(422, false),
    REVERSAL_EXCEEDED(422, false),
    ACCOUNT_INACTIVE(422, false),
    CASH_UNIT_INACTIVE(422, false),
    BOOK_MISMATCH(422, false),
    WRITER_UNAVAILABLE(503, true);

    private final int httpStatus;
    private final boolean retryable;

    PaymentErrorCode(int httpStatus, boolean retryable) {
        this.httpStatus = httpStatus;
        this.retryable = retryable;
    }

    public int httpStatus() {
        return httpStatus;
    }

    public boolean isRetryable() {
        return retryable;
    }
}
