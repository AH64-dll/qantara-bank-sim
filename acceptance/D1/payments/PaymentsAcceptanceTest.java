package bank.payments.day;

import static org.junit.jupiter.api.Assertions.*;

import bank.access.AccessDenialCode;
import bank.access.AccessPolicy;
import bank.access.AccessService;
import bank.access.ActorKind;
import bank.access.GrantEffect;
import bank.access.MandateSpec;
import bank.access.OrganizationService;
import bank.access.RoleGrantSpec;
import bank.access.ScopeKind;
import bank.accounting.Book;
import bank.accounting.ChartCatalog;
import bank.accounting.LedgerService;
import bank.accounting.PeriodService;
import bank.accounting.PositionService;
import bank.accounting.TrialBalance;
import bank.contracts.ApprovalRequest;
import bank.contracts.ApprovalResponse;
import bank.contracts.Instruction;
import bank.contracts.Money;
import bank.contracts.PayrollItem;
import bank.contracts.PayrollRequest;
import bank.contracts.PayrollResponse;
import bank.contracts.Position;
import bank.contracts.ReversalRequest;
import bank.contracts.Statement;
import bank.contracts.TransferRequest;
import bank.payments.day.PaymentModels.*;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

/**
 * D1 Payments integration acceptance suite ready for independent QA execution once concurrent
 * Accounts migrations (030/031), Payments migrations (032/033), and deferred upstream FKs (039)
 * are applied to PostgreSQL.
 *
 * <p>Covers: golden payroll fixture (J01 opening, J02 deposit/withdrawal, payroll submit/approve),
 * self-approval denial across logins, stale revision &amp; edit invalidation, tiered quorum &amp; daily cap,
 * physical cash locks &amp; insufficient cash, cash count shortage &amp; no self-review, same-book &amp; cross-book
 * transfers, maker/checker linked reversals, CommandStore replay &amp; revoked re-authorization,
 * clientInstructionId intent deduplication &amp; conflict, simultaneous holds &amp; repeated capture rejection,
 * and EG07 customer/post-closure secrecy.
 */
final class PaymentsAcceptanceTest {

