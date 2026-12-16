package bank.access;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Verifies F3 delegation narrowing, parent revocation cascading to child and grandchild grants,
 * explicit deny precedence, missing-scope/missing-limit denial, time boundaries,
 * and live Keycloak EdDSA (Ed25519) OIDC + cached session revocation recovery.
 */
final class AccessDelegationAndRevocationTest {

    private static final Instant T0 = Instant.parse("2026-03-01T08:00:00Z");

    @Test
    void revokedParentDelegationImmediatelyInvalidatesChildAndGrandchildGrants() throws Exception {
        AccessService access = new AccessService(AccessTestSupport.connectionSupplier());
        OrganizationService org = access.organization();

        try (Connection conn = AccessTestSupport.openConnection()) {
            conn.setAutoCommit(false);
            UUID run = AccessTestSupport.createRun(conn, "f3-delegation");
            UUID branchA = org.createBranch(conn, run, UUID.randomUUID(), "BR-A", "Cairo", null, "ACTIVE");
            UUID branchB = org.createBranch(conn, run, UUID.randomUUID(), "BR-B", "Alex", null, "ACTIVE");

            UUID owner = org.createPerson(conn, run, UUID.randomUUID(), "Role Owner", "ACTIVE", "del-own");
            UUID reviewer = org.createPerson(conn, run, UUID.randomUUID(), "Access Reviewer", "ACTIVE", "del-rev");
            UUID manager = org.createPerson(conn, run, UUID.randomUUID(), "Branch Mgr", "ACTIVE", "del-mgr");
            UUID deputy = org.createPerson(conn, run, UUID.randomUUID(), "Deputy Mgr", "ACTIVE", "del-dep");
            UUID clerk = org.createPerson(conn, run, UUID.randomUUID(), "Senior Teller", "ACTIVE", "del-clk");

            UUID mgrActor = org.createActor(conn, run, UUID.randomUUID(), "sub-del-mgr", manager, ActorKind.HUMAN, "ACTIVE");
            UUID depActor = org.createActor(conn, run, UUID.randomUUID(), "sub-del-dep", deputy, ActorKind.HUMAN, "ACTIVE");
            UUID clkActor = org.createActor(conn, run, UUID.randomUUID(), "sub-del-clk", clerk, ActorKind.HUMAN, "ACTIVE");
            UUID revActor = org.createActor(conn, run, UUID.randomUUID(), "sub-del-rev", reviewer, ActorKind.HUMAN, "ACTIVE");

            // Parent delegable grant: BRANCH A, ceiling 500k, delegation ceiling 300k, window [T0, T0+8h).
            UUID parentGrantId = access.issueRoleGrant(conn, new RoleGrantSpec(
                    run, UUID.randomUUID(), manager, "BRANCH_MANAGER", "AUTHORIZE_CASH_EXCEPTION",
                    "BRANCH_OPS", AccessPolicy.POLICY_ORG_1, GrantEffect.ALLOW, ScopeKind.BRANCH,
                    branchA, null, null, 500_000L, 2_000_000L, true, 300_000L,
                    T0, T0.plusSeconds(8 * 3600), owner, reviewer, UUID.randomUUID(), null)).id();

            // Child grant delegated from parent: narrowed to BRANCH_BOOK (branchA, CONV), ceiling 300k, [T0, T0+4h).
            UUID childGrantId = access.delegateRoleGrant(conn, parentGrantId, new RoleGrantSpec(
                    run, UUID.randomUUID(), deputy, "HEAD_TELLER", "AUTHORIZE_CASH_EXCEPTION",
                    "BRANCH_OPS", AccessPolicy.POLICY_ORG_1, GrantEffect.ALLOW, ScopeKind.BRANCH_BOOK,
                    branchA, Book.CONV, null, 300_000L, 1_000_000L, true, 200_000L,
                    T0, T0.plusSeconds(4 * 3600), manager, reviewer, UUID.randomUUID(), null)).id();

            // Grandchild grant delegated from child: ceiling 150k, [T0, T0+2h).
            access.delegateRoleGrant(conn, childGrantId, new RoleGrantSpec(
                    run, UUID.randomUUID(), clerk, "TELLER", "AUTHORIZE_CASH_EXCEPTION",
                    "BRANCH_OPS", AccessPolicy.POLICY_ORG_1, GrantEffect.ALLOW, ScopeKind.BRANCH_BOOK,
                    branchA, Book.CONV, null, 150_000L, 500_000L, false, null,
                    T0, T0.plusSeconds(2 * 3600), deputy, reviewer, UUID.randomUUID(), null));
            conn.commit();

            // Attempt invalid widening delegation (widening to INSTITUTION) -> rejected.
            AccessDeniedException widenEx = assertThrows(AccessDeniedException.class, () ->
                    access.delegateRoleGrant(conn, parentGrantId, new RoleGrantSpec(
                            run, UUID.randomUUID(), clerk, "TELLER", "AUTHORIZE_CASH_EXCEPTION",
                            "BRANCH_OPS", AccessPolicy.POLICY_ORG_1, GrantEffect.ALLOW, ScopeKind.INSTITUTION,
                            null, null, null, 100_000L, 500_000L, false, null,
                            T0, T0.plusSeconds(3600), manager, reviewer, UUID.randomUUID(), null)));
            assertEquals(AccessDenialCode.INVALID_DELEGATION, widenEx.code());
            conn.rollback();

            // Attempt delegation exceeding parent delegation ceiling (350k > 300k) -> rejected.
            AccessDeniedException ceilEx = assertThrows(AccessDeniedException.class, () ->
                    access.delegateRoleGrant(conn, parentGrantId, new RoleGrantSpec(
                            run, UUID.randomUUID(), clerk, "TELLER", "AUTHORIZE_CASH_EXCEPTION",
                            "BRANCH_OPS", AccessPolicy.POLICY_ORG_1, GrantEffect.ALLOW, ScopeKind.BRANCH,
                            branchA, null, null, 350_000L, 500_000L, false, null,
                            T0, T0.plusSeconds(3600), manager, reviewer, UUID.randomUUID(), null)));
            assertEquals(AccessDenialCode.INVALID_DELEGATION, ceilEx.code());
            conn.rollback();

            // Attempt delegation extending past parent until -> rejected.
            AccessDeniedException windowEx = assertThrows(AccessDeniedException.class, () ->
                    access.delegateRoleGrant(conn, parentGrantId, new RoleGrantSpec(
                            run, UUID.randomUUID(), clerk, "TELLER", "AUTHORIZE_CASH_EXCEPTION",
                            "BRANCH_OPS", AccessPolicy.POLICY_ORG_1, GrantEffect.ALLOW, ScopeKind.BRANCH,
                            branchA, null, null, 100_000L, 500_000L, false, null,
                            T0, T0.plusSeconds(12 * 3600), manager, reviewer, UUID.randomUUID(), null)));
            assertEquals(AccessDenialCode.INVALID_DELEGATION, windowEx.code());
            conn.rollback();

            // Grandchild is ALLOWED within scope, ceiling, and window.
            UUID resId = UUID.randomUUID();
            AccessDecision clkAllow = access.authorize(conn, AccessRequest.of(
                    run, clkActor, "AUTHORIZE_CASH_EXCEPTION", "BRANCH_OPS", AccessPolicy.POLICY_ORG_1,
                    "CASH_UNIT", resId, branchA, Book.CONV, 150_000L, T0.plusSeconds(60), UUID.randomUUID(), true));
            assertTrue(clkAllow.allowed());

            // Grandchild DENIED on wrong branch (branchB) and wrong book (ISL) and over ceiling (150,001).
            assertEquals(AccessDenialCode.SCOPE_MISMATCH, access.authorize(conn, AccessRequest.of(
                    run, clkActor, "AUTHORIZE_CASH_EXCEPTION", "BRANCH_OPS", AccessPolicy.POLICY_ORG_1,
                    "CASH_UNIT", resId, branchB, Book.CONV, 100_000L, T0.plusSeconds(60), UUID.randomUUID(), true)).denialCode());
            assertEquals(AccessDenialCode.SCOPE_MISMATCH, access.authorize(conn, AccessRequest.of(
                    run, clkActor, "AUTHORIZE_CASH_EXCEPTION", "BRANCH_OPS", AccessPolicy.POLICY_ORG_1,
                    "CASH_UNIT", resId, branchA, Book.ISL, 100_000L, T0.plusSeconds(60), UUID.randomUUID(), true)).denialCode());
            assertEquals(AccessDenialCode.LIMIT_EXCEEDED, access.authorize(conn, AccessRequest.of(
                    run, clkActor, "AUTHORIZE_CASH_EXCEPTION", "BRANCH_OPS", AccessPolicy.POLICY_ORG_1,
                    "CASH_UNIT", resId, branchA, Book.CONV, 150_001L, T0.plusSeconds(60), UUID.randomUUID(), true)).denialCode());

            // Time boundary: denied before effective and at exact until.
            assertEquals(AccessDenialCode.GRANT_EXPIRED, access.authorize(conn, AccessRequest.of(
                    run, clkActor, "AUTHORIZE_CASH_EXCEPTION", "BRANCH_OPS", AccessPolicy.POLICY_ORG_1,
                    "CASH_UNIT", resId, branchA, Book.CONV, 100_000L, T0.minusSeconds(1), UUID.randomUUID(), true)).denialCode());
            assertEquals(AccessDenialCode.GRANT_EXPIRED, access.authorize(conn, AccessRequest.of(
                    run, clkActor, "AUTHORIZE_CASH_EXCEPTION", "BRANCH_OPS", AccessPolicy.POLICY_ORG_1,
                    "CASH_UNIT", resId, branchA, Book.CONV, 100_000L, T0.plusSeconds(2 * 3600), UUID.randomUUID(), true)).denialCode());
            conn.commit();

            // Revoke ONLY the parent grant -> BOTH child and grandchild immediately lose access!
            access.revokeRoleGrant(conn, run, parentGrantId, revActor, T0.plusSeconds(300), UUID.randomUUID());
            conn.commit();

            AccessDecision mgrAfter = access.authorize(conn, AccessRequest.of(
                    run, mgrActor, "AUTHORIZE_CASH_EXCEPTION", "BRANCH_OPS", AccessPolicy.POLICY_ORG_1,
                    "CASH_UNIT", resId, branchA, Book.CONV, 100_000L, T0.plusSeconds(305), UUID.randomUUID(), true));
            assertFalse(mgrAfter.allowed());
            assertEquals(AccessDenialCode.GRANT_REVOKED, mgrAfter.denialCode());

            AccessDecision depAfter = access.authorize(conn, AccessRequest.of(
                    run, depActor, "AUTHORIZE_CASH_EXCEPTION", "BRANCH_OPS", AccessPolicy.POLICY_ORG_1,
                    "CASH_UNIT", resId, branchA, Book.CONV, 100_000L, T0.plusSeconds(305), UUID.randomUUID(), true));
            assertFalse(depAfter.allowed());
            assertEquals(AccessDenialCode.PARENT_DELEGATION_INVALID, depAfter.denialCode());

            AccessDecision clkAfter = access.authorize(conn, AccessRequest.of(
                    run, clkActor, "AUTHORIZE_CASH_EXCEPTION", "BRANCH_OPS", AccessPolicy.POLICY_ORG_1,
                    "CASH_UNIT", resId, branchA, Book.CONV, 100_000L, T0.plusSeconds(305), UUID.randomUUID(), true));
            assertFalse(clkAfter.allowed());
            assertEquals(AccessDenialCode.PARENT_DELEGATION_INVALID, clkAfter.denialCode());
        }
    }

