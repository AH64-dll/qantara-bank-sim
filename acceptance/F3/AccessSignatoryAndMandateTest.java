package bank.access;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import bank.contracts.IdentityScope;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

/**
 * Verifies F3 and D1 signatory mandates, cross-login self-approval and duplicate-approval checks,
 * tiered quorum (300,000 vs 300,001 piastres), book/time boundaries, stale revisions,
 * and concurrent 600,000 piastres daily-cap contention against a 1,000,000 piastres cap.
 */
final class AccessSignatoryAndMandateTest {

    private static final Instant T0 = Instant.parse("2026-03-01T08:00:00Z");
    private static final Instant T_END = Instant.parse("2026-03-31T23:59:59Z");
    private static final Instant DAY_START = Instant.parse("2026-03-01T00:00:00Z");

    @Test
    void enforcesMandatesQuorumBoundariesCrossLoginSelfApprovalAndDuplicateApprovals() throws Exception {
        AccessService access = new AccessService(AccessTestSupport.connectionSupplier());
        OrganizationService org = access.organization();

        try (Connection conn = AccessTestSupport.openConnection()) {
            conn.setAutoCommit(false);
            UUID run = AccessTestSupport.createRun(conn, "f3-mandates");
            UUID company = org.createCompany(conn, run, UUID.randomUUID(), "CR-CORP-1", "Nile Textiles", "ACTIVE");
            UUID corpAccount = UUID.randomUUID(); // D1 deferred reference

            UUID preparer = org.createPerson(conn, run, UUID.randomUUID(), "Preparer", "ACTIVE", "prep-1");
            UUID sig1 = org.createPerson(conn, run, UUID.randomUUID(), "Signatory 1", "ACTIVE", "sig-1");
            UUID sig2 = org.createPerson(conn, run, UUID.randomUUID(), "Signatory 2", "ACTIVE", "sig-2");
            UUID verifier = org.createPerson(conn, run, UUID.randomUUID(), "ID Reviewer", "ACTIVE", "ver-1");

            // Two logins for preparer and two logins for sig1!
            UUID prepLogin1 = org.createActor(conn, run, UUID.randomUUID(), "sub-prep-login-1", preparer, ActorKind.HUMAN, "ACTIVE");
            UUID prepLogin2 = org.createActor(conn, run, UUID.randomUUID(), "sub-prep-login-2", preparer, ActorKind.HUMAN, "ACTIVE");
            UUID sig1Login1 = org.createActor(conn, run, UUID.randomUUID(), "sub-sig1-login-1", sig1, ActorKind.HUMAN, "ACTIVE");
            UUID sig1Login2 = org.createActor(conn, run, UUID.randomUUID(), "sub-sig1-login-2", sig1, ActorKind.HUMAN, "ACTIVE");
            UUID sig2Login1 = org.createActor(conn, run, UUID.randomUUID(), "sub-sig2-login-1", sig2, ActorKind.HUMAN, "ACTIVE");

            // Both preparer logins resolve to the exact same personId and contract IdentityScope principal.
            ScopedPrincipal p1 = access.authenticateSubject(conn, run, "sub-prep-login-1", "s1", T0, UUID.randomUUID());
            ScopedPrincipal p2 = access.authenticateSubject(conn, run, "sub-prep-login-2", "s2", T0, UUID.randomUUID());
            assertEquals(preparer, p1.personId());
            assertEquals(preparer, p2.personId());
            IdentityScope scope1 = p1.toContractScope();
            IdentityScope scope2 = p2.toContractScope();
            assertEquals(scope1.principalId(), scope2.principalId());
            assertFalse(scope1.actorId().equals(scope2.actorId()));

            UUID verifierLogin = org.createActor(conn, run, UUID.randomUUID(), "sub-ver", verifier, ActorKind.HUMAN, "ACTIVE");
            for (UUID person : List.of(sig1, sig2)) {
                access.issueRoleGrant(conn, new RoleGrantSpec(run, UUID.randomUUID(), person,
                        "COMPANY_SIGNATORY", "APPROVE_PAYROLL", "CORPORATE_PAYMENTS", AccessPolicy.POLICY_ORG_1,
                        GrantEffect.ALLOW, ScopeKind.ACCOUNT, null, Book.CONV, corpAccount, 1_000_000L, null,
                        false, null, T0, T_END, preparer, verifier, UUID.randomUUID(), null));
            }
            // Issue fictional ORGANIZATION.md mandate:
            // - Tier 1: 1..300,000 piastres -> quorum 1, daily cap 1,000,000, book CONV.
            // - Tier 2: 300,001..1,000,000 piastres -> quorum 2, daily cap 1,000,000, book CONV.
            // Preparer also has a mandate to prove self-approval is STILL blocked even if mandated!
            access.issueMandate(conn, new MandateSpec(
                    run, UUID.randomUUID(), company, preparer, corpAccount, Book.CONV,
                    "APPROVE_PAYROLL", AccessPolicy.POLICY_ORG_1, 1L, 300_000L, 1, 1_000_000L,
                    T0, T_END, verifier, UUID.randomUUID()));
            UUID sig1Tier1 = access.issueMandate(conn, new MandateSpec(
                    run, UUID.randomUUID(), company, sig1, corpAccount, Book.CONV,
                    "APPROVE_PAYROLL", AccessPolicy.POLICY_ORG_1, 1L, 300_000L, 1, 1_000_000L,
                    T0, T_END, verifier, UUID.randomUUID())).id();
            UUID tierTwo = access.issueMandate(conn, new MandateSpec(
                    run, UUID.randomUUID(), company, sig1, corpAccount, Book.CONV,
                    "APPROVE_PAYROLL", AccessPolicy.POLICY_ORG_1, 300_001L, 1_000_000L, 2, 1_000_000L,
                    T0, T_END, verifier, UUID.randomUUID())).id();
            access.issueMandate(conn, new MandateSpec(
                    run, UUID.randomUUID(), company, sig2, corpAccount, Book.CONV,
                    "APPROVE_PAYROLL", AccessPolicy.POLICY_ORG_1, 300_001L, 1_000_000L, 2, 1_000_000L,
                    T0, T_END, verifier, UUID.randomUUID()));
            conn.commit();

            // 1. Deny second login of preparer (SELF_APPROVAL).
            UUID pay300k = UUID.randomUUID();
            UUID pay300kRev1 = UUID.randomUUID();
            AccessDeniedException selfEx = assertThrows(AccessDeniedException.class, () ->
                    access.recordApproval(conn, new ApprovalCommand(
                            run, prepLogin2, pay300k, pay300kRev1, 1, 1, preparer, company, corpAccount,
                            Book.CONV, "APPROVE_PAYROLL", "CORPORATE_PAYMENTS", AccessPolicy.POLICY_ORG_1,
                            300_000L, ApprovalDecision.APPROVE, T0.plusSeconds(60), DAY_START, UUID.randomUUID())));
            assertEquals(AccessDenialCode.SELF_APPROVAL, selfEx.code());
            conn.rollback();

            // 2. Deny wrong book (ISL instead of CONV -> BOOK_MISMATCH).
            AccessDeniedException bookEx = assertThrows(AccessDeniedException.class, () ->
                    access.recordApproval(conn, new ApprovalCommand(
                            run, sig1Login1, pay300k, pay300kRev1, 1, 1, preparer, company, corpAccount,
                            Book.ISL, "APPROVE_PAYROLL", "CORPORATE_PAYMENTS", AccessPolicy.POLICY_ORG_1,
                            300_000L, ApprovalDecision.APPROVE, T0.plusSeconds(60), DAY_START, UUID.randomUUID())));
            assertEquals(AccessDenialCode.BOOK_MISMATCH, bookEx.code());
            conn.rollback();

            // 3. Deny stale revision (STALE_REVISION).
            AccessDeniedException staleEx = assertThrows(AccessDeniedException.class, () ->
                    access.recordApproval(conn, new ApprovalCommand(
                            run, sig1Login1, pay300k, pay300kRev1, 1, 2, preparer, company, corpAccount,
                            Book.CONV, "APPROVE_PAYROLL", "CORPORATE_PAYMENTS", AccessPolicy.POLICY_ORG_1,
                            300_000L, ApprovalDecision.APPROVE, T0.plusSeconds(60), DAY_START, UUID.randomUUID())));
            assertEquals(AccessDenialCode.STALE_REVISION, staleEx.code());
            conn.rollback();

            // 4. Deny expired mandate at boundary (decidedAt == until -> MANDATE_EXPIRED) and before effective.
            AccessDeniedException beforeEx = assertThrows(AccessDeniedException.class, () ->
                    access.recordApproval(conn, new ApprovalCommand(
                            run, sig1Login1, pay300k, pay300kRev1, 1, 1, preparer, company, corpAccount,
                            Book.CONV, "APPROVE_PAYROLL", "CORPORATE_PAYMENTS", AccessPolicy.POLICY_ORG_1,
                            300_000L, ApprovalDecision.APPROVE, T0.minusSeconds(1), DAY_START, UUID.randomUUID())));
            assertEquals(AccessDenialCode.MANDATE_EXPIRED, beforeEx.code());
            conn.rollback();

            AccessDeniedException expiredEx = assertThrows(AccessDeniedException.class, () ->
                    access.recordApproval(conn, new ApprovalCommand(
                            run, sig1Login1, pay300k, pay300kRev1, 1, 1, preparer, company, corpAccount,
                            Book.CONV, "APPROVE_PAYROLL", "CORPORATE_PAYMENTS", AccessPolicy.POLICY_ORG_1,
                            300_000L, ApprovalDecision.APPROVE, T_END, DAY_START, UUID.randomUUID())));
            assertEquals(AccessDenialCode.MANDATE_EXPIRED, expiredEx.code());
            conn.rollback();

            // 5. Accept 300,000 piastres payroll with ONE independent signatory (sig1).
            ApprovalOutcome out300k = access.recordApproval(conn, new ApprovalCommand(
                    run, sig1Login1, pay300k, pay300kRev1, 1, 1, preparer, company, corpAccount,
                    Book.CONV, "APPROVE_PAYROLL", "CORPORATE_PAYMENTS", AccessPolicy.POLICY_ORG_1,
                    300_000L, ApprovalDecision.APPROVE, T0.plusSeconds(120), DAY_START, UUID.randomUUID()));
            conn.commit();
            assertTrue(out300k.quorumMet());
            assertEquals(1, out300k.approvalsCount());
            assertEquals(1, out300k.requiredQuorum());
            assertTrue(out300k.dailyCapConsumed());

            // 6. For 300,001 piastres: require TWO distinct approvers and reject same person under second login!
            UUID pay300k1 = UUID.randomUUID();
            UUID pay300k1Rev1 = UUID.randomUUID();
            ApprovalOutcome firstSig = access.recordApproval(conn, new ApprovalCommand(
                    run, sig1Login1, pay300k1, pay300k1Rev1, 1, 1, preparer, company, corpAccount,
                    Book.CONV, "APPROVE_PAYROLL", "CORPORATE_PAYMENTS", AccessPolicy.POLICY_ORG_1,
                    300_001L, ApprovalDecision.APPROVE, T0.plusSeconds(180), DAY_START, UUID.randomUUID()));
            conn.commit();
            assertFalse(firstSig.quorumMet());
            assertEquals(1, firstSig.approvalsCount());
            assertEquals(2, firstSig.requiredQuorum());
            assertFalse(firstSig.dailyCapConsumed());

            // sig1 attempts second approval under sig1Login2 -> DUPLICATE_APPROVAL!
            AccessDeniedException dupEx = assertThrows(AccessDeniedException.class, () ->
                    access.recordApproval(conn, new ApprovalCommand(
                            run, sig1Login2, pay300k1, pay300k1Rev1, 1, 1, preparer, company, corpAccount,
                            Book.CONV, "APPROVE_PAYROLL", "CORPORATE_PAYMENTS", AccessPolicy.POLICY_ORG_1,
                            300_001L, ApprovalDecision.APPROVE, T0.plusSeconds(185), DAY_START, UUID.randomUUID())));
            assertEquals(AccessDenialCode.DUPLICATE_APPROVAL, dupEx.code());
            conn.rollback();

            // sig2 (distinct person) approves -> quorum met (2/2)!
            ApprovalOutcome secondSig = access.recordApproval(conn, new ApprovalCommand(
                    run, sig2Login1, pay300k1, pay300k1Rev1, 1, 1, preparer, company, corpAccount,
                    Book.CONV, "APPROVE_PAYROLL", "CORPORATE_PAYMENTS", AccessPolicy.POLICY_ORG_1,
                    300_001L, ApprovalDecision.APPROVE, T0.plusSeconds(190), DAY_START, UUID.randomUUID()));
            conn.commit();
            assertTrue(secondSig.quorumMet());
            assertEquals(2, secondSig.approvalsCount());
            assertEquals(2, secondSig.requiredQuorum());
            assertTrue(secondSig.dailyCapConsumed());

            UUID pending = UUID.randomUUID(), revision = UUID.randomUUID();
            var partial = access.recordApproval(conn, new ApprovalCommand(
                    run, sig1Login1, pending, revision, 1, 1, preparer, company, corpAccount,
                    Book.CONV, "APPROVE_PAYROLL", "CORPORATE_PAYMENTS", AccessPolicy.POLICY_ORG_1,
                    300_001L, ApprovalDecision.APPROVE, T0.plusSeconds(191), DAY_START, UUID.randomUUID()));
            assertFalse(partial.quorumMet());
            conn.commit();
            var altered = assertThrows(AccessDeniedException.class, () ->
                    access.recordApproval(conn, new ApprovalCommand(
                            run, sig2Login1, pending, revision, 1, 1, preparer, company, corpAccount,
                            Book.CONV, "APPROVE_PAYROLL", "CORPORATE_PAYMENTS", AccessPolicy.POLICY_ORG_1,
                            300_002L, ApprovalDecision.APPROVE, T0.plusSeconds(192), DAY_START, UUID.randomUUID())));
            assertEquals(AccessDenialCode.STALE_REVISION, altered.code());
            conn.rollback();
            access.revokeMandate(conn, run, tierTwo, verifierLogin, T0.plusSeconds(193), UUID.randomUUID());
            conn.commit();
            var remaining = access.recordApproval(conn, new ApprovalCommand(
                    run, sig2Login1, pending, revision, 1, 1, preparer, company, corpAccount,
                    Book.CONV, "APPROVE_PAYROLL", "CORPORATE_PAYMENTS", AccessPolicy.POLICY_ORG_1,
                    300_001L, ApprovalDecision.APPROVE, T0.plusSeconds(194), DAY_START, UUID.randomUUID()));
            assertFalse(remaining.quorumMet());
            assertFalse(remaining.dailyCapConsumed());
            assertEquals(1, remaining.approvalsCount());
            conn.commit();

            // 7. Revoke sig1Tier1 mandate -> subsequent approval under that tier is DENIED (MANDATE_REVOKED).
            assertThrows(AccessDeniedException.class, () ->
                    access.revokeMandate(conn, run, sig1Tier1, prepLogin1, T0.plusSeconds(199), UUID.randomUUID()));
            conn.rollback();
            access.revokeMandate(conn, run, sig1Tier1, verifierLogin, T0.plusSeconds(200), UUID.randomUUID());
            conn.commit();

            AccessDeniedException revEx = assertThrows(AccessDeniedException.class, () ->
                    access.recordApproval(conn, new ApprovalCommand(
                            run, sig1Login1, UUID.randomUUID(), UUID.randomUUID(), 1, 1, preparer, company, corpAccount,
                            Book.CONV, "APPROVE_PAYROLL", "CORPORATE_PAYMENTS", AccessPolicy.POLICY_ORG_1,
                            100_000L, ApprovalDecision.APPROVE, T0.plusSeconds(195), DAY_START, UUID.randomUUID())));
            assertEquals(AccessDenialCode.MANDATE_REVOKED, revEx.code());
            conn.rollback();
        }
    }