    static final LocalDate DAY_1 = LocalDate.of(2026, 3, 1);
    static final Instant T0 = Instant.parse("2026-03-01T08:00:00Z");
    static final Instant T_END = Instant.parse("2026-03-31T23:59:59Z");
    static final String DIGEST = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    @Test
    void goldenPayrollFixtureCashCountsRetriesAndSecrecy() throws Exception {
        DataSource ds = requireProvisionedDb();
        Env env = seedEnvironment(ds);

        // 1. Open Branch A & B tills and fund Branch B opening cash 5,000 EGP (500,000 piastres) via J01.
        CashUnitView tillA = env.payments.openCashUnit(
                PaymentContext.of(env.run, env.tellerA, T0, "open-a"),
                new OpenCashUnitRequest(env.branchA, CashUnitKind.TILL, "TILL-A1", Book.CONV, env.tellerA));
        CashUnitView tillB = env.payments.openCashUnit(
                PaymentContext.of(env.run, env.tellerB, T0, "open-b"),
                new OpenCashUnitRequest(env.branchB, CashUnitKind.TILL, "TILL-B1", Book.CONV, env.tellerB));

        CashOperationResult openB = env.payments.fundOpeningCash(
                PaymentContext.of(env.run, env.tellerB, T0.plusSeconds(10), "j01-b"),
                new OpeningCashRequest("open-b-001", tillB.id(), new Money("EGP", "500000"), "opening-v1"));
        assertTrue(openB.posted());
        assertEquals(500_000L, openB.cashUnitBalancePiastres());

        // 2. Deposit 10,000 EGP (1,000,000 piastres) at Branch A into "company-a".
        CashOperationResult dep = env.payments.depositCash(
                PaymentContext.of(env.run, env.tellerA, T0.plusSeconds(20), "dep-1"),
                new CashDepositRequest("dep-co-001", tillA.id(), "company-a", new Money("EGP", "1000000")));
        assertEquals(1_000_000L, dep.cashUnitBalancePiastres());
        assertEquals(1_000_000L, dep.accountBookedPiastres());

        // 3. Preparer submits payroll 3,000 EGP -> PENDING_APPROVAL, posted=false, zero ledger impact.
        PayrollRequest payReq = new PayrollRequest("corp-payroll-007", "company-a",
                List.of(new PayrollItem("salary-01", "employee-b", new Money("EGP", "300000"))));
        PayrollResponse submitted = env.payments.submitPayroll(
                PaymentContext.of(env.run, env.preparerLogin1, T0.plusSeconds(30), "pay-sub-1"), payReq);
        assertEquals("PENDING_APPROVAL", submitted.state());
        assertEquals(1L, submitted.revision());
        assertFalse(submitted.posted());
        UUID payrollId = UUID.fromString(submitted.instructionId());

        // Repeat same clientInstructionId under fresh requestKey -> same instruction, no duplicate!
        PayrollResponse repeatSameIntent = env.payments.submitPayroll(
                PaymentContext.of(env.run, env.preparerLogin2, T0.plusSeconds(31), "pay-sub-fresh-key"), payReq);
        assertEquals(submitted.instructionId(), repeatSameIntent.instructionId());

        // Same clientInstructionId with changed payload -> 409 INTENT_CONFLICT.
        PaymentException intentConflict = assertThrows(PaymentException.class, () ->
                env.payments.submitPayroll(
                        PaymentContext.of(env.run, env.preparerLogin1, T0.plusSeconds(32), "pay-sub-conflict"),
                        new PayrollRequest("corp-payroll-007", "company-a",
                                List.of(new PayrollItem("salary-01", "employee-b", new Money("EGP", "300001"))))));
        assertEquals(PaymentErrorCode.INTENT_CONFLICT, intentConflict.code());

        // 4. Reject self-approval via preparer's SECOND login (403 SELF_APPROVAL).
        PaymentException selfApp = assertThrows(PaymentException.class, () ->
                env.payments.approvePayroll(
                        PaymentContext.of(env.run, env.preparerLogin2, T0.plusSeconds(35), "self-app-1"),
                        payrollId, new ApprovalRequest(1L, "APPROVE")));
        assertEquals(PaymentErrorCode.SELF_APPROVAL, selfApp.code());

        // 5. Distinct signatory approves -> POSTED, 1 posting; retry same key replays exact response!
        ApprovalResponse approved = env.payments.approvePayroll(
                PaymentContext.of(env.run, env.sig1Login1, T0.plusSeconds(40), "pay-app-1"),
                payrollId, new ApprovalRequest(1L, "APPROVE"));
        assertEquals("POSTED", approved.state());
        assertTrue(approved.posted());
        assertEquals(1, approved.postingIds().size());

        // Lost-response retry with same key -> identical response, 1 economic effect.
        ApprovalResponse retried = env.payments.approvePayroll(
                PaymentContext.of(env.run, env.sig1Login1, T0.plusSeconds(41), "pay-app-1"),
                payrollId, new ApprovalRequest(1L, "APPROVE"));
        assertEquals(approved, retried);

        // Same key with changed decision -> 409 KEY_REUSED.
        PaymentException keyReused = assertThrows(PaymentException.class, () ->
                env.payments.approvePayroll(
                        PaymentContext.of(env.run, env.sig1Login1, T0.plusSeconds(42), "pay-app-1"),
                        payrollId, new ApprovalRequest(1L, "REJECT")));
        assertEquals(PaymentErrorCode.KEY_REUSED, keyReused.code());

        // Edit after posting rejected (409 ILLEGAL_STATE).
        PaymentException editAfterPost = assertThrows(PaymentException.class, () ->
                env.payments.editPayroll(
                        PaymentContext.of(env.run, env.preparerLogin1, T0.plusSeconds(43), "edit-after-post"),
                        new EditPayrollRequest(payrollId, 1, payReq.items(), "late edit")));
        assertEquals(PaymentErrorCode.ILLEGAL_STATE, editAfterPost.code());

        // Revoke sig1's mandate -> retry with SAME key "pay-app-1" MUST BE DENIED (no cached disclosure!).
        try (Connection conn = ds.getConnection()) {
            conn.setAutoCommit(false);
            env.access.revokeMandate(conn, env.run, env.sig1Tier1Mandate, env.reviewerActor,
                    T0.plusSeconds(44), UUID.randomUUID());
            conn.commit();
        }
        PaymentException revokedRetry = assertThrows(PaymentException.class, () ->
                env.payments.approvePayroll(
                        PaymentContext.of(env.run, env.sig1Login1, T0.plusSeconds(45), "pay-app-1"),
                        payrollId, new ApprovalRequest(1L, "APPROVE")));
        assertEquals(PaymentErrorCode.FORBIDDEN, revokedRetry.code());
        assertEquals(AccessDenialCode.MANDATE_REVOKED, revokedRetry.accessDenialCode().orElseThrow());

        // 6. Employee withdraws 500 EGP (50,000 piastres) at Branch B.
        CashOperationResult wd = env.payments.withdrawCash(
                PaymentContext.of(env.run, env.tellerB, T0.plusSeconds(50), "wd-1"),
                new CashWithdrawalRequest("wd-emp-001", tillB.id(), "employee-b", new Money("EGP", "50000")));
        assertEquals(450_000L, wd.cashUnitBalancePiastres());
        assertEquals(250_000L, wd.accountBookedPiastres());

        // Insufficient physical cash at Branch B (> 450,000) rejected with 422 INSUFFICIENT_CASH.
        PaymentException lowCash = assertThrows(PaymentException.class, () ->
                env.payments.withdrawCash(
                        PaymentContext.of(env.run, env.tellerB, T0.plusSeconds(55), "wd-too-much-cash"),
                        new CashWithdrawalRequest("wd-co-cash", tillB.id(), "company-a", new Money("EGP", "500000"))));
        assertEquals(PaymentErrorCode.INSUFFICIENT_CASH, lowCash.code());

        // 7. Verify Golden Payroll Fixture closing totals (700k, 250k, 1,000k, 450k, 1,850k gross per side).
        Position compPos = env.payments.getAccountPosition(
                PaymentContext.readOnly(env.run, env.preparerLogin1, T0.plusSeconds(60)), "company-a");
        Position empPos = env.payments.getAccountPosition(
                PaymentContext.readOnly(env.run, env.employeeLogin, T0.plusSeconds(60)), "employee-b");
        assertEquals("700000", compPos.booked());
        assertEquals("250000", empPos.booked());
        assertTrue(env.payments.verifyCashUnitBalance(env.run, tillA.id()));
        assertTrue(env.payments.verifyCashUnitBalance(env.run, tillB.id()));

        // Repeatable cursor-paginated statement with fixed upperBound.
        Statement empStmt = env.payments.getAccountEntries(
                PaymentContext.readOnly(env.run, env.employeeLogin, T0.plusSeconds(60)), "employee-b", 0, 1);
        assertEquals(1, empStmt.entries().size());
        assertEquals("2", empStmt.upperBound());
        assertEquals("1", empStmt.nextCursor());

        // EG07: employee cannot read company account position.
        PaymentException otherAcct = assertThrows(PaymentException.class, () ->
                env.payments.getAccountPosition(
                        PaymentContext.readOnly(env.run, env.employeeLogin, T0.plusSeconds(60)), "company-a"));
        assertEquals(PaymentErrorCode.FORBIDDEN, otherAcct.code());

        // Outbox contains committed payment.posted.v1 event for payrollId.
        List<OutboxEventView> outbox = env.payments.listInstructionOutboxEvents(
                PaymentContext.readOnly(env.run, env.preparerLogin1, T0.plusSeconds(60)), payrollId);
        assertTrue(outbox.stream().anyMatch(e -> "payment.posted.v1".equals(e.kind())));

        // Verify trial balance = 1,850,000 per side.
        try (Connection conn = ds.getConnection()) {
            TrialBalance tb = LedgerService.trialBalance(conn, env.run, Book.CONV, DAY_1);
            assertTrue(tb.isBalanced());
            assertEquals(BigInteger.valueOf(1_850_000L), tb.grossDebits());
            assertEquals(BigInteger.valueOf(1_450_000L), tb.byCode("1020").netNormalBalance());
            assertEquals(BigInteger.valueOf(950_000L), tb.byCode("2010").netNormalBalance());
            assertEquals(BigInteger.valueOf(500_000L), tb.byCode("3010").netNormalBalance());
        }

        // 8. Cash count shortage (445,000 vs 450,000 at B): posts nothing, opens variance case, blocks self-review.
        for (LocalDate wrongDate : List.of(DAY_1.minusDays(1), DAY_1.plusDays(1))) {
            PaymentException rejected = assertThrows(PaymentException.class, () -> env.payments.recordCashCount(
                    PaymentContext.of(env.run, env.tellerB, T0.plusSeconds(69), "wrong-" + wrongDate),
                    new CashCountRequest(tillB.id(), wrongDate, 1, 445_000L)));
            assertEquals(PaymentErrorCode.PERIOD_CLOSED, rejected.code());
            assertFalse(env.payments.hasOpenCashVariances(env.run, wrongDate));
        }
        CashCountView shortage;
        try (var stale = ds.getConnection()) {
            stale.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            stale.setAutoCommit(false);
            var earlier = PeriodService.getOpenPeriod(stale, env.run).orElseThrow();
            shortage = env.payments.recordCashCount(
                    PaymentContext.of(env.run, env.tellerB, T0.plusSeconds(70), "count-b-1"),
                    new CashCountRequest(tillB.id(), DAY_1, 1, 445_000L));
            // The earlier snapshot cannot see this count. It must restart instead of rolling.
            var retry = assertThrows(bank.accounting.AccountingException.class, () ->
                    PeriodService.rollDate(stale, env.run, earlier.id(), DAY_1.plusDays(1),
                            T0.plusSeconds(100), env.branchManagerB, UUID.randomUUID()));
            assertInstanceOf(SQLException.class, retry.getCause());
            assertEquals("40001", ((SQLException) retry.getCause()).getSQLState());
            stale.rollback();
        }
        assertEquals(-5_000L, shortage.variancePiastres());
        assertEquals("VARIANCE_OPEN", shortage.status());
        assertNotNull(shortage.discrepancyCaseId());
        assertTrue(env.payments.hasOpenCashVariances(env.run, DAY_1));
        assertTrue(env.payments.verifyCashUnitBalance(env.run, tillB.id())); // ledger unchanged!

        try (var db = ds.getConnection()) {
            db.setAutoCommit(false);
            var open = PeriodService.getOpenPeriod(db, env.run).orElseThrow();
            var blocked = assertThrows(bank.accounting.AccountingException.class, () ->
                    PeriodService.rollDate(db, env.run, open.id(), DAY_1.plusDays(1),
                            T0.plusSeconds(100), env.branchManagerB, UUID.randomUUID()));
            assertInstanceOf(SQLException.class, blocked.getCause());
            assertEquals("55000", ((SQLException) blocked.getCause()).getSQLState());
            assertTrue(blocked.getCause().getMessage().contains("Cash variance requires independent review"));
            db.rollback();
            assertEquals(open.id(), PeriodService.getOpenPeriod(db, env.run).orElseThrow().id());
        }
        PaymentException selfReview = assertThrows(PaymentException.class, () ->
                env.payments.reviewCashCount(
                        PaymentContext.of(env.run, env.tellerB, T0.plusSeconds(75), "rev-self"),
                        new CashCountReviewRequest(shortage.id(), "self check")));
        assertEquals(PaymentErrorCode.SELF_APPROVAL, selfReview.code());

        CashCountView reviewed = env.payments.reviewCashCount(
                PaymentContext.of(env.run, env.branchManagerB, T0.plusSeconds(80), "rev-mgr"),
                new CashCountReviewRequest(shortage.id(), "escalated"));
        assertEquals("REVIEWED", reviewed.status());
        assertFalse(env.payments.hasOpenCashVariances(env.run, DAY_1));
        try (var db = ds.getConnection()) {
            db.setAutoCommit(false);
            var open = PeriodService.getOpenPeriod(db, env.run).orElseThrow();
            PeriodService.rollDate(db, env.run, open.id(), DAY_1.plusDays(1),
                    T0.plusSeconds(100), env.branchManagerB, UUID.randomUUID());
            db.commit();
        }
        assertEquals(shortage.id(), env.payments.recordCashCount(
                PaymentContext.of(env.run, env.tellerB, T0.plusSeconds(101), "count-b-1"),
                new CashCountRequest(tillB.id(), DAY_1, 1, 445_000L)).id());
        assertEquals(PaymentErrorCode.PERIOD_CLOSED, assertThrows(PaymentException.class, () ->
                env.payments.recordCashCount(PaymentContext.of(env.run, env.tellerB,
                        T0.plusSeconds(102), "late-count"), new CashCountRequest(tillB.id(), DAY_1, 2, 445_000L))).code());
        // Attempt numbers restart on each business date for the same till.
        var next = env.payments.recordCashCount(PaymentContext.of(env.run, env.tellerB,
                T0.plusSeconds(86400), "next-count"), new CashCountRequest(tillB.id(), DAY_1.plusDays(1), 1, 445_000L));
        assertNotEquals(shortage.id(), next.id());
        assertTrue(env.payments.hasOpenCashVariances(env.run, DAY_1.plusDays(1)));
        assertFalse(env.payments.hasOpenCashVariances(env.run, DAY_1));
        try (var db = ds.getConnection(); var events = db.prepareStatement("""
                SELECT aggregate_version,kind FROM integration.outbox
                WHERE run=? AND aggregate=? ORDER BY aggregate_version
                """)) {
            events.setObject(1,env.run);
            events.setObject(2,shortage.id());
            try (var rows = events.executeQuery()) {
                assertTrue(rows.next());
                assertEquals(1, rows.getLong(1));
                assertEquals("cash_count.variance.v1", rows.getString(2));
                assertTrue(rows.next());
                assertEquals(2, rows.getLong(1));
                assertEquals("cash_count.reviewed.v1", rows.getString(2));
                assertFalse(rows.next());
            }
            events.setObject(2, next.id());
            try (var rows = events.executeQuery()) {
                assertTrue(rows.next());
                assertEquals(1, rows.getLong(1));
                assertEquals("cash_count.variance.v1", rows.getString(2));
                assertFalse(rows.next());
            }
        }
    }

