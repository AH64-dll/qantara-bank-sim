package bank.payments.rails;

/**
 * Structured error codes for P1 payment rails (CD01, CS02, PY02, PY03).
 */
public enum RailsErrorCode {
    INVALID_INPUT(400),
    INVALID_CURRENCY(400),
    INVALID_ADAPTER(400),
    INVALID_TOKEN(400),
    NOT_FOUND(404),
    FORBIDDEN(403),
    SELF_APPROVAL(403),
    CONFLICT_OF_INTEREST(403),
    ACCOUNT_INACTIVE(409),
    CARD_NOT_ACTIVE(409),
    CARD_EXPIRED(409),
    CARD_LIMIT_EXCEEDED(422),
    HOLD_EXPIRED(409),
    HOLD_EXCEEDED(409),
    INSUFFICIENT_FUNDS(422),
    INSUFFICIENT_ATM_CASH(422),
    REFUND_EXCEEDS_CAPTURED(422),
    INVALID_STATE(409),
    CONFLICT(409),
    KEY_REUSED(409),
    BOOK_MISMATCH(422),
    PERIOD_NOT_OPEN(409);

    private final int httpStatus;

    RailsErrorCode(int httpStatus) {
        this.httpStatus = httpStatus;
    }

    public int httpStatus() {
        return httpStatus;
    }
}
