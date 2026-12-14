package bank.products.common;

/**
 * Structured error codes for P2 dual-book product contracts (AC03, AC04, CR01-CR03, CD02, IS01, SV02).
 */
public enum ProductErrorCode {
    INVALID_INPUT(400),
    INVALID_BOOK(422),
    NOT_FOUND(404),
    FORBIDDEN(403),
    SELF_APPROVAL(403),
    TEMPLATE_NOT_EFFECTIVE(409),
    TEMPLATE_EXPIRED(409),
    REVIEW_EXPIRED(409),
    BRANCH_INELIGIBLE(403),
    CREDIT_REPORT_MISSING_OR_EXPIRED(422),
    RELATED_PARTY_BREACH(403),
    EXPOSURE_LIMIT_EXCEEDED(422),
    OVERDRAFT_EXCEEDED(422),
    CARD_LIMIT_EXCEEDED(422),
    POSSESSION_REQUIRED(409),
    DUPLICATE_ASSET_SALE(409),
    PROHIBITED_ISLAMIC_INTEREST(422),
    UNQUOTED_BREAK_REJECTED(409),
    INSUFFICIENT_FUNDS(422),
    INSUFFICIENT_ALLOWANCE(422),
    INVALID_STATE(409),
    CONFLICT(409),
    PERIOD_NOT_OPEN(409),
    ACCOUNT_OWNER_MISMATCH(403),
    CONSENT_REQUIRED(409),
    HOLD_NOT_ACTIVE(409);

    private final int httpStatus;

    ProductErrorCode(int httpStatus) {
        this.httpStatus = httpStatus;
    }

    public int httpStatus() {
        return httpStatus;
    }
}