    @Test
    void revisionEditStaleRevisionCrossBookTransferReversalAndHolds() throws Exception {
        DataSource ds = requireProvisionedDb();
        Env env = seedEnvironment(ds);

        // Fund till A and company-a with 2,000,000 piastres.
        CashUnitView tillA = env.payments.openCashUnit(
                PaymentContext.of(env.run, env.tellerA, T0, "open-a2"),
                new OpenCashUnitRequest(env.branchA, CashUnitKind.TILL, "TILL-A2", Book.CONV, env.tellerA));
        env.payments.depositCash(
                PaymentContext.of(env.run, env.tellerA, T0.plusSeconds(5), "dep-2"),
                new CashDepositRequest("dep-co-2", tillA.id(), "company-a", new Money("EGP", "2000000")));

        // 1. Payroll revision edit invalidates rev 1 approvals & rejects stale revision.
        PayrollResponse sub = env.payments.submitPayroll(
                PaymentContext.of(env.run, env.preparerLogin1, T0.plusSeconds(10), "sub-ed-1"),
                new PayrollRequest("pay-edit-01", "company-a",
                        List.of(new PayrollItem("s1", "employee-b", new Money("EGP", "400000")))));
        UUID payId = UUID.fromString(sub.instructionId());

        // Tier 2 (400,000 > 300,000): 1st signatory approves rev 1 -> still PENDING_APPROVAL (1/2).
        ApprovalResponse partial1 = env.payments.approvePayroll(
                PaymentContext.of(env.run, env.sig1Login1, T0.plusSeconds(15), "app-ed-1"),
                payId, new ApprovalRequest(1L, "APPROVE"));
        assertEquals("PENDING_APPROVAL", partial1.state());
        assertFalse(partial1.posted());

        // Edit to rev 2 (amount 350,000) -> invalidates rev 1 approval!
        PayrollResponse edited = env.payments.editPayroll(
                PaymentContext.of(env.run, env.preparerLogin1, T0.plusSeconds(20), "ed-1"),
                new EditPayrollRequest(payId, 1,
                        List.of(new PayrollItem("s1", "employee-b", new Money("EGP", "350000"))), "adjusted"));
        assertEquals(2L, edited.revision());

        // Approving stale rev 1 rejected (409 STALE_REVISION).
        PaymentException stale = assertThrows(PaymentException.class, () ->
                env.payments.approvePayroll(
                        PaymentContext.of(env.run, env.sig2Login1, T0.plusSeconds(25), "app-stale"),
                        payId, new ApprovalRequest(1L, "APPROVE")));
        assertEquals(PaymentErrorCode.STALE_REVISION, stale.code());

        // Both distinct signatories must now approve rev 2.
        ApprovalResponse r2s1 = env.payments.approvePayroll(
                PaymentContext.of(env.run, env.sig1Login1, T0.plusSeconds(30), "app-r2-1"),
                payId, new ApprovalRequest(2L, "APPROVE"));
        assertFalse(r2s1.posted());
        ApprovalResponse r2s2 = env.payments.approvePayroll(
                PaymentContext.of(env.run, env.sig2Login1, T0.plusSeconds(35), "app-r2-2"),
                payId, new ApprovalRequest(2L, "APPROVE"));
        assertTrue(r2s2.posted());

        // 2. Same-book transfer + distinct business ID with equal terms creates distinct payment.
        TransferResult t1 = env.payments.submitTransfer(
                PaymentContext.of(env.run, env.employeeLogin, T0.plusSeconds(40), "tr-1"),
                new TransferRequest("tx-eq-1", "employee-b", "company-a", new Money("EGP", "10000")));
        TransferResult t2 = env.payments.submitTransfer(
                PaymentContext.of(env.run, env.employeeLogin, T0.plusSeconds(41), "tr-2"),
                new TransferRequest("tx-eq-2", "employee-b", "company-a", new Money("EGP", "10000")));
        assertTrue(t1.posted());
        assertTrue(t2.posted());
        assertNotEquals(t1.instructionId(), t2.instructionId());
        assertNotEquals(t1.journalId(), t2.journalId());

        // 3. Cross-book transfer (CONV employee-b -> ISL islamic-c) creates matched J03 reciprocal pair.
        TransferResult xbook = env.payments.submitTransfer(
                PaymentContext.of(env.run, env.employeeLogin, T0.plusSeconds(45), "tr-xbook"),
                new TransferRequest("tx-xbook-1", "employee-b", "islamic-c", new Money("EGP", "50000")));
        assertTrue(xbook.posted());
        assertTrue(xbook.crossBook());
        assertNotNull(xbook.reciprocalPairId());

        PaymentException partial = assertThrows(PaymentException.class, () -> env.payments.requestReversal(
                PaymentContext.of(env.run, env.opsMakerLogin1, T0.plusSeconds(49), "rev-partial"),
                xbook.instructionId(), new ReversalRequest("partial", new Money("EGP", "20000"), "partial refund")));
        assertEquals(PaymentErrorCode.INVALID_INPUT, partial.code());
        // 4. Linked reversal of same-book transfer (partial + cap) and cross-book transfer (full + maker/checker).
        ReversalResult revSameReq = env.payments.requestReversal(
                PaymentContext.of(env.run, env.opsMakerLogin1, T0.plusSeconds(50), "rev-req-same"),
                t1.instructionId(), new ReversalRequest("rev-same-1", new Money("EGP", "6000"), "partial refund"));
        assertEquals(InstructionState.PENDING_APPROVAL, revSameReq.state());

        // Self-approval via maker's second login rejected (403 SELF_APPROVAL).
        PaymentException revSelf = assertThrows(PaymentException.class, () ->
                env.payments.decideReversal(
                        PaymentContext.of(env.run, env.opsMakerLogin2, T0.plusSeconds(55), "rev-self"),
                        revSameReq.instructionId(), new ApprovalRequest(1L, "APPROVE")));
        assertEquals(PaymentErrorCode.SELF_APPROVAL, revSelf.code());

        // Distinct checker approves partial reversal of 6,000 on same-book transfer t1 (10,000).
        ApprovalResponse revSameOk = env.payments.decideReversal(
                PaymentContext.of(env.run, env.opsChecker, T0.plusSeconds(60), "rev-same-ok"),
                revSameReq.instructionId(), new ApprovalRequest(1L, "APPROVE"));
        assertTrue(revSameOk.posted());

        // Reversing more than remaining 4,000 on t1 rejected (422 REVERSAL_EXCEEDED).
        PaymentException revTooMuch = assertThrows(PaymentException.class, () ->
                env.payments.requestReversal(
                        PaymentContext.of(env.run, env.opsMakerLogin1, T0.plusSeconds(62), "rev-excess"),
                        t1.instructionId(), new ReversalRequest("rev-same-2", new Money("EGP", "4001"), "excess")));
        assertEquals(PaymentErrorCode.REVERSAL_EXCEEDED, revTooMuch.code());

        // Full reversal of OPEN cross-book transfer xbook (50,000) retires its reciprocal pair to REVERSED.
        ReversalResult revXbookReq = env.payments.requestReversal(
                PaymentContext.of(env.run, env.opsMakerLogin1, T0.plusSeconds(64), "rev-req-xbook"),
                xbook.instructionId(), new ReversalRequest("rev-xbook-1", new Money("EGP", "50000"), "full cross-book reversal"));
        ApprovalResponse revXbookOk = env.payments.decideReversal(
                PaymentContext.of(env.run, env.opsChecker, T0.plusSeconds(66), "rev-xbook-ok"),
                revXbookReq.instructionId(), new ApprovalRequest(1L, "APPROVE"));
        assertTrue(revXbookOk.posted());

        // 5. Simultaneous holds race & repeated capture rejection.
        // employee-b currently has: 350,000 - 10,000 - 10,000 - 50,000 + 6,000 + 50,000 = 336,000 booked.
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CyclicBarrier barrier = new CyclicBarrier(2);
            Future<Boolean> f1 = pool.submit(() -> {
                barrier.await();
                try {
                    env.payments.placeHold(
                            PaymentContext.of(env.run, env.opsMakerLogin1, T0.plusSeconds(70), "hold-race-1"),
                            new PlaceHoldRequest("h-race-1", "employee-b", new Money("EGP", "200000"), T_END));
                    return true;
                } catch (PaymentException ex) {
                    assertEquals(PaymentErrorCode.INSUFFICIENT_FUNDS, ex.code());
                    return false;
                }
            });
            Future<Boolean> f2 = pool.submit(() -> {
                barrier.await();
                try {
                    env.payments.placeHold(
                            PaymentContext.of(env.run, env.opsMakerLogin1, T0.plusSeconds(70), "hold-race-2"),
                            new PlaceHoldRequest("h-race-2", "employee-b", new Money("EGP", "200000"), T_END));
                    return true;
                } catch (PaymentException ex) {
                    assertEquals(PaymentErrorCode.INSUFFICIENT_FUNDS, ex.code());
                    return false;
                }
            });
            assertEquals(1, (f1.get() ? 1 : 0) + (f2.get() ? 1 : 0));
        } finally {
            pool.shutdownNow();
        }

