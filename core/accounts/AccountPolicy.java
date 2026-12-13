package bank.accounts;

import bank.access.AccessPolicy;
import java.util.Set;

/**
 * Policy constants, ORG-1 action/purpose identifiers, product codes and EG control IDs
 * for D1 templates, parties and current accounts (AC01/AC02).
 */
public final class AccountPolicy {

    public static final String POLICY_ORG_1 = AccessPolicy.POLICY_ORG_1;
    public static final String CURRENCY_EGP = "EGP";

    // Product catalog codes (PRODUCTS.md)
    public static final String PRODUCT_INDIVIDUAL_CURRENT = "AC01";
    public static final String PRODUCT_COMPANY_CURRENT = "AC02";

    // Control IDs (EGYPT.md)
    public static final String CONTROL_EG04 = "EG04";
    public static final String CONTROL_EG07 = "EG07";
    public static final String CONTROL_EG09 = "EG09";
    public static final String CONTROL_EG12 = "EG12";

    // Template governance actions & purpose
    public static final String ACTION_CREATE_TEMPLATE = "CREATE_TEMPLATE";
    public static final String ACTION_REVIEW_TEMPLATE = "REVIEW_TEMPLATE";
    public static final String ACTION_APPROVE_TEMPLATE = "APPROVE_TEMPLATE";
    public static final String ACTION_ACTIVATE_TEMPLATE = "ACTIVATE_TEMPLATE";
    public static final String ACTION_WITHDRAW_TEMPLATE = "WITHDRAW_TEMPLATE";
    public static final String ACTION_RETIRE_TEMPLATE = "RETIRE_TEMPLATE";
    public static final String PURPOSE_PRODUCT_GOVERNANCE = "PRODUCT_GOVERNANCE";

    // Party onboarding actions & purpose
    public static final String ACTION_CREATE_PERSON = "CREATE_PERSON";
    public static final String ACTION_CREATE_COMPANY = "CREATE_COMPANY";
    public static final String ACTION_RECORD_OWNERSHIP = "RECORD_OWNERSHIP";
    public static final String PURPOSE_PARTY_ONBOARDING = "PARTY_ONBOARDING";

    // Account lifecycle & verification actions & purposes
    public static final String ACTION_OPEN_ACCOUNT = "OPEN_ACCOUNT";
    public static final String ACTION_VERIFY_ACCOUNT_ONBOARDING = "VERIFY_ACCOUNT_ONBOARDING";
    public static final String ACTION_FREEZE_ACCOUNT = "FREEZE_ACCOUNT";
    public static final String ACTION_UNFREEZE_ACCOUNT = "UNFREEZE_ACCOUNT";
    public static final String ACTION_CLOSE_ACCOUNT = "CLOSE_ACCOUNT";
    public static final String ACTION_LINK_PARTY = "LINK_PARTY";
    public static final String ACTION_REVOKE_PARTY_LINK = "REVOKE_PARTY_LINK";
    public static final String ACTION_READ_ACCOUNT = "READ_ACCOUNT";
    public static final String ACTION_READ_CLOSED_ACCOUNT = "READ_CLOSED_ACCOUNT";

    public static final String PURPOSE_ACCOUNT_ONBOARDING = "ACCOUNT_ONBOARDING";
    public static final String PURPOSE_KYC_VERIFICATION = "KYC_VERIFICATION";
    public static final String PURPOSE_ACCOUNT_CONTROL = "ACCOUNT_CONTROL";
    public static final String PURPOSE_ACCOUNT_LIFECYCLE = "ACCOUNT_LIFECYCLE";
    public static final String PURPOSE_ACCOUNT_SERVICING = "ACCOUNT_SERVICING";

    /** Permitted exceptional disclosure grounds for reading a CLOSED account under EG07. */
    public static final Set<String> CLOSED_ACCOUNT_DISCLOSURE_PURPOSES = Set.of(
            "EXCEPTIONAL_DISCLOSURE",
            "AUDIT_REVIEW",
            "REGULATORY_INSPECTION",
            "AML_INVESTIGATION",
            "LEGAL_DISCLOSURE"
    );

    private AccountPolicy() {}
}
