package bank.payments.day;

import static bank.payments.day.PaymentsAcceptanceTest.DAY_1;
import static bank.payments.day.PaymentsAcceptanceTest.T0;
import static bank.payments.day.PaymentsAcceptanceTest.T_END;
import static org.junit.jupiter.api.Assertions.*;

import bank.access.AccessPolicy;
import bank.access.ActorKind;
import bank.access.GrantEffect;
import bank.access.OrganizationService;
import bank.access.RoleGrantSpec;
import bank.access.ScopeKind;
import bank.accounting.Book;
import bank.accounting.HoldRecord;
import bank.accounting.HoldService;
import bank.accounting.LedgerService;
import bank.accounting.PositionService;
import bank.contracts.ApprovalRequest;
import bank.contracts.ApprovalResponse;
import bank.contracts.Money;
import bank.contracts.PayrollItem;
import bank.contracts.PayrollRequest;
import bank.contracts.PayrollResponse;
import bank.contracts.ReversalRequest;
import bank.contracts.TransferRequest;
import bank.payments.day.PaymentModels.*;
import bank.payments.day.PaymentsAcceptanceTest.Env;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

/**
 * Focused D1 payment integrity regressions (ORG-1 · EG04, EG07, EG09):
 * 1. releaseHold requires HOLD kind and exact locked hold instruction & source account with zero mismatch transitions.
 * 2. Reversals into/out of CLOSED accounts rejected at request & approval, locked against concurrent closure,
 *    and guarded at DB level on ledger.line and accounts.position.
 * 3. EG07 recipient getInstructionDetail returns only own posted items, own sum, no raw transitions or batch
 *    disclosure; listInstructionOutboxEvents denies raw recipient events; multi-role recipients get least privilege.
 * 4. captureHold reserves role-grant daily cap once within actual posting and skips replays.
 * 5. Partial capture enforces stable domain captureId independent of requestKey, durable idempotent replay/conflict,
 *    full-capture compatibility, prior capture journal links, and never overwrites posted_journal.
 */
final class PaymentIntegrityTest {

    @Test
    void releaseHoldRequiresHoldKindAndExactHoldMatchWithZeroMismatchTransitions() throws Exception {
        DataSource ds = PaymentsAcceptanceTest.requireProvisionedDb();
        Env env = PaymentsAcceptanceTest.seedEnvironment(ds);

        CashUnitView tillA = env.payments().openCashUnit(
                PaymentContext.of(env.run(), env.tellerA(), T0, "rel-open-a"),
                new OpenCashUnitRequest(env.branchA(), CashUnitKind.TILL, "TILL-REL-A", Book.CONV, env.tellerA()));
        env.payments().depositCash(
                PaymentContext.of(env.run(), env.tellerA(), T0.plusSeconds(5), "rel-dep-co"),
                new CashDepositRequest("rel-dep-co-1", tillA.id(), "company-a", new Money("EGP", "1000000")));
        env.payments().depositCash(
                PaymentContext.of(env.run(), env.tellerA(), T0.plusSeconds(6), "rel-dep-emp"),
                new CashDepositRequest("rel-dep-emp-1", tillA.id(), "employee-b", new Money("EGP", "200000")));

        // Create a non-HOLD instruction (PAYROLL in PENDING_APPROVAL) and three HOLD instructions.
        PayrollResponse payroll = env.payments().submitPayroll(
                PaymentContext.of(env.run(), env.preparerLogin1(), T0.plusSeconds(10), "rel-pay-1"),
                new PayrollRequest("rel-payroll-1", "company-a",
                        List.of(new PayrollItem("s1", "employee-b", new Money("EGP", "50000")))));
        UUID payrollId = UUID.fromString(payroll.instructionId());

        HoldOperationResult hold1 = env.payments().placeHold(
                PaymentContext.of(env.run(), env.opsMakerLogin1(), T0.plusSeconds(11), "rel-hold-1"),
                new PlaceHoldRequest("h-rel-1", "company-a", new Money("EGP", "100000"), T_END));
        HoldOperationResult hold2 = env.payments().placeHold(
                PaymentContext.of(env.run(), env.opsMakerLogin1(), T0.plusSeconds(12), "rel-hold-2"),
                new PlaceHoldRequest("h-rel-2", "company-a", new Money("EGP", "100000"), T_END));
        HoldOperationResult holdEmp = env.payments().placeHold(
                PaymentContext.of(env.run(), env.opsMakerLogin1(), T0.plusSeconds(13), "rel-hold-3"),
                new PlaceHoldRequest("h-rel-3", "employee-b", new Money("EGP", "50000"), T_END));

        // 1a. Non-HOLD instructionId with a real holdId -> INVALID_INPUT, zero transitions, hold untouched.
        PaymentException nonHold = assertThrows(PaymentException.class, () ->
                env.payments().releaseHold(
                        PaymentContext.of(env.run(), env.opsMakerLogin1(), T0.plusSeconds(20), "rel-bad-kind"),
                        new ReleaseHoldRequest(payrollId, hold1.holdId(), new Money("EGP", "10000"))));
        assertEquals(PaymentErrorCode.INVALID_INPUT, nonHold.code());
        assertEquals(1, countTransitions(ds, env.run(), payrollId));
        assertEquals("PENDING_APPROVAL", instructionState(ds, env.run(), payrollId));
        assertEquals(100_000L, loadHold(ds, env.run(), hold1.holdId()).remaining());

        // 1b. Mismatched holdId on same source account (hold1 instruction + hold2 holdId) -> INVALID_INPUT.
        PaymentException sameAcctMismatch = assertThrows(PaymentException.class, () ->
                env.payments().releaseHold(
                        PaymentContext.of(env.run(), env.opsMakerLogin1(), T0.plusSeconds(21), "rel-mismatch-1"),
                        new ReleaseHoldRequest(hold1.instructionId(), hold2.holdId(), new Money("EGP", "100000"))));
        assertEquals(PaymentErrorCode.INVALID_INPUT, sameAcctMismatch.code());
        assertEquals(1, countTransitions(ds, env.run(), hold1.instructionId()));
        assertEquals(1, countTransitions(ds, env.run(), hold2.instructionId()));
        assertEquals("APPROVED", instructionState(ds, env.run(), hold1.instructionId()));
        assertEquals("APPROVED", instructionState(ds, env.run(), hold2.instructionId()));
        assertEquals(100_000L, loadHold(ds, env.run(), hold2.holdId()).remaining());

        // 1c. Mismatched holdId from a DIFFERENT source account -> INVALID_INPUT, zero transitions.
        PaymentException diffAcctMismatch = assertThrows(PaymentException.class, () ->
                env.payments().releaseHold(
                        PaymentContext.of(env.run(), env.opsMakerLogin1(), T0.plusSeconds(22), "rel-mismatch-2"),
                        new ReleaseHoldRequest(hold1.instructionId(), holdEmp.holdId(), new Money("EGP", "50000"))));
        assertEquals(PaymentErrorCode.INVALID_INPUT, diffAcctMismatch.code());
        assertEquals(1, countTransitions(ds, env.run(), hold1.instructionId()));
        assertEquals(1, countTransitions(ds, env.run(), holdEmp.instructionId()));
        assertEquals(50_000L, loadHold(ds, env.run(), holdEmp.holdId()).remaining());

        // 1d. Unknown holdId -> NOT_FOUND, zero transitions.
        PaymentException unknownHold = assertThrows(PaymentException.class, () ->
                env.payments().releaseHold(
                        PaymentContext.of(env.run(), env.opsMakerLogin1(), T0.plusSeconds(23), "rel-unknown"),
                        new ReleaseHoldRequest(hold1.instructionId(), UUID.randomUUID(), new Money("EGP", "10000"))));
        assertEquals(PaymentErrorCode.NOT_FOUND, unknownHold.code());
        assertEquals(1, countTransitions(ds, env.run(), hold1.instructionId()));

        // 1e. captureHold also rejects non-HOLD kind and mismatched hold/instruction.
        PaymentException capNonHold = assertThrows(PaymentException.class, () ->
                env.payments().captureHold(
                        PaymentContext.of(env.run(), env.opsMakerLogin1(), T0.plusSeconds(24), "cap-bad-kind"),
                        new CaptureHoldRequest(payrollId, hold1.holdId(), "employee-b", new Money("EGP", "10000"), false, "c-bad")));
        assertEquals(PaymentErrorCode.INVALID_INPUT, capNonHold.code());
        PaymentException capMismatch = assertThrows(PaymentException.class, () ->
                env.payments().captureHold(
                        PaymentContext.of(env.run(), env.opsMakerLogin1(), T0.plusSeconds(25), "cap-mismatch"),
                        new CaptureHoldRequest(hold1.instructionId(), hold2.holdId(), "employee-b", new Money("EGP", "10000"), false, "c-mis")));
        assertEquals(PaymentErrorCode.INVALID_INPUT, capMismatch.code());

        // 1f. Valid partial then final release on matching hold1 succeeds cleanly.
        HoldOperationResult partialRel = env.payments().releaseHold(
                PaymentContext.of(env.run(), env.opsMakerLogin1(), T0.plusSeconds(30), "rel-ok-1"),
                new ReleaseHoldRequest(hold1.instructionId(), hold1.holdId(), new Money("EGP", "40000")));
        assertEquals("ACTIVE", partialRel.holdState());
        assertEquals(60_000L, partialRel.remainingPiastres());
        assertEquals("APPROVED", instructionState(ds, env.run(), hold1.instructionId()));

        HoldOperationResult finalRel = env.payments().releaseHold(
                PaymentContext.of(env.run(), env.opsMakerLogin1(), T0.plusSeconds(31), "rel-ok-2"),
                new ReleaseHoldRequest(hold1.instructionId(), hold1.holdId(), new Money("EGP", "60000")));
        assertEquals("RELEASED", finalRel.holdState());
        assertEquals(0L, finalRel.remainingPiastres());
        assertEquals("CANCELLED", instructionState(ds, env.run(), hold1.instructionId()));
        assertEquals(3, countTransitions(ds, env.run(), hold1.instructionId()));
    }

