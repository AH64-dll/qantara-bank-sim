package bank.access;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** Input specification for issuing or delegating an organization.role_grant row. */
public record RoleGrantSpec(
        UUID runId,
        UUID grantId,
        UUID personId,
        String role,
        String action,
        String purpose,
        String policy,
        GrantEffect effect,
        ScopeKind scopeKind,
        UUID branchId,
        Book book,
        UUID objectRef,
        Long ceilingPiastres,
        Long dailyCapPiastres,
        boolean canDelegate,
        Long delegationCeilingPiastres,
        Instant effective,
        Instant until,
        UUID issuerPersonId,
        UUID reviewerPersonId,
        UUID correlationId,
        UUID auditedCompanyId) {

    public RoleGrantSpec {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(grantId, "grantId");
        Objects.requireNonNull(personId, "personId");
        Objects.requireNonNull(role, "role");
        Objects.requireNonNull(action, "action");
        Objects.requireNonNull(purpose, "purpose");
        Objects.requireNonNull(policy, "policy");
        Objects.requireNonNull(effect, "effect");
        Objects.requireNonNull(scopeKind, "scopeKind");
        Objects.requireNonNull(effective, "effective");
        Objects.requireNonNull(issuerPersonId, "issuerPersonId");
        Objects.requireNonNull(reviewerPersonId, "reviewerPersonId");
        Objects.requireNonNull(correlationId, "correlationId");
    }
}
