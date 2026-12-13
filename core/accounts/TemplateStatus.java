package bank.accounts;

/** Lifecycle status of a products.template_version record. */
public enum TemplateStatus {
    DRAFT,
    APPROVED,
    EFFECTIVE,
    WITHDRAWN,
    RETIRED,
    REJECTED;

    public boolean allowsNewAccounts() {
        return this == APPROVED || this == EFFECTIVE;
    }
}
