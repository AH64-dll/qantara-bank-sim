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
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

/**
 * P2 Acceptance Tests: Islamic Murabaha (IS01, Book ISL, J08) & EG12 Product Governance.
 * Exercises INSTITUTION.md Fixture 2, PRODUCTS.md IS01, possession-before-sale, duplicate-sale rejection,
 * concurrent duplicate-sale race, cross-cycle DB sale trigger, branch eligibility, bilingual disclosures,
 * rate-shock/interest prohibition, and expired/withdrawn template rules.
 */
public final class IslamicMurabahaAcceptanceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void dualBookFixture2Murabaha10000To11000Gross9900Deferred900Carrying9000AndAdversarialChecks() throws Exception {
        JsonNode fixture2 = MAPPER.readTree(Files.readString(Path.of("acceptance/fixtures/dual-book.json")))
                .path("scenarios").path("islamicMurabahaSale");
        long fxCost = fixture2.path("acquisitionCostPiastres").asLong();
        long fxSale = fixture2.path("grossSalePricePiastres").asLong();
        int fxInstCount = fixture2.path("installmentCount").asInt();
        long fxInstAmt = fixture2.path("installmentPiastres").asLong();
        long fxGrossAfterOne = fixture2.path("grossOutstandingAfterOnePaymentPiastres").asLong();

        AccessService access = P2TestSupport.newAccessService();
        ExposureControlService exposure = new ExposureControlService(access);
        MurabahaService murabaha = new MurabahaService(access, exposure);

        UUID runId;
        UUID branchA;
        UUID opsActor;
        UUID tplAllBranches;
        UUID islAcct;
        UUID customerPerson;
        UUID raceAssetId;

