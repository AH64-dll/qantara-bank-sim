package bank.i1;

import static org.junit.jupiter.api.Assertions.*;

import bank.access.AccessService;
import bank.accounting.Book;
import bank.accounting.JournalKind;
import bank.accounting.LedgerService;
import bank.accounting.LineDetailRef;
import bank.accounting.PostingLine;
import bank.accounting.PostingRequest;
import bank.accounting.Side;
import bank.i1.I1TestSupport.I1RunFixture;
import bank.products.common.CollectionsService;
import bank.products.common.ExposureControlService;
import bank.products.common.ProductModels.ContractView;
import bank.products.common.ProductModels.ProductContext;
import bank.products.conventional.ConventionalCreditService;
import bank.reporting.StatementVerifier;
import bank.reporting.StatementVerifier.ComputedBookSummary;
import bank.risk.RiskAndGovernanceService;
import bank.risk.RiskErrorCode;
import bank.risk.RiskException;
import bank.risk.RiskModels.RecoveryEscalationView;
import bank.risk.RiskModels.RiskContext;
import bank.risk.RiskModels.RiskSnapshotView;
import bank.treasury.TreasuryModels.CollateralKind;
import bank.treasury.TreasuryModels.FundingKind;
import bank.treasury.TreasuryModels.TreasuryContext;
import bank.treasury.TreasuryModels.TreasuryFundingView;
import bank.treasury.TreasuryService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Verifies exact parity with independent crisis fixture (acceptance/fixtures/crisis.json),
 * CHART.md isolated equity impact vs secured borrowing liability delta, EG08 insolvency
 * classification despite positive cash, anti-executive-suppression, and independent recovery retest.
 */
final class CrisisAndInsolvencyAcceptanceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void lossFixtureAndSeparateSecuredBorrowingMatchCrisisFixture() throws Exception {
        JsonNode root = MAPPER.readTree(Path.of("acceptance/fixtures/crisis.json").toFile());
        JsonNode scenarios = root.path("scenarios");
        JsonNode lossFix = scenarios.path("lossFixture");
        JsonNode borrowFix = scenarios.path("securedBorrowingSeparateDelta");
        assertFalse(lossFix.isMissingNode(), "crisis.json must contain scenarios.lossFixture");
        assertFalse(borrowFix.isMissingNode(), "crisis.json must contain scenarios.securedBorrowingSeparateDelta");

        long expCap = parsePiastres(lossFix.at("/initial/cashCapitalPiastres"));
        long expInitEq = parsePiastres(lossFix.at("/initial/equityPiastres"));
        long expLoan = parsePiastres(lossFix.at("/activityBeforeAllowance/loanIssuedThroughDepositPiastres"));
        long expPeer = parsePiastres(lossFix.at("/activityBeforeAllowance/peerFinalSettlementSentPiastres"));
        long expPostPeerCash = parsePiastres(lossFix.at("/afterPeerSettlement/settlementCashPiastres"));
        long expPostPeerDep = parsePiastres(lossFix.at("/afterPeerSettlement/customerDepositsPiastres"));
        long expAllow = parsePiastres(lossFix.at("/allowancePiastres"));
        long expAfterAllowAssets = parsePiastres(lossFix.at("/afterAllowance/netAssetsPiastres"));
        long expAfterAllowEq = parsePiastres(lossFix.at("/afterAllowance/equityPiastres"));
        long expWriteOff = parsePiastres(lossFix.at("/writeOffPiastres"));
        long expAfterWoLoan = parsePiastres(lossFix.at("/afterWriteOff/loanPrincipalPiastres"));
        long expAfterWoAllow = parsePiastres(lossFix.at("/afterWriteOff/allowanceContraPiastres"));
        long expAfterWoAssets = parsePiastres(lossFix.at("/afterWriteOff/netAssetsPiastres"));
        long expAfterWoDep = parsePiastres(lossFix.at("/afterWriteOff/customerDepositsPiastres"));
        long expAfterWoEq = parsePiastres(lossFix.at("/afterWriteOff/equityPiastres"));

        long expBorrowAmt = parsePiastres(borrowFix.at("/amountPiastres"));
        long expBorrowCashDelta = parsePiastres(borrowFix.at("/cashChangePiastres"));
        long expBorrowLiabDelta = parsePiastres(borrowFix.at("/securedBorrowingLiabilityChangePiastres"));
        long expBorrowEqDelta = parsePiastres(borrowFix.at("/equityChangePiastres"));

