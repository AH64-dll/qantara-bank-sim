package bank.access;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Production ORG-1 authorization policy rules, conflict-of-interest prohibitions,
 * scope-matching semantics and audit/telemetry redaction.
 * Contains no dependency on acceptance fixtures.
 */
public final class AccessPolicy {

    public static final String POLICY_ORG_1 = "ORG-1";

    public static final Set<String> KNOWN_ROLES = Set.of(
            "REGISTRAR",
            "BOARD_SECRETARY",
            "DIRECTOR",
            "COMMITTEE_MEMBER",
            "CEO",
            "BUSINESS_HEAD",
            "HR_OFFICER",
            "REGIONAL_MANAGER",
            "RELATIONSHIP_OFFICER",
            "SERVICE_OFFICER",
            "IDENTITY_REVIEWER",
            "PRODUCT_MANAGER",
            "LOAN_OFFICER",
            "UNDERWRITER",
            "CREDIT_AUTHORITY",
            "COLLECTIONS_OFFICER",
            "TELLER",
            "HEAD_TELLER",
            "VAULT_CUSTODIAN",
            "BRANCH_MANAGER",
            "PAYMENT_OPERATOR",
            "SETTLEMENT_REVIEWER",
            "CARD_OFFICER",
            "DISPUTE_OFFICER",
            "SUPPORT_OFFICER",
            "CUSTOMER_RIGHTS_OFFICER",
            "TREASURY_DEALER",
            "TREASURY_REVIEWER",
            "FINANCE_ACCOUNTANT",
            "CONTROLLER",
            "RISK_ANALYST",
            "HEAD_OF_RISK",
            "COMPLIANCE_OFFICER",
            "HEAD_OF_COMPLIANCE",
            "AML_INVESTIGATOR",
            "AML_REPORTING_OFFICER",
            "LEGAL_REVIEWER",
            "PRIVACY_REVIEWER",
            "INTERNAL_AUDITOR",
            "EXTERNAL_AUDITOR",
            "ACCESS_ADMIN",
            "SERVICE_OPERATOR",
            "INDIVIDUAL_CUSTOMER",
            "COMPANY_ADMIN",
            "COMPANY_PREPARER",
            "COMPANY_SIGNATORY",
            "SUPERVISOR",
            "SIMULATED_PEER",
            "SIMULATION_CONTROLLER"
    );

    public static final Set<String> AUDIT_AND_ASSURANCE_ROLES = Set.of(
            "INTERNAL_AUDITOR",
            "EXTERNAL_AUDITOR"
    );

    public static final Set<String> OVERSIGHT_ROLES = Set.of(
            "INTERNAL_AUDITOR",
            "EXTERNAL_AUDITOR",
            "COMPLIANCE_OFFICER",
            "HEAD_OF_COMPLIANCE",
            "RISK_ANALYST",
            "HEAD_OF_RISK",
            "SUPERVISOR"
    );

    public static final Set<String> OPERATIONAL_EXECUTION_ROLES = Set.of(
            "TELLER",
            "HEAD_TELLER",
            "VAULT_CUSTODIAN",
            "BRANCH_MANAGER",
            "PAYMENT_OPERATOR",
            "SETTLEMENT_REVIEWER",
            "TREASURY_DEALER",
            "LOAN_OFFICER",
            "COMPANY_PREPARER",
            "COMPANY_SIGNATORY",
            "INDIVIDUAL_CUSTOMER"
    );

    public static final Set<String> NON_PAYMENT_PRIVILEGED_ROLES = Set.of(
            "ACCESS_ADMIN",
            "SERVICE_OPERATOR",
            "SIMULATION_CONTROLLER",
            "SUPERVISOR",
            "SIMULATED_PEER",
            "INTERNAL_AUDITOR",
            "EXTERNAL_AUDITOR"
    );

    public static final Set<String> PAYMENT_AND_APPROVAL_ACTIONS = Set.of(
            "SUBMIT_PAYROLL",
            "APPROVE_PAYROLL",
            "SUBMIT_TRANSFER",
            "APPROVE_TRANSFER",
            "CREATE_PAYMENT",
            "APPROVE_PAYMENT",
            "POST_JOURNAL",
            "APPROVE_ADJUSTMENT",
            "RELEASE_VAULT"
    );

    public static final Set<String> RESTRICTED_AML_PURPOSES = Set.of(
            "AML_INVESTIGATION",
            "AML_REPORTING",
            "SUSPICION_DISCLOSURE"
    );

    public static final Set<String> AML_PROHIBITED_ROLES = Set.of(
            "SUPPORT_OFFICER",
            "CUSTOMER_RIGHTS_OFFICER",
            "ACCESS_ADMIN",
            "SERVICE_OPERATOR",
            "TELLER",
            "RELATIONSHIP_OFFICER",
            "SERVICE_OFFICER",
            "INDIVIDUAL_CUSTOMER",
            "COMPANY_ADMIN",
            "COMPANY_PREPARER",
            "COMPANY_SIGNATORY",
            "SIMULATION_CONTROLLER"
    );

    private static final Set<String> SENSITIVE_KEY_FRAGMENTS = Set.of(
            "token",
            "secret",
            "password",
            "passwd",
            "jwt",
            "bearer",
            "authorization",
            "cookie",
            "national_id",
            "ssn",
            "email",
            "phone",
            "raw_case",
            "raw_content",
            "case_body",
            "form_data"
    );

