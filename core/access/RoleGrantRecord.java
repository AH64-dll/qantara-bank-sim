package bank.access;

import java.time.Instant;
import java.util.UUID;

/** Persisted organization.role_grant row. */
public record RoleGrantRecord(
        UUID runId,
        UUID id,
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
        UUID delegatedFrom,
        Instant effective,
        Instant until,
        Instant revoked,
        UUID issuerPersonId,
        UUID reviewerPersonId,
        long version) {}
