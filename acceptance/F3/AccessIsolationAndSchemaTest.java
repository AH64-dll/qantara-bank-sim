package bank.access;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Verifies F3 relational isolation across runs, hierarchy/ownership invariants,
 * append-only audit/approval guarantees, redaction, and denial persistence across rollbacks.
 */
final class AccessIsolationAndSchemaTest {

    @Test
    void rejectsCrossRunForeignKeysAcrossOrganizationAndControlsTables() throws Exception {
        OrganizationService org = new OrganizationService();
        try (Connection conn = AccessTestSupport.openConnection()) {
            conn.setAutoCommit(false);
            UUID runA = AccessTestSupport.createRun(conn, "f3-iso-a");
            UUID runB = AccessTestSupport.createRun(conn, "f3-iso-b");

            UUID personA = org.createPerson(conn, runA, UUID.randomUUID(), "Alice A", "ACTIVE", "per-a-1");
            UUID issuerA = org.createPerson(conn, runA, UUID.randomUUID(), "Issuer A", "ACTIVE", "per-a-2");
            UUID reviewerA = org.createPerson(conn, runA, UUID.randomUUID(), "Reviewer A", "ACTIVE", "per-a-3");
            UUID actorA = org.createActor(conn, runA, UUID.randomUUID(), "sub-a-1", personA, ActorKind.HUMAN, "ACTIVE");
            UUID branchA = org.createBranch(conn, runA, UUID.randomUUID(), "CAI-01", "Cairo", null, "ACTIVE");
            UUID companyA = org.createCompany(conn, runA, UUID.randomUUID(), "CR-A-1", "Alpha Co", "ACTIVE");

            UUID personB = org.createPerson(conn, runB, UUID.randomUUID(), "Bob B", "ACTIVE", "per-b-1");
            UUID issuerB = org.createPerson(conn, runB, UUID.randomUUID(), "Issuer B", "ACTIVE", "per-b-2");
            UUID reviewerB = org.createPerson(conn, runB, UUID.randomUUID(), "Reviewer B", "ACTIVE", "per-b-3");
            conn.commit();

            // 1. Actor in runB referencing person in runA -> 23503 FK violation.
            assertFkViolation(conn, () ->
                    org.createActor(conn, runB, UUID.randomUUID(), "sub-cross", personA, ActorKind.HUMAN, "ACTIVE"));

            // 2. Branch in runB referencing parent branch in runA -> 23503 FK violation.
            assertFkViolation(conn, () ->
                    org.createBranch(conn, runB, UUID.randomUUID(), "GIZ-01", "Giza", branchA, "ACTIVE"));

            // 3. Ownership in runB referencing company in runA -> 23503 FK violation.
            assertFkViolation(conn, () ->
                    org.recordPersonOwnership(conn, runB, UUID.randomUUID(), companyA, personB,
                            new BigDecimal("0.50"), LocalDate.of(2026, 1, 1), null));

            // 4. Role grant in runB referencing branch in runA -> 23503 FK violation.
            AccessService access = new AccessService();
            assertFkViolation(conn, () -> access.issueRoleGrant(conn, new RoleGrantSpec(
                    runB, UUID.randomUUID(), personB, "TELLER", "OPERATE_TILL", "BRANCH_OPS",
                    AccessPolicy.POLICY_ORG_1, GrantEffect.ALLOW, ScopeKind.BRANCH,
                    branchA, null, null, 100_000L, null, false, null,
                    Instant.parse("2026-03-01T08:00:00Z"), Instant.parse("2026-03-02T08:00:00Z"),
                    issuerB, reviewerB, UUID.randomUUID(), null)));

            // 5. Mandate in runB referencing company in runA -> 23503 FK violation.
            assertFkViolation(conn, () -> access.issueMandate(conn, new MandateSpec(
                    runB, UUID.randomUUID(), companyA, personB, UUID.randomUUID(), Book.CONV,
                    "APPROVE_PAYROLL", AccessPolicy.POLICY_ORG_1, 1L, 300_000L, 1, 1_000_000L,
                    Instant.parse("2026-03-01T00:00:00Z"), Instant.parse("2026-12-31T00:00:00Z"),
                    reviewerB, UUID.randomUUID())));

            // 6. Case record in runB referencing owner actor in runA -> 23503 FK violation.
            assertFkViolation(conn, () -> org.openCase(
                    conn, runB, UUID.randomUUID(), "AML", UUID.randomUUID(), actorA,
                    "AML_INVESTIGATION", "OPEN", Instant.parse("2026-03-01T09:00:00Z"),
                    null, UUID.randomUUID()));

            // 7. Audit event in runB referencing actor in runA -> 23503 FK violation.
            AuditRecorder recorder = new AuditRecorder();
            assertFkViolation(conn, () -> recorder.recordInTransaction(
                    conn, runB, actorA, null, null, "READ", "CASE", UUID.randomUUID(),
                    "AUDIT", AccessPolicy.POLICY_ORG_1, "DENY", "CASE_ACCESS_DENIED",
                    Instant.parse("2026-03-01T09:00:00Z"), UUID.randomUUID(), Map.of()));
            assertTrue(issuerA != null && reviewerA != null);
        }
    }

