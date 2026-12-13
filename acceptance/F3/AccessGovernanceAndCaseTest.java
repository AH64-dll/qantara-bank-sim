package bank.access;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Verifies F3 restricted case scoping (EG07/EG09), conflicted external auditor and Audit Committee
 * independence (EG03/EG05), governance voting constraints, and test-only cross-checking against
 * acceptance/fixtures/authority.json (while asserting zero production dependency on fixtures).
 */
final class AccessGovernanceAndCaseTest {

    private static final Instant T0 = Instant.parse("2026-03-01T09:00:00Z");

    @Test
    void deniesUnrelatedCaseAccessAndProtectsRestrictedAmlCases() throws Exception {
        AccessService access = new AccessService(AccessTestSupport.connectionSupplier());
        OrganizationService org = access.organization();

        try (Connection conn = AccessTestSupport.openConnection()) {
            conn.setAutoCommit(false);
            UUID run = AccessTestSupport.createRun(conn, "f3-cases");
            UUID otherRun = AccessTestSupport.createRun(conn, "f3-cases-other");

            UUID owner = org.createPerson(conn, run, UUID.randomUUID(), "Role Owner", "ACTIVE", "cs-own");
            UUID rev = org.createPerson(conn, run, UUID.randomUUID(), "Role Rev", "ACTIVE", "cs-rev");
            UUID amlInv1 = org.createPerson(conn, run, UUID.randomUUID(), "AML Inv 1", "ACTIVE", "cs-aml1");
            UUID amlInv2 = org.createPerson(conn, run, UUID.randomUUID(), "AML Inv 2", "ACTIVE", "cs-aml2");
            UUID amlReviewer = org.createPerson(conn, run, UUID.randomUUID(), "AML Rev", "ACTIVE", "cs-amlr");
            UUID supportOfficer = org.createPerson(conn, run, UUID.randomUUID(), "Support", "ACTIVE", "cs-sup");

            UUID aml1Actor = org.createActor(conn, run, UUID.randomUUID(), "sub-aml-1", amlInv1, ActorKind.HUMAN, "ACTIVE");
            UUID aml2Actor = org.createActor(conn, run, UUID.randomUUID(), "sub-aml-2", amlInv2, ActorKind.HUMAN, "ACTIVE");
            UUID amlRevActor = org.createActor(conn, run, UUID.randomUUID(), "sub-aml-r", amlReviewer, ActorKind.HUMAN, "ACTIVE");
            UUID supportActor = org.createActor(conn, run, UUID.randomUUID(), "sub-sup-1", supportOfficer, ActorKind.HUMAN, "ACTIVE");

            // Give supportOfficer an active SUPPORT_OFFICER grant.
            access.issueRoleGrant(conn, new RoleGrantSpec(
                    run, UUID.randomUUID(), supportOfficer, "SUPPORT_OFFICER", "HANDLE_COMPLAINT",
                    "CUSTOMER_RIGHTS", AccessPolicy.POLICY_ORG_1, GrantEffect.ALLOW, ScopeKind.INSTITUTION,
                    null, null, null, null, null, false, null,
                    T0, T0.plusSeconds(86400), owner, rev, UUID.randomUUID(), null));

            // Open restricted AML case owned by aml1Actor.
            UUID amlCaseId = UUID.randomUUID();
            org.openCase(conn, run, amlCaseId, "AML", UUID.randomUUID(), aml1Actor,
                    "AML_INVESTIGATION", "OPEN", T0, T0.plusSeconds(86400 * 5L), UUID.randomUUID());

            // Explicitly grant amlReviewer CASE-scoped access to this specific AML case.
            access.issueRoleGrant(conn, new RoleGrantSpec(
                    run, UUID.randomUUID(), amlReviewer, "AML_REPORTING_OFFICER", "READ_CASE",
                    "AML_INVESTIGATION", AccessPolicy.POLICY_ORG_1, GrantEffect.ALLOW, ScopeKind.CASE,
                    null, null, amlCaseId, null, null, false, null,
                    T0, T0.plusSeconds(86400), owner, rev, UUID.randomUUID(), null));
            conn.commit();

            // 1. Owner with matching purpose -> ALLOWED.
            assertTrue(access.authorizeCaseAccess(conn, run, aml1Actor, amlCaseId,
                    "READ_CASE", "AML_INVESTIGATION", AccessPolicy.POLICY_ORG_1, T0.plusSeconds(10), UUID.randomUUID()).allowed());

            // 2. Owner with wrong purpose -> DENIED.
            assertEquals(AccessDenialCode.CASE_ACCESS_DENIED, access.authorizeCaseAccess(conn, run, aml1Actor, amlCaseId,
                    "READ_CASE", "CUSTOMER_RIGHTS", AccessPolicy.POLICY_ORG_1, T0.plusSeconds(10), UUID.randomUUID()).denialCode());

            // 3. Explicitly granted reviewer -> ALLOWED.
            assertTrue(access.authorizeCaseAccess(conn, run, amlRevActor, amlCaseId,
                    "READ_CASE", "AML_INVESTIGATION", AccessPolicy.POLICY_ORG_1, T0.plusSeconds(10), UUID.randomUUID()).allowed());

            // 4. Unrelated AML investigator (no grant on this case) -> DENIED.
            assertEquals(AccessDenialCode.CASE_ACCESS_DENIED, access.authorizeCaseAccess(conn, run, aml2Actor, amlCaseId,
                    "READ_CASE", "AML_INVESTIGATION", AccessPolicy.POLICY_ORG_1, T0.plusSeconds(10), UUID.randomUUID()).denialCode());

            // 5. Support officer -> DENIED (prohibited from AML cases).
            assertEquals(AccessDenialCode.CASE_ACCESS_DENIED, access.authorizeCaseAccess(conn, run, supportActor, amlCaseId,
                    "READ_CASE", "AML_INVESTIGATION", AccessPolicy.POLICY_ORG_1, T0.plusSeconds(10), UUID.randomUUID()).denialCode());

            // 6. Cross-run case lookup -> DENIED.
            UUID otherPerson = org.createPerson(conn, otherRun, UUID.randomUUID(), "Other", "ACTIVE", "oth-1");
            UUID otherActor = org.createActor(conn, otherRun, UUID.randomUUID(), "sub-oth-1", otherPerson, ActorKind.HUMAN, "ACTIVE");
            conn.commit();
            assertEquals(AccessDenialCode.CASE_ACCESS_DENIED, access.authorizeCaseAccess(conn, otherRun, otherActor, amlCaseId,
                    "READ_CASE", "AML_INVESTIGATION", AccessPolicy.POLICY_ORG_1, T0.plusSeconds(10), UUID.randomUUID()).denialCode());
        }
    }

