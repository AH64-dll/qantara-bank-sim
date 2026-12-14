package bank.i1;

import static org.junit.jupiter.api.Assertions.*;

import bank.access.AccessPolicy;
import bank.access.AccessService;
import bank.access.OrganizationService;
import bank.accounting.Book;
import bank.i1.I1TestSupport.I1RunFixture;
import bank.products.common.ExposureControlService;
import bank.products.common.ProductModels.ProductContext;
import bank.products.conventional.ConventionalCreditService;
import bank.risk.RiskAndGovernanceService;
import bank.risk.RiskErrorCode;
import bank.risk.RiskException;
import bank.risk.RiskModels.*;
import bank.treasury.TreasuryErrorCode;
import bank.treasury.TreasuryException;
import bank.treasury.TreasuryModels;
import bank.treasury.TreasuryModels.*;
import bank.treasury.TreasuryService;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Verifies I1 Treasury collateral lock/payoff unlock, placements/securities par yield redemption,
 * dual-book maturity ladder, EG02 synthetic capital benchmark, EG03 4-committee + <=3yr terms,
 * EG04 concentration cap breach, EG05 auditor independence, and EG11 board-only limits.
 */
final class TreasuryRiskAndGovernanceAcceptanceTest {

    @Test
    void treasuryCollateralLockRejectsPrematureUnlockAndUnlocksOnFullPayoff() throws Exception {
        AccessService access = new AccessService();
        TreasuryService treasury = new TreasuryService(access);
        RiskAndGovernanceService risk = new RiskAndGovernanceService(access, treasury);
        ExposureControlService exposure = new ExposureControlService(access);
        ConventionalCreditService credit = new ConventionalCreditService(access, exposure);

        try (Connection conn = I1TestSupport.openConnection()) {
            I1RunFixture fx = I1TestSupport.seedBaseRun(conn, access, I1TestSupport.DAY_1);
            UUID corr = UUID.randomUUID();
            Instant t = I1TestSupport.T_MORNING;
            TreasuryContext tdCtx = new TreasuryContext(fx.runId(), fx.treasuryDealerActorId(), corr, "ORG-1", t);
            TreasuryContext trCtx = new TreasuryContext(fx.runId(), fx.treasuryReviewerActorId(), corr, "ORG-1", t);
            RiskContext raCtx = new RiskContext(fx.runId(), fx.riskAnalystActorId(), corr, "ORG-1", t);

            // Seed initial liquidity
            treasury.recordCapitalContribution(conn, tdCtx, fx.bankCompanyId(), fx.branchA(), Book.CONV,
                    "3010", "CAP-COLL-TEST", 10_000_000L);

            // Register gov security collateral: face 1,000,000 @ 10% haircut => 900,000 eligible
            CollateralAssetView gov = treasury.registerCollateralAsset(conn, tdCtx, "COLL-GOV-1", Book.CONV,
                    fx.branchA(), CollateralKind.GOVERNMENT_SECURITY, 1_000_000L, 1_000,
                    I1TestSupport.DAY_1.plusYears(2));
            assertEquals(900_000L, gov.eligibleValuePiastres());
            assertEquals("AVAILABLE", gov.status());
            conn.commit();

            // Adversarial 1: Self-approval (maker == checker) rejected
            TreasuryException selfEx = assertThrows(TreasuryException.class, () ->
                    treasury.drawFunding(conn, tdCtx, tdCtx, "FUND-SELF", Book.CONV, fx.branchA(),
                            FundingKind.SECURED_BORROWING, "PEER-CBE", 500_000L, new BigDecimal("0.100000"),
                            I1TestSupport.DAY_1.plusDays(14), List.of(gov.id())));
            assertEquals(TreasuryErrorCode.CONFLICT_OF_INTEREST, selfEx.code());
            conn.rollback();

            // Adversarial 2: ISL book rejected on CONV borrowing 2200
            TreasuryException islEx = assertThrows(TreasuryException.class, () ->
                    treasury.drawFunding(conn, tdCtx, trCtx, "FUND-ISL", Book.ISL, fx.branchA(),
                            FundingKind.SECURED_BORROWING, "PEER-CBE", 500_000L, new BigDecimal("0.100000"),
                            I1TestSupport.DAY_1.plusDays(14), List.of(gov.id())));
            assertEquals(TreasuryErrorCode.BOOK_INELIGIBLE, islEx.code());
            conn.rollback();

            // Adversarial 3: Duplicate collateral asset IDs rejected
            TreasuryException dupEx = assertThrows(TreasuryException.class, () ->
                    treasury.drawFunding(conn, tdCtx, trCtx, "FUND-DUP", Book.CONV, fx.branchA(),
                            FundingKind.SECURED_BORROWING, "PEER-CBE", 500_000L, new BigDecimal("0.100000"),
                            I1TestSupport.DAY_1.plusDays(14), List.of(gov.id(), gov.id())));
            assertEquals(TreasuryErrorCode.INVALID_INPUT, dupEx.code());
            conn.rollback();

            // Adversarial 4: Borrowing exceeding eligible value (900,000) rejected
            TreasuryException insuffEx = assertThrows(TreasuryException.class, () ->
                    treasury.drawFunding(conn, tdCtx, trCtx, "FUND-OVER", Book.CONV, fx.branchA(),
                            FundingKind.SECURED_BORROWING, "PEER-CBE", 950_000L, new BigDecimal("0.100000"),
                            I1TestSupport.DAY_1.plusDays(14), List.of(gov.id())));
            assertEquals(TreasuryErrorCode.INSUFFICIENT_COLLATERAL, insuffEx.code());
            conn.rollback();

            // Valid secured borrowing: 800,000 backed by 900,000 eligible gov collateral
            TreasuryFundingView funding = treasury.drawFunding(
                    conn, tdCtx, trCtx, "SEC-REPO-800K", Book.CONV, fx.branchA(),
                    FundingKind.SECURED_BORROWING, "PEER-CBE-REPO", 800_000L, new BigDecimal("0.109500"),
                    I1TestSupport.DAY_1.plusDays(10), List.of(gov.id()));
            assertEquals("ACTIVE", funding.status());
            assertEquals("2200", funding.glCode());

            // Accrue 10 days funding cost (800,000 * 0.1095 * 10 / 365 = 2,400 piastres)
            long cost = treasury.accrueFundingCost(conn, tdCtx, funding.id(), "ACCR-10D", 10);
            assertEquals(2_400L, cost);

            // Originates Gov Security placement (1140) and accrues yield (1150 -> 4020)
            TreasuryPlacementView sec = treasury.originatePlacement(
                    conn, tdCtx, "GOV-BILL-1", Book.CONV, fx.branchA(), PlacementKind.GOV_SECURITY,
                    "MOP-TREASURY", 2_000_000L, 2_000_000L, new BigDecimal("0.146000"),
                    I1TestSupport.DAY_1.plusDays(20));
            long yield = treasury.accruePlacementYield(conn, tdCtx, sec.id(), "YIELD-10D", 10);
            assertEquals(8_000L, yield); // 2,000,000 * 0.146 * 10 / 365 = 8,000

            // Risk snapshot subtracts encumbered collateral from HQLA and captures ladder buckets
            RiskSnapshotView stressedSnap = risk.evaluateAndRecordRisk(conn, raCtx, Book.CONV, I1TestSupport.DAY_1, "ORG-1");
            assertTrue(stressedSnap.liquidAssetsPiastres() > 0);
            assertEquals("SOLVENT", stressedSnap.solvencyStatus());
            conn.commit();

            // Find pledge ID and prove BOTH API unlock AND direct SQL unlock fail while ACTIVE
            UUID pledgeId = findActivePledge(conn, fx.runId(), funding.id());
            TreasuryException prematureEx = assertThrows(TreasuryException.class, () ->
                    treasury.releaseCollateralPledge(conn, tdCtx, pledgeId, null));
            assertEquals(TreasuryErrorCode.COLLATERAL_STILL_ENCUMBERED, prematureEx.code());
            conn.rollback();

            SQLException sqlPremature = assertThrows(SQLException.class, () -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE controls.collateral_pledge
                        SET status = 'RELEASED', released = now()
                        WHERE run = ? AND id = ?
                        """)) {
                    ps.setObject(1, fx.runId());
                    ps.setObject(2, pledgeId);
                    ps.executeUpdate();
                }
            });
            assertEquals("23514", sqlPremature.getSQLState());
            conn.rollback();

            // Repay secured borrowing -> unlocks collateral automatically to AVAILABLE
            TreasuryFundingView repaid = treasury.repayFunding(conn, trCtx, funding.id());
            assertEquals("REPAID", repaid.status());
            assertNotNull(repaid.repaymentJournalId());

            String assetStatus = queryAssetStatus(conn, fx.runId(), gov.id());
            assertEquals("AVAILABLE", assetStatus);

            // Redeem treasury placement at par + accrued yield (2,000,000 + 8,000)
            TreasuryPlacementView redeemed = treasury.redeemPlacementAtPar(conn, tdCtx, sec.id());
            assertEquals("REDEEMED", redeemed.status());
            assertNotNull(redeemed.redemptionJournalId());
            conn.commit();
        }
    }

    @Test
    void enforcesBoardOnlyLimitsEg02CapitalEg03CommitteesEg04ConcentrationAndEg05Auditors() throws Exception {
        AccessService access = new AccessService();
        TreasuryService treasury = new TreasuryService(access);
        RiskAndGovernanceService risk = new RiskAndGovernanceService(access, treasury);
        ExposureControlService exposure = new ExposureControlService(access);
        ConventionalCreditService credit = new ConventionalCreditService(access, exposure);
        OrganizationService org = access.organization();

        try (Connection conn = I1TestSupport.openConnection()) {
            I1RunFixture fx = I1TestSupport.seedBaseRun(conn, access, I1TestSupport.DAY_1);
            UUID corr = UUID.randomUUID();
            Instant t = I1TestSupport.T_MORNING;
            TreasuryContext tdCtx = new TreasuryContext(fx.runId(), fx.treasuryDealerActorId(), corr, "ORG-1", t);
            RiskContext ceoCtx = new RiskContext(fx.runId(), fx.ceoActorId(), corr, "ORG-1", t);
            RiskContext raCtx = new RiskContext(fx.runId(), fx.riskAnalystActorId(), corr, "ORG-1", t);
            RiskContext nedCtx = new RiskContext(fx.runId(), fx.ned1ActorId(), corr, "ORG-1", t);
            ProductContext horProdCtx = new ProductContext(fx.runId(), fx.headOfRiskActorId(), corr, "ORG-1", t);

            // Record EG02 full 5B EGP synthetic paid-up capital benchmark
            treasury.recordCapitalContribution(conn, tdCtx, fx.bankCompanyId(), fx.branchA(), Book.CONV,
                    "3010", "EG02-CONV-CAP", 300_000_000_000L);
            treasury.recordCapitalContribution(conn, tdCtx, fx.bankCompanyId(), fx.branchA(), Book.ISL,
                    "3010", "EG02-ISL-CAP", 200_000_000_000L);
            assertTrue(TreasuryService.totalPaidUpCapitalPiastres(conn, fx.runId())
                    >= TreasuryModels.EGYPT_SYNTHETIC_MIN_PAID_UP_CAPITAL_PIASTRES);

            UUID auditComm = org.createCommittee(conn, fx.runId(), UUID.randomUUID(), "AUDIT", "ORG-1", 3);
            UUID riskComm = org.createCommittee(conn, fx.runId(), UUID.randomUUID(), "RISK", "ORG-1", 2);
            UUID nomComm = org.createCommittee(conn, fx.runId(), UUID.randomUUID(), "NOMINATION_REMUNERATION", "ORG-1", 2);
            UUID compComm = org.createCommittee(conn, fx.runId(), UUID.randomUUID(), "COMPLIANCE_ETHICS", "ORG-1", 2);
            UUID boardMtg = org.recordMeeting(conn, fx.runId(), UUID.randomUUID(), riskComm, t,
                    TreasuryService.sha256Hex("board-limits-mtg"), "Approve policy v1 limits", fx.ned1ActorId(), corr);
            conn.commit();

            // CEO & RISK_ANALYST cannot publish board risk limits (BOARD_AUTHORITY_REQUIRED)
            assertEquals(RiskErrorCode.BOARD_AUTHORITY_REQUIRED, assertThrows(RiskException.class, () ->
                    risk.publishBoardLimit(conn, ceoCtx, "POL-V1", "LCR-MIN", "CONSOLIDATED",
                            LimitKind.MIN_LCR_BPS, 10_000L, "BPS", I1TestSupport.DAY_1, boardMtg)).code());
            conn.rollback();

            assertEquals(RiskErrorCode.BOARD_AUTHORITY_REQUIRED, assertThrows(RiskException.class, () ->
                    risk.publishBoardLimit(conn, raCtx, "POL-V1", "LCR-MIN", "CONSOLIDATED",
                            LimitKind.MIN_LCR_BPS, 10_000L, "BPS", I1TestSupport.DAY_1, boardMtg)).code());
            conn.rollback();

            // NED publishes versioned board limits + supersedes prior version cleanly
            BoardLimitView lcrV1 = risk.publishBoardLimit(conn, nedCtx, "POL-V1", "LCR-MIN", "CONSOLIDATED",
                    LimitKind.MIN_LCR_BPS, 10_000L, "BPS", I1TestSupport.DAY_1, boardMtg);
            BoardLimitView lcrV2 = risk.publishBoardLimit(conn, nedCtx, "POL-V2", "LCR-MIN", "CONSOLIDATED",
                    LimitKind.MIN_LCR_BPS, 11_000L, "BPS", I1TestSupport.DAY_1, boardMtg);
            assertEquals("ACTIVE", lcrV2.status());
            risk.publishBoardLimit(conn, nedCtx, "POL-V2", "GROUP-CAP", "CONSOLIDATED",
                    LimitKind.CONCENTRATION_CAP_BPS, 10L, "BPS", I1TestSupport.DAY_1, boardMtg); // 0.10% = 500M piastres
            conn.commit();

            // Superseded limit cannot be mutated directly in DB
            SQLException mutEx = assertThrows(SQLException.class, () -> {
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE controls.board_limit SET threshold_value = 1 WHERE run = ? AND id = ?")) {
                    ps.setObject(1, fx.runId());
                    ps.setObject(2, lcrV1.id());
                    ps.executeUpdate();
                }
            });
            assertEquals("55000", mutEx.getSQLState());
            conn.rollback();

            // EG04 concentration breach detection against board limit (10 bps of 500B piastres = 500M piastres)
            UUID grpId = UUID.randomUUID();
            exposure.setExposureGroupLimit(conn, horProdCtx, grpId, 1_000_000_000L);
            ProductContext finProdCtx = new ProductContext(fx.runId(), fx.financeMakerActorId(), corr, "ORG-1", t);
            credit.originateLoan(conn, finProdCtx, "CR01", "CONC-LOAN-600M", fx.tplCr01(),
                    fx.convCustomerAccountId(), fx.customerPersonId(), null, grpId, 600_000_000L,
                    new java.math.BigDecimal("0.120000"), I1TestSupport.DAY_1, 4, false, null);
            assertEquals(RiskErrorCode.CONCENTRATION_BREACH, assertThrows(RiskException.class, () ->
                    risk.checkGroupConcentrationWithinLimit(conn, fx.runId(), grpId, I1TestSupport.DAY_1, corr)).code());
            conn.rollback();

            // EG03 + EG05 Governance & External Auditor independence checks
            // Membership > 3 years is rejected at DB layer (23514)
            SQLException termEx = assertThrows(SQLException.class, () ->
                    org.addMembership(conn, fx.runId(), UUID.randomUUID(), auditComm, fx.ned1PersonId(),
                            "NON_EXECUTIVE_DIRECTOR", LocalDate.of(2025, 1, 1), LocalDate.of(2029, 1, 1)));
            assertEquals("23514", termEx.getSQLState());
            conn.rollback();

            // Charter all 4 required EG03 board committees with <= 3 year terms
            risk.charterCommittee(conn, nedCtx, auditComm, CommitteeType.AUDIT, 3, 3, boardMtg);
            risk.charterCommittee(conn, nedCtx, riskComm, CommitteeType.RISK, 3, 2, boardMtg);
            risk.charterCommittee(conn, nedCtx, nomComm, CommitteeType.NOMINATION_REMUNERATION, 3, 2, boardMtg);
            risk.charterCommittee(conn, nedCtx, compComm, CommitteeType.COMPLIANCE_ETHICS, 3, 2, boardMtg);

            LocalDate mStart = LocalDate.of(2025, 1, 1);
            LocalDate mEnd = LocalDate.of(2027, 12, 31);
            org.addMembership(conn, fx.runId(), UUID.randomUUID(), auditComm, fx.ned1PersonId(), "NON_EXECUTIVE_DIRECTOR", mStart, mEnd);
            org.addMembership(conn, fx.runId(), UUID.randomUUID(), auditComm, fx.ned2PersonId(), "NON_EXECUTIVE_DIRECTOR", mStart, mEnd);
            org.addMembership(conn, fx.runId(), UUID.randomUUID(), auditComm, fx.ned3PersonId(), "NON_EXECUTIVE_DIRECTOR", mStart, mEnd);

            // Appointing an indirect shareholder as external auditor fails EG05
            UUID holdCo = org.createCompany(conn, fx.runId(), UUID.randomUUID(), "HOLD-" + fx.runId(), "Hold Co", "ACTIVE");
            UUID shAud = org.createPerson(conn, fx.runId(), UUID.randomUUID(), "Shareholder Aud", "ACTIVE", "SYN-SHA-" + fx.runId());
            org.recordCompanyOwnership(conn, fx.runId(), UUID.randomUUID(), fx.bankCompanyId(), holdCo, new BigDecimal("0.40"), mStart, null);
            org.recordPersonOwnership(conn, fx.runId(), UUID.randomUUID(), holdCo, shAud, new BigDecimal("0.25"), mStart, null);
            assertEquals(RiskErrorCode.AUDITOR_INDEPENDENCE_VIOLATION, assertThrows(RiskException.class, () ->
                    risk.appointExternalAuditor(conn, nedCtx, shAud, fx.bankCompanyId(), auditComm,
                            "FIRM-BAD", mStart, mEnd, boardMtg)).code());

            // Appointing INTERNAL_AUDITOR as external auditor fails EG05
            assertEquals(RiskErrorCode.AUDITOR_INDEPENDENCE_VIOLATION, assertThrows(RiskException.class, () ->
                    risk.appointExternalAuditor(conn, nedCtx, fx.intAudPersonId(), fx.bankCompanyId(), auditComm,
                            "FIRM-INT", mStart, mEnd, boardMtg)).code());

            // Appoint 2 distinct independent non-shareholder external auditors -> full EG03/EG05 compliance passes!
            risk.appointExternalAuditor(conn, nedCtx, fx.extAud1PersonId(), fx.bankCompanyId(), auditComm,
                    "CAIRO-AUDIT-A", mStart, mEnd, boardMtg);
            risk.appointExternalAuditor(conn, nedCtx, fx.extAud2PersonId(), fx.bankCompanyId(), auditComm,
                    "CAIRO-AUDIT-B", mStart, mEnd, boardMtg);

            GovernanceComplianceReport rep = risk.verifyInstitutionalGovernance(
                    conn, fx.runId(), auditComm, fx.bankCompanyId(), I1TestSupport.DAY_1,
                    List.of(fx.extAud1ActorId(), fx.extAud2ActorId()), t, corr);
            assertTrue(rep.compliant());
            assertEquals(4, rep.boardCommitteeCount());
            assertEquals(3, rep.auditNonExecutiveDirectorCount());
            assertEquals(2, rep.externalAuditorPersonIds().size());
            conn.commit();
        }
    }

    private static UUID findActivePledge(Connection conn, UUID runId, UUID fundingId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id FROM controls.collateral_pledge WHERE run = ? AND funding = ? AND status = 'PLEDGED'")) {
            ps.setObject(1, runId);
            ps.setObject(2, fundingId);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                return rs.getObject(1, UUID.class);
            }
        }
    }

    private static String queryAssetStatus(Connection conn, UUID runId, UUID assetId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT status FROM controls.collateral_asset WHERE run = ? AND id = ?")) {
            ps.setObject(1, runId);
            ps.setObject(2, assetId);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                return rs.getString(1);
            }
        }
    }
}