    @Test
    void enforcesBranchAndOwnershipCyclesAndShareTotals() throws Exception {
        OrganizationService org = new OrganizationService();
        try (Connection conn = AccessTestSupport.openConnection()) {
            conn.setAutoCommit(false);
            UUID run = AccessTestSupport.createRun(conn, "f3-cycles");

            UUID b1 = org.createBranch(conn, run, UUID.randomUUID(), "BR-HQ", "Cairo", null, "ACTIVE");
            UUID b2 = org.createBranch(conn, run, UUID.randomUUID(), "BR-SUB", "Cairo", b1, "ACTIVE");
            conn.commit();

            // Verify branch cycle (b1.parent = b2) is rejected by trigger.
            SQLException branchCycleEx = assertThrows(SQLException.class, () -> {
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE organization.branch SET parent = ? WHERE run = ? AND id = ?")) {
                    ps.setObject(1, b2);
                    ps.setObject(2, run);
                    ps.setObject(3, b1);
                    ps.executeUpdate();
                }
            });
            assertEquals("23514", branchCycleEx.getSQLState());
            conn.rollback();

            // Verify organization.branch exposes (run uuid, id uuid) for F2/D1.
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT run, id FROM organization.branch WHERE run = ? AND id = ?")) {
                ps.setObject(1, run);
                ps.setObject(2, b1);
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    assertEquals(run, rs.getObject(1, UUID.class));
                    assertEquals(b1, rs.getObject(2, UUID.class));
                }
            }

            // Ownership total share <= 1.0 and cycle rejection + beneficial owner resolution.
            UUID bankCo = org.createCompany(conn, run, UUID.randomUUID(), "CR-BANK", "Synth Bank", "ACTIVE");
            UUID holdCo = org.createCompany(conn, run, UUID.randomUUID(), "CR-HOLD", "Holding Co", "ACTIVE");
            UUID p1 = org.createPerson(conn, run, UUID.randomUUID(), "Owner 1", "ACTIVE", "own-1");
            UUID p2 = org.createPerson(conn, run, UUID.randomUUID(), "Owner 2", "ACTIVE", "own-2");

            LocalDate eff = LocalDate.of(2026, 1, 1);
            org.recordCompanyOwnership(conn, run, UUID.randomUUID(), bankCo, holdCo, new BigDecimal("0.60"), eff, null);
            org.recordPersonOwnership(conn, run, UUID.randomUUID(), bankCo, p1, new BigDecimal("0.40"), eff, null);
            org.recordPersonOwnership(conn, run, UUID.randomUUID(), holdCo, p2, new BigDecimal("0.50"), eff, null);
            org.recordPersonOwnership(conn, run, UUID.randomUUID(), holdCo, p1, new BigDecimal("0.50"), eff, null);
            conn.commit();

            // Adding 0.01 more to bankCo exceeds 1.0 -> rejected by trigger.
            SQLException shareEx = assertThrows(SQLException.class, () ->
                    org.recordPersonOwnership(conn, run, UUID.randomUUID(), bankCo, p2,
                            new BigDecimal("0.01"), eff, null));
            assertEquals("23514", shareEx.getSQLState());
            conn.rollback();

            // Corporate cycle (holdCo owned by bankCo) -> rejected by trigger.
            SQLException ownCycleEx = assertThrows(SQLException.class, () ->
                    org.recordCompanyOwnership(conn, run, UUID.randomUUID(), holdCo, bankCo,
                            new BigDecimal("0.10"), LocalDate.of(2027, 1, 1), null));
            assertEquals("23514", ownCycleEx.getSQLState());
            conn.rollback();

            // Beneficial owners of bankCo: p1 = 0.40 + (0.60 * 0.50) = 0.70, p2 = 0.60 * 0.50 = 0.30.
            List<BeneficialOwner> owners = org.resolveBeneficialOwners(conn, run, bankCo, LocalDate.of(2026, 3, 1));
            assertEquals(2, owners.size());
            assertEquals(p1, owners.get(0).personId());
            assertEquals(0, new BigDecimal("0.70").compareTo(owners.get(0).effectiveShare()));
            assertEquals(p2, owners.get(1).personId());
            assertEquals(0, new BigDecimal("0.30").compareTo(owners.get(1).effectiveShare()));
        }
    }

    @Test
    void denialAuditSurvivesBusinessRollbackAndIsAppendOnlyAndRedacted() throws Exception {
        OrganizationService org = new OrganizationService();
        AccessService access = new AccessService(AccessTestSupport.connectionSupplier());
        UUID run;
        UUID actorId;
        UUID corr = UUID.randomUUID();
        UUID resourceId = UUID.randomUUID();

        try (Connection setup = AccessTestSupport.openConnection()) {
            setup.setAutoCommit(false);
            run = AccessTestSupport.createRun(setup, "f3-rollback-audit");
            UUID person = org.createPerson(setup, run, UUID.randomUUID(), "Teller X", "ACTIVE", "tel-x");
            actorId = org.createActor(setup, run, UUID.randomUUID(), "sub-tel-x", person, ActorKind.HUMAN, "ACTIVE");
            setup.commit();
        }

        // Execute denied check inside a business transaction that rolls back.
        try (Connection bizConn = AccessTestSupport.openConnection()) {
            bizConn.setAutoCommit(false);
            org.createBranch(bizConn, run, UUID.randomUUID(), "TEMP-BR", "Cairo", null, "ACTIVE");

            AccessDecision decision = access.authorize(bizConn, AccessRequest.of(
                    run, actorId, "APPROVE_PAYROLL", "CORPORATE_PAYMENTS", AccessPolicy.POLICY_ORG_1,
                    "ACCOUNT", resourceId, null, Book.CONV, 50_000L,
                    Instant.parse("2026-03-01T10:00:00Z"), corr, true));
            assertFalse(decision.allowed());
            assertEquals(AccessDenialCode.NO_ACTIVE_GRANT, decision.denialCode());

            // Business transaction rolls back!
            bizConn.rollback();
        }

        // Verify provisional branch was rolled back, but DENY audit event persisted!
        try (Connection verifyConn = AccessTestSupport.openConnection()) {
            verifyConn.setAutoCommit(false);
            try (PreparedStatement ps = verifyConn.prepareStatement(
                    "SELECT COUNT(*) FROM organization.branch WHERE run = ? AND code = 'TEMP-BR'")) {
                ps.setObject(1, run);
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    assertEquals(0, rs.getInt(1));
                }
            }

            List<AuditEventRecord> events = access.audit().listByCorrelation(verifyConn, run, corr);
            assertEquals(1, events.size());
            assertEquals("DENY", events.get(0).outcome());
            assertEquals("NO_ACTIVE_GRANT", events.get(0).reasonCode());

            // Verify controls.audit_event is append-only (UPDATE and DELETE rejected).
            SQLException updEx = assertThrows(SQLException.class, () -> {
                try (PreparedStatement ps = verifyConn.prepareStatement(
                        "UPDATE controls.audit_event SET outcome = 'ALLOW' WHERE run = ? AND id = ?")) {
                    ps.setObject(1, run);
                    ps.setObject(2, events.get(0).id());
                    ps.executeUpdate();
                }
            });
            assertEquals("23514", updEx.getSQLState());
            verifyConn.rollback();

            SQLException delEx = assertThrows(SQLException.class, () -> {
                try (PreparedStatement ps = verifyConn.prepareStatement(
                        "DELETE FROM controls.audit_event WHERE run = ? AND id = ?")) {
                    ps.setObject(1, run);
                    ps.setObject(2, events.get(0).id());
                    ps.executeUpdate();
                }
            });
            assertEquals("23514", delEx.getSQLState());
            verifyConn.rollback();

            // Verify telemetry/audit redaction strips sensitive keys and JWT-like values.
            UUID redactCorr = UUID.randomUUID();
            access.audit().recordInTransaction(verifyConn, run, actorId, null, null,
                    "INSPECT", "CASE", resourceId, "PRIVACY_TEST", AccessPolicy.POLICY_ORG_1,
                    "ALLOW", "REDACTED_CHECK", Instant.parse("2026-03-01T10:05:00Z"), redactCorr,
                    Map.of(
                            "authorization", "Bearer eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiIxMjMifQ.sig",
                            "raw_case_content", "CONFIDENTIAL SAR BODY",
                            "email", "person@example.invalid",
                            "note", "Bearer secret-token-value",
                            "safeCode", "EG07"));
            verifyConn.commit();

            List<AuditEventRecord> redacted = access.audit().listByCorrelation(verifyConn, run, redactCorr);
            assertEquals(1, redacted.size());
            String details = redacted.get(0).detailsJson();
            assertFalse(details.contains("eyJhbGciOiJSUzI1NiJ9"));
            assertFalse(details.contains("CONFIDENTIAL SAR BODY"));
            assertFalse(details.contains("person@example.invalid"));
            assertFalse(details.contains("secret-token-value"));
            assertTrue(details.contains("[REDACTED]"));
            assertTrue(details.contains("EG07"));
        }
    }

    @FunctionalInterface
    private interface SqlAction {
        void run() throws SQLException;
    }

    private static void assertFkViolation(Connection conn, SqlAction action) throws SQLException {
        SQLException ex = assertThrows(SQLException.class, action::run);
        assertEquals("23503", ex.getSQLState(), "Expected FK violation 23503 but got " + ex.getSQLState());
        conn.rollback();
    }
}
