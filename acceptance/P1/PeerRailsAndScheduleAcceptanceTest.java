package bank.payments.rails;

import static org.junit.jupiter.api.Assertions.*;

import bank.access.AccessService;
import bank.accounting.Book;
import bank.accounting.PeriodRecord;
import bank.accounting.PeriodService;
import bank.accounting.PositionService;
import bank.accounting.Side;
import bank.payments.cases.EgyptianCalendar;
import bank.payments.rails.P1TestSupport.P1Fixture;
import bank.payments.rails.RailsModels.PaymentRail;
import bank.payments.rails.RailsModels.PeerReconciliationReport;
import bank.payments.rails.RailsModels.PeerStatementLineInput;
import bank.payments.rails.RailsModels.RailDirection;
import bank.payments.rails.RailsModels.RailsContext;
import bank.payments.rails.RailsModels.ScheduleCadence;
import bank.payments.rails.RailsModels.ScheduleOccurrenceView;
import bank.payments.rails.RailsModels.ScheduleView;
import bank.payments.rails.RailsModels.SettlementAttemptView;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * P1 Acceptance Tests: PY02 Peer Clearing & Settlement (J04), Late Confirmation Across Close,
 * Provisional Credit Blocking, Pre-Final Rejection, Settled Returns, Independent Peer Store
 * Reconciliation, and PY03 Scheduled Payments & Bills.
 */
public final class PeerRailsAndScheduleAcceptanceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void incomingProvisional300BlocksSpendSurvivesCloseAndConfirmsLateOnce() throws Exception {
        AccessService access = P1TestSupport.newAccessService();
        PeerRailService rails = new PeerRailService(access);