    @Test
    void concurrentDailyCapRaceAllowsAtMostOne600kInstructionAgainstOneMillionCap() throws Exception {
        AccessService access = new AccessService(AccessTestSupport.connectionSupplier());
        OrganizationService org = access.organization();

        UUID run;
        UUID company;
        UUID corpAccount = UUID.randomUUID();
        UUID preparer;
        UUID sig1Actor, sig2Actor, sig3Actor;
        Instant freshDay = Instant.parse("2026-03-02T00:00:00Z");
        Instant decidedAt = Instant.parse("2026-03-02T09:00:00Z");

        try (Connection setup = AccessTestSupport.openConnection()) {
            setup.setAutoCommit(false);
            run = AccessTestSupport.createRun(setup, "f3-cap-race");
            company = org.createCompany(setup, run, UUID.randomUUID(), "CR-RACE", "Race Corp", "ACTIVE");
            preparer = org.createPerson(setup, run, UUID.randomUUID(), "Maker", "ACTIVE", "race-maker");
            UUID sig1 = org.createPerson(setup, run, UUID.randomUUID(), "Approver", "ACTIVE", "race-sig");
            UUID verifier = org.createPerson(setup, run, UUID.randomUUID(), "Verifier", "ACTIVE", "race-ver");
            sig1Actor = org.createActor(setup, run, UUID.randomUUID(), "sub-race-sig", sig1, ActorKind.HUMAN, "ACTIVE");

            UUID sig2 = org.createPerson(setup, run, UUID.randomUUID(), "Second", "ACTIVE", "race-sig-2");
            sig2Actor = org.createActor(setup, run, UUID.randomUUID(), "race-login-2", sig2, ActorKind.HUMAN, "ACTIVE");
            UUID sig3 = org.createPerson(setup, run, UUID.randomUUID(), "Third", "ACTIVE", "race-sig-3");
            sig3Actor = org.createActor(setup, run, UUID.randomUUID(), "race-login-3", sig3, ActorKind.HUMAN, "ACTIVE");
            for (UUID person : List.of(sig1, sig2, sig3)) {
                access.issueRoleGrant(setup, new RoleGrantSpec(run, UUID.randomUUID(), person,
                        "COMPANY_SIGNATORY", "APPROVE_TRANSFER", "CORPORATE_PAYMENTS", AccessPolicy.POLICY_ORG_1,
                        GrantEffect.ALLOW, ScopeKind.ACCOUNT, null, Book.CONV, corpAccount, 700_000L, 900_000L,
                        false, null, freshDay, T_END, preparer, verifier, UUID.randomUUID(), null));
                access.issueMandate(setup, new MandateSpec(
                    run, UUID.randomUUID(), company, person, corpAccount, Book.CONV,
                    "APPROVE_TRANSFER", AccessPolicy.POLICY_ORG_1, 300_001L, 700_000L, 2, 1_000_000L,
                    freshDay, freshDay.plusSeconds(86400 * 30L), verifier, UUID.randomUUID()));
            }
            setup.commit();
        }

        // Race two 600,000-piastre instructions simultaneously against the 1,000,000 daily cap.
        // Two simultaneous decisions on a single revision must complete
        // quorum exactly once. Use a separate Cairo day for the cap race.
        UUID sharedInstruction = UUID.randomUUID(), sharedRevision = UUID.randomUUID();
        Instant tomorrow = decidedAt.plusSeconds(86400);
        var start = new CyclicBarrier(2);
        try (var threads = Executors.newFixedThreadPool(2)) {
            List<Future<ApprovalOutcome>> results = new ArrayList<>();
            for (UUID actor : List.of(sig1Actor, sig2Actor)) {
                results.add(threads.submit(() -> {
                    try (Connection tx = AccessTestSupport.openConnection()) {
                        tx.setAutoCommit(false);
                        start.await(15, java.util.concurrent.TimeUnit.SECONDS);
                        var result = access.recordApproval(tx, new ApprovalCommand(
                                run, actor, sharedInstruction, sharedRevision, 1, 1, preparer, company, corpAccount,
                                Book.CONV, "APPROVE_TRANSFER", "CORPORATE_PAYMENTS", AccessPolicy.POLICY_ORG_1,
                                600_000L, ApprovalDecision.APPROVE, tomorrow, freshDay.plusSeconds(86400), UUID.randomUUID()));
                        tx.commit();
                        return result;
                    }
                }));
            }
            var left = results.get(0).get();
            var right = results.get(1).get();
            assertTrue(left.quorumMet() != right.quorumMet());
            assertEquals(3, left.approvalsCount() + right.approvalsCount());
        }
        try (Connection tx = AccessTestSupport.openConnection()) {
            tx.setAutoCommit(false);
            var terminal = assertThrows(AccessDeniedException.class, () ->
                    access.recordApproval(tx, new ApprovalCommand(
                            run, sig3Actor, sharedInstruction, sharedRevision, 1, 1, preparer, company, corpAccount,
                            Book.CONV, "APPROVE_TRANSFER", "CORPORATE_PAYMENTS", AccessPolicy.POLICY_ORG_1,
                            600_000L, ApprovalDecision.APPROVE, tomorrow, freshDay.plusSeconds(86400), UUID.randomUUID())));
            assertEquals(AccessDenialCode.STALE_REVISION, terminal.code());
            tx.rollback();
            var exhausted = access.authorize(tx, AccessRequest.of(run, sig1Actor,
                    "APPROVE_TRANSFER", "CORPORATE_PAYMENTS", AccessPolicy.POLICY_ORG_1,
                    "ACCOUNT", corpAccount, null, Book.CONV, 300_001L, tomorrow, UUID.randomUUID(), true));
            assertEquals(AccessDenialCode.DAILY_CAP_EXCEEDED, exhausted.denialCode());
            tx.rollback();
        }

        CyclicBarrier barrier = new CyclicBarrier(2);
        List<String> outcomes = Collections.synchronizedList(new ArrayList<>());
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                futures.add(pool.submit(() -> {
                    try (Connection tx = AccessTestSupport.openConnection()) {
                        tx.setAutoCommit(false);
                        UUID instruction = UUID.randomUUID(), revision = UUID.randomUUID();
                        ApprovalOutcome first = access.recordApproval(tx, new ApprovalCommand(
                                run, sig2Actor, instruction, revision, 1, 1,
                                preparer, company, corpAccount, Book.CONV,
                                "APPROVE_TRANSFER", "CORPORATE_PAYMENTS", AccessPolicy.POLICY_ORG_1,
                                600_000L, ApprovalDecision.APPROVE, decidedAt, freshDay, UUID.randomUUID()));
                        assertFalse(first.quorumMet());
                        tx.commit();
                        barrier.await(15, java.util.concurrent.TimeUnit.SECONDS);
                        ApprovalCommand cmd = new ApprovalCommand(
                                run, sig1Actor, instruction, revision, 1, 1,
                                preparer, company, corpAccount, Book.CONV,
                                "APPROVE_TRANSFER", "CORPORATE_PAYMENTS", AccessPolicy.POLICY_ORG_1,
                                600_000L, ApprovalDecision.APPROVE, decidedAt, freshDay, UUID.randomUUID());
                        try {
                            ApprovalOutcome out = access.recordApproval(tx, cmd);
                            tx.commit();
                            assertTrue(out.dailyCapConsumed());
                            outcomes.add("COMMITTED");
                        } catch (AccessDeniedException denied) {
                            tx.rollback();
                            outcomes.add("DENIED:" + denied.code().name());
                        }
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }));
            }
            for (Future<?> f : futures) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }

