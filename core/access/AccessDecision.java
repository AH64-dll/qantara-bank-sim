package bank.access;

import java.util.UUID;

/** Result of an authorization evaluation with audit linkage. */
public record AccessDecision(
        boolean allowed,
        AccessDenialCode denialCode,
        UUID grantId,
        UUID personId,
        UUID actorId,
        String policy,
        UUID auditEventId,
        String detail) {}
