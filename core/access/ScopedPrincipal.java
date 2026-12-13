package bank.access;

import bank.contracts.IdentityScope;
import java.util.Objects;
import java.util.UUID;

/**
 * Resolved actor-to-person identity within one simulation run.
 */
public record ScopedPrincipal(
        UUID runId,
        UUID actorId,
        String subject,
        UUID personId,
        ActorKind kind,
        String actorStatus,
        String personStatus,
        String sessionId) {

    public ScopedPrincipal {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(subject, "subject");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(actorStatus, "actorStatus");
    }

    public boolean isActive() {
        if (!"ACTIVE".equals(actorStatus)) {
            return false;
        }
        return kind != ActorKind.HUMAN || (personId != null && "ACTIVE".equals(personStatus));
    }

    /** Maps to the shared F0 contract IdentityScope (personId for humans, actorId for system/service actors). */
    public IdentityScope toContractScope() {
        String principal = personId != null ? personId.toString() : actorId.toString();
        return new IdentityScope(runId.toString(), actorId.toString(), principal);
    }
}
