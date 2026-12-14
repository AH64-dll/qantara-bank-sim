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
import bank.contracts.ApprovalRequest;
import bank.contracts.ApprovalResponse;
import bank.contracts.Money;
import bank.contracts.ReversalRequest;
import bank.contracts.TransferRequest;
import bank.payments.day.PaymentModels.ReversalResult;
import bank.payments.day.PaymentModels.TransferResult;
import bank.payments.day.PaymentService;
import bank.products.P2TestSupport.P2Fixture;
import bank.products.common.ExposureControlService;
import bank.products.common.ProductErrorCode;
import bank.products.common.ProductException;
import bank.products.common.ProductGovernance;
import bank.products.common.ProductModels.AccrualResult;
import bank.products.common.ProductModels.CollectionResult;
import bank.products.common.ProductModels.ContractView;
import bank.products.common.ProductModels.ProductContext;
import bank.products.common.ProductModels.RevolvingHoldView;
import bank.products.common.ProductModels.RevolvingStatementView;
import bank.products.common.ProductModels.TermBreakQuoteView;
import bank.products.conventional.ConventionalCreditService;
import bank.products.conventional.ConventionalDepositService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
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
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

/**
 * P2 Acceptance Tests: Conventional Deposits (AC03, AC04), Conventional Credit
 * (CR01, CR02, CR03 Overdraft, CD02 Revolving Card), Dual-Book Fixture 3 Cross-Book J03 Transfer,
 * and EG04 consolidated exposure & indirect insider controls.
 */
public final class ConventionalProductsAcceptanceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void dualBookFixture1ConventionalLoan10000At10Percent73DaysAccrues200And700PaymentLeaves9500() throws Exception {
        JsonNode fixture1 = MAPPER.readTree(Files.readString(Path.of("acceptance/fixtures/dual-book.json")))
                .path("scenarios").path("conventionalLoanAccrual");
        long fxPrincipal = fixture1.path("principalPiastres").asLong();
        BigDecimal fxRate = new BigDecimal(fixture1.path("annualRatePercent").asText()).movePointLeft(2);
        int fxDays = fixture1.path("daysElapsed").asInt();
        long fxExpectedAccrued = fixture1.path("accruedInterestPiastres").asLong();
        long fxExpectedAfterRepeat = fixture1.path("accruedInterestAfterRepeatingClosePiastres").asLong();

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
                    fxPrincipal, fxRate, P2TestSupport.DAY_1, 10, false, null);
            assertEquals(fxPrincipal, P2TestSupport.contractGlBalance(conn, fx.runId(), Book.CONV, "1200", Side.D, loan.id()));

            // After 73 days without repayment: accrued interest = 200 EGP (20,000 piastres) exact!
            LocalDate day73 = P2TestSupport.DAY_1.plusDays(fxDays);
            AccrualResult acc = credit.accrueLoanInterest(conn, ctx, loan.id(), day73, fxDays);
            assertFalse(acc.idempotentReplay());
            assertEquals(fxExpectedAccrued, acc.amountPiastres());
            assertEquals(fxExpectedAccrued, P2TestSupport.contractGlBalance(conn, fx.runId(), Book.CONV, "1240", Side.D, loan.id()));
            assertEquals(fxExpectedAccrued, P2TestSupport.contractGlBalance(conn, fx.runId(), Book.CONV, "4010", Side.C, loan.id()));

            // Repeating close/accrual leaves amount unchanged at 20,000 piastres (200 EGP)
            AccrualResult accReplay = credit.accrueLoanInterest(conn, ctx, loan.id(), day73, fxDays);
            assertTrue(accReplay.idempotentReplay());
            assertEquals(acc.journalId(), accReplay.journalId());
            assertEquals(fxExpectedAfterRepeat, P2TestSupport.contractGlBalance(conn, fx.runId(), Book.CONV, "1240", Side.D, loan.id()));

            // PRODUCTS.md CR01: 700 EGP (70,000) payment allocated 200 interest then 500 principal -> 9,500 principal, 0 unpaid interest!
            CollectionResult col = credit.collectLoanPayment(conn, ctx, loan.id(), "PAY-700", 70_000L);
            assertFalse(col.idempotentReplay());
            assertEquals(20_000L, col.appliedToIncomePiastres());
            assertEquals(50_000L, col.appliedToPrincipalPiastres());
            assertEquals(950_000L, col.remainingPrincipalPiastres());
            assertEquals(0L, col.remainingAccruedIncomePiastres());
            assertEquals(950_000L, P2TestSupport.contractGlBalance(conn, fx.runId(), Book.CONV, "1200", Side.D, loan.id()));
            assertEquals(0L, P2TestSupport.contractGlBalance(conn, fx.runId(), Book.CONV, "1240", Side.D, loan.id()));

            // Replay collection is idempotent (and conflicting amount rejects!)
            CollectionResult colReplay = credit.collectLoanPayment(conn, ctx, loan.id(), "PAY-700", 70_000L);
            assertTrue(colReplay.idempotentReplay());
            assertEquals(950_000L, P2TestSupport.contractGlBalance(conn, fx.runId(), Book.CONV, "1200", Side.D, loan.id()));
            ProductException conflictingReplay = assertThrows(ProductException.class,
                    () -> credit.collectLoanPayment(conn, ctx, loan.id(), "PAY-700", 75_000L));
            assertEquals(ProductErrorCode.CONFLICT, conflictingReplay.code());

            assertTrue(PositionService.verifyPositions(conn, fx.runId()).isClean());
            conn.commit();
        }
    }

    @Test
    void dualBookFixture3CrossBook300TransferEliminatesAcrossBooksAndReversesOnce() throws Exception {
        JsonNode fixture3 = MAPPER.readTree(Files.readString(Path.of("acceptance/fixtures/dual-book.json")))
                .path("scenarios").path("crossBookTransfer");
        long transferAmt = fixture3.path("amountPiastres").asLong();
        long expectedElim = fixture3.path("matchedInternalEliminationPiastres").asLong();
        assertEquals(30_000L, transferAmt);

        AccessService access = P2TestSupport.newAccessService();
        DataSource ds = P2TestSupport.newDataSource();
        PaymentService payments = new PaymentService(ds, access);

        P2Fixture fx;
        long convOpening;
        long islOpening;
        try (Connection conn = P2TestSupport.openConnection()) {
            fx = P2TestSupport.seedBaseRun(conn, access);
            convOpening = PositionService.getPosition(conn, fx.runId(), fx.convAccountId()).orElseThrow().booked();
            islOpening = PositionService.getPosition(conn, fx.runId(), fx.islAccountId()).orElseThrow().booked();
        }

        // 1. Transfer 300 EGP (30,000 piastres) from CONV deposit to ISL deposit -> atomic J03 pair (2120 CONV / 1120 ISL).
        TransferRequest xbookReq = new TransferRequest("fix3-xbook-300", "P2-CONV-001", "P2-ISL-001",
                new Money("EGP", Long.toString(transferAmt)));
        TransferResult res = payments.submitTransfer(
                bank.payments.day.PaymentContext.of(fx.runId(), fx.customerActorId(), P2TestSupport.DAY_1_MORNING, "fix3-key-1"),
                xbookReq);
        assertTrue(res.posted());
        assertTrue(res.crossBook());
        assertNotNull(res.reciprocalPairId());

        // Lost reply retry with same requestKey AND fresh requestKey with same clientInstructionId -> one economic effect!
        TransferResult retrySameKey = payments.submitTransfer(
                bank.payments.day.PaymentContext.of(fx.runId(), fx.customerActorId(), P2TestSupport.DAY_1_MORNING.plusSeconds(5), "fix3-key-1"),
                xbookReq);
        assertEquals(res.journalId(), retrySameKey.journalId());
        TransferResult retryFreshKey = payments.submitTransfer(
                bank.payments.day.PaymentContext.of(fx.runId(), fx.customerActorId(), P2TestSupport.DAY_1_MORNING.plusSeconds(10), "fix3-key-lost-reply"),
                xbookReq);
        assertEquals(res.instructionId(), retryFreshKey.instructionId());
        assertEquals(res.journalId(), retryFreshKey.journalId());

        try (Connection conn = P2TestSupport.openConnection()) {
            long convAfter = PositionService.getPosition(conn, fx.runId(), fx.convAccountId()).orElseThrow().booked();
            long islAfter = PositionService.getPosition(conn, fx.runId(), fx.islAccountId()).orElseThrow().booked();
            assertEquals(convOpening - transferAmt, convAfter);
            assertEquals(islOpening + transferAmt, islAfter);
            assertEquals(0L, (convAfter + islAfter) - (convOpening + islOpening));

            long gl2120 = P2TestSupport.bookGlBalance(conn, fx.runId(), Book.CONV, "2120", Side.C);
            long gl1120 = P2TestSupport.bookGlBalance(conn, fx.runId(), Book.ISL, "1120", Side.D);
            assertEquals(expectedElim, gl2120);
            assertEquals(expectedElim, gl1120);
            assertEquals(0L, gl1120 - gl2120);
        }

        // 2. Maker requests full cross-book reversal; independent checker approves once -> both books return to opening!
        ReversalResult revReq = payments.requestReversal(
                bank.payments.day.PaymentContext.of(fx.runId(), fx.opsActorId(), P2TestSupport.DAY_1_MORNING.plusSeconds(20), "fix3-rev-req"),
                res.instructionId(), new ReversalRequest("fix3-rev-1", new Money("EGP", "30000"), "Fixture 3 reversal"));
        ApprovalResponse revOk = payments.decideReversal(
                bank.payments.day.PaymentContext.of(fx.runId(), fx.approver2ActorId(), P2TestSupport.DAY_1_MORNING.plusSeconds(30), "fix3-rev-ok"),
                revReq.instructionId(), new ApprovalRequest(1L, "APPROVE"));
        assertTrue(revOk.posted());

        try (Connection conn = P2TestSupport.openConnection()) {
            assertEquals(convOpening, PositionService.getPosition(conn, fx.runId(), fx.convAccountId()).orElseThrow().booked());
            assertEquals(islOpening, PositionService.getPosition(conn, fx.runId(), fx.islAccountId()).orElseThrow().booked());
            assertEquals(0L, P2TestSupport.bookGlBalance(conn, fx.runId(), Book.CONV, "2120", Side.C));
            assertEquals(0L, P2TestSupport.bookGlBalance(conn, fx.runId(), Book.ISL, "1120", Side.D));
            assertTrue(PositionService.verifyPositions(conn, fx.runId()).isClean());
        }
    }

    @Test
    void depositsAc04Term36500At5Percent20DaysPays36600QuotedBreakConsentRenewalAndAc03Savings() throws Exception {
        AccessService access = P2TestSupport.newAccessService();
        ConventionalDepositService deposits = new ConventionalDepositService(access);
        ConventionalCreditService credit = new ConventionalCreditService(access, new ExposureControlService(access));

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

            // Adversarial: unscheduled break without persisted quote is REJECTED!
            ProductException unquoted = assertThrows(ProductException.class,
                    () -> deposits.breakTermDeposit(conn, ctx, td.id(), null));
            assertEquals(ProductErrorCode.UNQUOTED_BREAK_REJECTED, unquoted.code());
            ProductException missingQuote = assertThrows(ProductException.class,
                    () -> deposits.breakTermDeposit(conn, ctx, td.id(), "NONEXISTENT-QUOTE"));
            assertEquals(ProductErrorCode.UNQUOTED_BREAK_REJECTED, missingQuote.code());

            // Mature at maturity date -> pays 36,600 EGP back to current (+100 EGP net over startBal)
            ContractView matured = deposits.matureTermDeposit(conn, ctx, td.id(), matDate);
            assertEquals("MATURED", matured.state());
            assertEquals(startBal + 10_000L, PositionService.getPosition(conn, fx.runId(), fx.convAccountId()).orElseThrow().booked());
            assertEquals(0L, P2TestSupport.contractGlBalance(conn, fx.runId(), Book.CONV, "2030", Side.C, td.id()));
            assertEquals(0L, P2TestSupport.contractGlBalance(conn, fx.runId(), Book.CONV, "2040", Side.C, td.id()));

            // AC04 Quoted break & renewal with consent vs missing consent:
            ContractView td2 = deposits.openTermDeposit(conn, ctx, "AC04-BRK-1", fx.tplAc04(),
                    fx.convAccountId(), fx.customerPersonId(), null,
                    365_000L, new BigDecimal("0.10"), P2TestSupport.DAY_1, P2TestSupport.DAY_1.plusDays(30));
            deposits.accrueTermInterest(conn, ctx, td2.id(), P2TestSupport.DAY_1.plusDays(10), 10); // 1,000 piastres accrued
            // Renewal without customer consent -> CONSENT_REQUIRED
            ProductException noConsent = assertThrows(ProductException.class,
                    () -> deposits.renewTermDeposit(conn, ctx, td2.id(), "AC04-REN-BAD", fx.tplAc04(),
                            new BigDecimal("0.08"), P2TestSupport.DAY_1.plusDays(30), P2TestSupport.DAY_1.plusDays(60), true, null));
            assertEquals(ProductErrorCode.CONSENT_REQUIRED, noConsent.code());

            // Expired quote rejected, valid quote pays 400 and forfeits 600 back to 5010
            TermBreakQuoteView expiredQ = deposits.quoteTermBreak(conn, ctx, td2.id(), "Q-EXP", 400L,
                    P2TestSupport.DAY_1_MORNING.plusSeconds(30));
            ProductContext afterExpCtx = new ProductContext(fx.runId(), fx.opsActorId(), UUID.randomUUID(),
                    "ORG-1", P2TestSupport.DAY_1_MORNING.plusSeconds(60));
            ProductException expBreak = assertThrows(ProductException.class,
                    () -> deposits.breakTermDeposit(conn, afterExpCtx, td2.id(), expiredQ.quoteRef()));
            assertEquals(ProductErrorCode.UNQUOTED_BREAK_REJECTED, expBreak.code());

            TermBreakQuoteView validQ = deposits.quoteTermBreak(conn, ctx, td2.id(), "Q-OK", 400L,
                    P2TestSupport.DAY_1_MORNING.plusSeconds(3600));
            assertEquals(600L, validQ.forfeitedInterestPiastres());
            ContractView broken = deposits.breakTermDeposit(conn, ctx, td2.id(), validQ.quoteRef());
            assertEquals("BROKEN", broken.state());
            assertEquals(0L, P2TestSupport.contractGlBalance(conn, fx.runId(), Book.CONV, "2030", Side.C, td2.id()));
            assertEquals(0L, P2TestSupport.contractGlBalance(conn, fx.runId(), Book.CONV, "2040", Side.C, td2.id()));
            assertEquals(400L, P2TestSupport.contractGlBalance(conn, fx.runId(), Book.CONV, "5010", Side.D, td2.id()));

            // Renewal WITH consent at maturity
            LocalDate mat3 = P2TestSupport.DAY_1.plusDays(10);
            ContractView td3 = deposits.openTermDeposit(conn, ctx, "AC04-REN-SRC", fx.tplAc04(),
                    fx.convAccountId(), fx.customerPersonId(), null,
                    365_000L, new BigDecimal("0.10"), P2TestSupport.DAY_1, mat3);
            deposits.accrueTermInterest(conn, ctx, td3.id(), mat3, 10); // 1,000 accrued
            ContractView renewed = deposits.renewTermDeposit(conn, ctx, td3.id(), "AC04-REN-DST", fx.tplAc04(),
                    new BigDecimal("0.09"), mat3, mat3.plusDays(20), true, "CONSENT-CUST-991");
            assertEquals("ACTIVE", renewed.state());
            assertEquals(366_000L, renewed.principalPiastres());

            // Breaking a non-AC04 contract is rejected (INVALID_BOOK)
            ContractView cr01 = credit.originateLoan(conn, ctx, "CR01", "CR01-NOBRK", fx.tplCr01(),
                    fx.convAccountId(), fx.customerPersonId(), null, null, 100_000L, new BigDecimal("0.10"),
                    P2TestSupport.DAY_1, 2, false, null);
            ProductException wrongProdBrk = assertThrows(ProductException.class,
                    () -> deposits.breakTermDeposit(conn, ctx, cr01.id(), "ANY"));
            assertEquals(ProductErrorCode.INVALID_BOOK, wrongProdBrk.code());

            // AC03 Savings: reject accrual beyond actual booked balance; valid accrue & credit; replay succeeds after 0 balance
            ContractView sav = deposits.openSavingsContract(conn, ctx, "AC03-FIX-1", fx.tplAc03(),
                    fx.convSavingsAccountId(), fx.customerPersonId(), new BigDecimal("0.073"), P2TestSupport.DAY_1);
            ProductException overSav = assertThrows(ProductException.class,
                    () -> deposits.accrueSavingsInterest(conn, ctx, sav.id(), P2TestSupport.DAY_1.plusDays(5), 5_000_000L, 5));
            assertEquals(ProductErrorCode.INVALID_INPUT, overSav.code());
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
    void overdraft100Spend80Reject21Allow20AndSweepRepaymentPlusCd02RevolvingCardFullLifecycle() throws Exception {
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

            // CD02 Revolving Credit Card: authorize hold -> partial capture releasing remainder -> settle -> accrue interest ->
            // issue statement -> repay (headroom reopens ONLY for principal paid!) -> refund excess over debt to 2010!
            ContractView rcard = credit.openRevolvingCard(conn, ctx, "CD02-CARD-1", fx.tplCd02(),
                    fx.convAccountId(), fx.customerPersonId(), null, 50_000L,
                    new BigDecimal("0.365"), P2TestSupport.DAY_1, P2TestSupport.DAY_1.plusYears(2));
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

            // Hold 20,000 (30,000 free headroom remaining), reject hold of 31,000, partial capture 15,000 releases 5,000 unused hold!
            RevolvingHoldView hold1 = credit.authorizeRevolvingCard(conn, ctx, rcard.id(), "HOLD-20K", 20_000L,
                    P2TestSupport.DAY_1_MORNING.plusSeconds(3600));
            assertEquals("ACTIVE", hold1.status());
            ContractView rcardRef0 = rcard;
            ProductException overHold = assertThrows(ProductException.class,
                    () -> credit.authorizeRevolvingCard(conn, ctx, rcardRef0.id(), "HOLD-OVER", 31_000L,
                            P2TestSupport.DAY_1_MORNING.plusSeconds(3600)));
            assertEquals(ProductErrorCode.CARD_LIMIT_EXCEEDED, overHold.code());

            rcard = credit.captureRevolvingCard(conn, ctx, rcard.id(), cardInstId, "HOLD-20K", "CAP-15K", 15_000L);
            assertEquals(15_000L, rcard.principalPiastres());
            assertEquals(0L, rcard.reservedLimitPiastres());

            // Direct capture 25,000 -> total principal 40,000; remaining headroom = 10,000 -> reject 15,000
            rcard = credit.captureRevolvingCard(conn, ctx, rcard.id(), cardInstId, "CAP-25K", 25_000L);
            assertEquals(40_000L, rcard.principalPiastres());
            ContractView rcardRef = rcard;
            ProductException overLimit = assertThrows(ProductException.class,
                    () -> credit.captureRevolvingCard(conn, ctx, rcardRef.id(), cardInstId, "CAP-OVER", 15_000L));
            assertEquals(ProductErrorCode.CARD_LIMIT_EXCEEDED, overLimit.code());

            // Settle capture (2110 -> 1100)
            credit.settleRevolvingCardCapture(conn, ctx, rcard.id(), cardInstId, "SET-40K", 40_000L);
            assertEquals(0L, P2TestSupport.contractGlBalance(conn, fx.runId(), Book.CONV, "2110", Side.C, rcard.id()));

            // Accrue 10 days card interest: 40,000 * 0.365 * 10 / 365 = 400 piastres
            AccrualResult cardInt = credit.accrueRevolvingCardInterest(conn, ctx, rcard.id(), P2TestSupport.DAY_1.plusDays(10), 10);
            assertEquals(400L, cardInt.amountPiastres());

            // Issue statement & replay statement -> returns identical persisted record
            RevolvingStatementView stmt = credit.issueRevolvingStatement(conn, ctx, rcard.id(),
                    P2TestSupport.DAY_1.plusDays(30), P2TestSupport.DAY_1.plusDays(50), 5_000L);
            RevolvingStatementView stmtReplay = credit.issueRevolvingStatement(conn, ctx, rcard.id(),
                    P2TestSupport.DAY_1.plusDays(30), P2TestSupport.DAY_1.plusDays(50), 9_999L);
            assertEquals(stmt.minimumDuePiastres(), stmtReplay.minimumDuePiastres());

            // Repay 10,000 -> allocates 400 to 1240 interest + 9,600 to 1230 principal -> principal = 30,400, headroom = 19,600 (NOT 20,000!)
            rcard = credit.collectRevolvingCardPayment(conn, ctx, rcard.id(), "PAY-10K", 10_000L);
            assertEquals(30_400L, rcard.principalPiastres());
            assertEquals(0L, rcard.accruedIncomePiastres());
            assertEquals(30_400L, P2TestSupport.contractGlBalance(conn, fx.runId(), Book.CONV, "1230", Side.D, rcard.id()));
            ContractView rcardAfterPay = rcard;
            ProductException interestNoHeadroom = assertThrows(ProductException.class,
                    () -> credit.captureRevolvingCard(conn, ctx, rcardAfterPay.id(), cardInstId, "CAP-19601", 19_601L));
            assertEquals(ProductErrorCode.CARD_LIMIT_EXCEEDED, interestNoHeadroom.code());

            // Merchant refund of 32,400 exceeds 30,400 debt by 2,000 -> zeros 1230 and credits 2,000 excess to 2010 deposit!
            long depBeforeRefund = PositionService.getPosition(conn, fx.runId(), fx.convAccountId()).orElseThrow().booked();
            rcard = credit.refundRevolvingCard(conn, ctx, rcard.id(), "REF-EXCESS", 32_400L);
            assertEquals(0L, rcard.principalPiastres());
            assertEquals(depBeforeRefund + 2_000L, PositionService.getPosition(conn, fx.runId(), fx.convAccountId()).orElseThrow().booked());

            // Cumulative refunds capped by net captured (40,000 captured - 32,400 refunded = 7,600 remaining)
            ContractView rcardAfterRef = rcard;
            ProductException overRefund = assertThrows(ProductException.class,
                    () -> credit.refundRevolvingCard(conn, ctx, rcardAfterRef.id(), "REF-OVER-CAP", 7_601L));
            assertEquals(ProductErrorCode.INVALID_INPUT, overRefund.code());

            assertTrue(PositionService.verifyPositions(conn, fx.runId()).isClean());
            conn.commit();
        }
    }

    @Test
    void eg04IndirectInsiderRestrictionCaseExceptionAndConcurrentConsolidatedExposureAggregation() throws Exception {
        AccessService access = P2TestSupport.newAccessService();
        ExposureControlService exposure = new ExposureControlService(access);
        ConventionalCreditService credit = new ConventionalCreditService(access, exposure);

        UUID runId;
        UUID tplCr02;
        UUID subAcctId;
        UUID cleanAcctId;
        UUID opsActor;
        UUID opsActor2;
        UUID approver2Actor;
        UUID subCo = UUID.randomUUID();
        UUID parentCo = UUID.randomUUID();
        UUID directorPerson = UUID.randomUUID();
        UUID groupRef = UUID.randomUUID();
        UUID cleanCo = UUID.randomUUID();

        try (Connection conn = P2TestSupport.openConnection()) {
            P2Fixture fx = P2TestSupport.seedBaseRun(conn, access);
            runId = fx.runId();
            tplCr02 = fx.tplCr02();
            opsActor = fx.opsActorId();
            opsActor2 = fx.opsActor2Id();
            approver2Actor = fx.approver2ActorId();

            ProductContext ctx = new ProductContext(runId, opsActor, UUID.randomUUID(), "ORG-1", P2TestSupport.DAY_1_MORNING);
            // Set up indirect ownership chain: subCo <- parentCo <- directorPerson (registered as insider!)
            access.organization().createPerson(conn, runId, directorPerson, "Board Director", "ACTIVE", "SYN-DIR-" + runId);
            access.organization().createCompany(conn, runId, parentCo, "CR-PAR-" + runId, "Holding Co", "ACTIVE");
            access.organization().createCompany(conn, runId, subCo, "CR-SUB-" + runId, "Operating Sub Co", "ACTIVE");
            access.organization().createCompany(conn, runId, cleanCo, "CR-CLN-" + runId, "Clean SME Co", "ACTIVE");

            subAcctId = P2TestSupport.seedAccount(conn, runId, fx.branchA(), Book.CONV, fx.tplAc01Conv(),
                    "P2-SUBCO-01", null, subCo, fx.systemActorId(), UUID.randomUUID());
            cleanAcctId = P2TestSupport.seedAccount(conn, runId, fx.branchA(), Book.CONV, fx.tplAc01Conv(),
                    "P2-CLEAN-01", null, cleanCo, fx.systemActorId(), UUID.randomUUID());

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

            // 0. Obligor mismatch against account owner -> ACCOUNT_OWNER_MISMATCH
            ProductException ownerMismatch = assertThrows(ProductException.class,
                    () -> credit.originateLoan(conn, ctx, "CR02", "CR02-WRONG-OWNER", tplCr02, cleanAcctId,
                            null, subCo, null, 50_000L, new BigDecimal("0.12"), P2TestSupport.DAY_1, 6, false, null));
            assertEquals(ProductErrorCode.ACCOUNT_OWNER_MISMATCH, ownerMismatch.code());

            // 1. Missing AND expired credit reports -> CREDIT_REPORT_MISSING_OR_EXPIRED
            ProductException noReport = assertThrows(ProductException.class,
                    () -> credit.originateLoan(conn, ctx, "CR02", "CR02-NOREP", tplCr02, subAcctId,
                            null, subCo, null, 50_000L, new BigDecimal("0.12"), P2TestSupport.DAY_1, 6, false, null));
            assertEquals(ProductErrorCode.CREDIT_REPORT_MISSING_OR_EXPIRED, noReport.code());

            exposure.recordCreditReport(conn, ctx, null, cleanCo, "CR-REP-EXP", 720, P2TestSupport.DAY_1.minusDays(1), null);
            ProductException expReport = assertThrows(ProductException.class,
                    () -> credit.originateLoan(conn, ctx, "CR02", "CR02-EXPREP", tplCr02, cleanAcctId,
                            null, cleanCo, null, 50_000L, new BigDecimal("0.12"), P2TestSupport.DAY_1, 6, false, null));
            assertEquals(ProductErrorCode.CREDIT_REPORT_MISSING_OR_EXPIRED, expReport.code());

            exposure.recordCreditReport(conn, ctx, null, subCo, "CR-REP-SUB", 710, P2TestSupport.DAY_1.plusDays(60), null);
            exposure.recordCreditReport(conn, ctx, null, cleanCo, "CR-REP-CLN", 760, P2TestSupport.DAY_1.plusDays(60), null);

            // 2. Indirect insider ownership -> RELATED_PARTY_BREACH without statutory exception!
            ProductException insiderEx = assertThrows(ProductException.class,
                    () -> credit.originateLoan(conn, ctx, "CR02", "CR02-INSIDER", tplCr02, subAcctId,
                            null, subCo, null, 50_000L, new BigDecimal("0.12"), P2TestSupport.DAY_1, 6, false, null));
            assertEquals(ProductErrorCode.RELATED_PARTY_BREACH, insiderEx.code());

            UUID exceptionCaseId = P2TestSupport.insertGovernanceCase(conn, runId, "INSIDER_CREDIT_EXCEPTION", subCo, approver2Actor);
            String resDigest = ProductGovernance.sha256Hex("board-statutory-exception-resolution-1");

            // Self-approval of statutory exception via originator's second login -> SELF_APPROVAL!
            ProductException selfExc = assertThrows(ProductException.class,
                    () -> credit.originateLoan(conn, ctx, "CR02", "CR02-INSIDER-SELF", tplCr02, subAcctId,
                            null, subCo, null, 50_000L, new BigDecimal("0.12"), P2TestSupport.DAY_1, 6,
                            true, exceptionCaseId, opsActor2, resDigest));
            assertEquals(ProductErrorCode.SELF_APPROVAL, selfExc.code());

            // Independent approver + governance case -> permitted & flagged!
            ContractView excLoan = credit.originateLoan(conn, ctx, "CR02", "CR02-INSIDER-EXC", tplCr02, subAcctId,
                    null, subCo, null, 50_000L, new BigDecimal("0.12"), P2TestSupport.DAY_1, 6,
                    true, exceptionCaseId, approver2Actor, resDigest);
            assertTrue(excLoan.isInsiderException());

            // 3. Configure consolidated exposure group cap = 100,000 piastres for concurrent race test
            exposure.setExposureGroupLimit(conn, ctx, groupRef, 100_000L);
            conn.commit();
        }

        // Concurrent race: two facilities of 60,000 and 50,000 against group cap 100,000 -> EXACTLY ONE commits!
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        Future<Boolean> f1 = pool.submit(() -> runConcurrentFacility(runId, opsActor, tplCr02, cleanAcctId, cleanCo, groupRef, "CR02-RACE-1", 60_000L, ready, go));
        Future<Boolean> f2 = pool.submit(() -> runConcurrentFacility(runId, opsActor, tplCr02, cleanAcctId, cleanCo, groupRef, "CR02-RACE-2", 50_000L, ready, go));
        ready.await();
        go.countDown();
        boolean r1 = f1.get();
        boolean r2 = f2.get();
        pool.shutdownNow();

        assertTrue(r1 ^ r2, "Exactly one concurrent over-limit facility must commit (r1=" + r1 + ", r2=" + r2 + ")");

        // Full payoff of the winning loan releases its group exposure reservation, freeing cap for a fresh 60,000 loan!
        String winnerRef = r1 ? "CR02-RACE-1" : "CR02-RACE-2";
        long winnerAmt = r1 ? 60_000L : 50_000L;
        try (Connection conn = P2TestSupport.openConnection()) {
            ProductContext ctx = new ProductContext(runId, opsActor, UUID.randomUUID(), "ORG-1", P2TestSupport.DAY_1_MORNING);
            ContractView winner = ProductGovernance.findContractByRef(conn, runId, winnerRef).orElseThrow();
            credit.collectLoanPayment(conn, ctx, winner.id(), "PAYOFF-WIN", winnerAmt);
            ContractView freshAfterRelease = credit.originateLoan(conn, ctx, "CR02", "CR02-AFTER-RELEASE", tplCr02, cleanAcctId,
                    null, cleanCo, groupRef, 60_000L, new BigDecimal("0.11"), P2TestSupport.DAY_1, 6, false, null);
            assertEquals("ACTIVE", freshAfterRelease.state());
            assertTrue(PositionService.verifyPositions(conn, runId).isClean());
            conn.commit();
        }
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