    @Test
    void rejectsConflictedExternalAuditorDuplicateIdentityAndEnforcesCommitteeGovernance() throws Exception {
        AccessService access = new AccessService(AccessTestSupport.connectionSupplier());
        OrganizationService org = access.organization();

        try (Connection conn = AccessTestSupport.openConnection()) {
            conn.setAutoCommit(false);
            UUID run = AccessTestSupport.createRun(conn, "f3-governance");
            LocalDate meetingDate = LocalDate.of(2026, 3, 1);

            UUID bankCo = org.createCompany(conn, run, UUID.randomUUID(), "CR-BANK-GOV", "Synth Bank", "ACTIVE");
            UUID holdCo = org.createCompany(conn, run, UUID.randomUUID(), "CR-HOLD-GOV", "Investor HoldCo", "ACTIVE");

            UUID owner = org.createPerson(conn, run, UUID.randomUUID(), "Gov Owner", "ACTIVE", "gov-own");
            UUID rev = org.createPerson(conn, run, UUID.randomUUID(), "Gov Rev", "ACTIVE", "gov-rev");
            UUID ned1 = org.createPerson(conn, run, UUID.randomUUID(), "NED 1", "ACTIVE", "gov-ned1");
            UUID ned2 = org.createPerson(conn, run, UUID.randomUUID(), "NED 2", "ACTIVE", "gov-ned2");
            UUID ned3 = org.createPerson(conn, run, UUID.randomUUID(), "NED 3", "ACTIVE", "gov-ned3");
            UUID secretary = org.createPerson(conn, run, UUID.randomUUID(), "Board Sec", "ACTIVE", "gov-sec");

            UUID extAud1 = org.createPerson(conn, run, UUID.randomUUID(), "Ext Auditor 1", "ACTIVE", "gov-ea1");
            UUID extAud2 = org.createPerson(conn, run, UUID.randomUUID(), "Ext Auditor 2", "ACTIVE", "gov-ea2");
            UUID conflictedAud = org.createPerson(conn, run, UUID.randomUUID(), "Shareholder Aud", "ACTIVE", "gov-cea");
            UUID intAud = org.createPerson(conn, run, UUID.randomUUID(), "Internal Aud", "ACTIVE", "gov-ia");

            UUID extAud1ActorA = org.createActor(conn, run, UUID.randomUUID(), "sub-ea1-a", extAud1, ActorKind.HUMAN, "ACTIVE");
            UUID extAud1ActorB = org.createActor(conn, run, UUID.randomUUID(), "sub-ea1-b", extAud1, ActorKind.HUMAN, "ACTIVE");
            UUID extAud2Actor = org.createActor(conn, run, UUID.randomUUID(), "sub-ea2", extAud2, ActorKind.HUMAN, "ACTIVE");
            UUID conflictedActor = org.createActor(conn, run, UUID.randomUUID(), "sub-cea", conflictedAud, ActorKind.HUMAN, "ACTIVE");
            UUID intAudActor = org.createActor(conn, run, UUID.randomUUID(), "sub-ia", intAud, ActorKind.HUMAN, "ACTIVE");

            // Indirect shareholder conflict: conflictedAud owns 30% of holdCo which owns 50% of bankCo.
            org.recordCompanyOwnership(conn, run, UUID.randomUUID(), bankCo, holdCo, new BigDecimal("0.50"), LocalDate.of(2026, 1, 1), null);
            org.recordPersonOwnership(conn, run, UUID.randomUUID(), holdCo, conflictedAud, new BigDecimal("0.30"), LocalDate.of(2026, 1, 1), null);

            // Grant INTERNAL_AUDITOR to intAud.
            access.issueRoleGrant(conn, new RoleGrantSpec(
                    run, UUID.randomUUID(), intAud, "INTERNAL_AUDITOR", "INSPECT_WORKPAPERS",
                    "INTERNAL_AUDIT", AccessPolicy.POLICY_ORG_1, GrantEffect.ALLOW, ScopeKind.INSTITUTION,
                    null, null, null, null, null, false, null,
                    T0, T0.plusSeconds(86400 * 30L), owner, rev, UUID.randomUUID(), null));

            // Create Audit Committee with initially only 2 non-executive directors.
            UUID auditCommittee = org.createCommittee(conn, run, UUID.randomUUID(), "AUDIT", "ORG-1", 3);
            org.addMembership(conn, run, UUID.randomUUID(), auditCommittee, ned1, "NON_EXECUTIVE_DIRECTOR",
                    LocalDate.of(2025, 1, 1), LocalDate.of(2027, 12, 31));
            org.addMembership(conn, run, UUID.randomUUID(), auditCommittee, ned2, "NON_EXECUTIVE_DIRECTOR",
                    LocalDate.of(2025, 1, 1), LocalDate.of(2027, 12, 31));
            conn.commit();

            // 1. Granting EXTERNAL_AUDITOR to indirect shareholder is DENIED (CONFLICT_OF_INTEREST).
            assertEquals(AccessDenialCode.CONFLICT_OF_INTEREST, assertThrows(AccessDeniedException.class, () ->
                    access.issueRoleGrant(conn, new RoleGrantSpec(
                            run, UUID.randomUUID(), conflictedAud, "EXTERNAL_AUDITOR", "EXTERNAL_AUDIT_INSPECT",
                            "EXTERNAL_AUDIT", AccessPolicy.POLICY_ORG_1, GrantEffect.ALLOW, ScopeKind.INSTITUTION,
                            null, null, null, null, null, false, null,
                            T0, T0.plusSeconds(86400 * 30L), owner, rev, UUID.randomUUID(), bankCo))).code());
            conn.rollback();

            // 2. Granting EXTERNAL_AUDITOR to INTERNAL_AUDITOR is DENIED (CONFLICT_OF_INTEREST).
            assertEquals(AccessDenialCode.CONFLICT_OF_INTEREST, assertThrows(AccessDeniedException.class, () ->
                    access.issueRoleGrant(conn, new RoleGrantSpec(
                            run, UUID.randomUUID(), intAud, "EXTERNAL_AUDITOR", "EXTERNAL_AUDIT_INSPECT",
                            "EXTERNAL_AUDIT", AccessPolicy.POLICY_ORG_1, GrantEffect.ALLOW, ScopeKind.INSTITUTION,
                            null, null, null, null, null, false, null,
                            T0, T0.plusSeconds(86400 * 30L), owner, rev, UUID.randomUUID(), bankCo))).code());
            conn.rollback();

            // 3. Audit committee with only 2 NEDs fails EG03 quorum check.
            assertEquals(AccessDenialCode.QUORUM_NOT_MET, assertThrows(AccessDeniedException.class, () ->
                    access.verifyAuditCommitteeAndExternalAuditors(
                            conn, run, auditCommittee, bankCo, meetingDate,
                            List.of(extAud1ActorA, extAud2Actor), T0, UUID.randomUUID())).code());
            conn.rollback();

            // Add 3rd NED -> now EG03 NED count satisfied!
            org.addMembership(conn, run, UUID.randomUUID(), auditCommittee, ned3, "NON_EXECUTIVE_DIRECTOR",
                    LocalDate.of(2025, 1, 1), LocalDate.of(2027, 12, 31));
            conn.commit();

            // 4. Duplicate external auditor across two logins -> DENIED (AUDIT_INDEPENDENCE_VIOLATION).
            assertEquals(AccessDenialCode.AUDIT_INDEPENDENCE_VIOLATION, assertThrows(AccessDeniedException.class, () ->
                    access.verifyAuditCommitteeAndExternalAuditors(
                            conn, run, auditCommittee, bankCo, meetingDate,
                            List.of(extAud1ActorA, extAud1ActorB), T0, UUID.randomUUID())).code());
            conn.rollback();

            // 5. Internal auditor masquerading as external auditor -> DENIED (AUDIT_INDEPENDENCE_VIOLATION).
            assertEquals(AccessDenialCode.AUDIT_INDEPENDENCE_VIOLATION, assertThrows(AccessDeniedException.class, () ->
                    access.verifyAuditCommitteeAndExternalAuditors(
                            conn, run, auditCommittee, bankCo, meetingDate,
                            List.of(extAud1ActorA, intAudActor), T0, UUID.randomUUID())).code());
            conn.rollback();

            // 6. Indirect shareholder as external auditor -> DENIED (CONFLICT_OF_INTEREST).
            assertEquals(AccessDenialCode.CONFLICT_OF_INTEREST, assertThrows(AccessDeniedException.class, () ->
                    access.verifyAuditCommitteeAndExternalAuditors(
                            conn, run, auditCommittee, bankCo, meetingDate,
                            List.of(extAud1ActorA, conflictedActor), T0, UUID.randomUUID())).code());
            conn.rollback();

            // 7. Two distinct independent external auditors + 3 NEDs -> ALLOWED!
            Set<UUID> verified = access.verifyAuditCommitteeAndExternalAuditors(
                    conn, run, auditCommittee, bankCo, meetingDate,
                    List.of(extAud1ActorA, extAud2Actor), T0, UUID.randomUUID());
            assertEquals(Set.of(extAud1, extAud2), verified);

            // 8. Governance vote constraints: conflicted member must RECUSED, secretary cannot invent FOR vote.
            UUID meeting = org.recordMeeting(conn, run, UUID.randomUUID(), auditCommittee, T0,
                    "a".repeat(64), "Q1 audit review", extAud1ActorA, UUID.randomUUID());
            org.recordVote(conn, run, UUID.randomUUID(), meeting, ned1, "VOTING_MEMBER", false, "FOR", UUID.randomUUID());
            org.recordVote(conn, run, UUID.randomUUID(), meeting, ned2, "VOTING_MEMBER", true, "RECUSED", UUID.randomUUID());
            org.recordVote(conn, run, UUID.randomUUID(), meeting, secretary, "SECRETARY", false, "ATTENDED", UUID.randomUUID());
            conn.commit();

            SQLException conflictedVote = assertThrows(SQLException.class, () ->
                    org.recordVote(conn, run, UUID.randomUUID(), meeting, ned3, "VOTING_MEMBER", true, "FOR", UUID.randomUUID()));
            assertEquals("23514", conflictedVote.getSQLState());
            conn.rollback();

            SQLException secVote = assertThrows(SQLException.class, () ->
                    org.recordVote(conn, run, UUID.randomUUID(), meeting, extAud2, "SECRETARY", false, "FOR", UUID.randomUUID()));
            assertEquals("23514", secVote.getSQLState());
            conn.rollback();
        }
    }