        long committed = outcomes.stream().filter("COMMITTED"::equals).count();
        long capExceeded = outcomes.stream().filter("DENIED:DAILY_CAP_EXCEEDED"::equals).count();
        assertEquals(1, committed, "Exactly one 600k instruction must commit; outcomes=" + outcomes);
        assertEquals(1, capExceeded, "Exactly one 600k instruction must fail with DAILY_CAP_EXCEEDED; outcomes=" + outcomes);

        // Verify limit_bucket consumed == 600,000 and autonomous denial audit exists.
        try (Connection verify = AccessTestSupport.openConnection()) {
            try (PreparedStatement ps = verify.prepareStatement(
                    "SELECT count(*),min(consumed),max(consumed) FROM controls.limit_bucket WHERE run = ?")) {
                ps.setObject(1, run);
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    assertEquals(6L, rs.getLong(1)); // two days, one account and two signatories per day
                    assertEquals(600_000L, rs.getLong(2));
                    assertEquals(600_000L, rs.getLong(3));
                }
            }
            try (PreparedStatement ps = verify.prepareStatement(
                    "SELECT COUNT(*) FROM controls.audit_event WHERE run = ? AND outcome = 'DENY' AND reason_code = 'DAILY_CAP_EXCEEDED'")) {
                ps.setObject(1, run);
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    assertEquals(2, rs.getInt(1));
                }
            }
        }
    }
}