        // Capture a hold once, replay same key cleanly, reject repeated capture under fresh key.
        HoldOperationResult hold = env.payments.placeHold(
                PaymentContext.of(env.run, env.opsMakerLogin1, T0.plusSeconds(80), "hold-cap-place"),
                new PlaceHoldRequest("h-cap-1", "employee-b", new Money("EGP", "50000"), T_END));
        HoldCaptureResult cap1 = env.payments.captureHold(
                PaymentContext.of(env.run, env.opsMakerLogin1, T0.plusSeconds(85), "hold-cap-key-1"),
                new CaptureHoldRequest(hold.instructionId(), hold.holdId(), "company-a",
                        new Money("EGP", "50000"), true));
        assertEquals("CAPTURED", cap1.holdState());

        // Same key replays cleanly.
        HoldCaptureResult capReplay = env.payments.captureHold(
                PaymentContext.of(env.run, env.opsMakerLogin1, T0.plusSeconds(86), "hold-cap-key-1"),
                new CaptureHoldRequest(hold.instructionId(), hold.holdId(), "company-a",
                        new Money("EGP", "50000"), true));
        assertEquals(cap1.journalId(), capReplay.journalId());

        // Fresh key repeated capture rejected with 409 HOLD_NOT_ACTIVE.
        PaymentException repeatCap = assertThrows(PaymentException.class, () ->
                env.payments.captureHold(
                        PaymentContext.of(env.run, env.opsMakerLogin1, T0.plusSeconds(87), "hold-cap-key-2"),
                        new CaptureHoldRequest(hold.instructionId(), hold.holdId(), "company-a",
                                new Money("EGP", "50000"), true)));
        assertEquals(PaymentErrorCode.HOLD_NOT_ACTIVE, repeatCap.code());

