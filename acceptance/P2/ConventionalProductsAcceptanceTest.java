package bank.products;

import static org.junit.jupiter.api.Assertions.*;

import bank.access.AccessService;
import bank.accounting.Book;
import bank.accounting.JournalKind;
import bank.accounting.LedgerService;
import bank.accounting.LineDetailRef;
import bank.accounting.PositionService;
import bank.accounting.PostingLine;
import bank.accounting.PostingRequest;
import bank.accounting.Side;
import bank.products.P2TestSupport.P2Fixture;
import bank.products.common.ExposureControlService;
import bank.products.common.ProductErrorCode;
import bank.products.common.ProductException;
import bank.products.common.ProductGovernance;
import bank.products.common.ProductModels.AccrualResult;
import bank.products.common.ProductModels.CollectionResult;
import bank.products.common.ProductModels.ContractView;
import bank.products.common.ProductModels.ProductContext;
import bank.products.conventional.ConventionalCreditService;
import bank.products.conventional.ConventionalDepositService;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

/**
 * P2 Acceptance Tests: Conventional Deposits (AC03, AC04) and Conventional Credit
 * (CR01, CR02, CR03 Overdraft, CD02 Revolving Card) + EG04 consolidated exposure & indirect insider controls.
 */
public final class ConventionalProductsAcceptanceTest {

    @Test
    void dualBookFixture1ConventionalLoan10000At10Percent73DaysAccrues200And700PaymentLeaves9500() throws Exception {
        AccessService access = P2TestSupport.newAccessService();
        ExposureControlService exposure = new ExposureControlService(access);
        ConventionalCreditService credit = new ConventionalCreditService(access, exposure);

        try (Connection conn = P2TestSupport.openConnection()) {
            P2Fixture fx = P2TestSupport.seedBaseRun(conn, access);
            ProductContext ctx = new ProductContext(fx.runId(), fx.opsActorId(), UUID.randomUUID(),
                    "ORG-1", P2TestSupport.DAY_1_MORNING);

            // INSTITUTION.md Fixture 1: 10,000 EGP (1,000,000 piastres) @ 10% actual/365
            ContractView loan = credit.originateLoan(conn, ctx, "CR01", "CR01-FIX-1", fx.tplCr01(),
                    fx.convAccountId(), fx.customerPersonId(), null, null,
                    1_000_000L, new BigDecimal("0.10"), P2TestSupport.DAY_1, 10, false, null);
            assertEquals(1_000_000L, P2TestSupport.contractGlBalance(conn, fx.runId(), Book.CONV, "1200", Side.D, loan.id()));

            // After 73 days without repayment: accrued interest = 200 EGP (20,000 piastres) exact!
            LocalDate day73 = P2TestSupport.DAY_1.plusDays(73);
            AccrualResult acc = credit.accrueLoanInterest(conn, ctx, loan.id(), day73, 73);
            assertFalse(acc.idempotentReplay());
            assertEquals(20_000L, acc.amountPiastres());
            assertEquals(20_000L, P2TestSupport.contractGlBalance(conn, fx.runId(), Book.CONV, "1240", Side.D, loan.id()));
            assertEquals(20_000L, P2TestSupport.contractGlBalance(conn, fx.runId(), Book.CONV, "4010", Side.C, loan.id()));

            // Repeating close/accrual leaves amount unchanged at 20,000 piastres (200 EGP)
            AccrualResult accReplay = credit.accrueLoanInterest(conn, ctx, loan.id(), day73, 73);
            assertTrue(accReplay.idempotentReplay());
            assertEquals(acc.journalId(), accReplay.journalId());
            assertEquals(20_000L, P2TestSupport.contractGlBalance(conn, fx.runId(), Book.CONV, "1240", Side.D, loan.id()));

            // PRODUCTS.md CR01: 700 EGP (70,000) payment allocated 200 interest then 500 principal -> 9,500 principal, 0 unpaid interest!
            CollectionResult col = credit.collectLoanPayment(conn, ctx, loan.id(), "PAY-700", 70_000L);
            assertFalse(col.idempotentReplay());
            assertEquals(20_000L, col.appliedToIncomePiastres());
            assertEquals(50_000L, col.appliedToPrincipalPiastres());
            assertEquals(950_000L, col.remainingPrincipalPiastres());
            assertEquals(0L, col.remainingAccruedIncomePiastres());
            assertEquals(950_000L, P2TestSupport.contractGlBalance(conn, fx.runId(), Book.CONV, "1200", Side.D, loan.id()));
            assertEquals(0L, P2TestSupport.contractGlBalance(conn, fx.runId(), Book.CONV, "1240", Side.D, loan.id()));

            // Replay collection is idempotent
            CollectionResult colReplay = credit.collectLoanPayment(conn, ctx, loan.id(), "PAY-700", 70_000L);
            assertTrue(colReplay.idempotentReplay());
            assertEquals(950_000L, P2TestSupport.contractGlBalance(conn, fx.runId(), Book.CONV, "1200", Side.D, loan.id()));

            assertTrue(PositionService.verifyPositions(conn, fx.runId()).isClean());
            conn.commit();
        }
    }

