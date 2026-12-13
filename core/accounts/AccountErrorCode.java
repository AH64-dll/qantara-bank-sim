package bank.accounts;

/** Machine-readable domain error codes for D1 templates, parties and accounts. */
public enum AccountErrorCode {
    TRANSACTION_REQUIRED(false),
    INVALID_REQUEST(false),
    TEMPLATE_NOT_FOUND(false),
    DUPLICATE_TEMPLATE_VERSION(false),
    TEMPLATE_NOT_APPROVED(false),
    TEMPLATE_EXPIRED(false),
    TEMPLATE_BOOK_MISMATCH(false),
    TEMPLATE_SEGMENT_MISMATCH(false),
    TEMPLATE_BRANCH_INELIGIBLE(false),
    TEMPLATE_IN_USE(false),
    TEMPLATE_IMMUTABLE(false),
    REVIEW_MISSING(false),
    REVIEW_EXPIRED(false),
    REVIEW_REJECTED(false),
    BRANCH_NOT_FOUND(false),
    BRANCH_INACTIVE(false),
    OWNER_NOT_FOUND(false),
    OWNER_INACTIVE(false),
    BENEFICIAL_OWNER_MISSING(false),
    BENEFICIAL_OWNER_INACTIVE(false),
    UNRESOLVED_BENEFICIAL_OWNERSHIP(false),
    ACCOUNT_NOT_FOUND(false),
    DUPLICATE_ACCOUNT_REFERENCE(false),
    ACCOUNT_CLOSED(false),
    INVALID_ACCOUNT_STATE(false),
    STALE_VERSION(false),
    NON_ZERO_BALANCE(false),
    ACTIVE_HOLDS_EXIST(false),
    UNRESOLVED_CLAIMS_EXIST(false),
    INVALID_PARTY_LINK(false),
    PARTY_LINK_NOT_FOUND(false),
    CLOSED_ACCOUNT_PRIVACY_RESTRICTED(false),
    SERIALIZATION_FAILURE(true),
    DATABASE_ERROR(false);

    private final boolean retryable;

    AccountErrorCode(boolean retryable) {
        this.retryable = retryable;
    }

    public boolean isRetryable() {
        return retryable;
    }
}
