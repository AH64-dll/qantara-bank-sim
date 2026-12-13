package bank.access;

import java.time.Instant;

/** Cryptographically verified OIDC bearer token claims (never cached as authorization proof). */
public record VerifiedToken(
        String issuer,
        String subject,
        String sessionId,
        String clientId,
        Instant issuedAt,
        Instant expiresAt,
        String acr) {}