    @Test
    void depositsAc04Term36500At5Percent20DaysPays36600AndRejectsUnquotedBreakPlusAc03Savings() throws Exception {
        AccessService access = P2TestSupport.newAccessService();
        ConventionalDepositService deposits = new ConventionalDepositService(access);

        try (Connection conn = P2TestSupport.openConnection()) {
            P2Fixture fx = P2TestSupport.seedBaseRun(conn, access);
            ProductContext ctx = new ProductContext(fx.runId(), fx.opsActorId(), UUID.randomUUID(),
                    "ORG-1", P2TestSupport.DAY_1_MORNING);

            // AC04: Deposit 36,500 EGP (3,650,000) @ 5% actual/365 for 20 days -> accrue 100 EGP (10,000) -> pay 36,600 EGP (3,660,000)
            long startBal = PositionService.getPosition(conn, fx.runId(), fx.convAccountId()).orElseThrow().booked();
            LocalDate matDate = P2TestSupport.DAY_1.plusDays(20);
            ContractView td = deposits.openTermDeposit(conn, ctx, "AC04-FIX-1", fx.tplAc04(),
                    fx.convAccountId(), fx.customerPersonId(), null,
                    3_650_000L, new BigDecimal("0.05"), P2TestSupport.DAY_1, matDate);
            assertEquals(startBal - 3_650_000L, PositionService.getPosition(conn, fx.runId(), fx.convAccountId()).orElseThrow().booked());
            assertEquals(3_650_000L, P2TestSupport.contractGlBalance(conn, fx.runId(), Book.CONV, "2030", Side.C, td.id()));

            AccrualResult tdAcc = deposits.accrueTermInterest(conn, ctx, td.id(), matDate, 20);
            assertEquals(10_000L, tdAcc.amountPiastres(), "36,500 @ 5% for 20/365 = 100 EGP exact");
            assertEquals(10_000L, P2TestSupport.contractGlBalance(conn, fx.runId(), Book.CONV, "2040", Side.C, td.id()));

            // Adversarial: unscheduled break without quoted settlement is REJECTED!
            ProductException unquoted = assertThrows(ProductException.class,
                    () -> deposits.breakTermDeposit(conn, ctx, td.id(), null, null));
            assertEquals(ProductErrorCode.UNQUOTED_BREAK_REJECTED, unquoted.code());

            // Mature at maturity date -> pays 36,600 EGP back to current (+100 EGP net over startBal)
            ContractView matured = deposits.matureTermDeposit(conn, ctx, td.id(), matDate);
            assertEquals("MATURED", matured.state());
            assertEquals(startBal + 10_000L, PositionService.getPosition(conn, fx.runId(), fx.convAccountId()).orElseThrow().booked());
            assertEquals(0L, P2TestSupport.contractGlBalance(conn, fx.runId(), Book.CONV, "2030", Side.C, td.id()));
            assertEquals(0L, P2TestSupport.contractGlBalance(conn, fx.runId(), Book.CONV, "2040", Side.C, td.id()));

            // AC03 Savings: accrue & credit on scheduled date; replaying cutoff cannot double credit
            ContractView sav = deposits.openSavingsContract(conn, ctx, "AC03-FIX-1", fx.tplAc03(),
                    fx.convSavingsAccountId(), fx.customerPersonId(), new BigDecimal("0.073"), P2TestSupport.DAY_1);
            // 1,000,000 * 0.073 * 5 / 365 = 1,000 piastres (10 EGP)
            AccrualResult savAcc = deposits.accrueSavingsInterest(conn, ctx, sav.id(), P2TestSupport.DAY_1.plusDays(5), 1_000_000L, 5);
            assertEquals(1_000L, savAcc.amountPiastres());
            AccrualResult savCred1 = deposits.creditSavingsInterest(conn, ctx, sav.id(), P2TestSupport.DAY_1.plusDays(5));
            AccrualResult savCred2 = deposits.creditSavingsInterest(conn, ctx, sav.id(), P2TestSupport.DAY_1.plusDays(5));
            assertTrue(savCred2.idempotentReplay());
            assertEquals(savCred1.journalId(), savCred2.journalId());
            assertEquals(1_001_000L, PositionService.getPosition(conn, fx.runId(), fx.convSavingsAccountId()).orElseThrow().booked());

            assertTrue(PositionService.verifyPositions(conn, fx.runId()).isClean());
            conn.commit();
        }
    }