    @Test
    void enforcesExplicitDenyMissingLimitAndMissingScopeChecks() throws Exception {
        AccessService access = new AccessService(AccessTestSupport.connectionSupplier());
        OrganizationService org = access.organization();

        try (Connection conn = AccessTestSupport.openConnection()) {
            conn.setAutoCommit(false);
            UUID run = AccessTestSupport.createRun(conn, "f3-deny-limits");
            UUID branchA = org.createBranch(conn, run, UUID.randomUUID(), "BR-LIM", "Cairo", null, "ACTIVE");
            UUID owner = org.createPerson(conn, run, UUID.randomUUID(), "Owner", "ACTIVE", "lim-own");
            UUID rev = org.createPerson(conn, run, UUID.randomUUID(), "Rev", "ACTIVE", "lim-rev");
            UUID staff = org.createPerson(conn, run, UUID.randomUUID(), "Staff", "ACTIVE", "lim-stf");
            UUID staffActor = org.createActor(conn, run, UUID.randomUUID(), "sub-lim-stf", staff, ActorKind.HUMAN, "ACTIVE");
            conn.commit();

            // Missing scope never implies global: BRANCH scope with NULL branch rejected by DB CHECK constraint.
            SQLException scopeCheckEx = assertThrows(SQLException.class, () -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO organization.role_grant (
                            run, id, person, role, action, purpose, policy, effect, scope_kind,
                            branch, book, object_ref, effective, issuer, reviewer, correlation
                        ) VALUES (?, ?, ?, 'TELLER', 'OPERATE_TILL', 'BRANCH_OPS', 'ORG-1', 'ALLOW', 'BRANCH',
                                  NULL, NULL, NULL, now(), ?, ?, ?)
                        """)) {
                    ps.setObject(1, run);
                    ps.setObject(2, UUID.randomUUID());
                    ps.setObject(3, staff);
                    ps.setObject(4, owner);
                    ps.setObject(5, rev);
                    ps.setObject(6, UUID.randomUUID());
                    ps.executeUpdate();
                }
            });
            assertEquals("23514", scopeCheckEx.getSQLState());
            conn.rollback();

            // Grant without ceiling: denied with MISSING_LIMIT when requireLimit=true!
            access.issueRoleGrant(conn, new RoleGrantSpec(
                    run, UUID.randomUUID(), staff, "TELLER", "DISBURSE_CASH", "BRANCH_OPS",
                    AccessPolicy.POLICY_ORG_1, GrantEffect.ALLOW, ScopeKind.BRANCH,
                    branchA, null, null, null, null, false, null,
                    T0, T0.plusSeconds(3600), owner, rev, UUID.randomUUID(), null));
            conn.commit();

            AccessDecision missingLim = access.authorize(conn, AccessRequest.of(
                    run, staffActor, "DISBURSE_CASH", "BRANCH_OPS", AccessPolicy.POLICY_ORG_1,
                    "CASH_UNIT", UUID.randomUUID(), branchA, Book.CONV, 10_000L,
                    T0.plusSeconds(60), UUID.randomUUID(), true));
            assertFalse(missingLim.allowed());
            assertEquals(AccessDenialCode.MISSING_LIMIT, missingLim.denialCode());

            // Add ALLOW with ceiling 50k -> succeeds, then add explicit DENY -> EXPLICIT_DENY takes precedence!
            access.issueRoleGrant(conn, new RoleGrantSpec(
                    run, UUID.randomUUID(), staff, "TELLER", "DISBURSE_CASH", "BRANCH_OPS",
                    AccessPolicy.POLICY_ORG_1, GrantEffect.ALLOW, ScopeKind.BRANCH,
                    branchA, null, null, 50_000L, null, false, null,
                    T0, T0.plusSeconds(3600), owner, rev, UUID.randomUUID(), null));
            conn.commit();

            assertTrue(access.authorize(conn, AccessRequest.of(
                    run, staffActor, "DISBURSE_CASH", "BRANCH_OPS", AccessPolicy.POLICY_ORG_1,
                    "CASH_UNIT", UUID.randomUUID(), branchA, Book.CONV, 10_000L,
                    T0.plusSeconds(60), UUID.randomUUID(), true)).allowed());

            access.issueRoleGrant(conn, new RoleGrantSpec(
                    run, UUID.randomUUID(), staff, "TELLER", "DISBURSE_CASH", "BRANCH_OPS",
                    AccessPolicy.POLICY_ORG_1, GrantEffect.DENY, ScopeKind.BRANCH,
                    branchA, null, null, null, null, false, null,
                    T0, T0.plusSeconds(3600), owner, rev, UUID.randomUUID(), null));
            conn.commit();

            AccessDecision explicitDeny = access.authorize(conn, AccessRequest.of(
                    run, staffActor, "DISBURSE_CASH", "BRANCH_OPS", AccessPolicy.POLICY_ORG_1,
                    "CASH_UNIT", UUID.randomUUID(), branchA, Book.CONV, 10_000L,
                    T0.plusSeconds(60), UUID.randomUUID(), true));
            assertFalse(explicitDeny.allowed());
            assertEquals(AccessDenialCode.EXPLICIT_DENY, explicitDeny.denialCode());
        }
    }

    @Test
    void keycloakOidcAuthenticationAndCachedSessionRevocationRecovery() throws Exception {
        JsonNode idp = AccessTestSupport.readProvisionedIdpFixture();
        String issuer = AccessTestSupport.requireEnv("BANK_ISSUER");
        OidcTokenVerifier verifier = new OidcTokenVerifier(issuer, Set.of("bank-web", "bank-ops"));
        AccessService access = new AccessService(AccessTestSupport.connectionSupplier());
        OrganizationService org = access.organization();

        JsonNode prep1User = idp.path("users").path("synth-preparer-login1");
        JsonNode prep2User = idp.path("users").path("synth-preparer-login2");
        JsonNode delegateUser = idp.path("users").path("synth-ops-delegate");

        String prep1Jwt = AccessTestSupport.fetchKeycloakAccessToken(
                "bank-web", prep1User.path("username").asText(), prep1User.path("password").asText());
        String prep2Jwt = AccessTestSupport.fetchKeycloakAccessToken(
                "bank-web", prep2User.path("username").asText(), prep2User.path("password").asText());
        String delegateJwt = AccessTestSupport.fetchKeycloakAccessToken(
                "bank-ops", delegateUser.path("username").asText(), delegateUser.path("password").asText());

        // Disallowed client (bank-audit not in verifier's allowedClients) must be rejected.
        String auditClientJwt = AccessTestSupport.fetchKeycloakAccessToken(
                "bank-audit", delegateUser.path("username").asText(), delegateUser.path("password").asText());

        try (Connection conn = AccessTestSupport.openConnection()) {
            conn.setAutoCommit(false);
            UUID run = AccessTestSupport.createRun(conn, "f3-keycloak-oidc");
            UUID branch = org.createBranch(conn, run, UUID.randomUUID(), "BR-KC", "Cairo", null, "ACTIVE");
            UUID owner = org.createPerson(conn, run, UUID.randomUUID(), "Owner", "ACTIVE", "kc-own");
            UUID rev = org.createPerson(conn, run, UUID.randomUUID(), "Rev", "ACTIVE", "kc-rev");
            UUID prepPerson = org.createPerson(conn, run, UUID.randomUUID(), "Preparer KC", "ACTIVE", "kc-prep");
            UUID delPerson = org.createPerson(conn, run, UUID.randomUUID(), "Delegate KC", "ACTIVE", "kc-del");

            // Map BOTH Keycloak subjects for preparer to the SAME person!
            org.createActor(conn, run, UUID.randomUUID(), prep1User.path("subject").asText(), prepPerson, ActorKind.HUMAN, "ACTIVE");
            org.createActor(conn, run, UUID.randomUUID(), prep2User.path("subject").asText(), prepPerson, ActorKind.HUMAN, "ACTIVE");
            org.createActor(conn, run, UUID.randomUUID(), delegateUser.path("subject").asText(), delPerson, ActorKind.HUMAN, "ACTIVE");
            UUID revActor = org.createActor(conn, run, UUID.randomUUID(), "sub-kc-rev", rev, ActorKind.HUMAN, "ACTIVE");

            Instant now = Instant.now();
            UUID grantId = access.issueRoleGrant(conn, new RoleGrantSpec(
                    run, UUID.randomUUID(), delPerson, "TELLER", "OPERATE_TILL", "BRANCH_OPS",
                    AccessPolicy.POLICY_ORG_1, GrantEffect.ALLOW, ScopeKind.BRANCH_BOOK,
                    branch, Book.CONV, null, 250_000L, null, false, null,
                    now.minusSeconds(60), now.plusSeconds(3600), owner, rev, UUID.randomUUID(), null)).id();
            conn.commit();

            // 1. Both real Keycloak EdDSA (Ed25519) tokens for preparer resolve to the SAME personId (zero RSA).
            JsonNode prepHeader = AccessTestSupport.MAPPER.readTree(
                    java.util.Base64.getUrlDecoder().decode(prep1Jwt.split("\\.")[0]));
            assertEquals("EdDSA", prepHeader.path("alg").asText());
            ScopedPrincipal p1 = access.authenticateBearerToken(conn, run, "Bearer " + prep1Jwt, verifier, now, UUID.randomUUID());
            ScopedPrincipal p2 = access.authenticateBearerToken(conn, run, "Bearer " + prep2Jwt, verifier, now, UUID.randomUUID());
            assertEquals(prepPerson, p1.personId());
            assertEquals(prepPerson, p2.personId());
            assertFalse(p1.actorId().equals(p2.actorId()));

            // 2. Reject tampered JWT signature and disallowed client.
            String tampered = delegateJwt.substring(0, delegateJwt.length() - 4) + "AAAA";
            assertEquals(AccessDenialCode.UNAUTHENTICATED, assertThrows(AccessDeniedException.class, () ->
                    access.authenticateBearerToken(conn, run, tampered, verifier, now, UUID.randomUUID())).code());
            assertEquals(AccessDenialCode.UNAUTHENTICATED, assertThrows(AccessDeniedException.class, () ->
                    access.authenticateBearerToken(conn, run, auditClientJwt, verifier, now, UUID.randomUUID())).code());

            // 3. Authenticate delegate via real Keycloak JWT, cache session, confirm access ALLOWED.
            ScopedPrincipal delPrincipal = access.authenticateBearerToken(
                    conn, run, "Bearer " + delegateJwt, verifier, now, UUID.randomUUID());
            assertNotNull(delPrincipal.sessionId());
            assertNotNull(verifier.getCachedSession(delPrincipal.sessionId(), now));

            UUID tillId = UUID.randomUUID();
            assertTrue(access.authorize(conn, AccessRequest.of(
                    run, delPrincipal.actorId(), "OPERATE_TILL", "BRANCH_OPS", AccessPolicy.POLICY_ORG_1,
                    "CASH_UNIT", tillId, branch, Book.CONV, 50_000L, now, UUID.randomUUID(), true)).allowed());
            conn.commit();

            // 4. F3 Recovery check: Revoke grant and confirm the STILL-CACHED session immediately loses access!
            access.revokeRoleGrant(conn, run, grantId, revActor, now.plusSeconds(1), UUID.randomUUID());
            conn.commit();

            ScopedPrincipal fromCachedSession = access.authenticateCachedSession(
                    conn, run, delPrincipal.sessionId(), verifier, now.plusSeconds(2), UUID.randomUUID());
            AccessDecision afterRevoke = access.authorize(conn, AccessRequest.of(
                    run, fromCachedSession.actorId(), "OPERATE_TILL", "BRANCH_OPS", AccessPolicy.POLICY_ORG_1,
                    "CASH_UNIT", tillId, branch, Book.CONV, 50_000L, now.plusSeconds(2), UUID.randomUUID(), true));
            assertFalse(afterRevoke.allowed());
            assertEquals(AccessDenialCode.GRANT_REVOKED, afterRevoke.denialCode());

            // Evicting session also prevents cached-session re-authentication.
            verifier.evictSession(delPrincipal.sessionId());
            assertEquals(AccessDenialCode.UNAUTHENTICATED, assertThrows(AccessDeniedException.class, () ->
                    access.authenticateCachedSession(conn, run, delPrincipal.sessionId(), verifier, now.plusSeconds(3), UUID.randomUUID())).code());
        }
    }
}