        try (Connection conn = P1TestSupport.openConnection()) {
            P1Fixture fx = P1TestSupport.seedBaseRun(conn, access);
            RailsContext day1Ctx = new RailsContext(fx.runId(), fx.opsActorId(), UUID.randomUUID(),
                    "req-in-1", "ORG-1", P1TestSupport.DAY_1_MORNING.plusSeconds(300));

            // Accept incoming 300 EGP (30,000 piastres) provisionally (1110 -> 2130)
            SettlementAttemptView pending = rails.acceptIncoming(conn, day1Ctx, fx.convAccountId(),
                    PaymentRail.INSTANT, "SIM-IPN", "PEER-EG-01", "EXT-IN-300", 30_000L,
                    P1TestSupport.DAY_1, null, null);
            assertEquals("PENDING", pending.state());
            assertEquals(P1TestSupport.DAY_1, pending.valueDate());

            // Customer availability MUST stay 1,000 EGP (100,000); provisional 300 CANNOT be spent!
            assertEquals(100_000L, PositionService.getPosition(conn, fx.runId(), fx.convAccountId()).orElseThrow().available());
            assertEquals(30_000L, PeerRailService.glBalance(conn, fx.runId(), Book.CONV, "1110", Side.D, P1TestSupport.DAY_1));
            assertEquals(30_000L, PeerRailService.glBalance(conn, fx.runId(), Book.CONV, "2130", Side.C, P1TestSupport.DAY_1));

            RailsException spendProvisional = assertThrows(RailsException.class,
                    () -> rails.submitOutgoing(conn, day1Ctx, fx.convAccountId(), PaymentRail.INSTANT,
                            "SIM-IPN", "PEER-EG-01", "EXT-SPEND-PROV", 120_000L, null, null));
            assertEquals(RailsErrorCode.INSUFFICIENT_FUNDS, spendProvisional.code());

            // Roll Day 1 -> Day 2 and seal Day 1 while incoming 300 is still pending across close!
            LocalDate day2 = P1TestSupport.DAY_1.plusDays(1); // Monday 2026-05-04
            Instant day2Morning = Instant.parse("2026-05-04T08:00:00Z");
            PeriodRecord.RollResult openDay2 = PeriodService.rollDate(conn, fx.runId(), fx.periodId(), day2,
                    day2Morning, fx.systemActorId(), UUID.randomUUID());
            PeriodService.closeAndSealPeriod(conn, fx.runId(), fx.periodId(), List.of(Book.CONV, Book.ISL), day2Morning,
                    fx.systemActorId(), UUID.randomUUID());

            // Day 1 sealed balances keep 1110=30,000 and 2130=30,000, availability still 100,000
            assertEquals(30_000L, PeerRailService.glBalance(conn, fx.runId(), Book.CONV, "1110", Side.D, P1TestSupport.DAY_1));
            assertEquals(30_000L, PeerRailService.glBalance(conn, fx.runId(), Book.CONV, "2130", Side.C, P1TestSupport.DAY_1));
            assertEquals(100_000L, PositionService.getPosition(conn, fx.runId(), fx.convAccountId()).orElseThrow().available());

            // Late confirmation arrives in Day 2: preserves Day 1 value_date, Day 2 settlement_date & actual Day 2 posted!
            RailsContext day2Ctx = new RailsContext(fx.runId(), fx.opsActorId(), UUID.randomUUID(),
                    "req-in-confirm", "ORG-1", day2Morning.plusSeconds(600));
            SettlementAttemptView settled = rails.confirmIncoming(conn, day2Ctx, pending.id(),
                    "PEER-CONF-300", day2, null);
            assertEquals("SETTLED", settled.state());
            assertEquals(P1TestSupport.DAY_1, settled.valueDate(), "Original value_date must be preserved");
            assertEquals(day2, settled.settlementDate());
            assertEquals(day2Morning.plusSeconds(600), settled.confirmedAt());

            // Clearing accounts 1110 & 2130 return to zero; customer balance increases by 300 once (130,000)
            assertEquals(0L, PeerRailService.glBalance(conn, fx.runId(), Book.CONV, "1110", Side.D, day2));
            assertEquals(0L, PeerRailService.glBalance(conn, fx.runId(), Book.CONV, "2130", Side.C, day2));
            assertEquals(130_000L, PositionService.getPosition(conn, fx.runId(), fx.convAccountId()).orElseThrow().booked());

            // Repeated confirmation posts ZERO additional effect
            SettlementAttemptView replay = rails.confirmIncoming(conn, day2Ctx, pending.id(),
                    "PEER-CONF-300", day2, null);
            assertEquals(settled.releaseJournalId(), replay.releaseJournalId());
            assertEquals(130_000L, PositionService.getPosition(conn, fx.runId(), fx.convAccountId()).orElseThrow().booked());

            // Settled return starts a NEW opposite payment linked to parent; cumulative returns capped at settled amount!
            SettlementAttemptView ret1 = rails.initiateSettledReturn(conn, day2Ctx, settled.id(), "EXT-RET-200", 20_000L);
            assertEquals(RailDirection.OUTGOING, ret1.direction());
            assertEquals("ACCEPTED", ret1.state());
            // Adversarial: second return of 15,000 would bring cumulative returns to 35,000 > 30,000 -> REJECTED!
            RailsException overReturn = assertThrows(RailsException.class,
                    () -> rails.initiateSettledReturn(conn, day2Ctx, settled.id(), "EXT-RET-OVER", 15_000L));
            assertEquals(RailsErrorCode.REFUND_EXCEEDS_CAPTURED, overReturn.code());
            // Remaining 10,000 succeeds and settles cleanly
            SettlementAttemptView ret2 = rails.initiateSettledReturn(conn, day2Ctx, settled.id(), "EXT-RET-100", 10_000L);
            rails.settleOutgoing(conn, day2Ctx, ret1.id(), "PEER-RET-200", day2, null);
            SettlementAttemptView ret2Settled = rails.settleOutgoing(conn, day2Ctx, ret2.id(), "PEER-RET-100", day2, null);
            assertEquals("SETTLED", ret2Settled.state());
            assertEquals(100_000L, PositionService.getPosition(conn, fx.runId(), fx.convAccountId()).orElseThrow().booked());
            assertEquals(0L, PeerRailService.glBalance(conn, fx.runId(), Book.CONV, "2100", Side.C, day2));
            assertNotNull(openDay2);

            assertTrue(PositionService.verifyPositions(conn, fx.runId()).isClean());
            conn.commit();
        }
    }

    @Test
    void freshRunPreFinalRejectionReturnsBothClearingBalancesToZero() throws Exception {
        AccessService access = P1TestSupport.newAccessService();
        PeerRailService rails = new PeerRailService(access);

        try (Connection conn = P1TestSupport.openConnection()) {
            P1Fixture fx = P1TestSupport.seedBaseRun(conn, access);
            RailsContext ctx = new RailsContext(fx.runId(), fx.opsActorId(), UUID.randomUUID(),
                    "req-rej-1", "ORG-1", P1TestSupport.DAY_1_MORNING.plusSeconds(300));

            SettlementAttemptView pending = rails.acceptIncoming(conn, ctx, fx.convAccountId(),
                    PaymentRail.BATCH, "SIM-ACH", "PEER-EG-02", "EXT-IN-REJ-300", 30_000L,
                    P1TestSupport.DAY_1, null, null);
            assertEquals(30_000L, PeerRailService.glBalance(conn, fx.runId(), Book.CONV, "1110", Side.D, null));
            assertEquals(30_000L, PeerRailService.glBalance(conn, fx.runId(), Book.CONV, "2130", Side.C, null));

            // Definitive pre-final rejection reverses 2130 -> 1110
            SettlementAttemptView rejected = rails.rejectIncomingPreFinal(conn, ctx, pending.id(), "PEER_INSUFFICIENT_COVER");
            assertEquals("REJECTED", rejected.state());
            assertEquals(0L, PeerRailService.glBalance(conn, fx.runId(), Book.CONV, "1110", Side.D, null));
            assertEquals(0L, PeerRailService.glBalance(conn, fx.runId(), Book.CONV, "2130", Side.C, null));
            assertEquals(100_000L, PositionService.getPosition(conn, fx.runId(), fx.convAccountId()).orElseThrow().booked());

            // Cannot confirm after rejection
            RailsException afterRej = assertThrows(RailsException.class,
                    () -> rails.confirmIncoming(conn, ctx, pending.id(), "LATE-REF", P1TestSupport.DAY_1, null));
            assertEquals(RailsErrorCode.INVALID_STATE, afterRej.code());

            conn.commit();
        }
    }

    @Test
    void railCutoffAndIndependentGoPeerLedgerReconciliation() throws Exception {
        AccessService access = P1TestSupport.newAccessService();
        PeerRailService rails = new PeerRailService(access);

        try (Connection conn = P1TestSupport.openConnection()) {
            P1Fixture fx = P1TestSupport.seedBaseRun(conn, access);
            // Configure GROSS cutoff at 14:00 Cairo and a holiday on Monday 2026-05-04
            RailsContext cfgCtx = new RailsContext(fx.runId(), fx.opsActorId(), UUID.randomUUID(),
                    "req-cfg", "ORG-1", P1TestSupport.DAY_1_MORNING);
            rails.configureCutoff(conn, cfgCtx, PaymentRail.GROSS, LocalTime.of(14, 0));
            EgyptianCalendar.addHoliday(conn, fx.runId(), LocalDate.of(2026, 5, 4),
                    "Sham El-Nessim (Simulated)", "شم النسيم (محاكاة)", fx.systemActorId(), UUID.randomUUID());

            // Submit after 14:00 Cairo (13:00 UTC = 16:00 Cairo DST / 15:00 Cairo standard) -> skips holiday 2026-05-04 -> value_date 2026-05-05!
            RailsContext afterCutoffCtx = new RailsContext(fx.runId(), fx.opsActorId(), UUID.randomUUID(),
                    "req-out-gross", "ORG-1", Instant.parse("2026-05-03T13:30:00Z"));
            SettlementAttemptView out1 = rails.submitOutgoing(conn, afterCutoffCtx, fx.convAccountId(),
                    PaymentRail.GROSS, "SIM-RTGS", "PEER-EG-01", "EXT-RTGS-001", 40_000L, null, null);
            assertEquals(LocalDate.of(2026, 5, 5), out1.valueDate(),
                    "Post-cutoff submission must roll past Egyptian holiday to next working day");
            rails.settleOutgoing(conn, afterCutoffCtx, out1.id(), "PR-RTGS-001", P1TestSupport.DAY_1, null);

            // Build independent external synthetic statement using Go peers/cmd/peerledger CLI
            Path peerDir = Files.createTempDirectory("p1-peer-ledger-");
            runPeerCli("record",
                    "-dir", peerDir.toString(),
                    "-run", fx.runId().toString(),
                    "-peer", "PEER-EG-01",
                    "-adapter", "SIM-RTGS",
                    "-settlement-ref", "STMT-RTGS-D1",
                    "-line-no", "1",
                    "-external-ref", "EXT-RTGS-001",
                    "-peer-ref", "PR-RTGS-001",
                    "-book", "CONV",
                    "-amount", "40000",
                    "-direction", "OUTGOING",
                    "-cutoff", "2026-05-03",
                    "-settlement-date", "2026-05-03");
            // Second unmatched external line to verify unmatched preservation
            runPeerCli("record",
                    "-dir", peerDir.toString(),
                    "-run", fx.runId().toString(),
                    "-peer", "PEER-EG-01",
                    "-adapter", "SIM-RTGS",
                    "-settlement-ref", "STMT-RTGS-D1",
                    "-line-no", "2",
                    "-external-ref", "EXT-RTGS-UNMATCHED",
                    "-peer-ref", "PR-RTGS-999",
                    "-book", "CONV",
                    "-amount", "12500",
                    "-direction", "INCOMING",
                    "-cutoff", "2026-05-03",
                    "-settlement-date", "2026-05-03");

            String stmtJson = runPeerCli("export",
                    "-dir", peerDir.toString(),
                    "-run", fx.runId().toString(),
                    "-peer", "PEER-EG-01",
                    "-adapter", "SIM-RTGS",
                    "-statement-ref", "STMT-RTGS-D1",
                    "-book", "CONV",
                    "-cutoff", "2026-05-03");
            JsonNode stmtNode = MAPPER.readTree(stmtJson);
            String stmtDigest = stmtNode.get("statementDigest").asText();
            assertTrue(stmtNode.get("simulationBanner").asText().contains("SIMULATION ONLY"));

            // Verify content-addressed artifact integrity via CLI
            String verifyJson = runPeerCli("verify", "-dir", peerDir.toString(), "-digest", stmtDigest);
            assertTrue(MAPPER.readTree(verifyJson).get("verified").asBoolean());

            List<PeerStatementLineInput> inputs = new ArrayList<>();
            for (JsonNode line : stmtNode.get("lines")) {
                inputs.add(new PeerStatementLineInput(
                        line.get("seq").asInt(),
                        line.get("externalRef").asText(),
                        line.get("peerRef").asText(),
                        Book.valueOf(line.get("book").asText()),
                        line.get("currency").asText(),
                        line.get("amountPiastres").asLong(),
                        RailDirection.valueOf(line.get("direction").asText())));
            }

            // Also settle a second bank-side payment NOT present in peer statement -> must appear in missingFromPeerStatementRefs!
            SettlementAttemptView outMissing = rails.submitOutgoing(conn, afterCutoffCtx, fx.convAccountId(),
                    PaymentRail.GROSS, "SIM-RTGS", "PEER-EG-01", "EXT-RTGS-MISSING-FROM-PEER", 5_000L, null, null);
            rails.settleOutgoing(conn, afterCutoffCtx, outMissing.id(), "PR-RTGS-MISS", P1TestSupport.DAY_1, null);

            PeerReconciliationReport report = rails.ingestPeerStatementAndReconcile(
                    conn, afterCutoffCtx, "SIM-RTGS", "PEER-EG-01", "STMT-RTGS-D1",
                    Book.CONV, P1TestSupport.DAY_1, stmtDigest, inputs);
            assertEquals(2, report.totalLines());
            assertEquals(1, report.matchedCount());
            assertEquals(1, report.unmatchedCount());
            assertEquals(List.of("EXT-RTGS-UNMATCHED"), report.unmatchedExternalRefs());
            assertEquals(List.of("EXT-RTGS-MISSING-FROM-PEER"), report.missingFromPeerStatementRefs());
            assertEquals(45_000L, report.bankSettledOutgoingPiastres());
            assertEquals(40_000L, report.peerStatementOutgoingPiastres());
            assertEquals(0L, report.peerOpenClearing2100Piastres());
            assertEquals(855_000L, report.bookGl1100BalancePiastres(),
                    "1,000,000 cap - 200,000 vault + 100,000 deposit - 40,000 - 5,000 = 855,000");

            // Adversarial: re-ingesting same (statementRef, seq) with tampered amount must fail KEY_REUSED!
            List<PeerStatementLineInput> tampered = List.of(
                    new PeerStatementLineInput(1, "EXT-RTGS-001", "PR-RTGS-001", Book.CONV, "EGP", 99_999L, RailDirection.OUTGOING));
            RailsException tamperedEx = assertThrows(RailsException.class,
                    () -> rails.ingestPeerStatementAndReconcile(conn, afterCutoffCtx, "SIM-RTGS", "PEER-EG-01",
                            "STMT-RTGS-D1", Book.CONV, P1TestSupport.DAY_1, stmtDigest, tampered));
            assertEquals(RailsErrorCode.KEY_REUSED, tamperedEx.code());

            conn.commit();
        }
    }

    @Test
    void scheduledBillsUniqueOccurrenceAndCancelFutureWithoutUndoingSettledBill() throws Exception {
        AccessService access = P1TestSupport.newAccessService();
        PeerRailService rails = new PeerRailService(access);
        ScheduledPaymentService schedules = new ScheduledPaymentService(access, rails);

        try (Connection conn = P1TestSupport.openConnection()) {
            P1Fixture fx = P1TestSupport.seedBaseRun(conn, access);
            RailsContext ctx = new RailsContext(fx.runId(), fx.opsActorId(), UUID.randomUUID(),
                    "req-sched-1", "ORG-1", P1TestSupport.DAY_1_MORNING.plusSeconds(500));

            ScheduleView bill = schedules.createExternalBillSchedule(conn, ctx, "BILL-ELEC-01",
                    fx.convAccountId(), "EG-ELEC", "METER-991", "PEER-BILL-01",
                    PaymentRail.BATCH, 15_000L, ScheduleCadence.MONTHLY,
                    P1TestSupport.DAY_1, P1TestSupport.DAY_1.plusMonths(6));
            assertEquals("ACTIVE", bill.status());

            // Execute first occurrence (May 3)
            ScheduleOccurrenceView occ1 = schedules.executeOccurrence(conn, ctx, bill.id(), P1TestSupport.DAY_1, "SIM-BILL");
            assertFalse(occ1.idempotentReplay());
            assertEquals("POSTED", occ1.state());
            assertEquals(85_000L, PositionService.getPosition(conn, fx.runId(), fx.convAccountId()).orElseThrow().booked());

            // Replay same schedule date -> unique occurrence, zero duplicate debit
            ScheduleOccurrenceView occ1Replay = schedules.executeOccurrence(conn, ctx, bill.id(), P1TestSupport.DAY_1, "SIM-BILL");
            assertTrue(occ1Replay.idempotentReplay());
            assertEquals(occ1.journalId(), occ1Replay.journalId());
            assertEquals(85_000L, PositionService.getPosition(conn, fx.runId(), fx.convAccountId()).orElseThrow().booked());

            // Cancel schedule + future June 3 occurrence -> must NOT undo May 3 posted bill!
            LocalDate juneDate = P1TestSupport.DAY_1.plusMonths(1);
            ScheduleView cancelled = schedules.cancelSchedule(conn, ctx, bill.id(), List.of(juneDate));
            assertEquals("CANCELLED", cancelled.status());

            // May 3 occurrence remains POSTED and balance remains 85,000
            assertEquals("POSTED", schedules.findOccurrence(conn, fx.runId(), bill.id(), P1TestSupport.DAY_1).orElseThrow().state());
            assertEquals(85_000L, PositionService.getPosition(conn, fx.runId(), fx.convAccountId()).orElseThrow().booked());

            // Executing future June 3 or July 3 occurrence fails
            RailsException blockedFuture = assertThrows(RailsException.class,
                    () -> schedules.executeOccurrence(conn, ctx, bill.id(), juneDate, "SIM-BILL"));
            assertEquals(RailsErrorCode.INVALID_STATE, blockedFuture.code());

            // Adversarial PY03 cadence check: off-cadence date on MONTHLY schedule rejected!
            ScheduleView monthly2 = schedules.createExternalBillSchedule(conn, ctx, "BILL-WATER-01",
                    fx.convAccountId(), "EG-WATER", "MTR-2", "PEER-BILL-01",
                    PaymentRail.BATCH, 5_000L, ScheduleCadence.MONTHLY,
                    P1TestSupport.DAY_1, P1TestSupport.DAY_1.plusMonths(3));
            RailsException offCadence = assertThrows(RailsException.class,
                    () -> schedules.executeOccurrence(conn, ctx, monthly2.id(), P1TestSupport.DAY_1.plusDays(4), "SIM-BILL"));
            assertEquals(RailsErrorCode.INVALID_INPUT, offCadence.code());

            // Collision-free check: second account (ISL) using identical clientScheduleId "BILL-ELEC-01" executes cleanly!
            ScheduleView islBill = schedules.createExternalBillSchedule(conn, ctx, "BILL-ELEC-01",
                    fx.islAccountId(), "EG-ELEC", "METER-ISL", "PEER-BILL-01",
                    PaymentRail.BATCH, 10_000L, ScheduleCadence.ONCE, P1TestSupport.DAY_1, P1TestSupport.DAY_1);
            ScheduleOccurrenceView islOcc = schedules.executeOccurrence(conn, ctx, islBill.id(), P1TestSupport.DAY_1, "SIM-BILL");
            assertEquals("POSTED", islOcc.state());

            conn.commit();
        }
    }

    private static String runPeerCli(String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add("go");
        cmd.add("run");
        cmd.add("./peers/cmd/peerledger");
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(false);
        Process proc = pb.start();
        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        proc.getInputStream().transferTo(stdout);
        proc.getErrorStream().transferTo(stderr);
        int code = proc.waitFor();
        if (code != 0) {
            throw new IllegalStateException("peerledger failed (exit=" + code + "): " + stderr.toString(StandardCharsets.UTF_8));
        }
        return stdout.toString(StandardCharsets.UTF_8);
    }
}