    @Test
    void overdraft100Spend80Reject21Allow20AndSweepRepaymentPlusCd02RevolvingCard() throws Exception {
        AccessService access = P2TestSupport.newAccessService();
        ExposureControlService exposure = new ExposureControlService(access);
        ConventionalCreditService credit = new ConventionalCreditService(access, exposure);

        try (Connection conn = P2TestSupport.openConnection()) {
            P2Fixture fx = P2TestSupport.seedBaseRun(conn, access);
            ProductContext ctx = new ProductContext(fx.runId(), fx.opsActorId(), UUID.randomUUID(),
                    "ORG-1", P2TestSupport.DAY_1_MORNING);

            // CHART.md & TICKETS.md P2: 100 EGP (10,000) overdraft on zero-deposit account
            ContractView od = credit.openOverdraftFacility(conn, ctx, "CR03-OD-100", fx.tplCr03(),
                    fx.convZeroAccountId(), fx.customerPersonId(), null, null,
                    10_000L, new BigDecimal("0.15"), P2TestSupport.DAY_1, P2TestSupport.DAY_1.plusYears(1));

            // Spend 80 EGP (8,000) -> J07 supplies 80 atomically; GL 1220 carries 80
            credit.spendUsingOverdraft(conn, ctx, od.id(), fx.convCounterpartyAccountId(), "SPEND-80", 8_000L);
            assertEquals(8_000L, P2TestSupport.contractGlBalance(conn, fx.runId(), Book.CONV, "1220", Side.D, od.id()));
            assertEquals(8_000L, PositionService.getPosition(conn, fx.runId(), fx.convZeroAccountId()).orElseThrow().overdraftUtilized());

            // Adversarial: reject 21 EGP (2,100) beyond remaining 20 EGP (2,000) headroom!
            ProductException overOd = assertThrows(ProductException.class,
                    () -> credit.spendUsingOverdraft(conn, ctx, od.id(), fx.convCounterpartyAccountId(), "SPEND-21", 2_100L));
            assertEquals(ProductErrorCode.OVERDRAFT_EXCEEDED, overOd.code());

            // Allow 20 EGP (2,000) -> GL 1220 carries 100 (10,000)
            credit.spendUsingOverdraft(conn, ctx, od.id(), fx.convCounterpartyAccountId(), "SPEND-20", 2_000L);
            assertEquals(10_000L, P2TestSupport.contractGlBalance(conn, fx.runId(), Book.CONV, "1220", Side.D, od.id()));

            // Incoming 60 EGP (6,000) deposit -> swept to 1220 -> restores ONLY 60 EGP principal (1220 = 4,000)
            UUID stmtEv = LedgerService.createEvidence(conn, fx.runId(), "SETTLEMENT_STATEMENT", "OD-IN-60", 1,
                    ProductGovernance.sha256Hex("od-in-60"), "SIM", fx.systemActorId(), UUID.randomUUID());
            LedgerService.post(conn, new PostingRequest(
                    fx.runId(), "od:inflow:60", JournalKind.ORDINARY, "J04", fx.periodId(), null, null,
                    P2TestSupport.DAY_1, P2TestSupport.DAY_1_MORNING, "OD:IN:60", "EGP", fx.systemActorId(), UUID.randomUUID(),
                    List.of(
                            PostingLine.forGl("1100", Book.CONV, fx.branchA(), Side.D, 6_000L, LineDetailRef.evidence(stmtEv)),
                            PostingLine.forAccount("2010", Book.CONV, fx.branchA(), fx.convZeroAccountId(), Side.C, 6_000L)
                    )));
            credit.sweepOverdraftRepayment(conn, ctx, od.id(), "SWEEP-60", 6_000L);
            assertEquals(4_000L, P2TestSupport.contractGlBalance(conn, fx.runId(), Book.CONV, "1220", Side.D, od.id()));
            assertEquals(6_000L, PositionService.getPosition(conn, fx.runId(), fx.convZeroAccountId()).orElseThrow().unusedOverdraft());

            // CD02 Revolving Credit Card: capture within limit, reject over-limit, issue statement, repay principal
            ContractView rcard = credit.openRevolvingCard(conn, ctx, "CD02-CARD-1", fx.tplCd02(),
                    fx.convAccountId(), fx.customerPersonId(), null, 50_000L,
                    new BigDecimal("0.20"), P2TestSupport.DAY_1, P2TestSupport.DAY_1.plusYears(2));
            // Create synthetic card instruction to satisfy GL 2110 instruction detail requirement
            UUID cardInstId = UUID.randomUUID();
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO payments.instruction (
                        run, id, kind, initiating_party, initiating_party_kind, client_instruction_id,
                        creation_hash, maker, state, current_revision, actor, correlation
                    ) VALUES (?, ?, 'HOLD', ?, 'PERSON', 'CD02-INST-1', ?, ?, 'POSTED', 1, ?, ?)
                    """)) {
                ps.setObject(1, fx.runId());
                ps.setObject(2, cardInstId);
                ps.setObject(3, fx.customerPersonId());
                ps.setString(4, ProductGovernance.sha256Hex("cd02-inst-1"));
                ps.setObject(5, fx.opsActorId());
                ps.setObject(6, fx.opsActorId());
                ps.setObject(7, UUID.randomUUID());
                ps.executeUpdate();
            }
            rcard = credit.captureRevolvingCard(conn, ctx, rcard.id(), cardInstId, "CAP-40K", 40_000L);
            assertEquals(40_000L, rcard.principalPiastres());
            ContractView rcardRef = rcard;
            ProductException overLimit = assertThrows(ProductException.class,
                    () -> credit.captureRevolvingCard(conn, ctx, rcardRef.id(), cardInstId, "CAP-OVER", 15_000L));
            assertEquals(ProductErrorCode.CARD_LIMIT_EXCEEDED, overLimit.code());
            credit.issueRevolvingStatement(conn, ctx, rcard.id(), P2TestSupport.DAY_1.plusDays(30),
                    P2TestSupport.DAY_1.plusDays(50), 5_000L);
            rcard = credit.collectRevolvingCardPayment(conn, ctx, rcard.id(), "PAY-15K", 15_000L);
            assertEquals(25_000L, rcard.principalPiastres());
            assertEquals(25_000L, P2TestSupport.contractGlBalance(conn, fx.runId(), Book.CONV, "1230", Side.D, rcard.id()));

            assertTrue(PositionService.verifyPositions(conn, fx.runId()).isClean());
            conn.commit();
        }
    }

    @Test
    void eg04IndirectInsiderRestrictionAndConcurrentConsolidatedExposureAggregation() throws Exception {
        AccessService access = P2TestSupport.newAccessService();
        ExposureControlService exposure = new ExposureControlService(access);
        ConventionalCreditService credit = new ConventionalCreditService(access, exposure);

        UUID runId;
        UUID tplCr02;
        UUID acctId;
        UUID opsActor;
        UUID subCo = UUID.randomUUID();
        UUID parentCo = UUID.randomUUID();
        UUID directorPerson = UUID.randomUUID();
        UUID groupRef = UUID.randomUUID();
        UUID cleanCo = UUID.randomUUID();

        try (Connection conn = P2TestSupport.openConnection()) {
            P2Fixture fx = P2TestSupport.seedBaseRun(conn, access);
            runId = fx.runId();
            tplCr02 = fx.tplCr02();
            acctId = fx.convCounterpartyAccountId();
            opsActor = fx.opsActorId();

            ProductContext ctx = new ProductContext(runId, opsActor, UUID.randomUUID(), "ORG-1", P2TestSupport.DAY_1_MORNING);
            // Set up indirect ownership chain: subCo <- parentCo <- directorPerson (registered as insider!)
            access.organization().createPerson(conn, runId, directorPerson, "Board Director", "ACTIVE", "SYN-DIR-" + runId);
            access.organization().createCompany(conn, runId, parentCo, "CR-PAR-" + runId, "Holding Co", "ACTIVE");
            access.organization().createCompany(conn, runId, subCo, "CR-SUB-" + runId, "Operating Sub Co", "ACTIVE");
            access.organization().createCompany(conn, runId, cleanCo, "CR-CLN-" + runId, "Clean SME Co", "ACTIVE");

            // Insert ownership links: parentCo owns 100% of subCo; directorPerson owns 60% of parentCo
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO organization.ownership (run, id, company, owner, parent, share, effective)
                    VALUES (?, ?, ?, NULL, ?, 1.0, ?),
                           (?, ?, ?, ?, NULL, 0.6, ?)
                    """)) {
                ps.setObject(1, runId);
                ps.setObject(2, UUID.randomUUID());
                ps.setObject(3, subCo);
                ps.setObject(4, parentCo);
                ps.setDate(5, Date.valueOf(P2TestSupport.DAY_1.minusDays(30)));
                ps.setObject(6, runId);
                ps.setObject(7, UUID.randomUUID());
                ps.setObject(8, parentCo);
                ps.setObject(9, directorPerson);
                ps.setDate(10, Date.valueOf(P2TestSupport.DAY_1.minusDays(30)));
                ps.executeUpdate();
            }

