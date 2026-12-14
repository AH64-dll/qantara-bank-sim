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
import bank.accounting.PostingResult;
import bank.accounting.Side;
import bank.products.P2TestSupport.P2Fixture;
import bank.products.common.CollectionsService;
import bank.products.common.ExposureControlService;
import bank.products.common.ProductErrorCode;
import bank.products.common.ProductException;
import bank.products.common.ProductGovernance;
import bank.products.common.ProductModels.AccrualResult;
import bank.products.common.ProductModels.AssetView;
import bank.products.common.ProductModels.CollectionResult;
import bank.products.common.ProductModels.ContractView;
import bank.products.common.ProductModels.ProductContext;
import bank.products.common.ProductModels.WriteOffView;
import bank.products.conventional.ConventionalCreditService;
import bank.products.conventional.ConventionalDepositService;
import bank.products.islamic.MurabahaService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * P2 Acceptance Tests: SV02 Collections (arrears aging, hardship amendment, J09 allowance,
 * independent conventional + overdraft + Islamic Murabaha write-off, linked recovery) and PostgreSQL restart replay.
 */
public final class CollectionsAndRecoveryAcceptanceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void sv02ArrearsHardshipAllowanceDualBookWriteOffAndLinkedRecovery() throws Exception {
        AccessService access = P2TestSupport.newAccessService();
        ExposureControlService exposure = new ExposureControlService(access);
        ConventionalDepositService deposits = new ConventionalDepositService(access);
        ConventionalCreditService credit = new ConventionalCreditService(access, exposure);
        MurabahaService murabaha = new MurabahaService(access, exposure);
        CollectionsService collections = new CollectionsService(access);