        AccessService access = new AccessService();
        TreasuryService treasury = new TreasuryService(access);
        RiskAndGovernanceService risk = new RiskAndGovernanceService(access, treasury);
        ExposureControlService exposure = new ExposureControlService(access);
        ConventionalCreditService credit = new ConventionalCreditService(access, exposure);
        CollectionsService collections = new CollectionsService(access);

        try (Connection conn = I1TestSupport.openConnection()) {
            I1RunFixture fx = I1TestSupport.seedBaseRun(conn, access, I1TestSupport.DAY_1);
            UUID corr = UUID.randomUUID();
            Instant t = I1TestSupport.T_MORNING;
            TreasuryContext tdCtx = new TreasuryContext(fx.runId(), fx.treasuryDealerActorId(), corr, "ORG-1", t);
            TreasuryContext trCtx = new TreasuryContext(fx.runId(), fx.treasuryReviewerActorId(), corr, "ORG-1", t);
            ProductContext finProdCtx = new ProductContext(fx.runId(), fx.financeMakerActorId(), corr, "ORG-1", t);
            RiskContext raCtx = new RiskContext(fx.runId(), fx.riskAnalystActorId(), corr, "ORG-1", t);

            // 1. Capital allocation (+10,000)
            treasury.recordCapitalContribution(conn, tdCtx, fx.bankCompanyId(), fx.branchA(), Book.CONV, "3010", "CRISIS-CAP-1", expCap);
            ComputedBookSummary afterCap = StatementVerifier.recomputeFromLedgerLines(conn, fx.runId(), "CONV", I1TestSupport.DAY_1, t);
            assertEquals(expInitEq, afterCap.comprehensiveEquity());

            // 2. Originate 10,000 CR01 loan -> D 1200 10000 / C 2010 10000
            ContractView loan = credit.originateLoan(
                    conn, finProdCtx, "CR01", "CRISIS-LOAN-1", fx.tplCr01(), fx.convCustomerAccountId(),
                    fx.customerPersonId(), null, null, expLoan, new BigDecimal("0.120000"),
                    I1TestSupport.DAY_1, 4, false, null);

            // 3. Peer outflow settlement (9,000) -> cash=1000, deposits=1000
            UUID peerEv = LedgerService.createEvidence(conn, fx.runId(), "SETTLEMENT_STATEMENT", "CRISIS-PEER-9000",
                    1, TreasuryService.sha256Hex("peer-9000"), "SIM", fx.systemActorId(), corr);
            LedgerService.post(conn, new PostingRequest(
                    fx.runId(), "i1:crisis:peer9000", JournalKind.ORDINARY, "J05", fx.periodId(), null, null,
                    I1TestSupport.DAY_1, t, "PEER:OUT:9000", "EGP", fx.systemActorId(), corr,
                    List.of(
                            PostingLine.forAccount("2010", Book.CONV, fx.branchA(), fx.convCustomerAccountId(), Side.D, expPeer),
                            PostingLine.forGl("1100", Book.CONV, fx.branchA(), Side.C, expPeer, LineDetailRef.evidence(peerEv))
                    )));
            assertEquals(expPostPeerCash, glBalance(conn, fx.runId(), "CONV", "1100"));
            assertEquals(expPostPeerDep, glBalance(conn, fx.runId(), "CONV", "2010"));

            // 4. Book 4,000 allowance via CollectionsService -> D 5030 4000 / C 1290 4000 -> equity drops 10000 -> 6000
            collections.adjustAllowance(conn, finProdCtx, loan.id(), "ALLOW-4000", expAllow, "MODEL-CRISIS-V1");
            ComputedBookSummary afterAllow = StatementVerifier.recomputeFromLedgerLines(
                    conn, fx.runId(), "CONV", I1TestSupport.DAY_1, t.plusSeconds(60));
            assertEquals(expAfterAllowAssets, afterAllow.totalAssets());
            assertEquals(expAfterAllowEq, afterAllow.comprehensiveEquity());
            assertTrue(afterAllow.isAccountingIdentityBalanced());

            // 5. Partial write-off of 4,000 allowance against 10,000 loan (J09: D 1290 4000 -> C 1200 4000)
            UUID woEv = LedgerService.createEvidence(conn, fx.runId(), "WRITEOFF_WORKPAPER", "CRISIS-WO-4000",
                    1, TreasuryService.sha256Hex("wo-4000"), "RISK", fx.controllerCheckerActorId(), corr);
            LedgerService.post(conn, new PostingRequest(
                    fx.runId(), "i1:crisis:wo4000", JournalKind.ORDINARY, "J09", fx.periodId(), null, null,
                    I1TestSupport.DAY_1, t, "J09:WO:4000", "EGP", fx.controllerCheckerActorId(), corr,
                    List.of(
                            PostingLine.forGl("1290", Book.CONV, fx.branchA(), Side.D, expWriteOff,
                                    LineDetailRef.evidence(woEv), LineDetailRef.contract(loan.id())),
                            PostingLine.forGl("1200", Book.CONV, fx.branchA(), Side.C, expWriteOff,
                                    LineDetailRef.evidence(woEv), LineDetailRef.contract(loan.id()))
                    )));

            ComputedBookSummary afterWo = StatementVerifier.recomputeFromLedgerLines(
                    conn, fx.runId(), "CONV", I1TestSupport.DAY_1, t.plusSeconds(120));
            assertEquals(expAfterWoAssets, afterWo.totalAssets());
            assertEquals(expAfterWoDep, afterWo.totalLiabilities());
            assertEquals(expAfterWoEq, afterWo.comprehensiveEquity());
            assertEquals(expAfterWoLoan, glBalance(conn, fx.runId(), "CONV", "1200"));
            assertEquals(expAfterWoAllow, glBalance(conn, fx.runId(), "CONV", "1290"));

            // 6. Separate +2,000 secured borrowing: cash +2000, borrowing 2200 +2000, equity unchanged (delta = 0)
            var coll = treasury.registerCollateralAsset(conn, tdCtx, "COLL-CRISIS-1", Book.CONV, fx.branchA(),
                    CollateralKind.GOVERNMENT_SECURITY, 3_000L, 0, I1TestSupport.DAY_1.plusYears(1));
            TreasuryFundingView secured = treasury.drawFunding(
                    conn, tdCtx, trCtx, "SEC-BORR-2000", Book.CONV, fx.branchA(), FundingKind.SECURED_BORROWING,
                    "PEER-CBE-REPO", expBorrowAmt, new BigDecimal("0.100000"), I1TestSupport.DAY_1.plusDays(14),
                    List.of(coll.id()));
            assertEquals(expBorrowAmt, secured.principalPiastres());

            RiskSnapshotView snap = risk.evaluateAndRecordRisk(conn, raCtx, Book.CONV, I1TestSupport.DAY_1, "ORG-1");
            assertEquals(expPostPeerCash + expBorrowCashDelta, glBalance(conn, fx.runId(), "CONV", "1100"));
            assertEquals(expBorrowLiabDelta, glBalance(conn, fx.runId(), "CONV", "2200"));
            assertEquals(expAfterWoAssets + expBorrowCashDelta, snap.totalAssetsPiastres());
            assertEquals(expAfterWoDep + expBorrowLiabDelta, snap.totalLiabilitiesPiastres());
            assertEquals(expAfterWoEq + expBorrowEqDelta, snap.totalEquityPiastres());
            conn.commit();
        }
    }

    @Test
    void positiveCashInsolvencyTriggersEscalationBlocksExecutiveSuppressionAndRecoversViaIndependentRetest()
            throws Exception {
        JsonNode root = MAPPER.readTree(Path.of("acceptance/fixtures/crisis.json").toFile());
        JsonNode insolvFix = root.path("scenarios").path("insolvencyRun");
        assertFalse(insolvFix.isMissingNode(), "crisis.json must contain scenarios.insolvencyRun");

        long expCap = parsePiastres(insolvFix.at("/opening/paidInCapitalPiastres"));
        long expLoan = parsePiastres(insolvFix.at("/loanIssuedByCreditingDepositsPiastres"));
        long expAllow = parsePiastres(insolvFix.at("/allowancePiastres"));
        long expPreFundCash = parsePiastres(insolvFix.at("/afterAllowance/settlementCashPiastres"));
        long expPreFundNetAssets = parsePiastres(insolvFix.at("/afterAllowance/netAssetsPiastres"));
        long expPreFundEquity = parsePiastres(insolvFix.at("/afterAllowance/equityPiastres"));
        long expFundAmt = parsePiastres(insolvFix.at("/conditionalEligibleFunding/fundingAmountPiastres"));
        long expPostFundCash = parsePiastres(insolvFix.at("/conditionalEligibleFunding/cashPiastres"));
        long expPostFundLiab = parsePiastres(insolvFix.at("/conditionalEligibleFunding/totalLiabilitiesPiastres"));
        long expPostFundNetAssets = parsePiastres(insolvFix.at("/conditionalEligibleFunding/netAssetsPiastres"));
        long expPostFundEquity = parsePiastres(insolvFix.at("/conditionalEligibleFunding/equityPiastres"));

        AccessService access = new AccessService();
        TreasuryService treasury = new TreasuryService(access);
        RiskAndGovernanceService risk = new RiskAndGovernanceService(access, treasury);
        ExposureControlService exposure = new ExposureControlService(access);
        ConventionalCreditService credit = new ConventionalCreditService(access, exposure);
        CollectionsService collections = new CollectionsService(access);

        try (Connection conn = I1TestSupport.openConnection()) {
            I1RunFixture fx = I1TestSupport.seedBaseRun(conn, access, I1TestSupport.DAY_1);
            UUID corr = UUID.randomUUID();
            Instant t = I1TestSupport.T_MORNING;
            TreasuryContext tdCtx = new TreasuryContext(fx.runId(), fx.treasuryDealerActorId(), corr, "ORG-1", t);
            TreasuryContext trCtx = new TreasuryContext(fx.runId(), fx.treasuryReviewerActorId(), corr, "ORG-1", t);
            ProductContext finProdCtx = new ProductContext(fx.runId(), fx.financeMakerActorId(), corr, "ORG-1", t);
            RiskContext raCtx = new RiskContext(fx.runId(), fx.riskAnalystActorId(), corr, "ORG-1", t);
            RiskContext horCtx = new RiskContext(fx.runId(), fx.headOfRiskActorId(), corr, "ORG-1", t);
            RiskContext ceoCtx = new RiskContext(fx.runId(), fx.ceoActorId(), corr, "ORG-1", t);
            RiskContext ea1Ctx = new RiskContext(fx.runId(), fx.extAud1ActorId(), corr, "ORG-1", t);

            // Seed 10,000 capital -> 15,000 loan -> 12,000 allowance -> cash=10,000, netAssets=13,000, equity=-2,000
            treasury.recordCapitalContribution(conn, tdCtx, fx.bankCompanyId(), fx.branchA(), Book.CONV, "3010", "INSOLV-CAP", expCap);
            ContractView bigLoan = credit.originateLoan(
                    conn, finProdCtx, "CR01", "INSOLV-LOAN-15K", fx.tplCr01(), fx.convCustomerAccountId(),
                    fx.customerPersonId(), null, null, expLoan, new BigDecimal("0.140000"),
                    I1TestSupport.DAY_1, 6, false, null);
            collections.adjustAllowance(conn, finProdCtx, bigLoan.id(), "INSOLV-ALLOW-12K", expAllow, "MODEL-STRESS-V1");

            assertEquals(expPreFundCash, glBalance(conn, fx.runId(), "CONV", "1100"));
            ComputedBookSummary preFundSum = StatementVerifier.recomputeFromLedgerLines(conn, fx.runId(), "CONV", I1TestSupport.DAY_1, t);
            assertEquals(expPreFundNetAssets, preFundSum.totalAssets());
            assertEquals(expPreFundEquity, preFundSum.comprehensiveEquity());

            // Add +2,000 secured borrowing: cash rises to +12,000 while equity stays -2,000!
            var coll = treasury.registerCollateralAsset(conn, tdCtx, "COLL-INSOLV-1", Book.CONV, fx.branchA(),
                    CollateralKind.GOVERNMENT_SECURITY, 3_000L, 0, I1TestSupport.DAY_1.plusYears(1));
            treasury.drawFunding(conn, tdCtx, trCtx, "INSOLV-FUND-2K", Book.CONV, fx.branchA(),
                    FundingKind.SECURED_BORROWING, "PEER-LIQ-LINE", expFundAmt, new BigDecimal("0.110000"),
                    I1TestSupport.DAY_1.plusDays(30), List.of(coll.id()));

            assertEquals(expPostFundCash, glBalance(conn, fx.runId(), "CONV", "1100"));

            RiskSnapshotView insolvSnap = risk.evaluateAndRecordRisk(conn, raCtx, null, I1TestSupport.DAY_1, "ORG-1");
            assertEquals(expPostFundCash, insolvSnap.liquidAssetsPiastres(), "Positive cash 12000 must not hide insolvency");
            assertEquals(expPostFundNetAssets, insolvSnap.totalAssetsPiastres());
            assertEquals(expPostFundLiab, insolvSnap.totalLiabilitiesPiastres());
            assertEquals(expPostFundEquity, insolvSnap.totalEquityPiastres());
            assertEquals("NEGATIVE_EQUITY_INSOLVENT", insolvSnap.solvencyStatus());
            assertEquals("INSOLVENT_ESCALATED", insolvSnap.overallStatus());

            // Automatic EG08 crisis escalation
            UUID riskCommittee = access.organization().createCommittee(conn, fx.runId(), UUID.randomUUID(), "RISK", "ORG-1", 2);
            UUID crMeeting = access.organization().recordMeeting(conn, fx.runId(), UUID.randomUUID(), riskCommittee, t,
                    TreasuryService.sha256Hex("crisis-meeting"), "Escalate insolvency", fx.headOfRiskActorId(), corr);
            RecoveryEscalationView esc = risk.triggerRecoveryEscalation(
                    conn, horCtx, "ESC-INSOLV-1", insolvSnap.id(), fx.supervisorActorId(), crMeeting,
                    TreasuryService.sha256Hex("recovery-plan-v1"));
            assertEquals("SUPERVISORY_ESCALATION", esc.severity());
            assertEquals("RECOVERY_PLAN_ACTIVE", esc.resolutionStatus());
            assertTrue(esc.executiveSuppressionBlocked());
            assertNotNull(esc.supervisorNotifiedAt());
            conn.commit();

            // Adversarial 1 (EG03/EG08): Executive CEO attempts to suppress / close escalation via API -> DENIED!
            RiskException ceoEx = assertThrows(RiskException.class, () ->
                    risk.performIndependentRetest(conn, ceoCtx, esc.id(), insolvSnap.id()));
            assertEquals(RiskErrorCode.EXECUTIVE_SUPPRESSION_BLOCKED, ceoEx.code());
            conn.rollback();

            // Adversarial 2 (DB Trigger): Direct SQL attempt to clear escalation without retest -> 23514!
            SQLException sqlEx = assertThrows(SQLException.class, () -> {
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE controls.recovery_escalation SET resolution_status = 'CLOSED' WHERE run = ? AND id = ?")) {
                    ps.setObject(1, fx.runId());
                    ps.setObject(2, esc.id());
                    ps.executeUpdate();
                }
            });
            assertEquals("23514", sqlEx.getSQLState());
            conn.rollback();

            // Adversarial 3: Independent auditor retest BEFORE recapitalization -> rejected (RETEST_VERIFICATION_FAILED)!
            RiskException failRetest = assertThrows(RiskException.class, () ->
                    risk.performIndependentRetest(conn, ea1Ctx, esc.id(), insolvSnap.id()));
            assertEquals(RiskErrorCode.RETEST_VERIFICATION_FAILED, failRetest.code());
            conn.rollback();

            // Recapitalize +5,000 piastres (-2,000 -> +3,000 equity) + log recovery action + independent auditor retest PASSES!
            var capRec = treasury.recordCapitalContribution(
                    conn, tdCtx, fx.bankCompanyId(), fx.branchA(), Book.CONV, "3010", "RECAP-5000", 5_000L);
            risk.recordRecoveryAction(conn, horCtx, esc.id(), "CAPITAL_INJECTION", 5_000L, capRec.journalId(), capRec.evidenceId(),
                    "Injected 50.00 EGP synthetic capital to restore positive solvency",
                    "ضخ 50.00 ج.م رأسمال اصطناعي لاستعادة الملاءة الموجبة");

            RiskSnapshotView postRecapSnap = risk.evaluateAndRecordRisk(conn, raCtx, null, I1TestSupport.DAY_1, "ORG-1");
            assertEquals(3_000L, postRecapSnap.totalEquityPiastres());
            assertEquals("SOLVENT", postRecapSnap.solvencyStatus());
            assertEquals("NORMAL", postRecapSnap.overallStatus());

            RecoveryEscalationView closedEsc = risk.performIndependentRetest(conn, ea1Ctx, esc.id(), postRecapSnap.id());
            assertEquals("CLOSED", closedEsc.resolutionStatus());
            assertEquals(Boolean.TRUE, closedEsc.retestPassed());
            assertEquals(postRecapSnap.id(), closedEsc.retestSnapshotId());
            conn.commit();
        }
    }

    private static long parsePiastres(JsonNode node) {
        assertFalse(node.isMissingNode(), "Missing expected crisis.json field");
        return Long.parseLong(node.asText());
    }

    private static long glBalance(Connection conn, UUID runId, String book, String glCode) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT COALESCE(SUM(
                    CASE WHEN g.normal_side = l.side THEN l.amount ELSE -l.amount END
                ), 0)
                FROM ledger.line l
                JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
                WHERE l.run = ? AND l.book = ? AND g.code = ?
                """)) {
            ps.setObject(1, runId);
            ps.setString(2, book);
            ps.setString(3, glCode);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        }
    }
}
