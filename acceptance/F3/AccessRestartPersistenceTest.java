package bank.access;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.sql.Connection;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Verifies that committed F3 grants, revocations, append-only denial audits, and Keycloak OIDC
 * token verification survive a full PostgreSQL + Keycloak stack restart (bank_stack restart).
 */
final class AccessRestartPersistenceTest {

    private static final UUID PERSIST_RUN = UUID.fromString("00000000-0000-4000-8000-00000000f301");
    private static final UUID PERSIST_BRANCH = UUID.fromString("00000000-0000-4000-8000-00000000f302");
    private static final UUID PERSIST_ACTOR = UUID.fromString("00000000-0000-4000-8000-00000000f303");
    private static final UUID PERSIST_ACTIVE_GRANT = UUID.fromString("00000000-0000-4000-8000-00000000f304");
    private static final UUID PERSIST_REVOKED_GRANT = UUID.fromString("00000000-0000-4000-8000-00000000f305");
    private static final UUID PERSIST_DENIAL_CORR = UUID.fromString("00000000-0000-4000-8000-00000000f306");
    private static final Instant T0 = Instant.parse("2026-03-01T08:00:00Z");

    @Test
    void persistsGrantsRevocationsDenialAuditsAndOidcAcrossRestart() throws Exception {
        String phase = System.getenv("BANK_F3_RESTART_PHASE");
        if (phase == null || phase.isBlank()) {
            seedState();
            verifyState();
            return;
        }
        switch (phase) {
            case "SEED" -> seedState();
            case "VERIFY" -> verifyState();
            default -> throw new IllegalArgumentException("Unknown BANK_F3_RESTART_PHASE: " + phase);
        }
    }

    private void seedState() throws Exception {
        AccessService access = new AccessService(AccessTestSupport.connectionSupplier());
        OrganizationService org = access.organization();
        JsonNode idp = AccessTestSupport.readProvisionedIdpFixture();
        String subject = idp.path("users").path("synth-signatory-a").path("subject").asText();

        try (Connection conn = AccessTestSupport.openConnection()) {
            conn.setAutoCommit(false);
            AccessTestSupport.createRunWithId(conn, PERSIST_RUN, "f3-restart-persist");
            org.createBranch(conn, PERSIST_RUN, PERSIST_BRANCH, "BR-RST", "Cairo", null, "ACTIVE");
            UUID owner = org.createPerson(conn, PERSIST_RUN, UUID.randomUUID(), "Rst Owner", "ACTIVE", "rst-own");
            UUID rev = org.createPerson(conn, PERSIST_RUN, UUID.randomUUID(), "Rst Rev", "ACTIVE", "rst-rev");
            UUID staff = org.createPerson(conn, PERSIST_RUN, UUID.randomUUID(), "Rst Staff", "ACTIVE", "rst-stf");

            org.createActor(conn, PERSIST_RUN, PERSIST_ACTOR, subject, staff, ActorKind.HUMAN, "ACTIVE");
            UUID revActor = org.createActor(conn, PERSIST_RUN, UUID.randomUUID(), "sub-rst-rev", rev, ActorKind.HUMAN, "ACTIVE");

            access.issueRoleGrant(conn, new RoleGrantSpec(
                    PERSIST_RUN, PERSIST_ACTIVE_GRANT, staff, "TELLER", "READ_BRANCH_CASH", "BRANCH_OPS",
                    AccessPolicy.POLICY_ORG_1, GrantEffect.ALLOW, ScopeKind.BRANCH_BOOK,
                    PERSIST_BRANCH, Book.CONV, null, 100_000L, null, false, null,
                    T0, T0.plusSeconds(86400 * 30L), owner, rev, UUID.randomUUID(), null));

            access.issueRoleGrant(conn, new RoleGrantSpec(
                    PERSIST_RUN, PERSIST_REVOKED_GRANT, staff, "TELLER", "RELEASE_VAULT_TEMP", "BRANCH_OPS",
                    AccessPolicy.POLICY_ORG_1, GrantEffect.ALLOW, ScopeKind.BRANCH_BOOK,
                    PERSIST_BRANCH, Book.CONV, null, 100_000L, null, false, null,
                    T0, T0.plusSeconds(86400 * 30L), owner, rev, UUID.randomUUID(), null));
            access.revokeRoleGrant(conn, PERSIST_RUN, PERSIST_REVOKED_GRANT, revActor, T0.plusSeconds(30), UUID.randomUUID());
            conn.commit();

            // Record a denial before restart so we verify it survives restart.
            AccessDecision preDenial = access.authorize(conn, AccessRequest.of(
                    PERSIST_RUN, PERSIST_ACTOR, "RELEASE_VAULT_TEMP", "BRANCH_OPS", AccessPolicy.POLICY_ORG_1,
                    "CASH_UNIT", UUID.randomUUID(), PERSIST_BRANCH, Book.CONV, 50_000L,
                    T0.plusSeconds(60), PERSIST_DENIAL_CORR, true));
            assertFalse(preDenial.allowed());
            assertEquals(AccessDenialCode.GRANT_REVOKED, preDenial.denialCode());
            conn.commit();
        }
    }