    @Test
    void crossChecksReferenceAuthorityFixtureAndVerifiesZeroProductionFixtureDependency() throws Exception {
        // Test-only read of acceptance/fixtures/authority.json.
        Path fixturePath = Path.of("acceptance/fixtures/authority.json");
        assertTrue(Files.exists(fixturePath), "Reference fixture authority.json must exist");
        JsonNode entries = AccessTestSupport.MAPPER.readTree(Files.readString(fixturePath, StandardCharsets.UTF_8));
        assertEquals(30, entries.size(), "Expected all 30 ORG-1 authority matrix rows");

        // Verify key prohibitions transcribed in authority.json match AccessPolicy production rules:
        // - Platform admin / access admin / simulation controller / supervisor / auditors cannot approve payments.
        for (String role : List.of("ACCESS_ADMIN", "SERVICE_OPERATOR", "SIMULATION_CONTROLLER",
                "SUPERVISOR", "INTERNAL_AUDITOR", "EXTERNAL_AUDITOR", "SIMULATED_PEER")) {
            assertTrue(AccessPolicy.KNOWN_ROLES.contains(role));
            assertTrue(AccessPolicy.isActionProhibitedForRoles("APPROVE_PAYROLL", "CORPORATE_PAYMENTS", Set.of(role)),
                    role + " must be prohibited from APPROVE_PAYROLL");
        }
        // - Support & customer rights officers cannot access AML investigations.
        assertTrue(AccessPolicy.isActionProhibitedForRoles("READ_CASE", "AML_INVESTIGATION", Set.of("SUPPORT_OFFICER")));
        assertTrue(AccessPolicy.isActionProhibitedForRoles("READ_CASE", "AML_INVESTIGATION", Set.of("CUSTOMER_RIGHTS_OFFICER")));
        // - Internal and external auditor separation & audit/operations conflict.
        assertTrue(AccessPolicy.hasRoleConflict("EXTERNAL_AUDITOR", Set.of("INTERNAL_AUDITOR")));
        assertTrue(AccessPolicy.hasRoleConflict("TELLER", Set.of("INTERNAL_AUDITOR")));

        // Verify ZERO production code under core/access/ references acceptance/fixtures or authority.json.
        Path coreAccessDir = Path.of("core/access");
        assertTrue(Files.isDirectory(coreAccessDir));
        try (Stream<Path> files = Files.walk(coreAccessDir)) {
            List<Path> javaFiles = files.filter(p -> p.toString().endsWith(".java")).toList();
            assertFalse(javaFiles.isEmpty());
            for (Path javaFile : javaFiles) {
                String content = Files.readString(javaFile, StandardCharsets.UTF_8);
                assertFalse(content.contains("authority.json"),
                        "Production file must not reference authority.json: " + javaFile);
                assertFalse(content.contains("acceptance/fixtures"),
                        "Production file must not reference acceptance/fixtures: " + javaFile);
            }
        }
    }
}