        try (Connection conn = P2TestSupport.openConnection()) {
            P2Fixture fx = P2TestSupport.seedBaseRun(conn, access);
            ProductContext opsCtx = new ProductContext(fx.runId(), fx.opsActorId(), UUID.randomUUID(),
                    "ORG-1", P2TestSupport.DAY_1_MORNING);
            ProductContext ops2Ctx = new ProductContext(fx.runId(), fx.opsActor2Id(), UUID.randomUUID(),
                    "ORG-1", P2TestSupport.DAY_1_MORNING);
            ProductContext ap2Ctx = new ProductContext(fx.runId(), fx.approver2ActorId(), UUID.randomUUID(),
                    "ORG-1", P2TestSupport.DAY_1_MORNING);

            // Reject deposit contracts in SV02 collections/write-off
            ContractView td = deposits.openTermDeposit(conn, opsCtx, "AC04-NOCOL", fx.tplAc04(),
                    fx.convAccountId(), fx.customerPersonId(), null,
                    100_000L, new BigDecimal("0.05"), P2TestSupport.DAY_1, P2TestSupport.DAY_1.plusDays(30));
            ProductException depAllowance = assertThrows(ProductException.class,
                    () -> collections.adjustAllowance(conn, opsCtx, td.id(), "ALL-BAD", 10_000L, "M1"));
            assertEquals(ProductErrorCode.INVALID_INPUT, depAllowance.code());

            // 1. Conventional loan CR01 (100,000 piastres)
            ContractView loan = credit.originateLoan(conn, opsCtx, "CR01", "CR01-COL-1", fx.tplCr01(),
                    fx.convAccountId(), fx.customerPersonId(), null, null,
                    100_000L, new BigDecimal("0.10"), P2TestSupport.DAY_1, 2, false, null);

            // Age arrears 45 days past 1st installment due date (DAY_1 + 1 month)
            LocalDate arrearsDate = P2TestSupport.DAY_1.plusMonths(1).plusDays(45);
            ContractView aged = collections.ageArrears(conn, opsCtx, loan.id(), arrearsDate);
            assertEquals(45, aged.daysPastDue());

            // Prospective hardship amendment shifts unpaid installments by 60 days while preserving original schedule digest
            // Replay with same amendmentRef is idempotent; note ap2Ctx modifies contract.actor here!
            UUID amendId = collections.recordHardshipAmendment(conn, ap2Ctx, loan.id(), "HARD-1", 60, null);
            assertNotNull(amendId);
            assertEquals(amendId, collections.recordHardshipAmendment(conn, ap2Ctx, loan.id(), "HARD-1", 60, null));

            // Increase allowance to cover 100% principal (5030 -> 1290)
            collections.adjustAllowance(conn, opsCtx, loan.id(), "ALL-100K", 100_000L, "ECL-MODEL-V1");
            assertEquals(100_000L, P2TestSupport.contractGlBalance(conn, fx.runId(), Book.CONV, "1290", Side.C, loan.id()));

            // Open collections case for write-off history
            UUID convCaseId = insertCollectionsCase(conn, fx.runId(), loan.id(), fx.approver2ActorId());

            // Adversarial: contract originator's SECOND login (ops2Ctx) MUST STILL be denied write-off (immutable created_by)!
            ProductException selfWo = assertThrows(ProductException.class,
                    () -> collections.approveWriteOff(conn, ops2Ctx, loan.id(), convCaseId, null));
            assertEquals(ProductErrorCode.SELF_APPROVAL, selfWo.code());

            // Independent approver writes off conventional loan (1290 -> 1200)
            WriteOffView convWo = collections.approveWriteOff(conn, ap2Ctx, loan.id(), convCaseId, null);
            assertEquals(100_000L, convWo.principalWrittenOffPiastres());
            assertEquals(0L, P2TestSupport.contractGlBalance(conn, fx.runId(), Book.CONV, "1200", Side.D, loan.id()));
            assertEquals(0L, P2TestSupport.contractGlBalance(conn, fx.runId(), Book.CONV, "1290", Side.C, loan.id()));

            // Linked post-write-off recovery (1100 -> 4050) tracked to contract
            WriteOffView rec1 = collections.recordRecovery(conn, ap2Ctx, loan.id(), "REC-01", 25_000L);
            assertEquals(25_000L, rec1.recoveredTotalPiastres());
            assertEquals(25_000L, P2TestSupport.contractGlBalance(conn, fx.runId(), Book.CONV, "4050", Side.C, loan.id()));
            WriteOffView recReplay = collections.recordRecovery(conn, ap2Ctx, loan.id(), "REC-01", 25_000L);
            assertEquals(25_000L, recReplay.recoveredTotalPiastres());

            // 1b. Overdraft CR03 write-off zeros 1220, zeros overdraft_utilized, AND closes overdraft_limit = 0!
            ContractView od = credit.openOverdraftFacility(conn, opsCtx, "CR03-WO-1", fx.tplCr03(),
                    fx.convZeroAccountId(), fx.customerPersonId(), null, null,
                    10_000L, new BigDecimal("0.15"), P2TestSupport.DAY_1, P2TestSupport.DAY_1.plusYears(1));
            credit.spendUsingOverdraft(conn, opsCtx, od.id(), fx.convCounterpartyAccountId(), "OD-WO-DRAW", 8_000L);
            collections.adjustAllowance(conn, opsCtx, od.id(), "ALL-OD-8K", 8_000L, "ECL-MODEL-V1");
            UUID odCaseId = insertCollectionsCase(conn, fx.runId(), od.id(), fx.approver2ActorId());
            WriteOffView odWo = collections.approveWriteOff(conn, ap2Ctx, od.id(), odCaseId, null);
            assertEquals(8_000L, odWo.principalWrittenOffPiastres());
            assertEquals(0L, P2TestSupport.contractGlBalance(conn, fx.runId(), Book.CONV, "1220", Side.D, od.id()));
            var odPos = PositionService.getPosition(conn, fx.runId(), fx.convZeroAccountId()).orElseThrow();
            assertEquals(0L, odPos.overdraftUtilized());
            assertEquals(0L, odPos.overdraftLimit());
            assertNull(odPos.facilityId());
            ProductException postWoSpend = assertThrows(ProductException.class,
                    () -> credit.spendUsingOverdraft(conn, opsCtx, od.id(), fx.convCounterpartyAccountId(), "OD-AFTER-WO", 500L));
            assertEquals(ProductErrorCode.INVALID_STATE, postWoSpend.code());

            // 2. Islamic Murabaha IS01 full write-off (CHART.md J09: D 1290 carrying + D 1320 deferred -> C 1310 gross!)
            AssetView asset = murabaha.acquireAsset(conn, opsCtx, fx.branchA(), "MUR-WO-1", "SIM-SUP-WO", 100_000L, null);
            asset = murabaha.recordPossession(conn, opsCtx, fx.branchA(), asset.id(), null);
            ContractView sale = murabaha.executeMurabahaSale(conn, opsCtx, "IS01-WO-1", fx.tplIs01BranchA(),
                    fx.islAccountId(), fx.customerPersonId(), null, null, asset.id(), 110_000L, P2TestSupport.DAY_1, 10);
            // Carrying value = 100,000 (110,000 gross - 10,000 deferred profit) -> allowance 100,000 covers carrying value
            collections.adjustAllowance(conn, opsCtx, sale.id(), "ALL-ISL-100K", 100_000L, "ECL-MODEL-V1");
            UUID islCaseId = insertCollectionsCase(conn, fx.runId(), sale.id(), fx.approver2ActorId());

            WriteOffView islWo = collections.approveWriteOff(conn, ap2Ctx, sale.id(), islCaseId, null);
            assertEquals(100_000L, islWo.principalWrittenOffPiastres());
            assertEquals(10_000L, islWo.deferredProfitReversedPiastres());
            assertEquals(0L, P2TestSupport.contractGlBalance(conn, fx.runId(), Book.ISL, "1310", Side.D, sale.id()));
            assertEquals(0L, P2TestSupport.contractGlBalance(conn, fx.runId(), Book.ISL, "1320", Side.C, sale.id()));
            assertEquals(0L, P2TestSupport.contractGlBalance(conn, fx.runId(), Book.ISL, "1290", Side.C, sale.id()));

            // Profit recognition on a WRITTEN_OFF Murabaha contract is rejected!
            ProductException woProfit = assertThrows(ProductException.class,
                    () -> murabaha.recognizeScheduledProfit(conn, opsCtx, sale.id(), P2TestSupport.DAY_1.plusMonths(1), 5_000L));
            assertEquals(ProductErrorCode.INVALID_STATE, woProfit.code());

            assertTrue(PositionService.verifyPositions(conn, fx.runId()).isClean());
            conn.commit();
        }
    }

    @Test
    void dualBookAccrualAndCollectionSurvivePostgresRestartWithUnchangedTermsAndBalances() throws Exception {
        String statePathStr = System.getenv("BANK_P2_STATE");
        if (statePathStr == null || statePathStr.isBlank()) {
            statePathStr = Files.createTempFile("p2-state-", ".properties").toString();
        }
        Path statePath = Path.of(statePathStr);
        boolean replayMode = "yes".equalsIgnoreCase(System.getenv("BANK_P2_REPLAY"));

        AccessService access = P2TestSupport.newAccessService();
        ExposureControlService exposure = new ExposureControlService(access);
        ConventionalCreditService credit = new ConventionalCreditService(access, exposure);
        MurabahaService murabaha = new MurabahaService(access, exposure);
        CollectionsService collections = new CollectionsService(access);

        LocalDate day73 = P2TestSupport.DAY_1.plusDays(73);
        LocalDate cutoff1 = P2TestSupport.DAY_1.plusMonths(1);

        if (!replayMode) {
            try (Connection conn = P2TestSupport.openConnection()) {
                P2Fixture fx = P2TestSupport.seedBaseRun(conn, access);
                ProductContext ctx = new ProductContext(fx.runId(), fx.opsActorId(), UUID.randomUUID(),
                        "ORG-1", P2TestSupport.DAY_1_MORNING);

                // Conventional 10,000 @ 10% for 73 days -> 200 accrued -> 700 collected (9,500 principal / 0 interest)
                ContractView loan = credit.originateLoan(conn, ctx, "CR01", "CR01-REC-1", fx.tplCr01(),
                        fx.convAccountId(), fx.customerPersonId(), null, null,
                        1_000_000L, new BigDecimal("0.10"), P2TestSupport.DAY_1, 10, false, null);
                AccrualResult loanAcc = credit.accrueLoanInterest(conn, ctx, loan.id(), day73, 73);
                CollectionResult loanCol = credit.collectLoanPayment(conn, ctx, loan.id(), "REC-PAY-700", 70_000L);

                // Allowance increase + full release to 0 (tests post-restart replay of release when balance is 0!)
                collections.adjustAllowance(conn, ctx, loan.id(), "REC-ALL-ADD", 50_000L, "ECL-V1");
                UUID allRelJournalId = collections.adjustAllowance(conn, ctx, loan.id(), "REC-ALL-REL", -50_000L, "ECL-V1");

                // Overdraft draw + sweep repayment (tests post-restart replay of sweep when utilized/booked changed!)
                ContractView od = credit.openOverdraftFacility(conn, ctx, "CR03-REC-1", fx.tplCr03(),
                        fx.convZeroAccountId(), fx.customerPersonId(), null, null,
                        10_000L, new BigDecimal("0.15"), P2TestSupport.DAY_1, P2TestSupport.DAY_1.plusYears(1));
                credit.spendUsingOverdraft(conn, ctx, od.id(), fx.convCounterpartyAccountId(), "REC-OD-80", 8_000L);
                UUID stmtEv = LedgerService.createEvidence(conn, fx.runId(), "SETTLEMENT_STATEMENT", "REC-OD-IN", 1,
                        ProductGovernance.sha256Hex("rec-od-in"), "SIM", fx.systemActorId(), UUID.randomUUID());
                LedgerService.post(conn, new PostingRequest(
                        fx.runId(), "rec:od:inflow", JournalKind.ORDINARY, "J04", fx.periodId(), null, null,
                        P2TestSupport.DAY_1, P2TestSupport.DAY_1_MORNING, "REC:OD:IN", "EGP", fx.systemActorId(), UUID.randomUUID(),
                        List.of(
                                PostingLine.forGl("1100", Book.CONV, fx.branchA(), Side.D, 8_000L, LineDetailRef.evidence(stmtEv)),
                                PostingLine.forAccount("2010", Book.CONV, fx.branchA(), fx.convZeroAccountId(), Side.C, 8_000L)
                        )));
                PostingResult odSweep = credit.sweepOverdraftRepayment(conn, ctx, od.id(), "REC-SWEEP-80", 8_000L);

                // Islamic Murabaha 10,000 -> 11,000 -> 1,100 collected (9,900 gross) + 100 profit release (900 deferred, 9,000 carrying)
                AssetView asset = murabaha.acquireAsset(conn, ctx, fx.branchA(), "MUR-REC-1", "SIM-SUP-REC", 1_000_000L, null);
                asset = murabaha.recordPossession(conn, ctx, fx.branchA(), asset.id(), null);
                ContractView sale = murabaha.executeMurabahaSale(conn, ctx, "IS01-REC-1", fx.tplIs01BranchA(),
                        fx.islAccountId(), fx.customerPersonId(), null, null, asset.id(), 1_100_000L, P2TestSupport.DAY_1, 10);
                CollectionResult saleCol = murabaha.collectInstallment(conn, ctx, sale.id(), "REC-INST-1", 110_000L);
                AccrualResult saleProf = murabaha.recognizeScheduledProfit(conn, ctx, sale.id(), cutoff1, 10_000L);

                conn.commit();

                Properties props = new Properties();
                props.setProperty("runId", fx.runId().toString());
                props.setProperty("opsActorId", fx.opsActorId().toString());
                props.setProperty("loanId", loan.id().toString());
                props.setProperty("loanAccJournalId", loanAcc.journalId().toString());
                props.setProperty("loanColJournalId", loanCol.journalId().toString());
                props.setProperty("allRelJournalId", allRelJournalId.toString());
                props.setProperty("odId", od.id().toString());
                props.setProperty("odSweepJournalId", odSweep.journalId().toString());
                props.setProperty("saleId", sale.id().toString());
                props.setProperty("saleColJournalId", saleCol.journalId().toString());
                props.setProperty("saleProfJournalId", saleProf.journalId().toString());
                try (OutputStream out = Files.newOutputStream(statePath)) {
                    props.store(out, "P2 pre-restart recovery state");
                }
            }
        } else {
            Properties props = new Properties();
            try (InputStream in = Files.newInputStream(statePath)) {
                props.load(in);
            }
            UUID runId = UUID.fromString(props.getProperty("runId"));
            UUID opsActorId = UUID.fromString(props.getProperty("opsActorId"));
            UUID loanId = UUID.fromString(props.getProperty("loanId"));
            UUID odId = UUID.fromString(props.getProperty("odId"));
            UUID saleId = UUID.fromString(props.getProperty("saleId"));

            try (Connection conn = P2TestSupport.openConnection()) {
                ProductContext replayCtx = new ProductContext(runId, opsActorId, UUID.randomUUID(),
                        "ORG-1", P2TestSupport.DAY_1_MORNING.plusSeconds(600));

                // Replay accrual, collection, overdraft sweep, allowance release, and profit recognition AFTER PostgreSQL restart!
                AccrualResult loanAccReplay = credit.accrueLoanInterest(conn, replayCtx, loanId, day73, 73);
                assertTrue(loanAccReplay.idempotentReplay());
                assertEquals(UUID.fromString(props.getProperty("loanAccJournalId")), loanAccReplay.journalId());

                CollectionResult loanColReplay = credit.collectLoanPayment(conn, replayCtx, loanId, "REC-PAY-700", 70_000L);
                assertTrue(loanColReplay.idempotentReplay());
                assertEquals(UUID.fromString(props.getProperty("loanColJournalId")), loanColReplay.journalId());

                UUID allRelReplay = collections.adjustAllowance(conn, replayCtx, loanId, "REC-ALL-REL", -50_000L, "ECL-V1");
                assertEquals(UUID.fromString(props.getProperty("allRelJournalId")), allRelReplay);

                PostingResult odSweepReplay = credit.sweepOverdraftRepayment(conn, replayCtx, odId, "REC-SWEEP-80", 8_000L);
                assertTrue(odSweepReplay.idempotentReplay());
                assertEquals(UUID.fromString(props.getProperty("odSweepJournalId")), odSweepReplay.journalId());

                CollectionResult saleColReplay = murabaha.collectInstallment(conn, replayCtx, saleId, "REC-INST-1", 110_000L);
                assertTrue(saleColReplay.idempotentReplay());
                assertEquals(UUID.fromString(props.getProperty("saleColJournalId")), saleColReplay.journalId());

                AccrualResult saleProfReplay = murabaha.recognizeScheduledProfit(conn, replayCtx, saleId, cutoff1, 10_000L);
                assertTrue(saleProfReplay.idempotentReplay());
                assertEquals(UUID.fromString(props.getProperty("saleProfJournalId")), saleProfReplay.journalId());

                // Independently verify every GL control balance matches contract expectations
                long convPrin = P2TestSupport.contractGlBalance(conn, runId, Book.CONV, "1200", Side.D, loanId);
                long convIntRec = P2TestSupport.contractGlBalance(conn, runId, Book.CONV, "1240", Side.D, loanId);
                long convIntInc = P2TestSupport.contractGlBalance(conn, runId, Book.CONV, "4010", Side.C, loanId);
                long islGross = P2TestSupport.contractGlBalance(conn, runId, Book.ISL, "1310", Side.D, saleId);
                long islDefProf = P2TestSupport.contractGlBalance(conn, runId, Book.ISL, "1320", Side.C, saleId);
                long islEarnedProf = P2TestSupport.contractGlBalance(conn, runId, Book.ISL, "4030", Side.C, saleId);

                assertEquals(950_000L, convPrin);
                assertEquals(0L, convIntRec);
                assertEquals(20_000L, convIntInc);
                assertEquals(990_000L, islGross);
                assertEquals(90_000L, islDefProf);
                assertEquals(10_000L, islEarnedProf);
                assertEquals(0L, P2TestSupport.contractGlBalance(conn, runId, Book.CONV, "1220", Side.D, odId));
                assertEquals(0L, P2TestSupport.contractGlBalance(conn, runId, Book.CONV, "1290", Side.C, loanId));
                assertTrue(PositionService.verifyPositions(conn, runId).isClean());
                conn.commit();

                String evidenceDir = System.getenv("EVIDENCE");
                if (evidenceDir != null && !evidenceDir.isBlank()) {
                    ObjectNode report = MAPPER.createObjectNode();
                    report.put("ticket", "P2");
                    report.put("policy", "ORG-1");
                    report.put("controls", "EG04,EG12");
                    report.put("runId", runId.toString());
                    report.put("convLoanPrincipalPiastres", convPrin);
                    report.put("convLoanInterestIncomePiastres", convIntInc);
                    report.put("islMurabahaGrossDuePiastres", islGross);
                    report.put("islMurabahaDeferredProfitPiastres", islDefProf);
                    report.put("islMurabahaCarryingValuePiastres", islGross - islDefProf);
                    report.put("islMurabahaEarnedProfitPiastres", islEarnedProf);
                    report.put("p2AssumptionsDocPresent", Files.isRegularFile(Path.of("core/products/common/P2_ASSUMPTIONS.md")));
                    report.put("restartReplayIdempotent", true);
                    report.put("positionsRebuildMatched", true);
                    Files.writeString(Path.of(evidenceDir, "p2-report.json"),
                            MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(report));
                }
            }
        }
    }

    private static UUID insertCollectionsCase(Connection conn, UUID runId, UUID subjectRef, UUID ownerActorId)
            throws Exception {
        UUID caseId = UUID.randomUUID();
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO controls.case_record
                    (run, id, category, subject_ref, owner, purpose, status, opened, correlation)
                VALUES (?, ?, 'COLLECTIONS_WRITEOFF', ?, ?, 'COLLECTIONS_SERVICING', 'OPEN', ?, ?)
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, caseId);
            ps.setObject(3, subjectRef);
            ps.setObject(4, ownerActorId);
            ps.setTimestamp(5, Timestamp.from(P2TestSupport.DAY_1_MORNING));
            ps.setObject(6, UUID.randomUUID());
            ps.executeUpdate();
        }
        return caseId;
    }
}