        // Verify both CONV and ISL trial balances are independently balanced.
        try (Connection conn = ds.getConnection()) {
            assertTrue(LedgerService.trialBalance(conn, env.run, Book.CONV, DAY_1).isBalanced());
            assertTrue(LedgerService.trialBalance(conn, env.run, Book.ISL, DAY_1).isBalanced());
        }
    }

    // ---- Test Environment Bootstrap (uses JDBC against agreed accounts.account contract) ----

    record Env(
            UUID run,
            UUID branchA,
            UUID branchB,
            UUID tellerA,
            UUID tellerB,
            UUID branchManagerB,
            UUID preparerLogin1,
            UUID preparerLogin2,
            UUID sig1Login1,
            UUID sig2Login1,
            UUID employeeLogin,
            UUID opsMakerLogin1,
            UUID opsMakerLogin2,
            UUID opsChecker,
            UUID sig1Tier1Mandate, UUID reviewerActor,
            AccessService access,
            PaymentService payments) {}

    static DataSource requireProvisionedDb() throws SQLException {
        String url = System.getenv("BANK_DB_URL");
        String user = System.getenv("BANK_DB_USER");
        String password = System.getenv("BANK_DB_PASSWORD");
        assertTrue(url != null && !url.isBlank(),
                "DB verification pending: BANK_DB_URL not set");
        PGSimpleDataSource ds = new PGSimpleDataSource();
        ds.setURL(url);
        ds.setUser(user);
        ds.setPassword(password);
        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT to_regclass('accounts.account') IS NOT NULL AND to_regclass('payments.instruction') IS NOT NULL");
             ResultSet rs = ps.executeQuery()) {
            rs.next();
            assertTrue(rs.getBoolean(1),
                    "DB verification pending: accounts.account (030/031) or payments.instruction (032) not migrated");
        }
        return ds;
    }

    static Env seedEnvironment(DataSource ds) throws SQLException {
        AccessService access = new AccessService(ds::getConnection);
        OrganizationService org = access.organization();
        PaymentService payments = new PaymentService(ds, access);

        UUID run = UUID.randomUUID();
        UUID corr = UUID.randomUUID();
        try (Connection conn = ds.getConnection()) {
            conn.setAutoCommit(false);
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO integration.run (id, entity, calendar, policy, fixture_digest)
                    VALUES (?, 'EGBANK-SIM', 'Africa/Cairo', 'ORG-1', ?)
                    """)) {
                ps.setObject(1, run);
                ps.setString(2, DIGEST);
                ps.executeUpdate();
            }

            UUID issuer = org.createPerson(conn, run, UUID.randomUUID(), "Issuer", "ACTIVE", "iss-1");
            UUID reviewer = org.createPerson(conn, run, UUID.randomUUID(), "Reviewer", "ACTIVE", "rev-1");
            UUID reviewerActor = org.createActor(conn, run, UUID.randomUUID(), "reviewer", reviewer, ActorKind.HUMAN, "ACTIVE");
            UUID bootstrapActor = org.createActor(conn, run, UUID.randomUUID(), "sys-boot", null, ActorKind.SYSTEM, "ACTIVE");
            ChartCatalog.seedChart(conn, run, DAY_1, bootstrapActor, corr);
            PeriodService.openInitialPeriod(conn, run, DAY_1, bootstrapActor, corr);

            UUID branchA = org.createBranch(conn, run, UUID.randomUUID(), "BR-A", "CAIRO", null, "ACTIVE");
            UUID branchB = org.createBranch(conn, run, UUID.randomUUID(), "BR-B", "CAIRO", null, "ACTIVE");
            UUID company = org.createCompany(conn, run, UUID.randomUUID(), "CR-100", "Nile Textiles", "ACTIVE");

            UUID pTellerA = org.createPerson(conn, run, UUID.randomUUID(), "Teller A", "ACTIVE", "tel-a");
            UUID pTellerB = org.createPerson(conn, run, UUID.randomUUID(), "Teller B", "ACTIVE", "tel-b");
            UUID pMgrB = org.createPerson(conn, run, UUID.randomUUID(), "Branch Mgr B", "ACTIVE", "mgr-b");
            UUID pPrep = org.createPerson(conn, run, UUID.randomUUID(), "Preparer", "ACTIVE", "prep-1");
            UUID pSig1 = org.createPerson(conn, run, UUID.randomUUID(), "Signatory 1", "ACTIVE", "sig-1");
            UUID pSig2 = org.createPerson(conn, run, UUID.randomUUID(), "Signatory 2", "ACTIVE", "sig-2");
            UUID pEmp = org.createPerson(conn, run, UUID.randomUUID(), "Employee B", "ACTIVE", "emp-b");
            UUID pIsl = org.createPerson(conn, run, UUID.randomUUID(), "Islamic Customer C", "ACTIVE", "isl-c");
            UUID pOpsMaker = org.createPerson(conn, run, UUID.randomUUID(), "Ops Maker", "ACTIVE", "ops-m");
            UUID pOpsChecker = org.createPerson(conn, run, UUID.randomUUID(), "Ops Checker", "ACTIVE", "ops-c");

            UUID tellerA = org.createActor(conn, run, UUID.randomUUID(), "sub-teller-a", pTellerA, ActorKind.HUMAN, "ACTIVE");
            UUID tellerB = org.createActor(conn, run, UUID.randomUUID(), "sub-teller-b", pTellerB, ActorKind.HUMAN, "ACTIVE");
            UUID mgrB = org.createActor(conn, run, UUID.randomUUID(), "sub-mgr-b", pMgrB, ActorKind.HUMAN, "ACTIVE");
            UUID prepL1 = org.createActor(conn, run, UUID.randomUUID(), "sub-prep-1", pPrep, ActorKind.HUMAN, "ACTIVE");
            UUID prepL2 = org.createActor(conn, run, UUID.randomUUID(), "sub-prep-2", pPrep, ActorKind.HUMAN, "ACTIVE");
            UUID sig1L1 = org.createActor(conn, run, UUID.randomUUID(), "sub-sig1-1", pSig1, ActorKind.HUMAN, "ACTIVE");
            UUID sig2L1 = org.createActor(conn, run, UUID.randomUUID(), "sub-sig2-1", pSig2, ActorKind.HUMAN, "ACTIVE");
            UUID empActor = org.createActor(conn, run, UUID.randomUUID(), "sub-emp-b", pEmp, ActorKind.HUMAN, "ACTIVE");
            UUID opsMakerL1 = org.createActor(conn, run, UUID.randomUUID(), "sub-ops-m1", pOpsMaker, ActorKind.HUMAN, "ACTIVE");
            UUID opsMakerL2 = org.createActor(conn, run, UUID.randomUUID(), "sub-ops-m2", pOpsMaker, ActorKind.HUMAN, "ACTIVE");
            UUID opsChecker = org.createActor(conn, run, UUID.randomUUID(), "sub-ops-c1", pOpsChecker, ActorKind.HUMAN, "ACTIVE");

            // Seed synthetic templates & accounts via agreed 030/031 SQL contract + F2 positions.
            UUID tplConv = insertTemplate(org, conn, run, "CA-CONV", Book.CONV, bootstrapActor, corr);
            UUID tplIsl = insertTemplate(org, conn, run, "CA-ISL", Book.ISL, bootstrapActor, corr);
            UUID compAcct = insertAccount(conn, run, branchA, "company-a", Book.CONV, tplConv, bootstrapActor, corr);
            UUID empAcct = insertAccount(conn, run, branchB, "employee-b", Book.CONV, tplConv, bootstrapActor, corr);
            UUID islAcct = insertAccount(conn, run, branchB, "islamic-c", Book.ISL, tplIsl, bootstrapActor, corr);
            insertPartyLink(conn, run, compAcct, null, company, bootstrapActor, corr);
            insertPartyLink(conn, run, empAcct, pEmp, null, bootstrapActor, corr);
            insertPartyLink(conn, run, islAcct, pIsl, null, bootstrapActor, corr);

            // Grants for Teller A & B
            for (String act : List.of("OPEN_CASH_UNIT", "VIEW_CASH_UNIT", "OPENING_CASH", "CASH_DEPOSIT",
                    "CASH_WITHDRAWAL", "RECORD_CASH_COUNT")) {
                grantBranchBook(access, conn, run, pTellerA, "TELLER", act, "BRANCH_CASH_OPERATIONS", branchA,
                        bank.access.Book.CONV, issuer, reviewer);
                grantBranchBook(access, conn, run, pTellerB, "TELLER", act, "BRANCH_CASH_OPERATIONS", branchB,
                        bank.access.Book.CONV, issuer, reviewer);
            }
            // Give the counter review authority to test separation independently of missing grants.
            grantBranchBook(access, conn, run, pTellerB, "TELLER", "REVIEW_CASH_COUNT",
                    "BRANCH_CASH_OPERATIONS", branchB, bank.access.Book.CONV, issuer, reviewer);
            grantBranchBook(access, conn, run, pMgrB, "BRANCH_MANAGER", "REVIEW_CASH_COUNT",
                    "BRANCH_CASH_OPERATIONS", branchB, bank.access.Book.CONV, issuer, reviewer);

            // Grants for Preparer & Employee
            grantAccount(access, conn, run, pPrep, "COMPANY_PREPARER", "SUBMIT_PAYROLL", "CORPORATE_PAYMENTS", compAcct, issuer, reviewer);
            grantAccount(access, conn, run, pPrep, "COMPANY_PREPARER", "EDIT_PAYROLL", "CORPORATE_PAYMENTS", compAcct, issuer, reviewer);
            grantAccount(access, conn, run, pPrep, "COMPANY_PREPARER", "VIEW_INSTRUCTION", "PAYMENT_READ", compAcct, issuer, reviewer);
            grantAccount(access, conn, run, pPrep, "COMPANY_PREPARER", "VIEW_ACCOUNT", "ACCOUNT_READ", compAcct, issuer, reviewer);

            grantAccount(access, conn, run, pEmp, "INDIVIDUAL_CUSTOMER", "SUBMIT_TRANSFER", "CUSTOMER_PAYMENTS", empAcct, issuer, reviewer);
            grantAccount(access, conn, run, pEmp, "INDIVIDUAL_CUSTOMER", "VIEW_ACCOUNT", "ACCOUNT_READ", empAcct, issuer, reviewer);
            grantAccount(access, conn, run, pEmp, "INDIVIDUAL_CUSTOMER", "VIEW_INSTRUCTION", "PAYMENT_READ", empAcct, issuer, reviewer);

            // Grants for Ops Maker & Ops Checker (reversals & holds)
            for (String act : List.of("REQUEST_REVERSAL", "PLACE_HOLD", "CAPTURE_HOLD", "RELEASE_HOLD")) {
                grantInstitution(access, conn, run, pOpsMaker, "PAYMENT_OPERATOR", act, "PAYMENT_OPERATIONS", issuer, reviewer);
            }
            grantInstitution(access, conn, run, pOpsMaker, "PAYMENT_OPERATOR", "APPROVE_REVERSAL", "PAYMENT_OPERATIONS", issuer, reviewer);
            grantInstitution(access, conn, run, pOpsChecker, "SETTLEMENT_REVIEWER", "APPROVE_REVERSAL", "PAYMENT_OPERATIONS", issuer, reviewer);

            for (UUID signer : List.of(pSig1, pSig2)) {
                grantAccount(access, conn, run, signer, "COMPANY_SIGNATORY", "APPROVE_PAYROLL", "CORPORATE_PAYMENTS", compAcct, issuer, reviewer);
            }
            // Mandates for corporate payroll (Tier 1: 1..300k quorum 1; Tier 2: 300,001..1M quorum 2)
            access.issueMandate(conn, new MandateSpec(run, UUID.randomUUID(), company, pPrep, compAcct,
                    bank.access.Book.CONV, "APPROVE_PAYROLL", AccessPolicy.POLICY_ORG_1,
                    1L, 300_000L, 1, 1_000_000L, T0, T_END, reviewer, corr));
            UUID sig1Tier1 = access.issueMandate(conn, new MandateSpec(run, UUID.randomUUID(), company, pSig1, compAcct,
                    bank.access.Book.CONV, "APPROVE_PAYROLL", AccessPolicy.POLICY_ORG_1,
                    1L, 300_000L, 1, 1_000_000L, T0, T_END, reviewer, corr)).id();
            access.issueMandate(conn, new MandateSpec(run, UUID.randomUUID(), company, pSig1, compAcct,
                    bank.access.Book.CONV, "APPROVE_PAYROLL", AccessPolicy.POLICY_ORG_1,
                    300_001L, 1_000_000L, 2, 1_000_000L, T0, T_END, reviewer, corr));
            access.issueMandate(conn, new MandateSpec(run, UUID.randomUUID(), company, pSig2, compAcct,
                    bank.access.Book.CONV, "APPROVE_PAYROLL", AccessPolicy.POLICY_ORG_1,
                    300_001L, 1_000_000L, 2, 1_000_000L, T0, T_END, reviewer, corr));

            conn.commit();
            return new Env(run, branchA, branchB, tellerA, tellerB, mgrB, prepL1, prepL2,
                    sig1L1, sig2L1, empActor, opsMakerL1, opsMakerL2, opsChecker, sig1Tier1, reviewerActor, access, payments);
        }
    }

    static UUID insertTemplate(
            OrganizationService org, Connection conn, UUID run, String code, Book book, UUID actor, UUID corr) throws SQLException {
        UUID id = UUID.randomUUID();
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO products.template_version
                    (run, id, code, revision, book, terms, rule, valid_from, valid_to, status, actor, correlation)
                VALUES (?, ?, ?, 1, ?, '{}'::jsonb, 'ORG-1', ?, NULL, 'DRAFT', ?, ?)
                """)) {
            ps.setObject(1, run);
            ps.setObject(2, id);
            ps.setString(3, code);
            ps.setString(4, book.name());
            ps.setDate(5, Date.valueOf(DAY_1));
            ps.setObject(6, actor);
            ps.setObject(7, corr);
            ps.executeUpdate();
        }
        for (String function : List.of("RISK", "FINANCE", "SHARIA")) {
            if (function.equals("SHARIA") && book != Book.ISL) continue;
            String ref = code + "-" + function;
            UUID person = org.createPerson(conn, run, UUID.randomUUID(), ref, "ACTIVE", ref);
            UUID login = org.createActor(conn, run, UUID.randomUUID(), ref, person, ActorKind.HUMAN, "ACTIVE");
            try (var review = conn.prepareStatement("""
                    INSERT INTO products.review
                        (run, id, template, function_code, reviewer, decision, actor, correlation)
                    VALUES (?, ?, ?, ?, ?, 'APPROVE', ?, ?)
                    """)) {
                review.setObject(1, run);
                review.setObject(2, UUID.randomUUID());
                review.setObject(3, id);
                review.setString(4, function);
                review.setObject(5, person);
                review.setObject(6, login);
                review.setObject(7, corr);
                review.executeUpdate();
            }
        }
        try (var approve = conn.prepareStatement("""
                UPDATE products.template_version SET status='APPROVED', version=version+1
                WHERE run=? AND id=?
                """)) {
            approve.setObject(1, run);
            approve.setObject(2, id);
            assertEquals(1, approve.executeUpdate());
        }
        return id;
    }

    static UUID insertAccount(
            Connection conn, UUID run, UUID branch, String ref, Book book, UUID templateId, UUID actor, UUID corr)
            throws SQLException {
        UUID id = UUID.randomUUID();
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO accounts.account
                    (run, id, branch, reference, status, book, currency, opened, closed, template, actor, correlation)
                VALUES (?, ?, ?, ?, 'ACTIVE', ?, 'EGP', ?, NULL, ?, ?, ?)
                """)) {
            ps.setObject(1, run);
            ps.setObject(2, id);
            ps.setObject(3, branch);
            ps.setString(4, ref);
            ps.setString(5, book.name());
            ps.setDate(6, Date.valueOf(DAY_1));
            ps.setObject(7, templateId);
            ps.setObject(8, actor);
            ps.setObject(9, corr);
            ps.executeUpdate();
        }
        PositionService.createPosition(conn, run, id, book, 0L, null, actor, corr);
        return id;
    }

    static void insertPartyLink(
            Connection conn, UUID run, UUID accountId, UUID personId, UUID companyId, UUID actor, UUID corr)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO accounts.party_link
                    (run, id, account, person, company, capacity, effective, until, actor, correlation)
                VALUES (?, ?, ?, ?, ?, 'OWNER', ?, NULL, ?, ?)
                """)) {
            ps.setObject(1, run);
            ps.setObject(2, UUID.randomUUID());
            ps.setObject(3, accountId);
            ps.setObject(4, personId);
            ps.setObject(5, companyId);
            ps.setTimestamp(6, Timestamp.from(T0.minusSeconds(60)));
            ps.setObject(7, actor);
            ps.setObject(8, corr);
            ps.executeUpdate();
        }
    }

    static void grantBranchBook(
            AccessService access, Connection conn, UUID run, UUID person, String role, String action,
            String purpose, UUID branch, bank.access.Book book, UUID issuer, UUID reviewer) throws SQLException {
        access.issueRoleGrant(conn, new RoleGrantSpec(
                run, UUID.randomUUID(), person, role, action, purpose, AccessPolicy.POLICY_ORG_1,
                GrantEffect.ALLOW, ScopeKind.BRANCH_BOOK, branch, book, null,
                10_000_000L, null, false, null, T0.minusSeconds(60), T_END, issuer, reviewer, UUID.randomUUID(), null));
    }

    static void grantAccount(
            AccessService access, Connection conn, UUID run, UUID person, String role, String action,
            String purpose, UUID accountId, UUID issuer, UUID reviewer) throws SQLException {
        access.issueRoleGrant(conn, new RoleGrantSpec(
                run, UUID.randomUUID(), person, role, action, purpose, AccessPolicy.POLICY_ORG_1,
                GrantEffect.ALLOW, ScopeKind.ACCOUNT, null, null, accountId,
                10_000_000L, null, false, null, T0.minusSeconds(60), T_END, issuer, reviewer, UUID.randomUUID(), null));
    }

    static void grantInstitution(
            AccessService access, Connection conn, UUID run, UUID person, String role, String action,
            String purpose, UUID issuer, UUID reviewer) throws SQLException {
        access.issueRoleGrant(conn, new RoleGrantSpec(
                run, UUID.randomUUID(), person, role, action, purpose, AccessPolicy.POLICY_ORG_1,
                GrantEffect.ALLOW, ScopeKind.INSTITUTION, null, null, null,
                10_000_000L, null, false, null, T0.minusSeconds(60), T_END, issuer, reviewer, UUID.randomUUID(), null));
    }
}