            exposure.registerRelatedParty(conn, ctx, directorPerson, "DIRECTOR", true, P2TestSupport.DAY_1.minusDays(30), null);

            // 1. Missing credit report for subCo -> CREDIT_REPORT_MISSING_OR_EXPIRED
            ProductException noReport = assertThrows(ProductException.class,
                    () -> credit.originateLoan(conn, ctx, "CR02", "CR02-NOREP", tplCr02, acctId,
                            null, subCo, null, 50_000L, new BigDecimal("0.12"), P2TestSupport.DAY_1, 6, false, null));
            assertEquals(ProductErrorCode.CREDIT_REPORT_MISSING_OR_EXPIRED, noReport.code());

            exposure.recordCreditReport(conn, ctx, null, subCo, "CR-REP-SUB", 710, P2TestSupport.DAY_1.plusDays(60), null);
            exposure.recordCreditReport(conn, ctx, null, cleanCo, "CR-REP-CLN", 760, P2TestSupport.DAY_1.plusDays(60), null);

            // 2. Indirect insider ownership -> RELATED_PARTY_BREACH without statutory exception!
            ProductException insiderEx = assertThrows(ProductException.class,
                    () -> credit.originateLoan(conn, ctx, "CR02", "CR02-INSIDER", tplCr02, acctId,
                            null, subCo, null, 50_000L, new BigDecimal("0.12"), P2TestSupport.DAY_1, 6, false, null));
            assertEquals(ProductErrorCode.RELATED_PARTY_BREACH, insiderEx.code());

