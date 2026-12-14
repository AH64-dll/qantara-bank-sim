package bank.i1;

import static org.junit.jupiter.api.Assertions.*;

import bank.access.AccessService;
import bank.accounting.Book;
import bank.accounting.JournalKind;
import bank.accounting.LedgerService;
import bank.accounting.LineDetailRef;
import bank.accounting.PeriodRecord;
import bank.accounting.PeriodService;
import bank.accounting.PeriodState;
import bank.accounting.PostingLine;
import bank.accounting.PostingRequest;
import bank.accounting.Side;
import bank.i1.I1TestSupport.I1RunFixture;
import bank.products.common.CollectionsService;
import bank.products.common.ProductModels.ContractView;
import bank.products.common.ProductModels.ProductContext;
import bank.products.common.ExposureControlService;
import bank.products.conventional.ConventionalCreditService;
import bank.reporting.FinancialReportingService;
import bank.reporting.QuarterAndYearCloseService;
import bank.reporting.ReportingErrorCode;
import bank.reporting.ReportingException;
import bank.reporting.ReportingModels.*;
import bank.reporting.StatementVerifier;
import bank.reporting.StatementVerifier.ComputedBookSummary;
import bank.treasury.TreasuryModels.TreasuryContext;
import bank.treasury.TreasuryService;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Verifies EG06 financial reporting, dual-control J11/J12 close adjustments, peer clearing
 * reconciliation, consolidated 1120/2120 elimination, line-level report_source drill-down,
 * frozen cutoff invariance, supervisory inspection, and crash-resumable Quarter/Year Close (J13)
 * across PostgreSQL restart (BANK_I1_PHASE=prepare|verify).
 */
final class ReportingAndQuarterYearCloseRestartTest {