    private void verifyState() throws Exception {
        AccessService access = new AccessService(AccessTestSupport.connectionSupplier());
        JsonNode idp = AccessTestSupport.readProvisionedIdpFixture();
        JsonNode user = idp.path("users").path("synth-signatory-a");
        String jwt = AccessTestSupport.fetchKeycloakAccessToken(
                "bank-web", user.path("username").asText(), user.path("password").asText());
        OidcTokenVerifier verifier = new OidcTokenVerifier(
                AccessTestSupport.requireEnv("BANK_ISSUER"), Set.of("bank-web"));

        try (Connection conn = AccessTestSupport.openConnection()) {
            conn.setAutoCommit(false);

            // Live Keycloak token verification works cleanly after restart.
            ScopedPrincipal principal = access.authenticateBearerToken(
                    conn, PERSIST_RUN, "Bearer " + jwt, verifier, Instant.now(), UUID.randomUUID());
            assertEquals(PERSIST_ACTOR, principal.actorId());

            // Active grant still allowed after restart.
            AccessDecision activeDecision = access.authorize(conn, AccessRequest.of(
                    PERSIST_RUN, PERSIST_ACTOR, "READ_BRANCH_CASH", "BRANCH_OPS", AccessPolicy.POLICY_ORG_1,
                    "CASH_UNIT", UUID.randomUUID(), PERSIST_BRANCH, Book.CONV, 50_000L,
                    T0.plusSeconds(120), UUID.randomUUID(), true));
            assertTrue(activeDecision.allowed());

            // Revoked grant still denied after restart.
            AccessDecision revokedDecision = access.authorize(conn, AccessRequest.of(
                    PERSIST_RUN, PERSIST_ACTOR, "RELEASE_VAULT_TEMP", "BRANCH_OPS", AccessPolicy.POLICY_ORG_1,
                    "CASH_UNIT", UUID.randomUUID(), PERSIST_BRANCH, Book.CONV, 50_000L,
                    T0.plusSeconds(120), UUID.randomUUID(), true));
            assertFalse(revokedDecision.allowed());
            assertEquals(AccessDenialCode.GRANT_REVOKED, revokedDecision.denialCode());

            // Pre-restart denial audit event persisted cleanly across restart.
            List<AuditEventRecord> audits = access.audit().listByCorrelation(conn, PERSIST_RUN, PERSIST_DENIAL_CORR);
            assertEquals(1, audits.size());
            assertEquals("DENY", audits.get(0).outcome());
            assertEquals("GRANT_REVOKED", audits.get(0).reasonCode());
            conn.commit();
        }
    }
}