        try (Connection conn = P2TestSupport.openConnection()) {
            P2Fixture fx = P2TestSupport.seedBaseRun(conn, access);
            runId = fx.runId();
            branchA = fx.branchA();
            opsActor = fx.opsActorId();
            islAcct = fx.islAccountId();
            customerPerson = fx.customerPersonId();

            ProductContext ctx = new ProductContext(fx.runId(), fx.opsActorId(), UUID.randomUUID(),
                    "ORG-1", P2TestSupport.DAY_1_MORNING);

            // Step 1: Acquire asset for 10,000 EGP (1,000,000 piastres) -> GL 1300 D / 1100 C
            AssetView asset = murabaha.acquireAsset(conn, ctx, fx.branchA(), "MUR-ASSET-001",
                    "SIM-SUPPLIER-EQ-1", fxCost, null);
            assertEquals("ACQUIRED", asset.status());

            // Adversarial 1: Reject sale BEFORE possession evidence!
            UUID assetId = asset.id();
            ProductException noPoss = assertThrows(ProductException.class,
                    () -> murabaha.executeMurabahaSale(conn, ctx, "IS01-PREMATURE", fx.tplIs01BranchA(),
                            fx.islAccountId(), fx.customerPersonId(), null, null,
                            assetId, fxSale, P2TestSupport.DAY_1, fxInstCount));
            assertEquals(ProductErrorCode.POSSESSION_REQUIRED, noPoss.code());

            // Adversarial 1b: Reject possession at wrong branch!
            ProductException wrongPossBranch = assertThrows(ProductException.class,
                    () -> murabaha.recordPossession(conn, ctx, fx.branchB(), assetId, null));
            assertEquals(ProductErrorCode.BRANCH_INELIGIBLE, wrongPossBranch.code());

            // Step 2: Record custody/possession evidence -> status POSSESSED
            asset = murabaha.recordPossession(conn, ctx, fx.branchA(), asset.id(), null);
            assertEquals("POSSESSED", asset.status());

            // Adversarial 2 (EG12): Reject unauthorized branch (Branch B when IS01 template allows Branch A only)!
            AssetView possessedRef = asset;
            ProductException wrongBranch = assertThrows(ProductException.class,
                    () -> murabaha.executeMurabahaSale(conn, ctx, "IS01-BRB", fx.tplIs01BranchA(),
                            fx.islBranchBAccountId(), fx.customerPersonId(), null, null,
                            possessedRef.id(), fxSale, P2TestSupport.DAY_1, fxInstCount));
            assertEquals(ProductErrorCode.BRANCH_INELIGIBLE, wrongBranch.code());

            // Adversarial 2b: Even with an all-branches template, selling Branch A asset to Branch B account fails!
            tplAllBranches = P2TestSupport.seedApprovedTemplate(conn, fx.runId(), "IS01", Book.ISL, "J08",
                    true, null, P2TestSupport.DAY_1.minusDays(5), null, null, fx.systemActorId(), UUID.randomUUID());
            ProductException assetBranchMismatch = assertThrows(ProductException.class,
                    () -> murabaha.executeMurabahaSale(conn, ctx, "IS01-ASSET-BRB", tplAllBranches,
                            fx.islBranchBAccountId(), fx.customerPersonId(), null, null,
                            possessedRef.id(), fxSale, P2TestSupport.DAY_1, fxInstCount));
            assertEquals(ProductErrorCode.BRANCH_INELIGIBLE, assetBranchMismatch.code());

            // Step 3: Execute Murabaha resale for 11,000 EGP (1,100,000) in 10 equal installments of 1,100 EGP
            ContractView sale = murabaha.executeMurabahaSale(conn, ctx, "IS01-SALE-001", fx.tplIs01BranchA(),
                    fx.islAccountId(), fx.customerPersonId(), null, null,
                    asset.id(), fxSale, P2TestSupport.DAY_1, fxInstCount);
            assertEquals(fxSale, sale.principalPiastres());
            assertEquals(fxSale - fxCost, sale.deferredProfitPiastres());
            assertNull(sale.rate());
            assertEquals(fxSale, P2TestSupport.contractGlBalance(conn, fx.runId(), Book.ISL, "1310", Side.D, sale.id()));
            assertEquals(fxSale - fxCost, P2TestSupport.contractGlBalance(conn, fx.runId(), Book.ISL, "1320", Side.C, sale.id()));

            // Adversarial 3: Reject duplicate sale of the same asset (service AND DB trigger cross-cycle check)!
            ProductException dupSale = assertThrows(ProductException.class,
                    () -> murabaha.executeMurabahaSale(conn, ctx, "IS01-DUP-SALE", fx.tplIs01BranchA(),
                            fx.islAccountId(), fx.customerPersonId(), null, null,
                            possessedRef.id(), fxSale, P2TestSupport.DAY_1, fxInstCount));
            assertEquals(ProductErrorCode.DUPLICATE_ASSET_SALE, dupSale.code());

            var spCycle = conn.setSavepoint();
            assertThrows(SQLException.class, () -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO products.ownership_event
                            (run, id, asset, cycle, kind, evidence_digest, effective, contract, actor, correlation)
                        VALUES (?, ?, ?, 2, 'SALE', ?, ?, ?, ?, ?)
                        """)) {
                    ps.setObject(1, fx.runId());
                    ps.setObject(2, UUID.randomUUID());
                    ps.setObject(3, possessedRef.id());
                    ps.setString(4, "d".repeat(64));
                    ps.setTimestamp(5, Timestamp.from(P2TestSupport.DAY_1_MORNING.plusSeconds(60)));
                    ps.setObject(6, sale.id());
                    ps.setObject(7, fx.opsActorId());
                    ps.setObject(8, UUID.randomUUID());
                    ps.executeUpdate();
                }
            });
            conn.rollback(spCycle);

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
            CollectionResult col1 = murabaha.collectInstallment(conn, ctx, sale.id(), "INST-1", fxInstAmt);
            assertFalse(col1.idempotentReplay());
            assertEquals(fxGrossAfterOne, col1.remainingPrincipalPiastres());
            assertEquals(fxGrossAfterOne, P2TestSupport.contractGlBalance(conn, fx.runId(), Book.ISL, "1310", Side.D, sale.id()));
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
            assertTrue(murabaha.collectInstallment(conn, ctx, sale.id(), "INST-1", fxInstAmt).idempotentReplay());
            assertTrue(murabaha.recognizeScheduledProfit(conn, ctx, sale.id(), cutoff1, 10_000L).idempotentReplay());
            assertEquals(fxGrossAfterOne, P2TestSupport.contractGlBalance(conn, fx.runId(), Book.ISL, "1310", Side.D, sale.id()));
            assertEquals(90_000L, P2TestSupport.contractGlBalance(conn, fx.runId(), Book.ISL, "1320", Side.C, sale.id()));

            // Adversarial 5 (EG12): Expired template, expired Sharia review, AND missing bilingual disclosures fail closed!
            AssetView asset2 = murabaha.acquireAsset(conn, ctx, fx.branchA(), "MUR-ASSET-002",
                    "SIM-SUPPLIER-EQ-2", 500_000L, null);
            asset2 = murabaha.recordPossession(conn, ctx, fx.branchA(), asset2.id(), null);
            AssetView asset2Ref = asset2;

            ProductException withdrawnEx = assertThrows(ProductException.class,
                    () -> murabaha.executeMurabahaSale(conn, ctx, "IS01-WITHDRAWN", fx.tplIs01BranchA(),
                            fx.islAccountId(), fx.customerPersonId(), null, null,
                            asset2Ref.id(), 550_000L, P2TestSupport.DAY_1, 5));
            assertEquals(ProductErrorCode.TEMPLATE_NOT_EFFECTIVE, withdrawnEx.code());

            UUID expiredTpl = P2TestSupport.seedApprovedTemplate(conn, fx.runId(), "IS01", Book.ISL, "J08",
                    true, null, P2TestSupport.DAY_1.minusDays(20), P2TestSupport.DAY_1.minusDays(1),
                    null, fx.systemActorId(), UUID.randomUUID());
            ProductException expTplEx = assertThrows(ProductException.class,
                    () -> murabaha.executeMurabahaSale(conn, ctx, "IS01-EXPTPL", expiredTpl,
                            fx.islAccountId(), fx.customerPersonId(), null, null,
                            asset2Ref.id(), 550_000L, P2TestSupport.DAY_1, 5));
            assertEquals(ProductErrorCode.TEMPLATE_EXPIRED, expTplEx.code());

            UUID expiredShariaTpl = P2TestSupport.seedApprovedTemplate(conn, fx.runId(), "IS01", Book.ISL, "J08",
                    true, null, P2TestSupport.DAY_1.minusDays(10), P2TestSupport.DAY_1.plusDays(90),
                    P2TestSupport.DAY_1_MORNING.minusSeconds(10), fx.systemActorId(), UUID.randomUUID());
            ProductException expShariaEx = assertThrows(ProductException.class,
                    () -> murabaha.executeMurabahaSale(conn, ctx, "IS01-EXPSHARIA", expiredShariaTpl,
                            fx.islAccountId(), fx.customerPersonId(), null, null,
                            asset2Ref.id(), 550_000L, P2TestSupport.DAY_1, 5));
            assertEquals(ProductErrorCode.REVIEW_EXPIRED, expShariaEx.code());

            UUID noDisclosuresTpl = P2TestSupport.seedApprovedTemplate(conn, fx.runId(), "IS01", Book.ISL, "J08",
                    true, null, P2TestSupport.DAY_1.minusDays(5), null,
                    null, false, fx.systemActorId(), UUID.randomUUID());
            ProductException noDiscEx = assertThrows(ProductException.class,
                    () -> murabaha.executeMurabahaSale(conn, ctx, "IS01-NODISC", noDisclosuresTpl,
                            fx.islAccountId(), fx.customerPersonId(), null, null,
                            asset2Ref.id(), 550_000L, P2TestSupport.DAY_1, 5));
            assertEquals(ProductErrorCode.INVALID_INPUT, noDiscEx.code());

            // Seed possessed asset2 for concurrent duplicate sale race
            raceAssetId = asset2.id();
            assertTrue(PositionService.verifyPositions(conn, fx.runId()).isClean());
            conn.commit();
        }

        // Concurrent race: two Murabaha sales against the same possessed asset -> EXACTLY ONE succeeds!
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        Future<Boolean> s1 = pool.submit(() -> runConcurrentSale(runId, opsActor, tplAllBranches, islAcct, customerPerson, raceAssetId, "IS01-RACE-1", ready, go));
        Future<Boolean> s2 = pool.submit(() -> runConcurrentSale(runId, opsActor, tplAllBranches, islAcct, customerPerson, raceAssetId, "IS01-RACE-2", ready, go));
        ready.await();
        go.countDown();
        boolean r1 = s1.get();
        boolean r2 = s2.get();
        pool.shutdownNow();
        assertTrue(r1 ^ r2, "Exactly one concurrent Murabaha sale on the same asset must commit (r1=" + r1 + ", r2=" + r2 + ")");
    }

    private static boolean runConcurrentSale(
            UUID runId, UUID actorId, UUID tplId, UUID islAcct, UUID customerPerson, UUID assetId,
            String ref, CountDownLatch ready, CountDownLatch go) throws Exception {
        AccessService access = P2TestSupport.newAccessService();
        MurabahaService murabaha = new MurabahaService(access, new ExposureControlService(access));
        try (Connection conn = P2TestSupport.openConnection()) {
            ready.countDown();
            go.await();
            try {
                ProductContext ctx = new ProductContext(runId, actorId, UUID.randomUUID(), "ORG-1", P2TestSupport.DAY_1_MORNING);
                murabaha.executeMurabahaSale(conn, ctx, ref, tplId, islAcct, customerPerson, null, null,
                        assetId, 550_000L, P2TestSupport.DAY_1, 5);
                conn.commit();
                return true;
            } catch (ProductException ex) {
                conn.rollback();
                if (ex.code() == ProductErrorCode.DUPLICATE_ASSET_SALE) {
                    return false;
                }
                throw ex;
            }
        }
    }
}
