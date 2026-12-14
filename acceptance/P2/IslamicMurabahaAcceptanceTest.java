package bank.products;

import static org.junit.jupiter.api.Assertions.*;

import bank.access.AccessService;
import bank.accounting.Book;
import bank.accounting.PositionService;
import bank.accounting.Side;
import bank.products.P2TestSupport.P2Fixture;
import bank.products.common.ExposureControlService;
import bank.products.common.ProductErrorCode;
import bank.products.common.ProductException;
import bank.products.common.ProductModels.AccrualResult;
import bank.products.common.ProductModels.AssetView;
import bank.products.common.ProductModels.CollectionResult;
import bank.products.common.ProductModels.ContractView;
import bank.products.common.ProductModels.ProductContext;
import bank.products.islamic.MurabahaService;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * P2 Acceptance Tests: Islamic Murabaha (IS01, Book ISL, J08) & EG12 Product Governance.
 * Exercises INSTITUTION.md Fixture 2, PRODUCTS.md IS01, possession-before-sale, duplicate-sale rejection,
 * rate-shock/interest prohibition, branch eligibility, and expired/withdrawn template rules.
 */
public final class IslamicMurabahaAcceptanceTest {

    @Test
    void dualBookFixture2Murabaha10000To11000Gross9900Deferred900Carrying9000AndAdversarialChecks() throws Exception {
        AccessService access = P2TestSupport.newAccessService();
        ExposureControlService exposure = new ExposureControlService(access);
        MurabahaService murabaha = new MurabahaService(access, exposure);

        try (Connection conn = P2TestSupport.openConnection()) {
            P2Fixture fx = P2TestSupport.seedBaseRun(conn, access);
            ProductContext ctx = new ProductContext(fx.runId(), fx.opsActorId(), UUID.randomUUID(),
                    "ORG-1", P2TestSupport.DAY_1_MORNING);

            // Step 1: Acquire asset for 10,000 EGP (1,000,000 piastres) -> GL 1300 D / 1100 C
            AssetView asset = murabaha.acquireAsset(conn, ctx, fx.branchA(), "MUR-ASSET-001",
                    "SIM-SUPPLIER-EQ-1", 1_000_000L, null);
            assertEquals("ACQUIRED", asset.status());

            // Adversarial 1: Reject sale BEFORE possession evidence!
            UUID assetId = asset.id();
            ProductException noPoss = assertThrows(ProductException.class,
                    () -> murabaha.executeMurabahaSale(conn, ctx, "IS01-PREMATURE", fx.tplIs01BranchA(),
                            fx.islAccountId(), fx.customerPersonId(), null, null,
                            assetId, 1_100_000L, P2TestSupport.DAY_1, 10));
            assertEquals(ProductErrorCode.POSSESSION_REQUIRED, noPoss.code());

            // Step 2: Record custody/possession evidence -> status POSSESSED
            asset = murabaha.recordPossession(conn, ctx, fx.branchA(), asset.id(), null);
            assertEquals("POSSESSED", asset.status());

            // Adversarial 2 (EG12): Reject unauthorized branch (Branch B when IS01 template allows Branch A only)!
            AssetView possessedRef = asset;
            ProductException wrongBranch = assertThrows(ProductException.class,
                    () -> murabaha.executeMurabahaSale(conn, ctx, "IS01-BRB", fx.tplIs01BranchA(),
                            fx.islBranchBAccountId(), fx.customerPersonId(), null, null,
                            possessedRef.id(), 1_100_000L, P2TestSupport.DAY_1, 10));
            assertEquals(ProductErrorCode.BRANCH_INELIGIBLE, wrongBranch.code());

            // Step 3: Execute Murabaha resale for 11,000 EGP (1,100,000) in 10 equal installments of 1,100 EGP
            ContractView sale = murabaha.executeMurabahaSale(conn, ctx, "IS01-SALE-001", fx.tplIs01BranchA(),
                    fx.islAccountId(), fx.customerPersonId(), null, null,
                    asset.id(), 1_100_000L, P2TestSupport.DAY_1, 10);
            assertEquals(1_100_000L, sale.principalPiastres());
            assertEquals(100_000L, sale.deferredProfitPiastres());
            assertNull(sale.rate());
            assertEquals(1_100_000L, P2TestSupport.contractGlBalance(conn, fx.runId(), Book.ISL, "1310", Side.D, sale.id()));
            assertEquals(100_000L, P2TestSupport.contractGlBalance(conn, fx.runId(), Book.ISL, "1320", Side.C, sale.id()));

            // Adversarial 3: Reject duplicate sale of the same asset!
            ProductException dupSale = assertThrows(ProductException.class,
                    () -> murabaha.executeMurabahaSale(conn, ctx, "IS01-DUP-SALE", fx.tplIs01BranchA(),
                            fx.islAccountId(), fx.customerPersonId(), null, null,
                            possessedRef.id(), 1_100_000L, P2TestSupport.DAY_1, 10));
            assertEquals(ProductErrorCode.DUPLICATE_ASSET_SALE, dupSale.code());

            // Adversarial 4: Reject rate shock / conventional late-payment interest (service AND DB trigger)!
            ProductException rateShock = assertThrows(ProductException.class,
                    () -> murabaha.rejectRateShockOrLateInterest(conn, ctx, sale.id(), new BigDecimal("0.18")));
            assertEquals(ProductErrorCode.PROHIBITED_ISLAMIC_INTEREST, rateShock.code());
            var sp = conn.setSavepoint();
            assertThrows(SQLException.class, () -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE products.contract SET principal = 1200000 WHERE run = ? AND id = ?
                        """)) {
                    ps.setObject(1, fx.runId());
                    ps.setObject(2, sale.id());
                    ps.executeUpdate();
                }
            });
            conn.rollback(sp);

            // Step 4: Collect 1st installment of 1,100 EGP (110,000) -> Gross due = 9,900 EGP (990,000), deferred profit unchanged (100,000)!
            CollectionResult col1 = murabaha.collectInstallment(conn, ctx, sale.id(), "INST-1", 110_000L);
            assertFalse(col1.idempotentReplay());
            assertEquals(990_000L, col1.remainingPrincipalPiastres());
            assertEquals(990_000L, P2TestSupport.contractGlBalance(conn, fx.runId(), Book.ISL, "1310", Side.D, sale.id()));
            assertEquals(100_000L, P2TestSupport.contractGlBalance(conn, fx.runId(), Book.ISL, "1320", Side.C, sale.id()));

            // Withdraw template AFTER contract origination: existing contract MUST continue servicing cleanly,
            // while new contracts on withdrawn template are blocked (EG12)!
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE products.template_version
                    SET status = 'WITHDRAWN', version = version + 1, updated_at = now()
                    WHERE run = ? AND id = ?
                    """)) {
                ps.setObject(1, fx.runId());
                ps.setObject(2, fx.tplIs01BranchA());
                ps.executeUpdate();
            }

            // Step 5: Separately approved illustrative 100 EGP (10,000) profit release at cutoff ->
            // Deferred profit = 900 EGP (90,000), carrying value = 9,900 - 900 = 9,000 EGP (900,000)!
            LocalDate cutoff1 = P2TestSupport.DAY_1.plusMonths(1);
            AccrualResult prof1 = murabaha.recognizeScheduledProfit(conn, ctx, sale.id(), cutoff1, 10_000L);
            assertFalse(prof1.idempotentReplay());
            assertEquals(90_000L, P2TestSupport.contractGlBalance(conn, fx.runId(), Book.ISL, "1320", Side.C, sale.id()));
            assertEquals(10_000L, P2TestSupport.contractGlBalance(conn, fx.runId(), Book.ISL, "4030", Side.C, sale.id()));
            long carryingValue = P2TestSupport.contractGlBalance(conn, fx.runId(), Book.ISL, "1310", Side.D, sale.id())
                    - P2TestSupport.contractGlBalance(conn, fx.runId(), Book.ISL, "1320", Side.C, sale.id());
            assertEquals(900_000L, carryingValue, "Carrying value = 9,900 gross - 900 deferred = 9,000 EGP");

            // Replay both collection and profit recognition independently -> zero duplicate effects!
            assertTrue(murabaha.collectInstallment(conn, ctx, sale.id(), "INST-1", 110_000L).idempotentReplay());
            assertTrue(murabaha.recognizeScheduledProfit(conn, ctx, sale.id(), cutoff1, 10_000L).idempotentReplay());
            assertEquals(990_000L, P2TestSupport.contractGlBalance(conn, fx.runId(), Book.ISL, "1310", Side.D, sale.id()));
            assertEquals(90_000L, P2TestSupport.contractGlBalance(conn, fx.runId(), Book.ISL, "1320", Side.C, sale.id()));

            // Adversarial 5 (EG12): Expired template validity & expired Sharia review reject NEW contracts!
            AssetView asset2 = murabaha.acquireAsset(conn, ctx, fx.branchA(), "MUR-ASSET-002",
                    "SIM-SUPPLIER-EQ-2", 500_000L, null);
            asset2 = murabaha.recordPossession(conn, ctx, fx.branchA(), asset2.id(), null);
            AssetView asset2Ref = asset2;

            // Withdrawn template rejected
            ProductException withdrawnEx = assertThrows(ProductException.class,
                    () -> murabaha.executeMurabahaSale(conn, ctx, "IS01-WITHDRAWN", fx.tplIs01BranchA(),
                            fx.islAccountId(), fx.customerPersonId(), null, null,
                            asset2Ref.id(), 550_000L, P2TestSupport.DAY_1, 5));
            assertEquals(ProductErrorCode.TEMPLATE_NOT_EFFECTIVE, withdrawnEx.code());

            // Expired template valid_to rejected
            UUID expiredTpl = P2TestSupport.seedApprovedTemplate(conn, fx.runId(), "IS01", Book.ISL, "J08",
                    true, null, P2TestSupport.DAY_1.minusDays(20), P2TestSupport.DAY_1.minusDays(1),
                    null, fx.systemActorId(), UUID.randomUUID());
            ProductException expTplEx = assertThrows(ProductException.class,
                    () -> murabaha.executeMurabahaSale(conn, ctx, "IS01-EXPTPL", expiredTpl,
                            fx.islAccountId(), fx.customerPersonId(), null, null,
                            asset2Ref.id(), 550_000L, P2TestSupport.DAY_1, 5));
            assertEquals(ProductErrorCode.TEMPLATE_EXPIRED, expTplEx.code());

            // Expired Sharia review rejected
            UUID expiredShariaTpl = P2TestSupport.seedApprovedTemplate(conn, fx.runId(), "IS01", Book.ISL, "J08",
                    true, null, P2TestSupport.DAY_1.minusDays(10), P2TestSupport.DAY_1.plusDays(90),
                    P2TestSupport.DAY_1_MORNING.minusSeconds(10), fx.systemActorId(), UUID.randomUUID());
            ProductException expShariaEx = assertThrows(ProductException.class,
                    () -> murabaha.executeMurabahaSale(conn, ctx, "IS01-EXPSHARIA", expiredShariaTpl,
                            fx.islAccountId(), fx.customerPersonId(), null, null,
                            asset2Ref.id(), 550_000L, P2TestSupport.DAY_1, 5));
            assertEquals(ProductErrorCode.REVIEW_EXPIRED, expShariaEx.code());

            assertTrue(PositionService.verifyPositions(conn, fx.runId()).isClean());
            conn.commit();
        }
    }
}