            // With documented statutory exception digest -> permitted & flagged
            String resDigest = ProductGovernance.sha256Hex("board-statutory-exception-resolution-1");
            ContractView excLoan = credit.originateLoan(conn, ctx, "CR02", "CR02-INSIDER-EXC", tplCr02, acctId,
                    null, subCo, null, 50_000L, new BigDecimal("0.12"), P2TestSupport.DAY_1, 6, true, resDigest);
            assertTrue(excLoan.isInsiderException());

            // 3. Configure consolidated exposure group cap = 100,000 piastres for concurrent race test
            exposure.setExposureGroupLimit(conn, ctx, groupRef, 100_000L);
            conn.commit();
        }

        // Concurrent race: two facilities of 60,000 and 50,000 against group cap 100,000 -> EXACTLY ONE commits!
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        Future<Boolean> f1 = pool.submit(() -> runConcurrentFacility(runId, opsActor, tplCr02, acctId, cleanCo, groupRef, "CR02-RACE-1", 60_000L, ready, go));
        Future<Boolean> f2 = pool.submit(() -> runConcurrentFacility(runId, opsActor, tplCr02, acctId, cleanCo, groupRef, "CR02-RACE-2", 50_000L, ready, go));
        ready.await();
        go.countDown();
        boolean r1 = f1.get();
        boolean r2 = f2.get();
        pool.shutdownNow();

        assertTrue(r1 ^ r2, "Exactly one concurrent over-limit facility must commit (r1=" + r1 + ", r2=" + r2 + ")");
    }

    private static boolean runConcurrentFacility(
            UUID runId, UUID actorId, UUID tplCr02, UUID acctId, UUID companyId, UUID groupRef,
            String ref, long amount, CountDownLatch ready, CountDownLatch go) throws Exception {
        AccessService access = P2TestSupport.newAccessService();
        ExposureControlService exp = new ExposureControlService(access);
        ConventionalCreditService credit = new ConventionalCreditService(access, exp);
        try (Connection conn = P2TestSupport.openConnection()) {
            ready.countDown();
            go.await();
            try {
                ProductContext ctx = new ProductContext(runId, actorId, UUID.randomUUID(), "ORG-1", P2TestSupport.DAY_1_MORNING);
                credit.originateLoan(conn, ctx, "CR02", ref, tplCr02, acctId, null, companyId, groupRef,
                        amount, new BigDecimal("0.11"), P2TestSupport.DAY_1, 6, false, null);
                conn.commit();
                return true;
            } catch (ProductException ex) {
                conn.rollback();
                if (ex.code() == ProductErrorCode.EXPOSURE_LIMIT_EXCEEDED) {
                    return false;
                }
                throw ex;
            }
        }
    }
}