    @Test
    void enforcesCloseAdjustmentsConsolidatedEliminationCutoffIsolationAndInspection() throws Exception {
        AccessService access = new AccessService();
        TreasuryService treasury = new TreasuryService(access);
        FinancialReportingService reporting = new FinancialReportingService(access);

        try (Connection conn = I1TestSupport.openConnection()) {
            I1RunFixture fx = I1TestSupport.seedBaseRun(conn, access, I1TestSupport.DAY_1);
            UUID corr = UUID.randomUUID();
            Instant t = I1TestSupport.T_MORNING;
            Instant cutoff = I1TestSupport.DAY_1.atTime(16, 0).toInstant(java.time.ZoneOffset.UTC);

            TreasuryContext tdCtx = new TreasuryContext(fx.runId(), fx.treasuryDealerActorId(), corr, "ORG-1", t);
            ReportingContext finCtx = new ReportingContext(fx.runId(), fx.financeMakerActorId(), corr, "ORG-1", t);
            ReportingContext finAltCtx = new ReportingContext(fx.runId(), fx.financeMakerAltActorId(), corr, "ORG-1", t);
            ReportingContext ctrlCtx = new ReportingContext(fx.runId(), fx.controllerCheckerActorId(), corr, "ORG-1", t);
            ReportingContext supCtx = new ReportingContext(fx.runId(), fx.supervisorActorId(), corr, "ORG-1", t);
            ReportingContext ea1Ctx = new ReportingContext(fx.runId(), fx.extAud1ActorId(), corr, "ORG-1", t);

            // Seed capital in CONV (100,000) and ISL (50,000), fund CONV customer deposit (15,000),
            // and transfer 15,000 CONV -> ISL via inter-book reciprocal pair (2120 CONV / 1120 ISL).
            treasury.recordCapitalContribution(conn, tdCtx, fx.bankCompanyId(), fx.branchA(), Book.CONV, "3010", "REP-CAP-CONV", 100_000L);
            treasury.recordCapitalContribution(conn, tdCtx, fx.bankCompanyId(), fx.branchA(), Book.ISL, "3010", "REP-CAP-ISL", 50_000L);
            UUID depEv = LedgerService.createEvidence(conn, fx.runId(), "CASH_DEPOSIT_SLIP", "DEP-CONV-15K",
                    1, TreasuryService.sha256Hex("dep-conv-15k"), "TELLER", fx.systemActorId(), corr);
            LedgerService.post(conn, new PostingRequest(
                    fx.runId(), "i1:rep:dep15k", JournalKind.ORDINARY, "J04", fx.periodId(), null, null,
                    I1TestSupport.DAY_1, t, "J04:DEP:15K", "EGP", fx.systemActorId(), corr,
                    List.of(
                            PostingLine.forGl("1100", Book.CONV, fx.branchA(), Side.D, 15_000L, LineDetailRef.evidence(depEv)),
                            PostingLine.forAccount("2010", Book.CONV, fx.branchA(), fx.convCustomerAccountId(), Side.C, 15_000L)
                    )));

            UUID pairId = UUID.randomUUID();
            UUID instId = UUID.randomUUID();
            try (PreparedStatement insInst = conn.prepareStatement("""
                    INSERT INTO payments.instruction
                        (run, id, kind, initiating_party, initiating_party_kind, client_instruction_id,
                         creation_hash, maker, state, actor, correlation)
                    VALUES (?, ?, 'TRANSFER', ?, 'PERSON', 'INST-RECIP-1', ?, ?, 'POSTED', ?, ?)
                    """)) {
                insInst.setObject(1, fx.runId());
                insInst.setObject(2, instId);
                insInst.setObject(3, fx.customerPersonId());
                insInst.setString(4, TreasuryService.sha256Hex("inst-recip-1"));
                insInst.setObject(5, fx.financeMakerActorId());
                insInst.setObject(6, fx.systemActorId());
                insInst.setObject(7, corr);
                insInst.executeUpdate();
            }
            LedgerService.createReciprocalPair(conn, fx.runId(), pairId, instId, Book.CONV, Book.ISL, 15_000L, null, fx.systemActorId(), corr);
            LedgerService.post(conn, new PostingRequest(
                    fx.runId(), "i1:rep:recip1", JournalKind.ORDINARY, "J03", fx.periodId(), null, null,
                    I1TestSupport.DAY_1, t, "J03:RECIP", "EGP", fx.systemActorId(), corr,
                    List.of(
                            PostingLine.forAccount("2010", Book.CONV, fx.branchA(), fx.convCustomerAccountId(), Side.D, 15_000L),
                            PostingLine.forGl("2120", Book.CONV, fx.branchA(), Side.C, 15_000L, LineDetailRef.pair(pairId)),
                            PostingLine.forGl("1120", Book.ISL, fx.branchA(), Side.D, 15_000L, LineDetailRef.pair(pairId)),
                            PostingLine.forAccount("2010", Book.ISL, fx.branchA(), fx.islCustomerAccountId(), Side.C, 15_000L)
                    )));

            // Adversarial 1: Close adjustment touching 2010 customer deposits rejected
            UUID evTax = LedgerService.createEvidence(conn, fx.runId(), "TAX_WORKPAPER", "TAX-2026-Q2",
                    1, TreasuryService.sha256Hex("tax-2026-q2"), "REPORTING", fx.financeMakerActorId(), corr);
            List<PostingLine> badDepLines = List.of(
                    PostingLine.forAccount("2010", Book.CONV, fx.branchA(), fx.convCustomerAccountId(), Side.D, 1_000L),
                    PostingLine.forGl("4040", Book.CONV, fx.branchA(), Side.C, 1_000L, LineDetailRef.evidence(evTax)));
            assertEquals(ReportingErrorCode.DEPOSIT_GL_FORBIDDEN, assertThrows(ReportingException.class, () ->
                    reporting.proposeCloseAdjustment(conn, finCtx, fx.periodId(), "BAD-DEP", "RECLASSIFICATION",
                            "J12", Book.CONV, TreasuryService.sha256Hex("bad-dep"), badDepLines)).code());

            // Adversarial 2: Unbalanced adjustment rejected
            List<PostingLine> unbalLines = List.of(
                    PostingLine.forGl("5070", Book.CONV, fx.branchA(), Side.D, 1_000L, LineDetailRef.evidence(evTax)),
                    PostingLine.forGl("2310", Book.CONV, fx.branchA(), Side.C, 900L, LineDetailRef.evidence(evTax)));
            assertEquals(ReportingErrorCode.UNBALANCED_ADJUSTMENT, assertThrows(ReportingException.class, () ->
                    reporting.proposeCloseAdjustment(conn, finCtx, fx.periodId(), "BAD-UNBAL", "TAX_PROVISION",
                            "J11", Book.CONV, TreasuryService.sha256Hex("bad-unbal"), unbalLines)).code());

            // Valid J11 synthetic tax provision (D 5070 4,000 -> C 2310 4,000) proposed by Maker
            List<PostingLine> taxLines = List.of(
                    PostingLine.forGl("5070", Book.CONV, fx.branchA(), Side.D, 4_000L, LineDetailRef.evidence(evTax)),
                    PostingLine.forGl("2310", Book.CONV, fx.branchA(), Side.C, 4_000L, LineDetailRef.evidence(evTax)));
            CloseAdjustmentView adj = reporting.proposeCloseAdjustment(conn, finCtx, fx.periodId(), "TAX-Q2-1",
                    "TAX_PROVISION", "J11", Book.CONV, TreasuryService.sha256Hex("tax-q2"), taxLines);

            // Adversarial 3: Same natural person using alternate login cannot self-approve close adjustment!
            assertEquals(ReportingErrorCode.CONFLICT_OF_INTEREST, assertThrows(ReportingException.class, () ->
                    reporting.approveAndPostCloseAdjustment(conn, finAltCtx, adj.id(), taxLines)).code());

            // Adversarial 4: Checker passing different lines from proposed digest rejected!
            List<PostingLine> alteredTaxLines = List.of(
                    PostingLine.forGl("5070", Book.CONV, fx.branchA(), Side.D, 4_500L, LineDetailRef.evidence(evTax)),
                    PostingLine.forGl("2310", Book.CONV, fx.branchA(), Side.C, 4_500L, LineDetailRef.evidence(evTax)));
            assertEquals(ReportingErrorCode.INVALID_INPUT, assertThrows(ReportingException.class, () ->
                    reporting.approveAndPostCloseAdjustment(conn, ctrlCtx, adj.id(), alteredTaxLines)).code());

            // Controller approves exact tax adjustment -> posted cleanly as CLOSE_ADJUSTMENT
            CloseAdjustmentView postedAdj = reporting.approveAndPostCloseAdjustment(conn, ctrlCtx, adj.id(), taxLines);
            assertEquals("POSTED", postedAdj.status());
            assertNotNull(postedAdj.journalId());

            // Peer clearing statement reconciliation (MATCHED & DISCREPANCY)
            PeerReconciliationView prMatch = reporting.reconcilePeerClearingStatement(conn, finCtx, fx.periodId(),
                    "PEER-CLEARING-1", 0L, TreasuryService.sha256Hex("peer-match-0"));
            assertEquals("MATCHED", prMatch.status());
            PeerReconciliationView prDiff = reporting.reconcilePeerClearingStatement(conn, finCtx, fx.periodId(),
                    "PEER-CLEARING-1", 500L, TreasuryService.sha256Hex("peer-diff-500"));
            assertEquals("DISCREPANCY", prDiff.status());
            assertEquals(-500L, prDiff.variancePiastres());

            // Snapshot v1 -> verifies CONSOLIDATED eliminates exact 15,000 reciprocal (1120/2120) & report_source matches!
            SnapshotBundle snapV1 = reporting.generateSnapshotAndStatements(conn, ctrlCtx, fx.periodId(), cutoff,
                    SnapshotPhase.PRE_YEAR_CLOSE, null, "Initial pre-close snapshot");
            StatementVersionView consBs = snapV1.statements().stream()
                    .filter(s -> "CONSOLIDATED".equals(s.bookLabel()) && s.statementKind() == StatementKind.BALANCE_SHEET)
                    .findFirst().orElseThrow();
            assertEquals(15_000L, consBs.eliminatedReciprocalPiastres());
            assertEquals(165_000L, consBs.totalAssetsPiastres());      // 115k CONV + 50k ISL cash (15k reciprocal 1120 eliminated!)
            assertEquals(19_000L, consBs.totalLiabilitiesPiastres());   // 15k ISL 2010 + 4k CONV 2310 tax (15k reciprocal 2120 eliminated!)
            assertEquals(146_000L, consBs.totalEquityPiastres());      // 150k cap - 4k tax expense

            List<ReportSourceRow> elimRows = reporting.drillDownSourcesForGl(conn, fx.runId(), consBs.id(), "1120");
            assertTrue(elimRows.stream().anyMatch(ReportSourceRow::eliminated));

            // Publish + EG06 Supervisor and External Auditor inspection
            ReportingSnapshotView published = reporting.publishSnapshot(conn, ctrlCtx, snapV1.snapshot().id());
            assertTrue(published.published());
            SupervisoryInspectionView inspSup = reporting.inspectAndRetestSnapshot(conn, supCtx, published.id(), "SUPERVISOR");
            assertEquals(ReportingErrorCode.UNAUTHORIZED, assertThrows(ReportingException.class, () ->
                    reporting.inspectAndRetestSnapshot(conn, ea1Ctx, published.id(), "EXTERNAL_AUDITOR")).code());
            var org = access.organization();
            UUID committee = org.createCommittee(conn, fx.runId(), UUID.randomUUID(), "AUDIT", "ORG-1", 3);
            UUID meeting = org.recordMeeting(conn, fx.runId(), UUID.randomUUID(), committee, t,
                    TreasuryService.sha256Hex("auditor-appointment"), "External audit", fx.ned1ActorId(), corr);
            new bank.risk.RiskAndGovernanceService(access, treasury).appointExternalAuditor(conn,
                    new bank.risk.RiskModels.RiskContext(fx.runId(), fx.ned1ActorId(), corr, "ORG-1", t),
                    fx.extAud1PersonId(), fx.bankCompanyId(), committee, "SYN-REPORTING",
                    I1TestSupport.DAY_1, I1TestSupport.DAY_1.plusYears(1), meeting);
            SupervisoryInspectionView inspEa = reporting.inspectAndRetestSnapshot(conn, ea1Ctx, published.id(), "EXTERNAL_AUDITOR");
            assertEquals("PASSED", inspSup.outcome());
            assertEquals("PASSED", inspEa.outcome());
            conn.commit();

            // Frozen cutoff invariance: roll period D1 -> D2, post next-day journal on D2, verify snapV1 & recomputation at D1/cutoff unchanged!
            Instant day2T = I1TestSupport.DAY_Q2_END.atTime(9, 0).toInstant(java.time.ZoneOffset.UTC);
            var rolled = PeriodService.rollDate(conn, fx.runId(), fx.periodId(), I1TestSupport.DAY_Q2_END,
                    cutoff, fx.systemActorId(), corr);
            UUID d2CapEv = LedgerService.createEvidence(conn, fx.runId(), "CAPITAL_RESOLUTION", "DAY2-CAP",
                    1, TreasuryService.sha256Hex("day2-cap"), "TREASURY", fx.systemActorId(), corr);
            LedgerService.post(conn, new PostingRequest(
                    fx.runId(), "i1:rep:d2cap", JournalKind.ORDINARY, "J01", rolled.nextOpenPeriod().id(),
                    null, null, I1TestSupport.DAY_Q2_END, day2T, "J01:D2", "EGP", fx.systemActorId(), corr,
                    List.of(
                            PostingLine.forGl("1100", Book.CONV, fx.branchA(), Side.D, 25_000L, LineDetailRef.evidence(d2CapEv)),
                            PostingLine.forGl("3010", Book.CONV, fx.branchA(), Side.C, 25_000L, LineDetailRef.evidence(d2CapEv))
                    )));

            ComputedBookSummary frozenCheck = StatementVerifier.recomputeFromLedgerLines(
                    conn, fx.runId(), "CONSOLIDATED", I1TestSupport.DAY_1, cutoff);
            assertEquals(165_000L, frozenCheck.totalAssets());
            assertEquals(146_000L, frozenCheck.comprehensiveEquity());

            // Snapshot & statement immutability check at DB layer (SQLSTATE 55000)
            SQLException snapMutEx = assertThrows(SQLException.class, () -> {
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE reporting.snapshot SET published = false WHERE run = ? AND id = ?")) {
                    ps.setObject(1, fx.runId());
                    ps.setObject(2, published.id());
                    ps.executeUpdate();
                }
            });
            assertEquals("55000", snapMutEx.getSQLState());
            conn.rollback();
        }
    }

    @Test
    void interruptedQuarterAndYearCloseResumeAtDurableCheckpoints() throws Exception {
        String phase = System.getenv("BANK_I1_PHASE");
        boolean standalone = phase == null || phase.isBlank();
        Properties runs = new Properties();
        if (standalone || "prepare".equals(phase)) {
            for (String kind : List.of("QUARTER_CLOSE", "YEAR_CLOSE")) {
                runs.setProperty(kind, seedAndCloseRun(kind, null).toString());
                String stop = kind.equals("YEAR_CLOSE") ? "INCOME_CLOSED_CONV" : "PRE_CLOSE_SNAPSHOTTED";
                runs.setProperty(kind + "_paused", seedAndCloseRun(kind, stop).toString());
            }
            if (!standalone) {
                try (OutputStream out = Files.newOutputStream(Path.of(System.getenv("BANK_I1_STATE")))) {
                    runs.store(out, "I1 recovery run IDs");
                }
                return;
            }
        } else if ("verify".equals(phase)) {
            try (InputStream in = Files.newInputStream(Path.of(System.getenv("BANK_I1_STATE")))) {
                runs.load(in);
            }
        } else {
            throw new IllegalArgumentException("Unknown BANK_I1_PHASE: " + phase);
        }
        var results = new java.util.LinkedHashMap<String, Object>();
        for (String kind : List.of("QUARTER_CLOSE", "YEAR_CLOSE")) {
            results.put(kind, resumeAndAssertParity(kind, UUID.fromString(runs.getProperty(kind)),
                    UUID.fromString(runs.getProperty(kind + "_paused"))));
        }
        if (!standalone) {
            new com.fasterxml.jackson.databind.ObjectMapper().writerWithDefaultPrettyPrinter()
                    .writeValue(Path.of(System.getenv("EVIDENCE"), "report.json").toFile(), results);
        }
    }

    private UUID seedAndCloseRun(String kind, String stopAfterStage) throws Exception {
        var date = kind.equals("YEAR_CLOSE") ? I1TestSupport.DAY_YEAR_END : I1TestSupport.DAY_Q2_END;
        AccessService access = new AccessService();
        TreasuryService treasury = new TreasuryService(access);
        FinancialReportingService reporting = new FinancialReportingService(access);
        QuarterAndYearCloseService closeService = new QuarterAndYearCloseService(access, reporting);
        ExposureControlService exposure = new ExposureControlService(access);
        ConventionalCreditService credit = new ConventionalCreditService(access, exposure);
        CollectionsService collections = new CollectionsService(access);

        try (Connection conn = I1TestSupport.openConnection()) {
            I1RunFixture fx = I1TestSupport.seedBaseRun(conn, access, date);
            UUID corr = UUID.randomUUID();
            Instant t = date.atTime(9, 0).toInstant(java.time.ZoneOffset.UTC);
            Instant cutoff = date.atTime(17, 0).toInstant(java.time.ZoneOffset.UTC);

            TreasuryContext tdCtx = new TreasuryContext(fx.runId(), fx.treasuryDealerActorId(), corr, "ORG-1", t);
            ProductContext finProdCtx = new ProductContext(fx.runId(), fx.financeMakerActorId(), corr, "ORG-1", t);
            ReportingContext ctrlCtx = new ReportingContext(fx.runId(), fx.controllerCheckerActorId(), corr, "ORG-1", cutoff);

            // Seed dual-book capital + CONV loan + multi-detail 5030 impairment (tests 1:1 LATERAL query!) + fee income + ISL fee
            treasury.recordCapitalContribution(conn, tdCtx, fx.bankCompanyId(), fx.branchA(), Book.CONV, "3010", "YC-CAP-C", 50_000L);
            treasury.recordCapitalContribution(conn, tdCtx, fx.bankCompanyId(), fx.branchA(), Book.ISL, "3010", "YC-CAP-I", 30_000L);
            ContractView loan = credit.originateLoan(conn, finProdCtx, "CR01", "YC-LOAN-1", fx.tplCr01(),
                    fx.convCustomerAccountId(), fx.customerPersonId(), null, null, 20_000L, new BigDecimal("0.100000"),
                    date, 4, false, null);
            collections.adjustAllowance(conn, finProdCtx, loan.id(), "YC-ALLOW-5K", 5_000L, "YC-MODEL-1");

            UUID convFeeEv = LedgerService.createEvidence(conn, fx.runId(), "FEE_SCHEDULE", "YC-FEE-C", 1,
                    TreasuryService.sha256Hex("yc-fee-c"), "REPORTING", fx.systemActorId(), corr);
            UUID islFeeEv = LedgerService.createEvidence(conn, fx.runId(), "FEE_SCHEDULE", "YC-FEE-I", 1,
                    TreasuryService.sha256Hex("yc-fee-i"), "REPORTING", fx.systemActorId(), corr);
            LedgerService.post(conn, new PostingRequest(
                    fx.runId(), "i1:yc:fee:conv", JournalKind.ORDINARY, "J11", fx.periodId(), null, null,
                    date, t, "FEE:CONV", "EGP", fx.systemActorId(), corr,
                    List.of(
                            PostingLine.forGl("1100", Book.CONV, fx.branchA(), Side.D, 12_000L, LineDetailRef.evidence(convFeeEv)),
                            PostingLine.forGl("4040", Book.CONV, fx.branchA(), Side.C, 12_000L, LineDetailRef.evidence(convFeeEv))
                    )));
            LedgerService.post(conn, new PostingRequest(
                    fx.runId(), "i1:yc:fee:isl", JournalKind.ORDINARY, "J11", fx.periodId(), null, null,
                    date, t, "FEE:ISL", "EGP", fx.systemActorId(), corr,
                    List.of(
                            PostingLine.forGl("1100", Book.ISL, fx.branchA(), Side.D, 3_000L, LineDetailRef.evidence(islFeeEv)),
                            PostingLine.forGl("4040", Book.ISL, fx.branchA(), Side.C, 3_000L, LineDetailRef.evidence(islFeeEv))
                    )));

            // Verify pre-close equity = (50k + 12k - 5k) + (30k + 3k) = 57k + 33k = 90,000
            ComputedBookSummary preCheck = StatementVerifier.recomputeFromLedgerLines(
                    conn, fx.runId(), "CONSOLIDATED", date, cutoff);
            assertEquals(90_000L, preCheck.comprehensiveEquity());

            CloseCycleJobView job = closeService.runOrResumeCloseCycle(
                    conn, ctrlCtx, fx.periodId(), fx.branchA(), kind, cutoff,
                    stopAfterStage);
            assertEquals(stopAfterStage != null ? stopAfterStage : "COMPLETED", job.state());
            conn.commit();
            return fx.runId();
        }
    }

    private Object resumeAndAssertParity(String kind, UUID uninterruptedRun, UUID interruptedRun) throws Exception {
        boolean annual = kind.equals("YEAR_CLOSE");
        var date = annual ? I1TestSupport.DAY_YEAR_END : I1TestSupport.DAY_Q2_END;
        AccessService access = new AccessService();
        FinancialReportingService reporting = new FinancialReportingService(access);
        QuarterAndYearCloseService closeService = new QuarterAndYearCloseService(access, reporting);

        try (Connection conn = I1TestSupport.openConnection()) {
            PeriodRecord intPeriod = PeriodService.getPeriodByDate(conn, interruptedRun, date).orElseThrow();
            UUID controllerActor = findControllerActor(conn, interruptedRun);
            UUID branchA = findBranchA(conn, interruptedRun);
            Instant cutoff = date.atTime(17, 0).toInstant(java.time.ZoneOffset.UTC);
            ReportingContext ctrlCtx = new ReportingContext(interruptedRun, controllerActor, UUID.randomUUID(), "ORG-1", cutoff);

            assertEquals(ReportingErrorCode.CUTOFF_MISMATCH, assertThrows(ReportingException.class, () ->
                    closeService.runOrResumeCloseCycle(conn, ctrlCtx, intPeriod.id(), branchA, kind,
                            cutoff.plusSeconds(1), null)).code());
            assertEquals(ReportingErrorCode.INVALID_INPUT, assertThrows(ReportingException.class, () ->
                    closeService.runOrResumeCloseCycle(conn, ctrlCtx, intPeriod.id(), UUID.randomUUID(), kind,
                            cutoff, null)).code());
            CloseCycleJobView resumed = closeService.runOrResumeCloseCycle(
                    conn, ctrlCtx, intPeriod.id(), branchA, kind, cutoff, null);
            assertEquals("COMPLETED", resumed.state());

            // Calling resume again after COMPLETED is a strict no-op without duplicating J13!
            CloseCycleJobView replay = closeService.runOrResumeCloseCycle(
                    conn, ctrlCtx, intPeriod.id(), branchA, kind, cutoff, null);
            assertEquals("COMPLETED", replay.state());
            assertEquals(resumed.postCloseSnapshotId(), replay.postCloseSnapshotId());
            conn.commit();

            // Verify period is SEALED, J13 posted exactly once per book, pre-close snapshot preserved, and equity unchanged at 90,000!
            assertEquals(PeriodState.SEALED, PeriodService.getPeriod(conn, interruptedRun, intPeriod.id()).orElseThrow().state());
            assertEquals(annual ? 2 : 0, countYearCloseJournals(conn, interruptedRun)); // 1 CONV + 1 ISL
            assertEquals(annual ? 2 : 0, countYearCloseJournals(conn, uninterruptedRun));

            ComputedBookSummary intPost = StatementVerifier.recomputeFromLedgerLines(
                    conn, interruptedRun, "CONSOLIDATED", date, cutoff);
            ComputedBookSummary unPost = StatementVerifier.recomputeFromLedgerLines(
                    conn, uninterruptedRun, "CONSOLIDATED", date, cutoff);

            assertEquals(90_000L, intPost.comprehensiveEquity());
            assertEquals(annual ? 0L : 10_000L, intPost.netIncome());
            assertEquals(annual ? 90_000L : 80_000L, intPost.statedEquity());
            assertEquals(unPost.totalAssets(), intPost.totalAssets());
            assertEquals(unPost.totalLiabilities(), intPost.totalLiabilities());
            assertEquals(unPost.statedEquity(), intPost.statedEquity());
            assertEquals(unPost.comprehensiveEquity(), intPost.comprehensiveEquity());

            // Both PRE_YEAR_CLOSE and POST_YEAR_CLOSE snapshots coexist and POST links -> PRE
            ReportingSnapshotView postSnap = reporting.requireSnapshot(conn, interruptedRun, resumed.postCloseSnapshotId(), UUID.randomUUID());
            ReportingSnapshotView preSnap = reporting.requireSnapshot(conn, interruptedRun, resumed.preCloseSnapshotId(), UUID.randomUUID());
            assertEquals(annual ? SnapshotPhase.PRE_YEAR_CLOSE : SnapshotPhase.PRE_QUARTER_CLOSE, preSnap.phase());
            assertEquals(annual ? SnapshotPhase.POST_YEAR_CLOSE : SnapshotPhase.POST_QUARTER_CLOSE, postSnap.phase());
            assertEquals(preSnap.id(), postSnap.priorSnapshotId());
            return java.util.Map.of("run", interruptedRun, "controlRun", uninterruptedRun,
                    "state", resumed.state(), "journalCount", countYearCloseJournals(conn, interruptedRun),
                    "equityPiastres", Long.toString(intPost.comprehensiveEquity()),
                    "incomePiastres", Long.toString(intPost.netIncome()),
                    "preSnapshot", preSnap.id(), "postSnapshot", postSnap.id());
        }
    }

    private static UUID findControllerActor(Connection conn, UUID runId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id FROM organization.actor WHERE run = ? AND subject = ?")) {
            ps.setObject(1, runId);
            ps.setString(2, "oidc:ctrl:" + runId);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                return rs.getObject(1, UUID.class);
            }
        }
    }

    private static UUID findBranchA(Connection conn, UUID runId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id FROM organization.branch WHERE run = ? AND code = 'BR-I1-A'")) {
            ps.setObject(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                return rs.getObject(1, UUID.class);
            }
        }
    }

    private static int countYearCloseJournals(Connection conn, UUID runId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT COUNT(*) FROM ledger.journal WHERE run = ? AND kind = 'YEAR_CLOSE'")) {
            ps.setObject(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }
}