    @Test
    void preventsReversalsIntoClosedAccountsAndGuardsDbWritesRaceSafe() throws Exception {
        DataSource ds = PaymentsAcceptanceTest.requireProvisionedDb();
        Env env = PaymentsAcceptanceTest.seedEnvironment(ds);

        CashUnitView tillA = env.payments().openCashUnit(
                PaymentContext.of(env.run(), env.tellerA(), T0, "cls-open-a"),
                new OpenCashUnitRequest(env.branchA(), CashUnitKind.TILL, "TILL-CLS-A", Book.CONV, env.tellerA()));
        env.payments().depositCash(
                PaymentContext.of(env.run(), env.tellerA(), T0.plusSeconds(5), "cls-dep-co"),
                new CashDepositRequest("cls-dep-co-1", tillA.id(), "company-a", new Money("EGP", "1000000")));
        env.payments().depositCash(
                PaymentContext.of(env.run(), env.tellerA(), T0.plusSeconds(6), "cls-dep-emp"),
                new CashDepositRequest("cls-dep-emp-1", tillA.id(), "employee-b", new Money("EGP", "100000")));

        // Transfer out of employee-b to company-a (reversing this credits employee-b!).
        TransferResult empToCo = env.payments().submitTransfer(
                PaymentContext.of(env.run(), env.employeeLogin(), T0.plusSeconds(10), "cls-tx-out"),
                new TransferRequest("cls-tx-out-1", "employee-b", "company-a", new Money("EGP", "100000")));
        assertTrue(empToCo.posted());

        UUID empAcctId = findAccountId(ds, env.run(), "employee-b");
        closeAccountSql(ds, env.run(), empAcctId);

        // 2a. requestReversal into ALREADY CLOSED account is rejected (422 ACCOUNT_INACTIVE).
        PaymentException reqClosed = assertThrows(PaymentException.class, () ->
                env.payments().requestReversal(
                        PaymentContext.of(env.run(), env.opsMakerLogin1(), T0.plusSeconds(20), "cls-rev-req-1"),
                        empToCo.instructionId(),
                        new ReversalRequest("cls-rev-1", new Money("EGP", "100000"), "closed target")));
        assertEquals(PaymentErrorCode.ACCOUNT_INACTIVE, reqClosed.code());

        // 2b. Account closed BETWEEN requestReversal and decideReversal -> APPROVE rejected, REJECT still allowed.
        UUID acctD = addIndividualAccount(ds, env, "employee-d", "emp-d-login");
        TransferResult txToD = env.payments().submitTransfer(
                PaymentContext.of(env.run(), env.opsMakerLogin1(), T0.plusSeconds(25), "cls-tx-to-d"),
                new TransferRequest("cls-tx-to-d-1", "company-a", "employee-d", new Money("EGP", "50000")));
        assertTrue(txToD.posted());
        UUID empDActor = findActorIdBySubject(ds, env.run(), "emp-d-login");
        TransferResult txFromD = env.payments().submitTransfer(
                PaymentContext.of(env.run(), empDActor, T0.plusSeconds(26), "cls-tx-from-d"),
                new TransferRequest("cls-tx-from-d-1", "employee-d", "company-a", new Money("EGP", "50000")));
        assertTrue(txFromD.posted());

        ReversalResult pendingRev = env.payments().requestReversal(
                PaymentContext.of(env.run(), env.opsMakerLogin1(), T0.plusSeconds(27), "cls-rev-req-d"),
                txFromD.instructionId(),
                new ReversalRequest("cls-rev-d-1", new Money("EGP", "50000"), "pending before close"));
        assertEquals(InstructionState.PENDING_APPROVAL, pendingRev.state());

        closeAccountSql(ds, env.run(), acctD);

        PaymentException approveClosed = assertThrows(PaymentException.class, () ->
                env.payments().decideReversal(
                        PaymentContext.of(env.run(), env.opsChecker(), T0.plusSeconds(28), "cls-rev-app-d"),
                        pendingRev.instructionId(), new ApprovalRequest(1L, "APPROVE")));
        assertEquals(PaymentErrorCode.ACCOUNT_INACTIVE, approveClosed.code());
        assertEquals("PENDING_APPROVAL", instructionState(ds, env.run(), pendingRev.instructionId()));
        assertEquals(0L, bookedBalance(ds, env.run(), acctD));

        ApprovalResponse rejectClosed = env.payments().decideReversal(
                PaymentContext.of(env.run(), env.opsChecker(), T0.plusSeconds(29), "cls-rev-rej-d"),
                pendingRev.instructionId(), new ApprovalRequest(1L, "REJECT"));
        assertEquals("REJECTED", rejectClosed.state());
        assertFalse(rejectClosed.posted());

        // 2c. Direct DB guards reject ledger.line INSERT and accounts.position UPDATE for CLOSED accounts (SQLSTATE 55000).
        try (Connection conn = ds.getConnection()) {
            conn.setAutoCommit(false);
            SQLException posEx = assertThrows(SQLException.class, () -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE accounts.position
                        SET booked = 100, version = version + 1
                        WHERE run = ? AND account = ?
                        """)) {
                    ps.setObject(1, env.run());
                    ps.setObject(2, empAcctId);
                    ps.executeUpdate();
                }
            });
            assertEquals("55000", posEx.getSQLState());
            conn.rollback();

            // Direct ledger.line insert on a fresh journal referencing CLOSED empAcctId must also fail with 55000.
            UUID periodId = openPeriodId(ds, env.run());
            UUID gl2010 = findGlId(ds, env.run(), "2010", Book.CONV);
            UUID jId = UUID.randomUUID();
            try (PreparedStatement jps = conn.prepareStatement("""
                    INSERT INTO ledger.journal
                        (run, id, effect, payload_digest, kind, rule, period, value_date, posted, source_ref, currency, actor, correlation)
                    VALUES (?, ?, ?, ?, 'ORDINARY', 'J02:v1', ?, ?, ?, 'raw-closed-test', 'EGP', ?, ?)
                    """)) {
                jps.setObject(1, env.run());
                jps.setObject(2, jId);
                jps.setString(3, "raw-closed-" + jId);
                jps.setString(4, PaymentsAcceptanceTest.DIGEST);
                jps.setObject(5, periodId);
                jps.setDate(6, Date.valueOf(DAY_1));
                jps.setTimestamp(7, java.sql.Timestamp.from(T0.plusSeconds(30)));
                jps.setObject(8, env.tellerA());
                jps.setObject(9, UUID.randomUUID());
                jps.executeUpdate();
            }
            SQLException lineEx = assertThrows(SQLException.class, () -> {
                try (PreparedStatement lps = conn.prepareStatement("""
                        INSERT INTO ledger.line
                            (run, journal, seq, gl, book, branch, account, side, amount, account_seq, actor, correlation)
                        VALUES (?, ?, 1, ?, 'CONV', ?, ?, 'C', 100, 99, ?, ?)
                        """)) {
                    lps.setObject(1, env.run());
                    lps.setObject(2, jId);
                    lps.setObject(3, gl2010);
                    lps.setObject(4, env.branchB());
                    lps.setObject(5, empAcctId);
                    lps.setObject(6, env.tellerA());
                    lps.setObject(7, UUID.randomUUID());
                    lps.executeUpdate();
                }
            });
            assertEquals("55000", lineEx.getSQLState());
            conn.rollback();
        }

        // 2d. Concurrency race between account closure and decideReversal(APPROVE): never both succeed!
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < 4; i++) {
                String ref = "race-acct-" + i;
                String subj = "race-login-" + i;
                UUID raceAcct = addIndividualAccount(ds, env, ref, subj);
                UUID raceActor = findActorIdBySubject(ds, env.run(), subj);

                env.payments().submitTransfer(
                        PaymentContext.of(env.run(), env.opsMakerLogin1(), T0.plusSeconds(40 + i), "race-fund-" + i),
                        new TransferRequest("race-fund-tx-" + i, "company-a", ref, new Money("EGP", "25000")));
                TransferResult back = env.payments().submitTransfer(
                        PaymentContext.of(env.run(), raceActor, T0.plusSeconds(50 + i), "race-back-" + i),
                        new TransferRequest("race-back-tx-" + i, ref, "company-a", new Money("EGP", "25000")));
                ReversalResult revReq = env.payments().requestReversal(
                        PaymentContext.of(env.run(), env.opsMakerLogin1(), T0.plusSeconds(60 + i), "race-rev-req-" + i),
                        back.instructionId(),
                        new ReversalRequest("race-rev-" + i, new Money("EGP", "25000"), "race test"));

                CyclicBarrier barrier = new CyclicBarrier(2);
                final int idx = i;
                Future<Boolean> closeFuture = pool.submit(() -> {
                    barrier.await();
                    try {
                        closeAccountSql(ds, env.run(), raceAcct);
                        return true;
                    } catch (SQLException ex) {
                        assertTrue("23514".equals(ex.getSQLState()) || "40P01".equals(ex.getSQLState()),
                                "Unexpected SQL state on closure race: " + ex.getSQLState() + " " + ex.getMessage());
                        return false;
                    }
                });
                Future<Boolean> revFuture = pool.submit(() -> {
                    barrier.await();
                    try {
                        ApprovalResponse r = env.payments().decideReversal(
                                PaymentContext.of(env.run(), env.opsChecker(), T0.plusSeconds(70 + idx), "race-rev-app-" + idx),
                                revReq.instructionId(), new ApprovalRequest(1L, "APPROVE"));
                        return r.posted();
                    } catch (PaymentException ex) {
                        assertEquals(PaymentErrorCode.ACCOUNT_INACTIVE, ex.code());
                        return false;
                    }
                });

                boolean closedOk = closeFuture.get();
                boolean reversedOk = revFuture.get();
                assertEquals(1, (closedOk ? 1 : 0) + (reversedOk ? 1 : 0),
                        "Exactly one of closeAccount or decideReversal must win");
                if (closedOk) {
                    assertEquals("CLOSED", accountStatus(ds, env.run(), raceAcct));
                    assertEquals(0L, bookedBalance(ds, env.run(), raceAcct));
                    assertEquals("PENDING_APPROVAL", instructionState(ds, env.run(), revReq.instructionId()));
                } else {
                    assertEquals("ACTIVE", accountStatus(ds, env.run(), raceAcct));
                    assertEquals(25_000L, bookedBalance(ds, env.run(), raceAcct));
                    assertEquals("POSTED", instructionState(ds, env.run(), revReq.instructionId()));
                }
            }
        } finally {
            pool.shutdownNow();
        }

        try (Connection conn = ds.getConnection()) {
            assertEquals(0, PositionService.verifyPositions(conn, env.run()).driftedAccounts());
            assertTrue(LedgerService.trialBalance(conn, env.run(), Book.CONV, DAY_1).isBalanced());
        }
    }

    @Test
    void eg07RecipientRedactionOutboxDenialAndMultiRoleLeastPrivilege() throws Exception {
        DataSource ds = PaymentsAcceptanceTest.requireProvisionedDb();
        Env env = PaymentsAcceptanceTest.seedEnvironment(ds);

        // Add a second employee (employee-e) and make BOTH recipients multi-role:
        // - employee-b owner gets an additional INSTITUTION VIEW_INSTRUCTION role (must STILL get least privilege!)
        // - employee-e owner gets an additional unrelated TELLER role at Branch B (must STILL see own posted item, redacted!)
        UUID empEAcct = addIndividualAccount(ds, env, "employee-e", "emp-e-login");
        UUID empEActor = findActorIdBySubject(ds, env.run(), "emp-e-login");
        UUID pEmpB = findPersonIdByActor(ds, env.run(), env.employeeLogin());
        UUID pEmpE = findPersonIdByActor(ds, env.run(), empEActor);
        UUID pIssuer = findPersonIdByRef(ds, env.run(), "iss-1");
        UUID pReviewer = findPersonIdByRef(ds, env.run(), "rev-1");

        try (Connection conn = ds.getConnection()) {
            conn.setAutoCommit(false);
            PaymentsAcceptanceTest.grantInstitution(env.access(), conn, env.run(), pEmpB,
                    "PAYMENT_OPERATOR", "VIEW_INSTRUCTION", "PAYMENT_READ", pIssuer, pReviewer);
            PaymentsAcceptanceTest.grantBranchBook(env.access(), conn, env.run(), pEmpE,
                    "TELLER", "CASH_DEPOSIT", "BRANCH_CASH_OPERATIONS", env.branchB(),
                    bank.access.Book.CONV, pIssuer, pReviewer);
            conn.commit();
        }

        CashUnitView tillA = env.payments().openCashUnit(
                PaymentContext.of(env.run(), env.tellerA(), T0, "eg07-open-a"),
                new OpenCashUnitRequest(env.branchA(), CashUnitKind.TILL, "TILL-EG07-A", Book.CONV, env.tellerA()));
        env.payments().depositCash(
                PaymentContext.of(env.run(), env.tellerA(), T0.plusSeconds(5), "eg07-dep-co"),
                new CashDepositRequest("eg07-dep-co-1", tillA.id(), "company-a", new Money("EGP", "1000000")));

        // Submit 2-item payroll, then edit to rev 2 (120k to employee-b, 180k to employee-e, total 300k).
        PayrollResponse sub = env.payments().submitPayroll(
                PaymentContext.of(env.run(), env.preparerLogin1(), T0.plusSeconds(10), "eg07-sub-1"),
                new PayrollRequest("secret-exec-batch-01", "company-a", List.of(
                        new PayrollItem("sal-b", "employee-b", new Money("EGP", "100000")),
                        new PayrollItem("sal-e", "employee-e", new Money("EGP", "150000")))));
        UUID payrollId = UUID.fromString(sub.instructionId());
        env.payments().editPayroll(
                PaymentContext.of(env.run(), env.preparerLogin1(), T0.plusSeconds(12), "eg07-ed-1"),
                new EditPayrollRequest(payrollId, 1, List.of(
                        new PayrollItem("sal-b", "employee-b", new Money("EGP", "120000")),
                        new PayrollItem("sal-e", "employee-e", new Money("EGP", "180000"))), "adjusted"));

        // 3a. While PENDING_APPROVAL, even multi-role recipient with INSTITUTION VIEW_INSTRUCTION is DENIED!
        PaymentException unpostedB = assertThrows(PaymentException.class, () ->
                env.payments().getInstructionDetail(
                        PaymentContext.readOnly(env.run(), env.employeeLogin(), T0.plusSeconds(15)), payrollId));
        assertEquals(PaymentErrorCode.FORBIDDEN, unpostedB.code());
        PaymentException unpostedE = assertThrows(PaymentException.class, () ->
                env.payments().getInstructionDetail(
                        PaymentContext.readOnly(env.run(), empEActor, T0.plusSeconds(16)), payrollId));
        assertEquals(PaymentErrorCode.FORBIDDEN, unpostedE.code());

        // Approve rev 2 -> POSTED.
        ApprovalResponse approved = env.payments().approvePayroll(
                PaymentContext.of(env.run(), env.sig1Login1(), T0.plusSeconds(20), "eg07-app-1"),
                payrollId, new ApprovalRequest(2L, "APPROVE"));
        assertEquals("POSTED", approved.state());
        assertEquals(2, approved.postingIds().size());

        // 3b. Multi-role recipient employee-b gets LEAST PRIVILEGE redacted detail: own item, own sum, no transitions/batch disclosure.
        InstructionDetail detailB = env.payments().getInstructionDetail(
                PaymentContext.readOnly(env.run(), env.employeeLogin(), T0.plusSeconds(25)), payrollId);
        assertEquals(1, detailB.payrollItems().size());
        assertEquals("sal-b", detailB.payrollItems().get(0).itemKey());
        assertEquals("employee-b", detailB.payrollItems().get(0).destinationAccountReference());
        assertEquals(120_000L, detailB.payrollItems().get(0).amountPiastres());
        assertNull(detailB.payrollItems().get(0).effect());
        assertEquals(120_000L, detailB.totalPiastres());
        assertTrue(detailB.transitions().isEmpty());
        assertNull(detailB.clientInstructionId());
        assertNull(detailB.makerActorId());
        assertNull(detailB.sourceAccountReference());
        assertNull(detailB.postedJournalId());
        assertEquals(InstructionState.POSTED, detailB.state());
        assertEquals(1, detailB.currentRevision());
        assertEquals(1L, detailB.version());
        assertTrue(detailB.allowedActions().isEmpty());
        assertEquals(List.of(detailB.payrollItems().get(0).journalId().toString()), detailB.references());

        // 3c. Multi-role recipient employee-e (unrelated TELLER role) also receives redacted own-only detail.
        InstructionDetail detailE = env.payments().getInstructionDetail(
                PaymentContext.readOnly(env.run(), empEActor, T0.plusSeconds(26)), payrollId);
        assertEquals(1, detailE.payrollItems().size());
        assertEquals("sal-e", detailE.payrollItems().get(0).itemKey());
        assertEquals(180_000L, detailE.totalPiastres());
        assertTrue(detailE.transitions().isEmpty());
        assertNull(detailE.clientInstructionId());
        assertEquals(List.of(detailE.payrollItems().get(0).journalId().toString()), detailE.references());
        assertNotEquals(detailB.references(), detailE.references());

        // 3d. listInstructionOutboxEvents MUST DENY raw recipient events for BOTH recipients (and audit denial).
        PaymentException outboxB = assertThrows(PaymentException.class, () ->
                env.payments().listInstructionOutboxEvents(
                        PaymentContext.readOnly(env.run(), env.employeeLogin(), T0.plusSeconds(27)), payrollId));
        assertEquals(PaymentErrorCode.FORBIDDEN, outboxB.code());
        PaymentException outboxE = assertThrows(PaymentException.class, () ->
                env.payments().listInstructionOutboxEvents(
                        PaymentContext.readOnly(env.run(), empEActor, T0.plusSeconds(28)), payrollId));
        assertEquals(PaymentErrorCode.FORBIDDEN, outboxE.code());
        assertTrue(countDenialAudits(ds, env.run(), env.employeeLogin(), payrollId) >= 1);

        // Non-recipient company preparer still receives full unredacted detail and outbox events.
        InstructionDetail detailPrep = env.payments().getInstructionDetail(
                PaymentContext.readOnly(env.run(), env.preparerLogin1(), T0.plusSeconds(29)), payrollId);
        assertEquals("secret-exec-batch-01", detailPrep.clientInstructionId());
        assertEquals(300_000L, detailPrep.totalPiastres());
        assertEquals(2, detailPrep.payrollItems().size());
        assertFalse(detailPrep.transitions().isEmpty());
        assertEquals(2, detailPrep.currentRevision());
        assertFalse(env.payments().listInstructionOutboxEvents(
                PaymentContext.readOnly(env.run(), env.preparerLogin1(), T0.plusSeconds(30)), payrollId).isEmpty());

        // 3e. PARTIAL payroll: posted recipient sees POSTED (no batch failure disclosure); failed recipient is DENIED.
        PayrollResponse subPartial = env.payments().submitPayroll(
                PaymentContext.of(env.run(), env.preparerLogin1(), T0.plusSeconds(35), "eg07-sub-part"),
                new PayrollRequest("partial-batch-02", "company-a", List.of(
                        new PayrollItem("p-b", "employee-b", new Money("EGP", "50000")),
                        new PayrollItem("p-e", "employee-e", new Money("EGP", "50000")))));
        UUID partialPayrollId = UUID.fromString(subPartial.instructionId());
        freezeAccountSql(ds, env.run(), empEAcct);

        ApprovalResponse partApproved = env.payments().approvePayroll(
                PaymentContext.of(env.run(), env.sig1Login1(), T0.plusSeconds(40), "eg07-app-part"),
                partialPayrollId, new ApprovalRequest(1L, "APPROVE"));
        assertEquals("PARTIAL", partApproved.state());

        InstructionDetail partDetailB = env.payments().getInstructionDetail(
                PaymentContext.readOnly(env.run(), env.employeeLogin(), T0.plusSeconds(42)), partialPayrollId);
        assertEquals(InstructionState.POSTED, partDetailB.state());
        assertEquals(50_000L, partDetailB.totalPiastres());
        assertEquals(1, partDetailB.payrollItems().size());
        assertTrue(partDetailB.transitions().isEmpty());

        PaymentException failedRecipient = assertThrows(PaymentException.class, () ->
                env.payments().getInstructionDetail(
                        PaymentContext.readOnly(env.run(), empEActor, T0.plusSeconds(43)), partialPayrollId));
        assertEquals(PaymentErrorCode.FORBIDDEN, failedRecipient.code());
    }

    @Test
    void captureHoldReservesDailyCapOnceWithinPostingAndSkipsReplays() throws Exception {
        DataSource ds = PaymentsAcceptanceTest.requireProvisionedDb();
        Env env = PaymentsAcceptanceTest.seedEnvironment(ds);

        CashUnitView tillA = env.payments().openCashUnit(
                PaymentContext.of(env.run(), env.tellerA(), T0, "cap-open-a"),
                new OpenCashUnitRequest(env.branchA(), CashUnitKind.TILL, "TILL-CAP-A", Book.CONV, env.tellerA()));
        env.payments().depositCash(
                PaymentContext.of(env.run(), env.tellerA(), T0.plusSeconds(5), "cap-dep-co"),
                new CashDepositRequest("cap-dep-co-1", tillA.id(), "company-a", new Money("EGP", "1000000")));

        // Dedicated operator with CAPTURE_HOLD daily_cap = 100,000 piastres.
        OrganizationService org = env.access().organization();
        UUID pIssuer = findPersonIdByRef(ds, env.run(), "iss-1");
        UUID pReviewer = findPersonIdByRef(ds, env.run(), "rev-1");
        UUID pCapOp;
        UUID capOpActor;
        try (Connection conn = ds.getConnection()) {
            conn.setAutoCommit(false);
            pCapOp = org.createPerson(conn, env.run(), UUID.randomUUID(), "Capped Capture Op", "ACTIVE", "cap-op-1");
            capOpActor = org.createActor(conn, env.run(), UUID.randomUUID(), "sub-cap-op-1", pCapOp, ActorKind.HUMAN, "ACTIVE");
            env.access().issueRoleGrant(conn, new RoleGrantSpec(
                    env.run(), UUID.randomUUID(), pCapOp, "PAYMENT_OPERATOR", "CAPTURE_HOLD",
                    "PAYMENT_OPERATIONS", AccessPolicy.POLICY_ORG_1, GrantEffect.ALLOW,
                    ScopeKind.INSTITUTION, null, null, null,
                    100_000L, 100_000L, false, null, T0.minusSeconds(60), T_END,
                    pIssuer, pReviewer, UUID.randomUUID(), null));
            conn.commit();
        }

        HoldOperationResult h1 = env.payments().placeHold(
                PaymentContext.of(env.run(), env.opsMakerLogin1(), T0.plusSeconds(10), "cap-h1"),
                new PlaceHoldRequest("cap-hold-1", "company-a", new Money("EGP", "100000"), T_END));
        HoldOperationResult h2 = env.payments().placeHold(
                PaymentContext.of(env.run(), env.opsMakerLogin1(), T0.plusSeconds(11), "cap-h2"),
                new PlaceHoldRequest("cap-hold-2", "company-a", new Money("EGP", "100000"), T_END));

        // 4a. First capture of 40,000 reserves 40,000 in controls.limit_bucket.
        CaptureHoldRequest req1 = new CaptureHoldRequest(
                h1.instructionId(), h1.holdId(), "employee-b", new Money("EGP", "40000"), false, "cap-id-1");
        HoldCaptureResult res1 = env.payments().captureHold(
                PaymentContext.of(env.run(), capOpActor, T0.plusSeconds(20), "cap-rk-1"), req1);
        assertEquals(40_000L, queryLimitBucketConsumed(ds, env.run(), pCapOp, "GRANT_DAILY_CAP:CAPTURE_HOLD"));

        // 4b. Same requestKey replay skips daily cap reservation.
        HoldCaptureResult replaySameKey = env.payments().captureHold(
                PaymentContext.of(env.run(), capOpActor, T0.plusSeconds(21), "cap-rk-1"), req1);
        assertEquals(res1, replaySameKey);
        assertEquals(40_000L, queryLimitBucketConsumed(ds, env.run(), pCapOp, "GRANT_DAILY_CAP:CAPTURE_HOLD"));

        // 4c. Fresh requestKey replay with same domain captureId skips daily cap reservation.
        HoldCaptureResult replayFreshKey = env.payments().captureHold(
                PaymentContext.of(env.run(), capOpActor, T0.plusSeconds(22), "cap-rk-1-fresh"), req1);
        assertEquals(res1, replayFreshKey);
        assertEquals(40_000L, queryLimitBucketConsumed(ds, env.run(), pCapOp, "GRANT_DAILY_CAP:CAPTURE_HOLD"));

        // 4d. Second distinct capture of 40,000 increments consumed to 80,000.
        HoldCaptureResult res2 = env.payments().captureHold(
                PaymentContext.of(env.run(), capOpActor, T0.plusSeconds(23), "cap-rk-2"),
                new CaptureHoldRequest(h1.instructionId(), h1.holdId(), "employee-b", new Money("EGP", "40000"), false, "cap-id-2"));
        assertNotEquals(res1.journalId(), res2.journalId());
        assertEquals(80_000L, queryLimitBucketConsumed(ds, env.run(), pCapOp, "GRANT_DAILY_CAP:CAPTURE_HOLD"));

        // 4e. Third capture of 25,000 exceeds remaining 20,000 daily cap -> 422 DAILY_CAP_EXCEEDED; consumed remains 80,000.
        PaymentException exceeded = assertThrows(PaymentException.class, () ->
                env.payments().captureHold(
                        PaymentContext.of(env.run(), capOpActor, T0.plusSeconds(24), "cap-rk-3"),
                        new CaptureHoldRequest(h2.instructionId(), h2.holdId(), "employee-b", new Money("EGP", "25000"), false, "cap-id-3")));
        assertEquals(PaymentErrorCode.DAILY_CAP_EXCEEDED, exceeded.code());
        assertEquals(80_000L, queryLimitBucketConsumed(ds, env.run(), pCapOp, "GRANT_DAILY_CAP:CAPTURE_HOLD"));
        assertEquals(0L, loadHold(ds, env.run(), h2.holdId()).captured());

        // The ledger period is still open. A grant rolls over at Cairo midnight.
        var midnight = java.time.Instant.parse("2026-03-01T22:00:00Z");
        var finalCapture = new CaptureHoldRequest(h2.instructionId(), h2.holdId(), "employee-b",
                new Money("EGP", "100000"), true, "midnight");
        assertEquals(PaymentErrorCode.DAILY_CAP_EXCEEDED, assertThrows(PaymentException.class, () ->
                env.payments().captureHold(PaymentContext.of(env.run(), capOpActor,
                        midnight.minusSeconds(1), "last-second"), finalCapture)).code());
        var posted = env.payments().captureHold(
                PaymentContext.of(env.run(), capOpActor, midnight, "midnight-post"), finalCapture);
        assertEquals(posted, env.payments().captureHold(
                PaymentContext.of(env.run(), capOpActor, midnight.plusSeconds(1), "midnight-retry"), finalCapture));
        assertEquals(180_000L, queryLimitBucketConsumed(ds, env.run(), pCapOp, "GRANT_DAILY_CAP:CAPTURE_HOLD"));
    }

    @Test
    void partialCaptureDomainIdReplayConflictPriorLinksAndFullCaptureCompatibility() throws Exception {
        DataSource ds = PaymentsAcceptanceTest.requireProvisionedDb();
        Env env = PaymentsAcceptanceTest.seedEnvironment(ds);

        CashUnitView tillA = env.payments().openCashUnit(
                PaymentContext.of(env.run(), env.tellerA(), T0, "pc-open-a"),
                new OpenCashUnitRequest(env.branchA(), CashUnitKind.TILL, "TILL-PC-A", Book.CONV, env.tellerA()));
        env.payments().depositCash(
                PaymentContext.of(env.run(), env.tellerA(), T0.plusSeconds(5), "pc-dep-co"),
                new CashDepositRequest("pc-dep-co-1", tillA.id(), "company-a", new Money("EGP", "1000000")));

        HoldOperationResult hPart = env.payments().placeHold(
                PaymentContext.of(env.run(), env.opsMakerLogin1(), T0.plusSeconds(10), "pc-place-1"),
                new PlaceHoldRequest("pc-hold-1", "company-a", new Money("EGP", "100000"), T_END));

        // 5a. Partial capture without captureId is rejected (both releaseRemainder=false and captureAmount < original).
        PaymentException missingId1 = assertThrows(PaymentException.class, () ->
                env.payments().captureHold(
                        PaymentContext.of(env.run(), env.opsMakerLogin1(), T0.plusSeconds(11), "pc-no-id-1"),
                        new CaptureHoldRequest(hPart.instructionId(), hPart.holdId(), "employee-b",
                                new Money("EGP", "40000"), false)));
        assertEquals(PaymentErrorCode.INVALID_INPUT, missingId1.code());

        PaymentException missingId2 = assertThrows(PaymentException.class, () ->
                env.payments().captureHold(
                        PaymentContext.of(env.run(), env.opsMakerLogin1(), T0.plusSeconds(12), "pc-no-id-2"),
                        new CaptureHoldRequest(hPart.instructionId(), hPart.holdId(), "employee-b",
                                new Money("EGP", "40000"), true)));
        assertEquals(PaymentErrorCode.INVALID_INPUT, missingId2.code());

        // 5b. Partial capture 1 with stable captureId "part-1" (40,000 same-book) leaves posted_journal NULL.
        CaptureHoldRequest part1Req = new CaptureHoldRequest(
                hPart.instructionId(), hPart.holdId(), "employee-b", new Money("EGP", "40000"), false, "part-1");
        HoldCaptureResult cap1 = env.payments().captureHold(
                PaymentContext.of(env.run(), env.opsMakerLogin1(), T0.plusSeconds(15), "pc-rk-1"), part1Req);
        assertEquals("ACTIVE", cap1.holdState());
        assertEquals(InstructionState.APPROVED, cap1.instructionState());
        assertEquals(40_000L, cap1.capturedPiastres());
        assertEquals(60_000L, cap1.remainingPiastres());
        assertEquals("part-1", cap1.captureId());
        assertNull(instructionPostedJournal(ds, env.run(), hPart.instructionId()));

        // 5c. Replay "part-1" under a FRESH requestKey -> exact same journalId, no double capture!
        HoldCaptureResult cap1FreshReplay = env.payments().captureHold(
                PaymentContext.of(env.run(), env.opsMakerLogin1(), T0.plusSeconds(16), "pc-rk-1-fresh"), part1Req);
        assertEquals(cap1, cap1FreshReplay);
        assertEquals(40_000L, loadHold(ds, env.run(), hPart.holdId()).captured());
        assertEquals(60_000L, loadHold(ds, env.run(), hPart.holdId()).remaining());

        // 5d. Reuse "part-1" with conflicting payload under fresh requestKey -> 409 INTENT_CONFLICT.
        PaymentException part1Conflict = assertThrows(PaymentException.class, () ->
                env.payments().captureHold(
                        PaymentContext.of(env.run(), env.opsMakerLogin1(), T0.plusSeconds(17), "pc-rk-1-conflict"),
                        new CaptureHoldRequest(hPart.instructionId(), hPart.holdId(), "employee-b",
                                new Money("EGP", "45000"), false, "part-1")));
        assertEquals(PaymentErrorCode.INTENT_CONFLICT, part1Conflict.code());
        assertEquals(40_000L, loadHold(ds, env.run(), hPart.holdId()).captured());

        // 5e. Partial capture 2 with captureId "part-2" (60,000 cross-book to islamic-c) completes hold without overwriting posted_journal.
        HoldCaptureResult cap2 = env.payments().captureHold(
                PaymentContext.of(env.run(), env.opsMakerLogin1(), T0.plusSeconds(20), "pc-rk-2"),
                new CaptureHoldRequest(hPart.instructionId(), hPart.holdId(), "islamic-c",
                        new Money("EGP", "60000"), true, "part-2"));
        assertEquals("CAPTURED", cap2.holdState());
        assertEquals(InstructionState.POSTED, cap2.instructionState());
        assertEquals(100_000L, cap2.capturedPiastres());
        assertEquals(0L, cap2.remainingPiastres());
        assertNotNull(cap2.reciprocalPairId());
        assertNotEquals(cap1.journalId(), cap2.journalId());
        assertNull(instructionPostedJournal(ds, env.run(), hPart.instructionId()));

        // Prior capture links are preserved in InstructionDetail.references().
        InstructionDetail holdDetail = env.payments().getInstructionDetail(
                PaymentContext.readOnly(env.run(), env.preparerLogin1(), T0.plusSeconds(21)), hPart.instructionId());
        assertNull(holdDetail.postedJournalId());
        assertEquals(List.of(cap1.journalId().toString(), cap2.journalId().toString()), holdDetail.references());

        // 5f. Late replay of "part-1" after hold is CAPTURED still returns exact cap1 result cleanly.
        HoldCaptureResult lateReplay = env.payments().captureHold(
                PaymentContext.of(env.run(), env.opsMakerLogin1(), T0.plusSeconds(22), "pc-rk-1-late"), part1Req);
        assertEquals(cap1, lateReplay);

        // 5g. Reversing a specific partial capture by its captureId succeeds cleanly.
        ReversalResult revPart1 = env.payments().requestReversal(
                PaymentContext.of(env.run(), env.opsMakerLogin1(), T0.plusSeconds(25), "pc-rev-req"),
                hPart.instructionId(),
                new ReversalRequest("pc-rev-part-1", new Money("EGP", "40000"), "refund part-1"),
                "part-1");
        assertEquals(cap1.journalId(), revPart1.originalJournalId());
        ApprovalResponse revPart1App = env.payments().decideReversal(
                PaymentContext.of(env.run(), env.opsChecker(), T0.plusSeconds(26), "pc-rev-app"),
                revPart1.instructionId(), new ApprovalRequest(1L, "APPROVE"));
        assertTrue(revPart1App.posted());

        // 5h. Legacy 5-arg FULL capture compatibility: sets posted_journal once, DB forbids overwrite, fresh-key repeat -> HOLD_NOT_ACTIVE.
        HoldOperationResult hFull = env.payments().placeHold(
                PaymentContext.of(env.run(), env.opsMakerLogin1(), T0.plusSeconds(30), "pc-place-full"),
                new PlaceHoldRequest("pc-hold-full", "company-a", new Money("EGP", "50000"), T_END));
        CaptureHoldRequest fullReq = new CaptureHoldRequest(
                hFull.instructionId(), hFull.holdId(), "employee-b", new Money("EGP", "50000"), true);
        HoldCaptureResult fullRes = env.payments().captureHold(
                PaymentContext.of(env.run(), env.opsMakerLogin1(), T0.plusSeconds(31), "pc-full-rk-1"), fullReq);
        assertEquals("CAPTURED", fullRes.holdState());
        assertEquals(InstructionState.POSTED, fullRes.instructionState());
        assertNull(fullRes.captureId());
        try (var conn = ds.getConnection();
             var ps = conn.prepareStatement("SELECT effect FROM ledger.journal WHERE run=? AND id=?")) {
            ps.setObject(1, env.run());
            ps.setObject(2, fullRes.journalId());
            try (var rows = ps.executeQuery()) {
                assertTrue(rows.next());
                assertEquals("capture:full:" + hFull.holdId(), rows.getString(1));
            }
        }
        assertEquals(fullRes.journalId(), instructionPostedJournal(ds, env.run(), hFull.instructionId()));

        // Same key replays cleanly; fresh key without captureId returns HOLD_NOT_ACTIVE.
        assertEquals(fullRes, env.payments().captureHold(
                PaymentContext.of(env.run(), env.opsMakerLogin1(), T0.plusSeconds(32), "pc-full-rk-1"), fullReq));
        PaymentException repeatFull = assertThrows(PaymentException.class, () ->
                env.payments().captureHold(
                        PaymentContext.of(env.run(), env.opsMakerLogin1(), T0.plusSeconds(33), "pc-full-rk-2"), fullReq));
        assertEquals(PaymentErrorCode.HOLD_NOT_ACTIVE, repeatFull.code());

        // DB immutability guard rejects overwriting payments.instruction.posted_journal directly.
        try (Connection conn = ds.getConnection()) {
            conn.setAutoCommit(false);
            SQLException overwriteEx = assertThrows(SQLException.class, () -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE payments.instruction
                        SET posted_journal = ?, version = version + 1
                        WHERE run = ? AND id = ?
                        """)) {
                    ps.setObject(1, cap1.journalId());
                    ps.setObject(2, env.run());
                    ps.setObject(3, hFull.instructionId());
                    ps.executeUpdate();
                }
            });
            assertEquals("55000", overwriteEx.getSQLState());
            conn.rollback();
        }

        try (Connection conn = ds.getConnection()) {
            assertEquals(0, PositionService.verifyPositions(conn, env.run()).driftedAccounts());
            assertTrue(LedgerService.trialBalance(conn, env.run(), Book.CONV, DAY_1).isBalanced());
            assertTrue(LedgerService.trialBalance(conn, env.run(), Book.ISL, DAY_1).isBalanced());
        }
    }

    // ---- Test Helpers ----

    private static UUID addIndividualAccount(DataSource ds, Env env, String accountRef, String loginSubject)
            throws SQLException {
        OrganizationService org = env.access().organization();
        UUID pIssuer = findPersonIdByRef(ds, env.run(), "iss-1");
        UUID pReviewer = findPersonIdByRef(ds, env.run(), "rev-1");
        UUID bootActor = findActorIdBySubject(ds, env.run(), "sys-boot");
        UUID tplConv = findTemplateId(ds, env.run(), "CA-CONV");
        UUID corr = UUID.randomUUID();
        try (Connection conn = ds.getConnection()) {
            conn.setAutoCommit(false);
            UUID person = org.createPerson(conn, env.run(), UUID.randomUUID(), accountRef, "ACTIVE", "ref-" + accountRef);
            org.createActor(conn, env.run(), UUID.randomUUID(), loginSubject, person, ActorKind.HUMAN, "ACTIVE");
            UUID acctId = PaymentsAcceptanceTest.insertAccount(
                    conn, env.run(), env.branchB(), accountRef, Book.CONV, tplConv, bootActor, corr);
            PaymentsAcceptanceTest.insertPartyLink(conn, env.run(), acctId, person, null, bootActor, corr);
            PaymentsAcceptanceTest.grantAccount(env.access(), conn, env.run(), person, "INDIVIDUAL_CUSTOMER",
                    "SUBMIT_TRANSFER", "CUSTOMER_PAYMENTS", acctId, pIssuer, pReviewer);
            PaymentsAcceptanceTest.grantAccount(env.access(), conn, env.run(), person, "INDIVIDUAL_CUSTOMER",
                    "VIEW_ACCOUNT", "ACCOUNT_READ", acctId, pIssuer, pReviewer);
            PaymentsAcceptanceTest.grantAccount(env.access(), conn, env.run(), person, "INDIVIDUAL_CUSTOMER",
                    "VIEW_INSTRUCTION", "PAYMENT_READ", acctId, pIssuer, pReviewer);
            // Allow opsMaker to initiate transfers out of company-a in test setup when needed.
            UUID pOpsMaker = findPersonIdByActor(ds, env.run(), env.opsMakerLogin1());
            PaymentsAcceptanceTest.grantInstitution(env.access(), conn, env.run(), pOpsMaker,
                    "PAYMENT_OPERATOR", "SUBMIT_TRANSFER", "CUSTOMER_PAYMENTS", pIssuer, pReviewer);
            conn.commit();
            return acctId;
        }
    }

    private static void closeAccountSql(DataSource ds, UUID run, UUID accountId) throws SQLException {
        try (Connection conn = ds.getConnection()) {
            conn.setAutoCommit(false);
            try {
                try (PreparedStatement lock = conn.prepareStatement(
                        "SELECT 1 FROM accounts.account WHERE run = ? AND id = ? FOR UPDATE")) {
                    lock.setObject(1, run);
                    lock.setObject(2, accountId);
                    lock.executeQuery().close();
                }
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE accounts.account
                        SET status = 'CLOSED', closed = ?, version = version + 1, updated_at = now()
                        WHERE run = ? AND id = ?
                        """)) {
                    ps.setDate(1, Date.valueOf(DAY_1));
                    ps.setObject(2, run);
                    ps.setObject(3, accountId);
                    assertEquals(1, ps.executeUpdate());
                }
                conn.commit();
            } catch (SQLException ex) {
                conn.rollback();
                throw ex;
            }
        }
    }

    private static void freezeAccountSql(DataSource ds, UUID run, UUID accountId) throws SQLException {
        try (Connection conn = ds.getConnection()) {
            conn.setAutoCommit(false);
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE accounts.account
                    SET status = 'FROZEN', version = version + 1, updated_at = now()
                    WHERE run = ? AND id = ?
                    """)) {
                ps.setObject(1, run);
                ps.setObject(2, accountId);
                assertEquals(1, ps.executeUpdate());
            }
            conn.commit();
        }
    }

    private static int countTransitions(DataSource ds, UUID run, UUID instructionId) throws SQLException {
        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT count(*) FROM payments.transition WHERE run = ? AND instruction = ?")) {
            ps.setObject(1, run);
            ps.setObject(2, instructionId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    private static String instructionState(DataSource ds, UUID run, UUID instructionId) throws SQLException {
        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT state FROM payments.instruction WHERE run = ? AND id = ?")) {
            ps.setObject(1, run);
            ps.setObject(2, instructionId);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                return rs.getString(1);
            }
        }
    }

    private static UUID instructionPostedJournal(DataSource ds, UUID run, UUID instructionId) throws SQLException {
        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT posted_journal FROM payments.instruction WHERE run = ? AND id = ?")) {
            ps.setObject(1, run);
            ps.setObject(2, instructionId);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                return rs.getObject(1, UUID.class);
            }
        }
    }

    private static HoldRecord loadHold(DataSource ds, UUID run, UUID holdId) throws SQLException {
        try (Connection conn = ds.getConnection()) {
            return HoldService.getHold(conn, run, holdId).orElseThrow();
        }
    }

    private static UUID findAccountId(DataSource ds, UUID run, String reference) throws SQLException {
        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT id FROM accounts.account WHERE run = ? AND reference = ?")) {
            ps.setObject(1, run);
            ps.setString(2, reference);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                return rs.getObject(1, UUID.class);
            }
        }
    }

    private static String accountStatus(DataSource ds, UUID run, UUID accountId) throws SQLException {
        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT status FROM accounts.account WHERE run = ? AND id = ?")) {
            ps.setObject(1, run);
            ps.setObject(2, accountId);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                return rs.getString(1);
            }
        }
    }

    private static long bookedBalance(DataSource ds, UUID run, UUID accountId) throws SQLException {
        try (Connection conn = ds.getConnection()) {
            return PositionService.getPosition(conn, run, accountId).orElseThrow().booked();
        }
    }

    private static UUID openPeriodId(DataSource ds, UUID run) throws SQLException {
        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT id FROM ledger.period WHERE run = ? AND state = 'OPEN'")) {
            ps.setObject(1, run);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                return rs.getObject(1, UUID.class);
            }
        }
    }

    private static UUID findGlId(DataSource ds, UUID run, String code, Book book) throws SQLException {
        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT id FROM ledger.gl_account WHERE run = ? AND code = ? AND book = ?")) {
            ps.setObject(1, run);
            ps.setString(2, code);
            ps.setString(3, book.name());
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                return rs.getObject(1, UUID.class);
            }
        }
    }

    private static UUID findPersonIdByRef(DataSource ds, UUID run, String externalRef) throws SQLException {
        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT id FROM organization.person WHERE run = ? AND synthetic_ref = ?")) {
            ps.setObject(1, run);
            ps.setString(2, externalRef);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                return rs.getObject(1, UUID.class);
            }
        }
    }

    private static UUID findPersonIdByActor(DataSource ds, UUID run, UUID actorId) throws SQLException {
        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT person FROM organization.actor WHERE run = ? AND id = ?")) {
            ps.setObject(1, run);
            ps.setObject(2, actorId);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                return rs.getObject(1, UUID.class);
            }
        }
    }

    private static UUID findActorIdBySubject(DataSource ds, UUID run, String subject) throws SQLException {
        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT id FROM organization.actor WHERE run = ? AND subject = ?")) {
            ps.setObject(1, run);
            ps.setString(2, subject);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                return rs.getObject(1, UUID.class);
            }
        }
    }

    private static UUID findTemplateId(DataSource ds, UUID run, String code) throws SQLException {
        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT id FROM products.template_version WHERE run = ? AND code = ?")) {
            ps.setObject(1, run);
            ps.setString(2, code);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                return rs.getObject(1, UUID.class);
            }
        }
    }

    private static int countDenialAudits(DataSource ds, UUID run, UUID actorId, UUID resourceId) throws SQLException {
        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement("""
                     SELECT count(*) FROM controls.audit_event
                     WHERE run = ? AND actor = ? AND resource = ? AND outcome = 'DENY'
                     """)) {
            ps.setObject(1, run);
            ps.setObject(2, actorId);
            ps.setObject(3, resourceId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    private static long queryLimitBucketConsumed(DataSource ds, UUID run, UUID personId, String rule)
            throws SQLException {
        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement("""
                     SELECT COALESCE(SUM(consumed), 0)
                     FROM controls.limit_bucket
                     WHERE run = ? AND scope = ? AND rule = ?
                     """)) {
            ps.setObject(1, run);
            ps.setString(2, "GRANT:" + personId + ":ALL");
            ps.setString(3, rule);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }
}
