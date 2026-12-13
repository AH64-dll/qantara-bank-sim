package bank.access;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * Focused regression suite for F3 independent review findings 1-4 (ORG-1 / EG03, EG05, EG07, EG09):
 * - Canonical role validation across grants, delegations, memberships and DB triggers.
 * - Overlapping authority interval conflicts (later starts, memberships, mandates) and concurrent serialization.
 * - Privileged role restrictions against operational combinations, all mandate approvals (incl. APPROVE_WIRE),
 *   and till/cash operations.
 * - Case access non-owner CASE ALLOW respecting INSTITUTION DENY and locking authority.
 * - Cross-run / unknown revoker returning audited AccessDeniedException with null actor (no FK failure).
 * - Active party validation (issuer, reviewer/verifier, grantee) on grants, delegations, mandates and memberships.
 */
final class AuthorityIntegrityTest {

    private static final Instant T0 = Instant.parse("2026-03-01T08:00:00Z");
    private static final Instant T_END = Instant.parse("2026-03-31T23:59:59Z");
    private static final Instant DAY_START = Instant.parse("2026-03-01T00:00:00Z");

    @Test
    void rejectsUnknownAndNonCanonicalRolesWhileAcceptingCanonicalD1AndF3Roles() throws Exception {
        AccessService access = new AccessService(AccessTestSupport.connectionSupplier());
        OrganizationService org = access.organization();

        try (Connection conn = AccessTestSupport.openConnection()) {
            conn.setAutoCommit(false);
            UUID run = AccessTestSupport.createRun(conn, "f3-canonical-roles");
            UUID branch = org.createBranch(conn, run, UUID.randomUUID(), "BR-CAN", "Cairo", null, "ACTIVE");
            UUID owner = org.createPerson(conn, run, UUID.randomUUID(), "Owner", "ACTIVE", "can-own");
            UUID rev = org.createPerson(conn, run, UUID.randomUUID(), "Reviewer", "ACTIVE", "can-rev");
            UUID staff = org.createPerson(conn, run, UUID.randomUUID(), "Staff", "ACTIVE", "can-stf");
            UUID delegate = org.createPerson(conn, run, UUID.randomUUID(), "Delegate", "ACTIVE", "can-del");
            UUID director = org.createPerson(conn, run, UUID.randomUUID(), "NED", "ACTIVE", "can-ned");
            UUID committee = org.createCommittee(conn, run, UUID.randomUUID(), "AUDIT-CAN", "ORG-1", 3);

            UUID parentGrant = access.issueRoleGrant(conn, new RoleGrantSpec(
                    run, UUID.randomUUID(), staff, "BRANCH_MANAGER", "OPERATE_TILL", "BRANCH_OPS",
                    AccessPolicy.POLICY_ORG_1, GrantEffect.ALLOW, ScopeKind.BRANCH,
                    branch, null, null, 200_000L, null, true, 100_000L,
                    T0, T0.plusSeconds(8 * 3600), owner, rev, UUID.randomUUID(), null)).id();

            // Legitimate F3 NON_EXECUTIVE_DIRECTOR membership succeeds.
            org.addMembership(conn, run, UUID.randomUUID(), committee, director, "NON_EXECUTIVE_DIRECTOR",
                    LocalDate.of(2026, 1, 1), LocalDate.of(2026, 12, 31));
            conn.commit();

            // Verify canonical D1/F3 roles are recognized.
            for (String valid : List.of("NON_EXECUTIVE_DIRECTOR", "TELLER", "HEAD_TELLER", "CONTROLLER",
                    "PAYMENT_OPERATOR", "SETTLEMENT_REVIEWER", "RELATIONSHIP_OFFICER", "PRODUCT_MANAGER",
                    "LEGAL_REVIEWER", "PRIVACY_REVIEWER", "IDENTITY_REVIEWER", "BUSINESS_HEAD",
                    "RISK_ANALYST", "COMPANY_SIGNATORY", "COMPANY_PREPARER", "INDIVIDUAL_CUSTOMER")) {
                assertTrue(AccessPolicy.isKnownRole(valid), "Expected canonical role: " + valid);
            }

            // Reject lowercase, whitespace-padded and unknown roles across issueRoleGrant, delegateRoleGrant, addMembership.
            for (String badRole : List.of("teller", "Teller", " TELLER", "TELLER ", "SUPER_ADMIN", "INTERNAL_AUDITOR_2", "")) {
                assertFalse(AccessPolicy.isKnownRole(badRole));

                UUID issueCorr = UUID.randomUUID();
                AccessDeniedException issueEx = assertThrows(AccessDeniedException.class, () ->
                        access.issueRoleGrant(conn, new RoleGrantSpec(
                                run, UUID.randomUUID(), delegate, badRole, "OPERATE_TILL", "BRANCH_OPS",
                                AccessPolicy.POLICY_ORG_1, GrantEffect.ALLOW, ScopeKind.BRANCH,
                                branch, null, null, 50_000L, null, false, null,
                                T0, T0.plusSeconds(3600), owner, rev, issueCorr, null)));
                assertEquals(AccessDenialCode.INVALID_INPUT, issueEx.code());
                conn.rollback();
                List<AuditEventRecord> audits = access.audit().listByCorrelation(conn, run, issueCorr);
                assertEquals(1, audits.size());
                assertEquals("DENY", audits.get(0).outcome());
                assertEquals("INVALID_INPUT", audits.get(0).reasonCode());

                AccessDeniedException delEx = assertThrows(AccessDeniedException.class, () ->
                        access.delegateRoleGrant(conn, parentGrant, new RoleGrantSpec(
                                run, UUID.randomUUID(), delegate, badRole, "OPERATE_TILL", "BRANCH_OPS",
                                AccessPolicy.POLICY_ORG_1, GrantEffect.ALLOW, ScopeKind.BRANCH,
                                branch, null, null, 50_000L, null, false, null,
                                T0, T0.plusSeconds(3600), staff, rev, UUID.randomUUID(), null)));
                assertEquals(AccessDenialCode.INVALID_INPUT, delEx.code());
                conn.rollback();

                AccessDeniedException memEx = assertThrows(AccessDeniedException.class, () ->
                        org.addMembership(conn, run, UUID.randomUUID(), committee, delegate, badRole,
                                LocalDate.of(2026, 3, 1), LocalDate.of(2026, 3, 31)));
                assertEquals(AccessDenialCode.INVALID_INPUT, memEx.code());
                conn.rollback();
            }

            // Direct SQL bypass with non-canonical role is rejected by 023_authority.sql CHECK/trigger.
            SQLException sqlGrantEx = assertThrows(SQLException.class, () -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO organization.role_grant (
                            run, id, person, role, action, purpose, policy, effect, scope_kind,
                            branch, effective, issuer, reviewer, correlation
                        ) VALUES (?, ?, ?, 'teller', 'OPERATE_TILL', 'BRANCH_OPS', 'ORG-1', 'ALLOW', 'BRANCH',
                                  ?, ?, ?, ?, ?)
                        """)) {
                    ps.setObject(1, run);
                    ps.setObject(2, UUID.randomUUID());
                    ps.setObject(3, delegate);
                    ps.setObject(4, branch);
                    ps.setTimestamp(5, Timestamp.from(T0));
                    ps.setObject(6, owner);
                    ps.setObject(7, rev);
                    ps.setObject(8, UUID.randomUUID());
                    ps.executeUpdate();
                }
            });
            assertEquals("23514", sqlGrantEx.getSQLState());
            conn.rollback();

            SQLException sqlMemEx = assertThrows(SQLException.class, () -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO organization.membership (run, id, committee, person, role, starts, ends, status)
                        VALUES (?, ?, ?, ?, 'internal_auditor', DATE '2026-03-01', DATE '2026-03-31', 'ACTIVE')
                        """)) {
                    ps.setObject(1, run);
                    ps.setObject(2, UUID.randomUUID());
                    ps.setObject(3, committee);
                    ps.setObject(4, delegate);
                    ps.executeUpdate();
                }
            });
            assertEquals("23514", sqlMemEx.getSQLState());
            conn.rollback();
        }
    }

    @Test
    void enforcesOverlappingAuthorityIntervalsIncludingLaterStartsMembershipsAndConcurrentRaces() throws Exception {
        AccessService access = new AccessService(AccessTestSupport.connectionSupplier());
        OrganizationService org = access.organization();

        UUID run;
        UUID branch;
        UUID owner;
        UUID rev;
        UUID committee;
        UUID racePersonA;
        UUID racePersonB;

        try (Connection conn = AccessTestSupport.openConnection()) {
            conn.setAutoCommit(false);
            run = AccessTestSupport.createRun(conn, "f3-overlaps");
            branch = org.createBranch(conn, run, UUID.randomUUID(), "BR-OVL", "Cairo", null, "ACTIVE");
            owner = org.createPerson(conn, run, UUID.randomUUID(), "Owner", "ACTIVE", "ovl-own");
            rev = org.createPerson(conn, run, UUID.randomUUID(), "Rev", "ACTIVE", "ovl-rev");
            committee = org.createCommittee(conn, run, UUID.randomUUID(), "AUDIT-OVL", "ORG-1", 3);

            UUID pFuture = org.createPerson(conn, run, UUID.randomUUID(), "Future Aud", "ACTIVE", "ovl-fut");
            UUID pMemFirst = org.createPerson(conn, run, UUID.randomUUID(), "Mem First", "ACTIVE", "ovl-mf");
            UUID pGrantFirst = org.createPerson(conn, run, UUID.randomUUID(), "Grant First", "ACTIVE", "ovl-gf");
            UUID pSeq = org.createPerson(conn, run, UUID.randomUUID(), "Sequential", "ACTIVE", "ovl-seq");
            racePersonA = org.createPerson(conn, run, UUID.randomUUID(), "Race A", "ACTIVE", "ovl-ra");
            racePersonB = org.createPerson(conn, run, UUID.randomUUID(), "Race B", "ACTIVE", "ovl-rb");

            // 1. Grant INTERNAL_AUDITOR starting LATER [T0+2h, T0+6h).
            access.issueRoleGrant(conn, new RoleGrantSpec(
                    run, UUID.randomUUID(), pFuture, "INTERNAL_AUDITOR", "INSPECT_WORKPAPERS", "INTERNAL_AUDIT",
                    AccessPolicy.POLICY_ORG_1, GrantEffect.ALLOW, ScopeKind.INSTITUTION,
                    null, null, null, null, null, false, null,
                    T0.plusSeconds(2 * 3600), T0.plusSeconds(6 * 3600), owner, rev, UUID.randomUUID(), null));

            // 2. Membership INTERNAL_AUDITOR starting TOMORROW (2026-03-02 .. 2026-03-10).
            org.addMembership(conn, run, UUID.randomUUID(), committee, pMemFirst, "INTERNAL_AUDITOR",
                    LocalDate.of(2026, 3, 2), LocalDate.of(2026, 3, 10));

            // 3. Grant TELLER starting today [2026-03-01T08:00Z, 2026-03-05T08:00Z).
            access.issueRoleGrant(conn, new RoleGrantSpec(
                    run, UUID.randomUUID(), pGrantFirst, "TELLER", "OPERATE_TILL", "BRANCH_OPS",
                    AccessPolicy.POLICY_ORG_1, GrantEffect.ALLOW, ScopeKind.BRANCH,
                    branch, null, null, 100_000L, null, false, null,
                    T0, T0.plusSeconds(4 * 86400), owner, rev, UUID.randomUUID(), null));
            conn.commit();

            // Issuing TELLER [T0, T0+3h) overlaps later-starting INTERNAL_AUDITOR [T0+2h, T0+6h) -> DENIED!
            AccessDeniedException laterEx = assertThrows(AccessDeniedException.class, () ->
                    access.issueRoleGrant(conn, new RoleGrantSpec(
                            run, UUID.randomUUID(), pFuture, "TELLER", "OPERATE_TILL", "BRANCH_OPS",
                            AccessPolicy.POLICY_ORG_1, GrantEffect.ALLOW, ScopeKind.BRANCH,
                            branch, null, null, 100_000L, null, false, null,
                            T0, T0.plusSeconds(3 * 3600), owner, rev, UUID.randomUUID(), null)));
            assertEquals(AccessDenialCode.CONFLICT_OF_INTEREST, laterEx.code());
            conn.rollback();

            // Open-ended TELLER [T0, null) also overlaps later-starting INTERNAL_AUDITOR -> DENIED!
            AccessDeniedException openEndEx = assertThrows(AccessDeniedException.class, () ->
                    access.issueRoleGrant(conn, new RoleGrantSpec(
                            run, UUID.randomUUID(), pFuture, "TELLER", "OPERATE_TILL", "BRANCH_OPS",
                            AccessPolicy.POLICY_ORG_1, GrantEffect.ALLOW, ScopeKind.BRANCH,
                            branch, null, null, 100_000L, null, false, null,
                            T0, null, owner, rev, UUID.randomUUID(), null)));
            assertEquals(AccessDenialCode.CONFLICT_OF_INTEREST, openEndEx.code());
            conn.rollback();

            // Issuing TELLER [2026-03-01T08:00Z, 2026-03-03T08:00Z) overlaps tomorrow's INTERNAL_AUDITOR membership -> DENIED!
            AccessDeniedException memOvlEx = assertThrows(AccessDeniedException.class, () ->
                    access.issueRoleGrant(conn, new RoleGrantSpec(
                            run, UUID.randomUUID(), pMemFirst, "TELLER", "OPERATE_TILL", "BRANCH_OPS",
                            AccessPolicy.POLICY_ORG_1, GrantEffect.ALLOW, ScopeKind.BRANCH,
                            branch, null, null, 100_000L, null, false, null,
                            T0, T0.plusSeconds(2 * 86400), owner, rev, UUID.randomUUID(), null)));
            assertEquals(AccessDenialCode.CONFLICT_OF_INTEREST, memOvlEx.code());
            conn.rollback();

            // Adding INTERNAL_AUDITOR membership [2026-03-04 .. 2026-03-10] overlaps pGrantFirst's TELLER grant -> DENIED!
            AccessDeniedException grantOvlEx = assertThrows(AccessDeniedException.class, () ->
                    org.addMembership(conn, run, UUID.randomUUID(), committee, pGrantFirst, "INTERNAL_AUDITOR",
                            LocalDate.of(2026, 3, 4), LocalDate.of(2026, 3, 10)));
            assertEquals(AccessDenialCode.CONFLICT_OF_INTEREST, grantOvlEx.code());
            conn.rollback();

            // Non-overlapping touching half-open intervals [T0, T0+2h) and [T0+2h, T0+6h) SUCCEED.
            access.issueRoleGrant(conn, new RoleGrantSpec(
                    run, UUID.randomUUID(), pSeq, "TELLER", "OPERATE_TILL", "BRANCH_OPS",
                    AccessPolicy.POLICY_ORG_1, GrantEffect.ALLOW, ScopeKind.BRANCH,
                    branch, null, null, 100_000L, null, false, null,
                    T0, T0.plusSeconds(2 * 3600), owner, rev, UUID.randomUUID(), null));
            access.issueRoleGrant(conn, new RoleGrantSpec(
                    run, UUID.randomUUID(), pSeq, "INTERNAL_AUDITOR", "INSPECT_WORKPAPERS", "INTERNAL_AUDIT",
                    AccessPolicy.POLICY_ORG_1, GrantEffect.ALLOW, ScopeKind.INSTITUTION,
                    null, null, null, null, null, false, null,
                    T0.plusSeconds(2 * 3600), T0.plusSeconds(6 * 3600), owner, rev, UUID.randomUUID(), null));
            conn.commit();

            // Direct SQL bypass inserting conflicting role_grant is rejected by 023_authority.sql trigger.
            SQLException sqlConflict = assertThrows(SQLException.class, () -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO organization.role_grant (
                            run, id, person, role, action, purpose, policy, effect, scope_kind,
                            effective, until, issuer, reviewer, correlation
                        ) VALUES (?, ?, ?, 'ACCESS_ADMIN', 'PROVISION_ACCESS', 'ACCESS_GOVERNANCE', 'ORG-1',
                                  'ALLOW', 'INSTITUTION', ?, ?, ?, ?, ?)
                        """)) {
                    ps.setObject(1, run);
                    ps.setObject(2, UUID.randomUUID());
                    ps.setObject(3, pGrantFirst);
                    ps.setTimestamp(4, Timestamp.from(T0.plusSeconds(3600)));
                    ps.setTimestamp(5, Timestamp.from(T0.plusSeconds(7200)));
                    ps.setObject(6, owner);
                    ps.setObject(7, rev);
                    ps.setObject(8, UUID.randomUUID());
                    ps.executeUpdate();
                }
            });
            assertEquals("23514", sqlConflict.getSQLState());
            conn.rollback();
        }

        // Concurrent race 1: TELLER grant vs INTERNAL_AUDITOR grant for the same person.
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CyclicBarrier b1 = new CyclicBarrier(2);
            List<String> res1 = Collections.synchronizedList(new ArrayList<>());
            Future<?> f1 = pool.submit(() -> {
                try (Connection tx = AccessTestSupport.openConnection()) {
                    tx.setAutoCommit(false);
                    b1.await(15, TimeUnit.SECONDS);
                    try {
                        access.issueRoleGrant(tx, new RoleGrantSpec(
                                run, UUID.randomUUID(), racePersonA, "TELLER", "OPERATE_TILL", "BRANCH_OPS",
                                AccessPolicy.POLICY_ORG_1, GrantEffect.ALLOW, ScopeKind.BRANCH,
                                branch, null, null, 100_000L, null, false, null,
                                T0, T0.plusSeconds(8 * 3600), owner, rev, UUID.randomUUID(), null));
                        tx.commit();
                        res1.add("COMMITTED");
                    } catch (AccessDeniedException ex) {
                        tx.rollback();
                        res1.add("DENIED:" + ex.code().name());
                    }
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            Future<?> f2 = pool.submit(() -> {
                try (Connection tx = AccessTestSupport.openConnection()) {
                    tx.setAutoCommit(false);
                    b1.await(15, TimeUnit.SECONDS);
                    try {
                        access.issueRoleGrant(tx, new RoleGrantSpec(
                                run, UUID.randomUUID(), racePersonA, "INTERNAL_AUDITOR", "INSPECT_WORKPAPERS", "INTERNAL_AUDIT",
                                AccessPolicy.POLICY_ORG_1, GrantEffect.ALLOW, ScopeKind.INSTITUTION,
                                null, null, null, null, null, false, null,
                                T0.plusSeconds(3600), T0.plusSeconds(8 * 3600), owner, rev, UUID.randomUUID(), null));
                        tx.commit();
                        res1.add("COMMITTED");
                    } catch (AccessDeniedException ex) {
                        tx.rollback();
                        res1.add("DENIED:" + ex.code().name());
                    }
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            f1.get(20, TimeUnit.SECONDS);
            f2.get(20, TimeUnit.SECONDS);
            assertEquals(1, res1.stream().filter("COMMITTED"::equals).count(), "res1=" + res1);
            assertEquals(1, res1.stream().filter("DENIED:CONFLICT_OF_INTEREST"::equals).count(), "res1=" + res1);

            // Concurrent race 2: COMPANY_SIGNATORY grant vs ACCESS_ADMIN membership for the same person.
            CyclicBarrier b2 = new CyclicBarrier(2);
            List<String> res2 = Collections.synchronizedList(new ArrayList<>());
            Future<?> f3 = pool.submit(() -> {
                try (Connection tx = AccessTestSupport.openConnection()) {
                    tx.setAutoCommit(false);
                    b2.await(15, TimeUnit.SECONDS);
                    try {
                        access.issueRoleGrant(tx, new RoleGrantSpec(
                                run, UUID.randomUUID(), racePersonB, "COMPANY_SIGNATORY", "APPROVE_WIRE", "CORPORATE_PAYMENTS",
                                AccessPolicy.POLICY_ORG_1, GrantEffect.ALLOW, ScopeKind.INSTITUTION,
                                null, null, null, 500_000L, null, false, null,
                                T0, T0.plusSeconds(8 * 3600), owner, rev, UUID.randomUUID(), null));
                        tx.commit();
                        res2.add("COMMITTED");
                    } catch (AccessDeniedException ex) {
                        tx.rollback();
                        res2.add("DENIED:" + ex.code().name());
                    }
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            Future<?> f4 = pool.submit(() -> {
                try (Connection tx = AccessTestSupport.openConnection()) {
                    tx.setAutoCommit(false);
                    b2.await(15, TimeUnit.SECONDS);
                    try {
                        org.addMembership(tx, run, UUID.randomUUID(), committee, racePersonB, "ACCESS_ADMIN",
                                LocalDate.of(2026, 3, 1), LocalDate.of(2026, 3, 10));
                        tx.commit();
                        res2.add("COMMITTED");
                    } catch (AccessDeniedException ex) {
                        tx.rollback();
                        res2.add("DENIED:" + ex.code().name());
                    }
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            f3.get(20, TimeUnit.SECONDS);
            f4.get(20, TimeUnit.SECONDS);
            assertEquals(1, res2.stream().filter("COMMITTED"::equals).count(), "res2=" + res2);
            assertEquals(1, res2.stream().filter("DENIED:CONFLICT_OF_INTEREST"::equals).count(), "res2=" + res2);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void blocksPrivilegedRolesFromOperationalCombinationsMandatesIncludingApproveWireAndCashTillOps() throws Exception {
        AccessService access = new AccessService(AccessTestSupport.connectionSupplier());
        OrganizationService org = access.organization();

        List<String> privilegedRoles = List.of(
                "ACCESS_ADMIN",
                "SERVICE_OPERATOR",
                "SIMULATION_CONTROLLER",
                "SUPERVISOR",
                "SIMULATED_PEER",
                "INTERNAL_AUDITOR",
                "EXTERNAL_AUDITOR"
        );
        List<String> blockedActions = List.of(
                "APPROVE_WIRE",
                "OPERATE_TILL",
                "OPEN_CASH_UNIT",
                "OPENING_CASH",
                "CASH_DEPOSIT",
                "CASH_WITHDRAWAL",
                "DISBURSE_CASH",
                "RECORD_CASH_COUNT",
                "REVIEW_CASH_COUNT",
                "AUTHORIZE_CASH_EXCEPTION",
                "RELEASE_VAULT"
        );

        // Policy-level assertions across all 7 privileged roles.
        for (String role : privilegedRoles) {
            assertTrue(AccessPolicy.hasRoleConflict(role, Set.of("TELLER")), role + " vs TELLER");
            assertTrue(AccessPolicy.hasRoleConflict(role, Set.of("COMPANY_SIGNATORY")), role + " vs COMPANY_SIGNATORY");
            assertTrue(AccessPolicy.hasRoleConflict("PAYMENT_OPERATOR", Set.of(role)), "PAYMENT_OPERATOR vs " + role);
            assertTrue(AccessPolicy.hasAnyRoleConflict(Set.of(role, "BRANCH_MANAGER")), role + " + BRANCH_MANAGER");
            assertTrue(AccessPolicy.hasPrivilegedNonPaymentRole(Set.of(role)));
            for (String action : blockedActions) {
                assertTrue(AccessPolicy.isActionProhibitedForRoles(action, "GENERAL", Set.of(role)),
                        role + " must be prohibited from " + action);
            }
        }

        try (Connection conn = AccessTestSupport.openConnection()) {
            conn.setAutoCommit(false);
            UUID run = AccessTestSupport.createRun(conn, "f3-privileged-roles");
            UUID branch = org.createBranch(conn, run, UUID.randomUUID(), "BR-PRV", "Cairo", null, "ACTIVE");
            UUID company = org.createCompany(conn, run, UUID.randomUUID(), "CR-PRV", "Wire Corp", "ACTIVE");
            UUID corpAccount = UUID.randomUUID();

            UUID owner = org.createPerson(conn, run, UUID.randomUUID(), "Owner", "ACTIVE", "prv-own");
            UUID rev = org.createPerson(conn, run, UUID.randomUUID(), "Reviewer", "ACTIVE", "prv-rev");
            UUID maker = org.createPerson(conn, run, UUID.randomUUID(), "Maker", "ACTIVE", "prv-mkr");
            UUID mandateHolder = org.createPerson(conn, run, UUID.randomUUID(), "Mandate Holder", "ACTIVE", "prv-mh");

            // Give mandateHolder a valid APPROVE_WIRE mandate first, then verify privileged role cannot overlap it.
            access.issueMandate(conn, new MandateSpec(
                    run, UUID.randomUUID(), company, mandateHolder, corpAccount, Book.CONV,
                    "APPROVE_WIRE", AccessPolicy.POLICY_ORG_1, 1L, 500_000L, 1, 1_000_000L,
                    T0, T_END, rev, UUID.randomUUID()));
            conn.commit();

            for (String privRole : privilegedRoles) {
                AccessDeniedException reverseEx = assertThrows(AccessDeniedException.class, () ->
                        access.issueRoleGrant(conn, new RoleGrantSpec(
                                run, UUID.randomUUID(), mandateHolder, privRole, "INSPECT_FILINGS", "GOVERNANCE",
                                AccessPolicy.POLICY_ORG_1, GrantEffect.ALLOW, ScopeKind.INSTITUTION,
                                null, null, null, null, null, false, null,
                                T0, T_END, owner, rev, UUID.randomUUID(), null)));
                assertEquals(AccessDenialCode.CONFLICT_OF_INTEREST, reverseEx.code(),
                        privRole + " must conflict with existing mandate");
                conn.rollback();
            }

            // For each privileged role, issue a legitimate non-operational grant and verify:
            // (a) combining with TELLER or COMPANY_SIGNATORY fails,
            // (b) issuing APPROVE_WIRE / OPERATE_TILL / CASH_DEPOSIT grant fails,
            // (c) issuing APPROVE_WIRE mandate fails,
            // (d) authorize() for APPROVE_WIRE and till/cash operations returns CONFLICT_OF_INTEREST,
            // (e) recordApproval() for APPROVE_WIRE and custom mandate action throws CONFLICT_OF_INTEREST.
            int idx = 0;
            for (String privRole : privilegedRoles) {
                idx++;
                UUID person = org.createPerson(conn, run, UUID.randomUUID(), "Priv " + idx, "ACTIVE", "prv-" + idx);
                UUID actor = org.createActor(conn, run, UUID.randomUUID(), "sub-prv-" + idx, person, ActorKind.HUMAN, "ACTIVE");
                access.issueRoleGrant(conn, new RoleGrantSpec(
                        run, UUID.randomUUID(), person, privRole, "INSPECT_EVIDENCE", "OVERSIGHT",
                        AccessPolicy.POLICY_ORG_1, GrantEffect.ALLOW, ScopeKind.INSTITUTION,
                        null, null, null, null, null, false, null,
                        T0, T_END, owner, rev, UUID.randomUUID(), null));
                conn.commit();

                assertEquals(AccessDenialCode.CONFLICT_OF_INTEREST, assertThrows(AccessDeniedException.class, () ->
                        access.issueRoleGrant(conn, new RoleGrantSpec(
                                run, UUID.randomUUID(), person, "TELLER", "OPERATE_TILL", "BRANCH_OPS",
                                AccessPolicy.POLICY_ORG_1, GrantEffect.ALLOW, ScopeKind.BRANCH,
                                branch, null, null, 100_000L, null, false, null,
                                T0, T_END, owner, rev, UUID.randomUUID(), null))).code());
                conn.rollback();

                assertEquals(AccessDenialCode.CONFLICT_OF_INTEREST, assertThrows(AccessDeniedException.class, () ->
                        access.issueRoleGrant(conn, new RoleGrantSpec(
                                run, UUID.randomUUID(), person, "COMPANY_SIGNATORY", "APPROVE_WIRE", "CORPORATE_PAYMENTS",
                                AccessPolicy.POLICY_ORG_1, GrantEffect.ALLOW, ScopeKind.ACCOUNT,
                                null, Book.CONV, corpAccount, 500_000L, null, false, null,
                                T0, T_END, owner, rev, UUID.randomUUID(), null))).code());
                conn.rollback();

                assertEquals(AccessDenialCode.CONFLICT_OF_INTEREST, assertThrows(AccessDeniedException.class, () ->
                        access.issueRoleGrant(conn, new RoleGrantSpec(
                                run, UUID.randomUUID(), person, privRole, "APPROVE_WIRE", "WIRE_OPS",
                                AccessPolicy.POLICY_ORG_1, GrantEffect.ALLOW, ScopeKind.INSTITUTION,
                                null, null, null, 500_000L, null, false, null,
                                T0, T_END, owner, rev, UUID.randomUUID(), null))).code());
                conn.rollback();

                assertEquals(AccessDenialCode.CONFLICT_OF_INTEREST, assertThrows(AccessDeniedException.class, () ->
                        access.issueMandate(conn, new MandateSpec(
                                run, UUID.randomUUID(), company, person, corpAccount, Book.CONV,
                                "APPROVE_WIRE", AccessPolicy.POLICY_ORG_1, 1L, 500_000L, 1, 1_000_000L,
                                T0, T_END, rev, UUID.randomUUID()))).code());
                conn.rollback();

                for (String action : List.of("APPROVE_WIRE", "OPERATE_TILL", "CASH_DEPOSIT", "CASH_WITHDRAWAL", "RELEASE_VAULT")) {
                    AccessDecision dec = access.authorize(conn, AccessRequest.of(
                            run, actor, action, "CUSTOM_PURPOSE", AccessPolicy.POLICY_ORG_1,
                            "CASH_UNIT", UUID.randomUUID(), branch, Book.CONV, 50_000L,
                            T0.plusSeconds(60), UUID.randomUUID(), false));
                    assertFalse(dec.allowed(), privRole + " must be denied " + action);
                    assertEquals(AccessDenialCode.CONFLICT_OF_INTEREST, dec.denialCode(),
                            privRole + " denial code for " + action);
                    conn.rollback();
                }

                for (String mandateAction : List.of("APPROVE_WIRE", "EXECUTE_TREASURY_SWEEP")) {
                    AccessDeniedException appEx = assertThrows(AccessDeniedException.class, () ->
                            access.recordApproval(conn, new ApprovalCommand(
                                    run, actor, UUID.randomUUID(), UUID.randomUUID(), 1, 1, maker,
                                    company, corpAccount, Book.CONV, mandateAction, "CUSTOM_MANDATE",
                                    AccessPolicy.POLICY_ORG_1, 100_000L, ApprovalDecision.APPROVE,
                                    T0.plusSeconds(120), DAY_START, UUID.randomUUID())));
                    assertEquals(AccessDenialCode.CONFLICT_OF_INTEREST, appEx.code(),
                            privRole + " must be denied mandate approval for " + mandateAction);
                    conn.rollback();
                }
            }
        }
    }

    @Test
    void enforcesInstitutionDenyOverNonOwnerCaseAllowAndLocksAuthority() throws Exception {
        AccessService access = new AccessService(AccessTestSupport.connectionSupplier());
        OrganizationService org = access.organization();

        UUID run;
        UUID owner;
        UUID rev;
        UUID caseOwnerPerson;
        UUID caseOwnerActor;
        UUID nonOwnerPerson;
        UUID nonOwnerActor;
        UUID caseId = UUID.randomUUID();

        try (Connection conn = AccessTestSupport.openConnection()) {
            conn.setAutoCommit(false);
            run = AccessTestSupport.createRun(conn, "f3-case-deny");
            owner = org.createPerson(conn, run, UUID.randomUUID(), "Owner", "ACTIVE", "cd-own");
            rev = org.createPerson(conn, run, UUID.randomUUID(), "Reviewer", "ACTIVE", "cd-rev");
            caseOwnerPerson = org.createPerson(conn, run, UUID.randomUUID(), "AML Owner", "ACTIVE", "cd-aml1");
            nonOwnerPerson = org.createPerson(conn, run, UUID.randomUUID(), "AML Reviewer", "ACTIVE", "cd-aml2");
            caseOwnerActor = org.createActor(conn, run, UUID.randomUUID(), "sub-cd-aml1", caseOwnerPerson, ActorKind.HUMAN, "ACTIVE");
            nonOwnerActor = org.createActor(conn, run, UUID.randomUUID(), "sub-cd-aml2", nonOwnerPerson, ActorKind.HUMAN, "ACTIVE");

            org.openCase(conn, run, caseId, "AML", UUID.randomUUID(), caseOwnerActor,
                    "AML_INVESTIGATION", "OPEN", T0, T0.plusSeconds(86400), UUID.randomUUID());

            // Non-owner has explicit CASE-scoped ALLOW on caseId.
            access.issueRoleGrant(conn, new RoleGrantSpec(
                    run, UUID.randomUUID(), nonOwnerPerson, "AML_REPORTING_OFFICER", "READ_CASE",
                    "AML_INVESTIGATION", AccessPolicy.POLICY_ORG_1, GrantEffect.ALLOW, ScopeKind.CASE,
                    null, null, caseId, null, null, false, null,
                    T0, T0.plusSeconds(86400), owner, rev, UUID.randomUUID(), null));
            conn.commit();

            // Initially ALLOWED via CASE grant.
            AccessDecision beforeDeny = access.authorizeCaseAccess(conn, run, nonOwnerActor, caseId,
                    "READ_CASE", "AML_INVESTIGATION", AccessPolicy.POLICY_ORG_1, T0.plusSeconds(60), UUID.randomUUID());
            assertTrue(beforeDeny.allowed());
            conn.commit();
        }

        // Concurrency & authority-lock check:
        // Tx1 inserts an INSTITUTION DENY grant for nonOwnerPerson (holding FOR NO KEY UPDATE on person).
        // Tx2 calls authorizeCaseAccess while Tx1 is uncommitted; Tx2 MUST wait for Tx1 and then see EXPLICIT_DENY!
        CountDownLatch writerLocked = new CountDownLatch(1);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (Connection writer = AccessTestSupport.openConnection()) {
            writer.setAutoCommit(false);
            access.issueRoleGrant(writer, new RoleGrantSpec(
                    run, UUID.randomUUID(), nonOwnerPerson, "AML_REPORTING_OFFICER", "READ_CASE",
                    "AML_INVESTIGATION", AccessPolicy.POLICY_ORG_1, GrantEffect.DENY, ScopeKind.INSTITUTION,
                    null, null, null, null, null, false, null,
                    T0, T0.plusSeconds(86400), owner, rev, UUID.randomUUID(), null));
            writerLocked.countDown();

            Future<AccessDecision> readerFuture = pool.submit(() -> {
                writerLocked.await(5, TimeUnit.SECONDS);
                try (Connection reader = AccessTestSupport.openConnection()) {
                    reader.setAutoCommit(false);
                    AccessDecision dec = access.authorizeCaseAccess(reader, run, nonOwnerActor, caseId,
                            "READ_CASE", "AML_INVESTIGATION", AccessPolicy.POLICY_ORG_1,
                            T0.plusSeconds(120), UUID.randomUUID());
                    reader.rollback();
                    return dec;
                }
            });

            // Wait briefly to ensure reader is blocked on lockAuthority rather than bypassing the uncommitted DENY.
            Thread.sleep(250);
            assertFalse(readerFuture.isDone(), "authorizeCaseAccess must block on lockAuthority while DENY write is in flight");
            writer.commit();

            AccessDecision afterDeny = readerFuture.get(10, TimeUnit.SECONDS);
            assertFalse(afterDeny.allowed());
            assertEquals(AccessDenialCode.EXPLICIT_DENY, afterDeny.denialCode());
        } finally {
            pool.shutdownNow();
        }

        // Owner with INSTITUTION DENY is also denied with EXPLICIT_DENY.
        try (Connection conn = AccessTestSupport.openConnection()) {
            conn.setAutoCommit(false);
            access.issueRoleGrant(conn, new RoleGrantSpec(
                    run, UUID.randomUUID(), caseOwnerPerson, "AML_INVESTIGATOR", "READ_CASE",
                    "AML_INVESTIGATION", AccessPolicy.POLICY_ORG_1, GrantEffect.DENY, ScopeKind.INSTITUTION,
                    null, null, null, null, null, false, null,
                    T0, T0.plusSeconds(86400), owner, rev, UUID.randomUUID(), null));
            conn.commit();

            AccessDecision ownerDenied = access.authorizeCaseAccess(conn, run, caseOwnerActor, caseId,
                    "READ_CASE", "AML_INVESTIGATION", AccessPolicy.POLICY_ORG_1, T0.plusSeconds(180), UUID.randomUUID());
            assertFalse(ownerDenied.allowed());
            assertEquals(AccessDenialCode.EXPLICIT_DENY, ownerDenied.denialCode());
            conn.rollback();
        }
    }

    @Test
    void crossRunAndUnknownRevokerReturnsAuditedAccessDeniedWithNullActor() throws Exception {
        AccessService access = new AccessService(AccessTestSupport.connectionSupplier());
        OrganizationService org = access.organization();

        try (Connection conn = AccessTestSupport.openConnection()) {
            conn.setAutoCommit(false);
            UUID runA = AccessTestSupport.createRun(conn, "f3-rev-a");
            UUID runB = AccessTestSupport.createRun(conn, "f3-rev-b");

            UUID branchA = org.createBranch(conn, runA, UUID.randomUUID(), "BR-RA", "Cairo", null, "ACTIVE");
            UUID companyA = org.createCompany(conn, runA, UUID.randomUUID(), "CR-RA", "Rev Corp", "ACTIVE");
            UUID ownerA = org.createPerson(conn, runA, UUID.randomUUID(), "Owner A", "ACTIVE", "ra-own");
            UUID revA = org.createPerson(conn, runA, UUID.randomUUID(), "Rev A", "ACTIVE", "ra-rev");
            UUID staffA = org.createPerson(conn, runA, UUID.randomUUID(), "Staff A", "ACTIVE", "ra-stf");
            UUID grantId = access.issueRoleGrant(conn, new RoleGrantSpec(
                    runA, UUID.randomUUID(), staffA, "TELLER", "OPERATE_TILL", "BRANCH_OPS",
                    AccessPolicy.POLICY_ORG_1, GrantEffect.ALLOW, ScopeKind.BRANCH,
                    branchA, null, null, 100_000L, null, false, null,
                    T0, T_END, ownerA, revA, UUID.randomUUID(), null)).id();
            UUID mandateId = access.issueMandate(conn, new MandateSpec(
                    runA, UUID.randomUUID(), companyA, staffA, UUID.randomUUID(), Book.CONV,
                    "APPROVE_PAYROLL", AccessPolicy.POLICY_ORG_1, 1L, 300_000L, 1, 1_000_000L,
                    T0, T_END, revA, UUID.randomUUID())).id();

            UUID personB = org.createPerson(conn, runB, UUID.randomUUID(), "Person B", "ACTIVE", "rb-p");
            UUID actorB = org.createActor(conn, runB, UUID.randomUUID(), "sub-rb-p", personB, ActorKind.HUMAN, "ACTIVE");
            conn.commit();

            // Test cross-run actor, unknown random UUID, and null revoker on BOTH revokeRoleGrant and revokeMandate.
            List<UUID> invalidRevokers = new ArrayList<>();
            invalidRevokers.add(actorB);
            invalidRevokers.add(UUID.randomUUID());
            invalidRevokers.add(null);

            for (UUID badRevoker : invalidRevokers) {
                UUID grantCorr = UUID.randomUUID();
                AccessDeniedException gEx = assertThrows(AccessDeniedException.class, () ->
                        access.revokeRoleGrant(conn, runA, grantId, badRevoker, T0.plusSeconds(60), grantCorr));
                assertEquals(AccessDenialCode.ACTOR_NOT_FOUND, gEx.code());
                conn.rollback();

                List<AuditEventRecord> gAudits = access.audit().listByCorrelation(conn, runA, grantCorr);
                assertEquals(1, gAudits.size(), "Expected autonomous denial audit for revokeRoleGrant");
                assertEquals("DENY", gAudits.get(0).outcome());
                assertEquals("ACTOR_NOT_FOUND", gAudits.get(0).reasonCode());
                assertNull(gAudits.get(0).actorId(), "Audit actor must be null for cross-run/unknown revoker");
                assertNull(gAudits.get(0).personId(), "Audit person must be null for cross-run/unknown revoker");
                assertNotNull(gAudits.get(0).subjectRef());

                UUID mandateCorr = UUID.randomUUID();
                AccessDeniedException mEx = assertThrows(AccessDeniedException.class, () ->
                        access.revokeMandate(conn, runA, mandateId, badRevoker, T0.plusSeconds(60), mandateCorr));
                assertEquals(AccessDenialCode.ACTOR_NOT_FOUND, mEx.code());
                conn.rollback();

                List<AuditEventRecord> mAudits = access.audit().listByCorrelation(conn, runA, mandateCorr);
                assertEquals(1, mAudits.size(), "Expected autonomous denial audit for revokeMandate");
                assertEquals("DENY", mAudits.get(0).outcome());
                assertEquals("ACTOR_NOT_FOUND", mAudits.get(0).reasonCode());
                assertNull(mAudits.get(0).actorId(), "Audit actor must be null for cross-run/unknown revoker");
                assertNull(mAudits.get(0).personId(), "Audit person must be null for cross-run/unknown revoker");
            }

            // Target grant and mandate remain unrevoked.
            assertNull(access.findRoleGrant(conn, runA, grantId).orElseThrow().revoked());
            assertNull(access.findMandate(conn, runA, mandateId).orElseThrow().revoked());
        }
    }

    @Test
    void validatesActiveIssuerReviewerAndGranteeOnGrantsDelegationsAndMandates() throws Exception {
        AccessService access = new AccessService(AccessTestSupport.connectionSupplier());
        OrganizationService org = access.organization();

        try (Connection conn = AccessTestSupport.openConnection()) {
            conn.setAutoCommit(false);
            UUID run = AccessTestSupport.createRun(conn, "f3-active-parties");
            UUID otherRun = AccessTestSupport.createRun(conn, "f3-active-parties-other");

            UUID branch = org.createBranch(conn, run, UUID.randomUUID(), "BR-ACT", "Cairo", null, "ACTIVE");
            UUID company = org.createCompany(conn, run, UUID.randomUUID(), "CR-ACT", "Active Corp", "ACTIVE");
            UUID committee = org.createCommittee(conn, run, UUID.randomUUID(), "AUDIT-ACT", "ORG-1", 3);

            UUID activeOwner = org.createPerson(conn, run, UUID.randomUUID(), "Active Owner", "ACTIVE", "act-own");
            UUID activeRev = org.createPerson(conn, run, UUID.randomUUID(), "Active Rev", "ACTIVE", "act-rev");
            UUID activeStaff = org.createPerson(conn, run, UUID.randomUUID(), "Active Staff", "ACTIVE", "act-stf");
            UUID suspendedPerson = org.createPerson(conn, run, UUID.randomUUID(), "Suspended", "SUSPENDED", "act-sus");
            UUID departedPerson = org.createPerson(conn, run, UUID.randomUUID(), "Departed", "DEPARTED", "act-dep");
            UUID crossRunPerson = org.createPerson(conn, otherRun, UUID.randomUUID(), "Other Run", "ACTIVE", "act-oth");

            UUID parentGrant = access.issueRoleGrant(conn, new RoleGrantSpec(
                    run, UUID.randomUUID(), activeStaff, "BRANCH_MANAGER", "OPERATE_TILL", "BRANCH_OPS",
                    AccessPolicy.POLICY_ORG_1, GrantEffect.ALLOW, ScopeKind.BRANCH,
                    branch, null, null, 200_000L, null, true, 100_000L,
                    T0, T_END, activeOwner, activeRev, UUID.randomUUID(), null)).id();
            conn.commit();

            // 1. Inactive grantee, issuer, reviewer on issueRoleGrant -> PERSON_INACTIVE + autonomous DENY.
            for (UUID[] trio : List.of(
                    new UUID[]{suspendedPerson, activeOwner, activeRev},
                    new UUID[]{departedPerson, activeOwner, activeRev},
                    new UUID[]{activeStaff, suspendedPerson, activeRev},
                    new UUID[]{activeStaff, departedPerson, activeRev},
                    new UUID[]{activeStaff, activeOwner, suspendedPerson},
                    new UUID[]{activeStaff, activeOwner, departedPerson},
                    new UUID[]{crossRunPerson, activeOwner, activeRev},
                    new UUID[]{activeStaff, crossRunPerson, activeRev},
                    new UUID[]{activeStaff, activeOwner, crossRunPerson}
            )) {
                UUID corr = UUID.randomUUID();
                AccessDeniedException ex = assertThrows(AccessDeniedException.class, () ->
                        access.issueRoleGrant(conn, new RoleGrantSpec(
                                run, UUID.randomUUID(), trio[0], "TELLER", "OPERATE_TILL", "BRANCH_OPS",
                                AccessPolicy.POLICY_ORG_1, GrantEffect.ALLOW, ScopeKind.BRANCH,
                                branch, null, null, 50_000L, null, false, null,
                                T0, T_END, trio[1], trio[2], corr, null)));
                assertEquals(AccessDenialCode.PERSON_INACTIVE, ex.code());
                conn.rollback();
                List<AuditEventRecord> audits = access.audit().listByCorrelation(conn, run, corr);
                assertEquals(1, audits.size());
                assertEquals("DENY", audits.get(0).outcome());
                assertEquals("PERSON_INACTIVE", audits.get(0).reasonCode());
            }

            // 2. Inactive grantee or reviewer on delegateRoleGrant -> PERSON_INACTIVE.
            assertEquals(AccessDenialCode.PERSON_INACTIVE, assertThrows(AccessDeniedException.class, () ->
                    access.delegateRoleGrant(conn, parentGrant, new RoleGrantSpec(
                            run, UUID.randomUUID(), suspendedPerson, "TELLER", "OPERATE_TILL", "BRANCH_OPS",
                            AccessPolicy.POLICY_ORG_1, GrantEffect.ALLOW, ScopeKind.BRANCH,
                            branch, null, null, 50_000L, null, false, null,
                            T0, T_END, activeStaff, activeRev, UUID.randomUUID(), null))).code());
            conn.rollback();

            assertEquals(AccessDenialCode.PERSON_INACTIVE, assertThrows(AccessDeniedException.class, () ->
                    access.delegateRoleGrant(conn, parentGrant, new RoleGrantSpec(
                            run, UUID.randomUUID(), activeOwner, "TELLER", "OPERATE_TILL", "BRANCH_OPS",
                            AccessPolicy.POLICY_ORG_1, GrantEffect.ALLOW, ScopeKind.BRANCH,
                            branch, null, null, 50_000L, null, false, null,
                            T0, T_END, activeStaff, departedPerson, UUID.randomUUID(), null))).code());
            conn.rollback();

            // 3. Inactive or cross-run signatory / verifier on issueMandate -> PERSON_INACTIVE + autonomous DENY.
            for (UUID[] pair : List.of(
                    new UUID[]{suspendedPerson, activeRev},
                    new UUID[]{departedPerson, activeRev},
                    new UUID[]{activeStaff, suspendedPerson},
                    new UUID[]{activeStaff, departedPerson},
                    new UUID[]{crossRunPerson, activeRev},
                    new UUID[]{activeStaff, crossRunPerson}
            )) {
                UUID corr = UUID.randomUUID();
                AccessDeniedException ex = assertThrows(AccessDeniedException.class, () ->
                        access.issueMandate(conn, new MandateSpec(
                                run, UUID.randomUUID(), company, pair[0], UUID.randomUUID(), Book.CONV,
                                "APPROVE_PAYROLL", AccessPolicy.POLICY_ORG_1, 1L, 300_000L, 1, 1_000_000L,
                                T0, T_END, pair[1], corr)));
                assertEquals(AccessDenialCode.PERSON_INACTIVE, ex.code());
                conn.rollback();
                List<AuditEventRecord> audits = access.audit().listByCorrelation(conn, run, corr);
                assertEquals(1, audits.size());
                assertEquals("DENY", audits.get(0).outcome());
                assertEquals("PERSON_INACTIVE", audits.get(0).reasonCode());
            }

            // 4. Inactive person on addMembership -> PERSON_INACTIVE.
            assertEquals(AccessDenialCode.PERSON_INACTIVE, assertThrows(AccessDeniedException.class, () ->
                    org.addMembership(conn, run, UUID.randomUUID(), committee, suspendedPerson, "NON_EXECUTIVE_DIRECTOR",
                            LocalDate.of(2026, 3, 1), LocalDate.of(2026, 12, 31))).code());
            conn.rollback();
        }
    }
}