    private AccessPolicy() {}

    /**
     * Checks whether assigning {@code candidateRole} conflicts with any of the person's active roles.
     * Enforces EG03/EG05 separation between internal audit, external audit, oversight, platform admin and operations.
     */
    public static boolean hasRoleConflict(String candidateRole, Set<String> activeRoles) {
        if ("EXTERNAL_AUDITOR".equals(candidateRole) && activeRoles.contains("INTERNAL_AUDITOR")) {
            return true;
        }
        if ("INTERNAL_AUDITOR".equals(candidateRole) && activeRoles.contains("EXTERNAL_AUDITOR")) {
            return true;
        }
        if (AUDIT_AND_ASSURANCE_ROLES.contains(candidateRole)) {
            for (String existing : activeRoles) {
                if (OPERATIONAL_EXECUTION_ROLES.contains(existing)) {
                    return true;
                }
            }
        }
        if (OPERATIONAL_EXECUTION_ROLES.contains(candidateRole)) {
            for (String existing : activeRoles) {
                if (AUDIT_AND_ASSURANCE_ROLES.contains(existing)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Checks whether executing {@code action} with {@code purpose} is prohibited by any of the person's active roles.
     */
    public static boolean isActionProhibitedForRoles(String action, String purpose, Set<String> activeRoles) {
        if (PAYMENT_AND_APPROVAL_ACTIONS.contains(action)) {
            for (String role : activeRoles) {
                if (NON_PAYMENT_PRIVILEGED_ROLES.contains(role)) {
                    return true;
                }
            }
        }
        if (RESTRICTED_AML_PURPOSES.contains(purpose)) {
            for (String role : activeRoles) {
                if (AML_PROHIBITED_ROLES.contains(role)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Evaluates whether a grant's explicit scope covers the requested scope.
     * Missing scope never implies global access.
     */
    public static boolean grantMatchesScope(
            RoleGrantRecord grant,
            String resourceType,
            UUID resourceId,
            UUID branchId,
            Book book) {
        if (grant.branchId() != null && !grant.branchId().equals(branchId)) {
            return false;
        }
        if (grant.book() != null && grant.book() != book) {
            return false;
        }
        return switch (grant.scopeKind()) {
            case INSTITUTION -> true;
            case BRANCH -> branchId != null && branchId.equals(grant.branchId());
            case BOOK -> book != null && book == grant.book();
            case BRANCH_BOOK -> branchId != null && branchId.equals(grant.branchId())
                    && book != null && book == grant.book();
            case ACCOUNT -> "ACCOUNT".equals(resourceType)
                    && resourceId != null && resourceId.equals(grant.objectRef());
            case COMPANY -> "COMPANY".equals(resourceType)
                    && resourceId != null && resourceId.equals(grant.objectRef());
            case CASE -> "CASE".equals(resourceType)
                    && resourceId != null && resourceId.equals(grant.objectRef());
            case COMMITTEE -> "COMMITTEE".equals(resourceType)
                    && resourceId != null && resourceId.equals(grant.objectRef());
            case SELF -> resourceId != null && resourceId.equals(grant.objectRef());
        };
    }

    /**
     * Validates that a child delegation scope is equal to or narrower than the parent grant scope.
     */
    public static boolean isScopeNarrowerOrEqual(RoleGrantRecord parent, RoleGrantSpec child) {
        if (parent.scopeKind() != ScopeKind.INSTITUTION && child.scopeKind() == ScopeKind.INSTITUTION) {
            return false;
        }
        if (parent.branchId() != null && !parent.branchId().equals(child.branchId())) {
            return false;
        }
        if (parent.book() != null && parent.book() != child.book()) {
            return false;
        }
        if (parent.objectRef() != null) {
            return parent.scopeKind() == child.scopeKind()
                    && parent.objectRef().equals(child.objectRef());
        }
        return true;
    }

    /**
     * Redacts sensitive keys and raw token-like values before writing audit or telemetry details.
     */
    public static Map<String, Object> redactDetails(Map<String, Object> input) {
        if (input == null || input.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, Object> safe = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : input.entrySet()) {
            String key = entry.getKey();
            if (key == null || key.isBlank()) {
                continue;
            }
            if (isSensitiveKey(key)) {
                safe.put(key, "[REDACTED]");
                continue;
            }
            Object val = entry.getValue();
            if (val instanceof String s && looksLikeBearerOrJwt(s)) {
                safe.put(key, "[REDACTED]");
            } else {
                safe.put(key, val);
            }
        }
        return safe;
    }

    private static boolean isSensitiveKey(String key) {
        String lower = key.toLowerCase(Locale.ROOT);
        for (String fragment : SENSITIVE_KEY_FRAGMENTS) {
            if (lower.contains(fragment)) {
                return true;
            }
        }
        return false;
    }

    private static boolean looksLikeBearerOrJwt(String value) {
        String trimmed = value.trim();
        if (trimmed.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return true;
        }
        int firstDot = trimmed.indexOf('.');
        if (firstDot > 8) {
            int secondDot = trimmed.indexOf('.', firstDot + 1);
            if (secondDot > firstDot + 8 && trimmed.indexOf(' ') < 0 && trimmed.startsWith("eyJ")) {
                return true;
            }
        }
        return false;
    }
}
