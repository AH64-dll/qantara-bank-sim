package bank.access;

/**
 * Explicit grant scope kind. Missing scope never implies global access.
 */
public enum ScopeKind {
    INSTITUTION,
    BRANCH,
    BOOK,
    BRANCH_BOOK,
    COMPANY,
    ACCOUNT,
    CASE,
    COMMITTEE,
    SELF
}
