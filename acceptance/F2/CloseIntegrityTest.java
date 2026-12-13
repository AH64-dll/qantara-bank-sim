package bank.accounting;

import java.math.BigInteger;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class CloseIntegrityTest {

    @Test
    void datedCloseAndRetryAreStableUnderConcurrentNextDayActivity() throws Exception {
        try (Connection conn = AccountingTestSupport.openConnection()) {
            AccountingTestSupport.RunContext ctx = AccountingTestSupport.createRun(conn);
            UUID day1Conv = UUID.randomUUID();
            UUID day1Overdraft = UUID.randomUUID();
            UUID day1Facility = UUID.randomUUID();
            UUID day1Isl = UUID.randomUUID();

            PositionService.createPosition(conn, ctx.run(), day1Conv, Book.CONV, 0L, null, ctx.actor(), ctx.correlation());
            PositionService.createPosition(conn, ctx.run(), day1Overdraft, Book.CONV, 50_000L, day1Facility, ctx.actor(), ctx.correlation());
            PositionService.createPosition(conn, ctx.run(), day1Isl, Book.ISL, 0L, null, ctx.actor(), ctx.correlation());
            conn.commit();

            // Day 1 deposits (CONV 100,000; overdraft account 10,000; ISL 40,000).
            AccountingTestSupport.depositCash(conn, ctx, day1Conv, 100_000L, "ci-d1-conv-dep");
            AccountingTestSupport.depositCash(conn, ctx, day1Overdraft, 10_000L, "ci-d1-od-dep");
            LedgerService.post(conn, PostingRequest.ordinary(
                ctx.run(), "ci-d1-isl-dep", "J02:v1", ctx.period().id(), ctx.period().businessDate(),
                AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(10), "d1-isl-dep", ctx.actor(), UUID.randomUUID(),
                List.of(
                    PostingLine.forCashUnit("1020", Book.ISL, ctx.branchB(), ctx.cashB(), Side.D, 40_000L),
                    PostingLine.forAccount("2010", Book.ISL, ctx.branchB(), day1Isl, Side.C, 40_000L)
                )
            ));
            conn.commit();

            // Day 1 J07 overdraft draw of 25,000 from day1Overdraft (10,000 deposit + 15,000 GL 1220 draw).
            LedgerService.postWithOverdraftDraw(conn, PostingRequest.ordinary(
                ctx.run(), "ci-d1-od-draw", "J07:v1", ctx.period().id(), ctx.period().businessDate(),
                AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(20), "d1-od-draw", ctx.actor(), UUID.randomUUID(),
                List.of(
                    PostingLine.forAccount("2010", Book.CONV, ctx.branchA(), day1Overdraft, Side.D, 25_000L),
                    PostingLine.forAccount("2010", Book.CONV, ctx.branchA(), day1Conv, Side.C, 25_000L)
                )
            ), day1Overdraft, ctx.branchA());
            conn.commit();

            // Day 1 cross-book reciprocal transfer CONV -> ISL (20,000), left OPEN at Day 1 cutoff.
            UUID pairId = UUID.randomUUID();
            UUID xferInstr = UUID.randomUUID();
            LedgerService.createReciprocalPair(
                conn, ctx.run(), pairId, xferInstr, Book.CONV, Book.ISL, 20_000L, null, ctx.actor(), ctx.correlation()
            );
            LedgerService.post(conn, PostingRequest.ordinary(
                ctx.run(), "ci-d1-xbook-open", "J10:v1", ctx.period().id(), ctx.period().businessDate(),
                AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(30), "d1-xbook", ctx.actor(), UUID.randomUUID(),
                List.of(
                    PostingLine.forAccount("2010", Book.CONV, ctx.branchA(), day1Conv, Side.D, 20_000L),
                    PostingLine.forGl("2120", Book.CONV, ctx.branchA(), Side.C, 20_000L, LineDetailRef.pair(pairId)),
                    PostingLine.forGl("1120", Book.ISL, ctx.branchB(), Side.D, 20_000L, LineDetailRef.pair(pairId)),
                    PostingLine.forAccount("2010", Book.ISL, ctx.branchB(), day1Isl, Side.C, 20_000L)
                )
            ));
            conn.commit();

            // Roll Day 1 -> CLOSING (cutoff T+3600) and open Day 2.
            Instant cutoff = AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(3600);
            PeriodRecord.RollResult rolled = PeriodService.rollDate(
                conn, ctx.run(), ctx.period().id(), ctx.period().businessDate().plusDays(1),
                cutoff, ctx.actor(), UUID.randomUUID()
            );
            conn.commit();
            PeriodRecord day2 = rolled.nextOpenPeriod();

            // Post permitted CLOSE_ADJUSTMENT to Day 1 AFTER cutoff (T+3800): 1,500 fee on day1Conv.
            UUID feeEv = LedgerService.createEvidence(
                conn, ctx.run(), "PRICED_EVENT", "ci-d1-fee", 1,
                MoneyMath.sha256Hex("ci-d1-fee"), "close", ctx.actor(), ctx.correlation()
            );
            LedgerService.post(conn, new PostingRequest(
                ctx.run(), "ci-d1-close-adj", JournalKind.CLOSE_ADJUSTMENT, "J11:v1", ctx.period().id(), null, null,
                ctx.period().businessDate(), cutoff.plusSeconds(200), "d1-close-adj", "EGP",
                ctx.actor(), UUID.randomUUID(),
                List.of(
                    PostingLine.forAccount("2010", Book.CONV, ctx.branchA(), day1Conv, Side.D, 1_500L),
                    PostingLine.forGl("4040", Book.CONV, ctx.branchA(), Side.C, 1_500L, LineDetailRef.evidence(feeEv))
                )
            ));
            conn.commit();

            // Launch concurrent Day 2 activity: new accounts, holds/captures/releases, postings, and reciprocal settlement.
            CountDownLatch nextDayStarted = new CountDownLatch(3);
            AtomicBoolean keepRunning = new AtomicBoolean(true);
            ExecutorService pool = Executors.newFixedThreadPool(3);
            List<Future<Integer>> workers = new ArrayList<>();
            try {
                // Worker 1: create brand-new CONV & ISL accounts on Day 2 and deposit to them.
                workers.add(pool.submit(() -> {
                    int ops = 0;
                    try (Connection c = AccountingTestSupport.openConnection()) {
                        for (int i = 0; i < 12 && (ops < 3 || keepRunning.get()); i++) {
                            UUID newConv = UUID.randomUUID();
                            UUID newIsl = UUID.randomUUID();
                            PositionService.createPosition(c, ctx.run(), newConv, Book.CONV, 0L, null, ctx.actor(), UUID.randomUUID());
                            PositionService.createPosition(c, ctx.run(), newIsl, Book.ISL, 0L, null, ctx.actor(), UUID.randomUUID());
                            LedgerService.post(c, PostingRequest.ordinary(
                                ctx.run(), "ci-d2-new-acct-" + i, "J02:v1", day2.id(), day2.businessDate(),
                                cutoff.plusSeconds(500 + i), "d2-new-" + i, ctx.actor(), UUID.randomUUID(),
                                List.of(
                                    PostingLine.forCashUnit("1020", Book.CONV, ctx.branchA(), ctx.cashA(), Side.D, 5_000L),
                                    PostingLine.forAccount("2010", Book.CONV, ctx.branchA(), newConv, Side.C, 5_000L),
                                    PostingLine.forCashUnit("1020", Book.ISL, ctx.branchB(), ctx.cashB(), Side.D, 3_000L),
                                    PostingLine.forAccount("2010", Book.ISL, ctx.branchB(), newIsl, Side.C, 3_000L)
                                )
                            ));
                            c.commit();
                            ops++;
                            if (ops == 2) {
                                nextDayStarted.countDown();
                            }
                        }
                    }
                    return ops;
                }));

                // Worker 2: place, partially capture (with instruction detail), and release holds on Day 1's CONV account during Day 2.
                workers.add(pool.submit(() -> {
                    int ops = 0;
                    try (Connection c = AccountingTestSupport.openConnection()) {
                        for (int i = 0; i < 8 && (ops < 2 || keepRunning.get()); i++) {
                            UUID instrId = UUID.randomUUID();
                            HoldRecord h = HoldService.placeHold(
                                c, ctx.run(), day1Conv, instrId, 1_000L,
                                cutoff.plusSeconds(7200), ctx.actor(), UUID.randomUUID()
                            );
                            c.commit();
                            HoldService.captureHold(
                                c, ctx.run(), h.id(), 600L, true,
                                PostingRequest.ordinary(
                                    ctx.run(), "ci-d2-hold-cap-" + i, "J05:v1", day2.id(), day2.businessDate(),
                                    cutoff.plusSeconds(600 + i), "d2-cap-" + i, ctx.actor(), UUID.randomUUID(),
                                    List.of(
                                        PostingLine.forAccount("2010", Book.CONV, ctx.branchA(), day1Conv, Side.D, 600L),
                                        PostingLine.forGl("2100", Book.CONV, ctx.branchA(), Side.C, 600L, LineDetailRef.instruction(instrId))
                                    )
                                )
                            );
                            c.commit();
                            ops++;
                            if (ops == 1) {
                                nextDayStarted.countDown();
                            }
                        }
                    }
                    return ops;
                }));

                // Worker 3: settle Day 1's reciprocal pair on Day 2 (mutating reciprocal_pair.state) and post Day 2 ISL activity.
                workers.add(pool.submit(() -> {
                    int ops = 0;
                    try (Connection c = AccountingTestSupport.openConnection()) {
                        UUID settleEv = LedgerService.createEvidence(
                            c, ctx.run(), "SETTLEMENT_STATEMENT", "ci-d2-xbook-settle", 1,
                            MoneyMath.sha256Hex("ci-d2-xbook-settle"), "settlement", ctx.actor(), UUID.randomUUID()
                        );
                        LedgerService.settleReciprocalPair(c, ctx.run(), pairId, PostingRequest.ordinary(
                            ctx.run(), "ci-d2-xbook-settle", "J10:v1", day2.id(), day2.businessDate(),
                            cutoff.plusSeconds(700), "d2-xbook-settle", ctx.actor(), UUID.randomUUID(),
                            List.of(
                                PostingLine.forGl("2120", Book.CONV, ctx.branchA(), Side.D, 20_000L, LineDetailRef.pair(pairId)),
                                PostingLine.forGl("1100", Book.CONV, ctx.branchA(), Side.C, 20_000L, LineDetailRef.evidence(settleEv)),
                                PostingLine.forGl("1100", Book.ISL, ctx.branchB(), Side.D, 20_000L, LineDetailRef.evidence(settleEv)),
                                PostingLine.forGl("1120", Book.ISL, ctx.branchB(), Side.C, 20_000L, LineDetailRef.pair(pairId))
                            )
                        ));
                        c.commit();
                        ops++;
                        nextDayStarted.countDown();

                        for (int i = 0; i < 6 && keepRunning.get(); i++) {
                            LedgerService.post(c, PostingRequest.ordinary(
                                ctx.run(), "ci-d2-isl-extra-" + i, "J02:v1", day2.id(), day2.businessDate(),
                                cutoff.plusSeconds(800 + i), "d2-isl-" + i, ctx.actor(), UUID.randomUUID(),
                                List.of(
                                    PostingLine.forCashUnit("1020", Book.ISL, ctx.branchB(), ctx.cashB(), Side.D, 1_000L),
                                    PostingLine.forAccount("2010", Book.ISL, ctx.branchB(), day1Isl, Side.C, 1_000L)
                                )
                            ));
                            c.commit();
                            ops++;
                        }
                    }
                    return ops;
                }));

                assertTrue(nextDayStarted.await(15, TimeUnit.SECONDS), "Concurrent Day 2 workers must start before Day 1 close");

                // Close and seal Day 1 right in the middle of live Day 2 activity!
                PeriodRecord.CloseReport report1 = PeriodService.closeAndSealPeriod(
                    conn, ctx.run(), ctx.period().id(), List.of(Book.CONV, Book.ISL),
                    cutoff.plusSeconds(1000), ctx.actor(), UUID.randomUUID()
                );
                conn.commit();

                assertEquals(PeriodState.SEALED, report1.sealedPeriod().state());
                assertEquals(8, report1.steps().size());
                assertEquals(2, report1.trialBalances().size());

                // Allow workers to keep mutating Day 2 AFTER Day 1 seal, then finish cleanly.
                keepRunning.set(false);
                int totalDay2Ops = 0;
                for (Future<Integer> f : workers) {
                    totalDay2Ops += f.get(30, TimeUnit.SECONDS);
                }
                assertTrue(totalDay2Ops >= 5, "Expected concurrent Day 2 operations to complete");

                // Independent Day 1 expected figures (strictly excluding ALL Day 2 postings & Day 2 reciprocal settlement):
                // CONV: 1020=+110,000; 1220=+15,000; 2010=(100,000+10,000+15,000+25,000-25,000-20,000-1,500)=103,500;
                //       2120=+20,000 (OPEN on Day 1!); 4040=+1,500. Gross D=C=171,500.
                // ISL:  1020=+40,000; 1120=+20,000 (OPEN on Day 1!); 2010=+60,000. Gross D=C=60,000.
                TrialBalance convTb = report1.trialBalances().stream().filter(t -> t.book() == Book.CONV).findFirst().orElseThrow();
                TrialBalance islTb = report1.trialBalances().stream().filter(t -> t.book() == Book.ISL).findFirst().orElseThrow();
                assertTrue(convTb.isBalanced());
                assertTrue(islTb.isBalanced());
                assertEquals(BigInteger.valueOf(171_500L), convTb.grossDebits());
                assertEquals(BigInteger.valueOf(103_500L), convTb.byCode("2010").netNormalBalance());
                assertEquals(BigInteger.valueOf(15_000L), convTb.byCode("1220").netNormalBalance());
                assertEquals(BigInteger.valueOf(20_000L), convTb.byCode("2120").netNormalBalance());
                assertEquals(BigInteger.valueOf(1_500L), convTb.byCode("4040").netNormalBalance());

                assertEquals(BigInteger.valueOf(60_000L), islTb.grossDebits());
                assertEquals(BigInteger.valueOf(20_000L), islTb.byCode("1120").netNormalBalance());
                assertEquals(BigInteger.valueOf(60_000L), islTb.byCode("2010").netNormalBalance());

                // Verify close step checkpoints reflect ONLY Day 1 dated counts (2 CONV accounts, 1 ISL account),
                // NOT the extra live accounts created on Day 2.
                PeriodRecord.CloseStepRecord convPosStep = report1.steps().stream()
                    .filter(s -> s.book() == Book.CONV && PeriodService.STEP_RECONCILE_POSITIONS.equals(s.step()))
                    .findFirst().orElseThrow();
                assertEquals("dated:" + ctx.period().businessDate() + ":accounts=2:facilities=1:cash_units=1", convPosStep.checkpoint());
                PeriodRecord.CloseStepRecord islPosStep = report1.steps().stream()
                    .filter(s -> s.book() == Book.ISL && PeriodService.STEP_RECONCILE_POSITIONS.equals(s.step()))
                    .findFirst().orElseThrow();
                assertEquals("dated:" + ctx.period().businessDate() + ":accounts=1:facilities=0:cash_units=1", islPosStep.checkpoint());

                // Add one more brand-new account and active hold on Day 2 AFTER seal, then retry Day 1 close with reversed book order.
                UUID postSealNewAcct = UUID.randomUUID();
                PositionService.createPosition(conn, ctx.run(), postSealNewAcct, Book.CONV, 0L, null, ctx.actor(), UUID.randomUUID());
                HoldService.placeHold(
                    conn, ctx.run(), day1Conv, UUID.randomUUID(), 500L,
                    cutoff.plusSeconds(9000), ctx.actor(), UUID.randomUUID()
                );
                conn.commit();

                Map<String, Long> versionsBeforeRetry = closeStepVersions(conn, ctx.run(), ctx.period().id());
                PeriodRecord.CloseReport report2 = PeriodService.closeAndSealPeriod(
                    conn, ctx.run(), ctx.period().id(), List.of(Book.ISL, Book.CONV),
                    cutoff.plusSeconds(5000), ctx.actor(), UUID.randomUUID()
                );
                conn.commit();

                assertEquals(report1.consolidatedDigest(), report2.consolidatedDigest());
                assertEquals(report1.sealedPeriod().sealed(), report2.sealedPeriod().sealed());
                assertEquals(report1.sealedPeriod().version(), report2.sealedPeriod().version());
                assertEquals(versionsBeforeRetry, closeStepVersions(conn, ctx.run(), ctx.period().id()));

                // Live position verification remains separate and clean across all Day 1 + Day 2 accounts.
                RebuildReport liveCheck = PositionService.verifyPositions(conn, ctx.run());
                assertTrue(liveCheck.isClean());
                assertTrue(liveCheck.accountsChecked() > 3, "Live position verification must cover Day 2 accounts too");
            } finally {
                keepRunning.set(false);
                pool.shutdownNow();
            }
        }
    }

    @Test
    void earlierOpenOrClosingBlocksSealAndCutoffAndBackInsertGuardsHold() throws Exception {
        try (Connection conn = AccountingTestSupport.openConnection()) {
            AccountingTestSupport.RunContext ctx = AccountingTestSupport.createRun(conn);
            UUID acct = UUID.randomUUID();
            PositionService.createPosition(conn, ctx.run(), acct, Book.CONV, 0L, null, ctx.actor(), ctx.correlation());
            conn.commit();
            AccountingTestSupport.depositCash(conn, ctx, acct, 10_000L, "ci-chron-d1-dep");

            // Cutoff preceding an already-posted ordinary journal is rejected by API and DB trigger.
            Instant tooEarlyCutoff = AccountingTestSupport.DEFAULT_INSTANT.minusSeconds(1);
            AccountingException earlyCutoffApi = assertThrows(AccountingException.class, () ->
                PeriodService.rollDate(
                    conn, ctx.run(), ctx.period().id(), ctx.period().businessDate().plusDays(1),
                    tooEarlyCutoff, ctx.actor(), UUID.randomUUID()
                )
            );
            assertEquals(AccountingException.ErrorCode.INVALID_REQUEST, earlyCutoffApi.errorCode());
            conn.rollback();

            SQLException earlyCutoffDb = assertThrows(SQLException.class, () -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE ledger.period SET state = 'CLOSING', cutoff = ?, version = version + 1
                    WHERE run = ? AND id = ?
                    """)) {
                    ps.setTimestamp(1, Timestamp.from(tooEarlyCutoff));
                    ps.setObject(2, ctx.run());
                    ps.setObject(3, ctx.period().id());
                    ps.executeUpdate();
                }
            });
            assertEquals("23514", earlyCutoffDb.getSQLState());
            conn.rollback();

            // Roll Day 1 -> Day 2, then Day 2 -> Day 3 so BOTH Day 1 and Day 2 are CLOSING.
            Instant cutoff1 = AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(3600);
            PeriodRecord.RollResult r1 = PeriodService.rollDate(
                conn, ctx.run(), ctx.period().id(), ctx.period().businessDate().plusDays(1),
                cutoff1, ctx.actor(), UUID.randomUUID()
            );
            conn.commit();

            // Attempting to seal OPEN Day 2 is rejected.
            AccountingException openSealEx = assertThrows(AccountingException.class, () ->
                PeriodService.closeAndSealPeriod(
                    conn, ctx.run(), r1.nextOpenPeriod().id(), List.of(Book.CONV, Book.ISL),
                    cutoff1.plusSeconds(60), ctx.actor(), UUID.randomUUID()
                )
            );
            assertEquals(AccountingException.ErrorCode.INVALID_REQUEST, openSealEx.errorCode());
            conn.rollback();

            Instant cutoff2 = cutoff1.plusSeconds(86400);
            PeriodRecord.RollResult r2 = PeriodService.rollDate(
                conn, ctx.run(), r1.nextOpenPeriod().id(), r1.nextOpenPeriod().businessDate().plusDays(1),
                cutoff2, ctx.actor(), UUID.randomUUID()
            );
            conn.commit();
            UUID day2Id = r2.closingPeriod().id();

            // Attempting to seal Day 2 while earlier Day 1 is CLOSING must fail in API.
            AccountingException earlierClosingApi = assertThrows(AccountingException.class, () ->
                PeriodService.closeAndSealPeriod(
                    conn, ctx.run(), day2Id, List.of(Book.CONV, Book.ISL),
                    cutoff2.plusSeconds(60), ctx.actor(), UUID.randomUUID()
                )
            );
            assertEquals(AccountingException.ErrorCode.INVALID_REQUEST, earlierClosingApi.errorCode());
            conn.rollback();
            assertEquals(PeriodState.CLOSING, PeriodService.getPeriod(conn, ctx.run(), day2Id).orElseThrow().state());

            // Direct SQL seal of Day 2 while Day 1 is CLOSING must also fail in DB trigger even with completed steps.
            recordDummyCompletedSteps(conn, ctx.run(), day2Id, List.of(Book.CONV, Book.ISL), ctx.actor());
            SQLException earlierClosingDb = assertThrows(SQLException.class, () -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE ledger.period SET state = 'SEALED', sealed = ?, version = version + 1
                    WHERE run = ? AND id = ?
                    """)) {
                    ps.setTimestamp(1, Timestamp.from(cutoff2.plusSeconds(60)));
                    ps.setObject(2, ctx.run());
                    ps.setObject(3, day2Id);
                    ps.executeUpdate();
                }
            });
            assertEquals("23514", earlierClosingDb.getSQLState());
            conn.rollback();

            // sealedAt before cutoff is rejected.
            AccountingException badSealedAt = assertThrows(AccountingException.class, () ->
                PeriodService.closeAndSealPeriod(
                    conn, ctx.run(), ctx.period().id(), List.of(Book.CONV, Book.ISL),
                    cutoff1.minusSeconds(1), ctx.actor(), UUID.randomUUID()
                )
            );
            assertEquals(AccountingException.ErrorCode.INVALID_REQUEST, badSealedAt.errorCode());
            conn.rollback();

            // Seal Day 1 first -> succeeds, then Day 2 seals cleanly!
            PeriodRecord.CloseReport d1Report = PeriodService.closeAndSealPeriod(
                conn, ctx.run(), ctx.period().id(), List.of(Book.CONV, Book.ISL),
                cutoff1.plusSeconds(60), ctx.actor(), UUID.randomUUID()
            );
            conn.commit();
            assertEquals(PeriodState.SEALED, d1Report.sealedPeriod().state());

            PeriodRecord.CloseReport d2Report = PeriodService.closeAndSealPeriod(
                conn, ctx.run(), day2Id, List.of(Book.CONV, Book.ISL),
                cutoff2.plusSeconds(60), ctx.actor(), UUID.randomUUID()
            );
            conn.commit();
            assertEquals(PeriodState.SEALED, d2Report.sealedPeriod().state());

            // Back-inserting an earlier period before an already-SEALED period is rejected.
            LocalDate day0 = ctx.period().businessDate().minusDays(1);
            SQLException backInsertEx = assertThrows(SQLException.class, () -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO ledger.period (run, id, business_date, state, cutoff, actor, correlation)
                    VALUES (?, ?, ?, 'CLOSING', ?, ?, ?)
                    """)) {
                    ps.setObject(1, ctx.run());
                    ps.setObject(2, UUID.randomUUID());
                    ps.setDate(3, Date.valueOf(day0));
                    ps.setTimestamp(4, Timestamp.from(AccountingTestSupport.DEFAULT_INSTANT.minusSeconds(3600)));
                    ps.setObject(5, ctx.actor());
                    ps.setObject(6, UUID.randomUUID());
                    ps.executeUpdate();
                }
            });
            assertEquals("55000", backInsertEx.getSQLState());
            conn.rollback();
        }

        // Separate run: verify earlier OPEN period blocks sealing a later CLOSING period (both API and DB).
        try (Connection conn = AccountingTestSupport.openConnection()) {
            AccountingTestSupport.RunContext ctx = AccountingTestSupport.createRun(conn);
            UUID laterId = UUID.randomUUID();
            LocalDate laterDate = ctx.period().businessDate().plusDays(1);
            Instant laterCutoff = AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(86400);
            try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO ledger.period (run, id, business_date, state, cutoff, actor, correlation)
                VALUES (?, ?, ?, 'CLOSING', ?, ?, ?)
                """)) {
                ps.setObject(1, ctx.run());
                ps.setObject(2, laterId);
                ps.setDate(3, Date.valueOf(laterDate));
                ps.setTimestamp(4, Timestamp.from(laterCutoff));
                ps.setObject(5, ctx.actor());
                ps.setObject(6, UUID.randomUUID());
                ps.executeUpdate();
            }
            conn.commit();

            AccountingException earlierOpenApi = assertThrows(AccountingException.class, () ->
                PeriodService.closeAndSealPeriod(
                    conn, ctx.run(), laterId, List.of(Book.CONV, Book.ISL),
                    laterCutoff.plusSeconds(60), ctx.actor(), UUID.randomUUID()
                )
            );
            assertEquals(AccountingException.ErrorCode.INVALID_REQUEST, earlierOpenApi.errorCode());
            conn.rollback();

            recordDummyCompletedSteps(conn, ctx.run(), laterId, List.of(Book.CONV, Book.ISL), ctx.actor());
            SQLException earlierOpenDb = assertThrows(SQLException.class, () -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE ledger.period SET state = 'SEALED', sealed = ?, version = version + 1
                    WHERE run = ? AND id = ?
                    """)) {
                    ps.setTimestamp(1, Timestamp.from(laterCutoff.plusSeconds(60)));
                    ps.setObject(2, ctx.run());
                    ps.setObject(3, laterId);
                    ps.executeUpdate();
                }
            });
            assertEquals("23514", earlierOpenDb.getSQLState());
            conn.rollback();
        }
    }

    @Test
    void closeRequiresFullCoverageOfAllActiveBooksNoSilentSkippedIsl() throws Exception {
        try (Connection conn = AccountingTestSupport.openConnection()) {
            AccountingTestSupport.RunContext ctx = AccountingTestSupport.createRun(conn);
            UUID convAcct = UUID.randomUUID();
            PositionService.createPosition(conn, ctx.run(), convAcct, Book.CONV, 0L, null, ctx.actor(), ctx.correlation());
            conn.commit();

            // Post ONLY in CONV; ISL has zero journals on Day 1 yet is active in ledger.gl_account.
            AccountingTestSupport.depositCash(conn, ctx, convAcct, 25_000L, "ci-books-conv-only");

            Instant cutoff = AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(3600);
            PeriodService.rollDate(
                conn, ctx.run(), ctx.period().id(), ctx.period().businessDate().plusDays(1),
                cutoff, ctx.actor(), UUID.randomUUID()
            );
            conn.commit();

            // Omitting ISL must be rejected; no silent skip!
            AccountingException missingIsl = assertThrows(AccountingException.class, () ->
                PeriodService.closeAndSealPeriod(
                    conn, ctx.run(), ctx.period().id(), List.of(Book.CONV),
                    cutoff.plusSeconds(60), ctx.actor(), UUID.randomUUID()
                )
            );
            assertEquals(AccountingException.ErrorCode.INVALID_REQUEST, missingIsl.errorCode());
            assertTrue(missingIsl.getMessage().contains("ISL"), missingIsl.getMessage());
            conn.rollback();
            assertEquals(PeriodState.CLOSING, PeriodService.getPeriod(conn, ctx.run(), ctx.period().id()).orElseThrow().state());

            // Empty book list must be rejected.
            AccountingException emptyBooks = assertThrows(AccountingException.class, () ->
                PeriodService.closeAndSealPeriod(
                    conn, ctx.run(), ctx.period().id(), List.of(),
                    cutoff.plusSeconds(60), ctx.actor(), UUID.randomUUID()
                )
            );
            assertEquals(AccountingException.ErrorCode.INVALID_REQUEST, emptyBooks.errorCode());
            conn.rollback();

            // DB trigger must also reject raw SQL seal when only CONV close steps exist (missing active ISL).
            recordDummyCompletedSteps(conn, ctx.run(), ctx.period().id(), List.of(Book.CONV), ctx.actor());
            SQLException dbMissingIsl = assertThrows(SQLException.class, () -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE ledger.period SET state = 'SEALED', sealed = ?, version = version + 1
                    WHERE run = ? AND id = ?
                    """)) {
                    ps.setTimestamp(1, Timestamp.from(cutoff.plusSeconds(60)));
                    ps.setObject(2, ctx.run());
                    ps.setObject(3, ctx.period().id());
                    ps.executeUpdate();
                }
            });
            assertEquals("23514", dbMissingIsl.getSQLState());
            conn.rollback();

            // Covering both active books succeeds and records steps for both CONV and ISL.
            PeriodRecord.CloseReport report = PeriodService.closeAndSealPeriod(
                conn, ctx.run(), ctx.period().id(), List.of(Book.CONV, Book.ISL),
                cutoff.plusSeconds(60), ctx.actor(), UUID.randomUUID()
            );
            conn.commit();
            assertEquals(PeriodState.SEALED, report.sealedPeriod().state());
            assertEquals(8, report.steps().size());
            assertEquals(4L, report.steps().stream().filter(s -> s.book() == Book.ISL).count());

            // Post-seal retry omitting ISL is also rejected; full active book retry succeeds with identical digest.
            AccountingException retryMissingIsl = assertThrows(AccountingException.class, () ->
                PeriodService.closeAndSealPeriod(
                    conn, ctx.run(), ctx.period().id(), List.of(Book.CONV),
                    cutoff.plusSeconds(120), ctx.actor(), UUID.randomUUID()
                )
            );
            assertEquals(AccountingException.ErrorCode.INVALID_REQUEST, retryMissingIsl.errorCode());
            conn.rollback();

            PeriodRecord.CloseReport retry = PeriodService.closeAndSealPeriod(
                conn, ctx.run(), ctx.period().id(), List.of(Book.CONV, Book.ISL),
                cutoff.plusSeconds(120), ctx.actor(), UUID.randomUUID()
            );
            conn.commit();
            assertEquals(report.consolidatedDigest(), retry.consolidatedDigest());
        }
    }

    @Test
    void closeStepGuardedAfterSealAndInterruptedCloseRetryWorks() throws Exception {
        try (Connection conn = AccountingTestSupport.openConnection()) {
            AccountingTestSupport.RunContext ctx = AccountingTestSupport.createRun(conn);
            UUID convAcct = UUID.randomUUID();
            PositionService.createPosition(conn, ctx.run(), convAcct, Book.CONV, 0L, null, ctx.actor(), ctx.correlation());
            conn.commit();
            AccountingTestSupport.depositCash(conn, ctx, convAcct, 15_000L, "ci-step-d1-dep");

            // Recording a close_step while period is still OPEN is rejected by API and DB trigger.
            AccountingException openStepApi = assertThrows(AccountingException.class, () ->
                PeriodService.recordCloseStep(
                    conn, ctx.run(), ctx.period().id(), Book.CONV, PeriodService.STEP_VERIFY_TRIAL_BALANCE,
                    "RUNNING", "open-attempt", null, ctx.actor(), UUID.randomUUID()
                )
            );
            assertEquals(AccountingException.ErrorCode.INVALID_REQUEST, openStepApi.errorCode());
            conn.rollback();

            SQLException openStepDb = assertThrows(SQLException.class, () -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO ledger.close_step
                        (run, id, period, step, book, state, checkpoint, digest, actor, correlation)
                    VALUES (?, ?, ?, 'VERIFY_TRIAL_BALANCE', 'CONV', 'RUNNING', 'open-sql', NULL, ?, ?)
                    """)) {
                    ps.setObject(1, ctx.run());
                    ps.setObject(2, UUID.randomUUID());
                    ps.setObject(3, ctx.period().id());
                    ps.setObject(4, ctx.actor());
                    ps.setObject(5, UUID.randomUUID());
                    ps.executeUpdate();
                }
            });
            assertEquals("23514", openStepDb.getSQLState());
            conn.rollback();

            Instant cutoff = AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(3600);
            PeriodRecord.RollResult rolled = PeriodService.rollDate(
                conn, ctx.run(), ctx.period().id(), ctx.period().businessDate().plusDays(1),
                cutoff, ctx.actor(), UUID.randomUUID()
            );
            conn.commit();

            // Simulate interrupted close: COMPLETED trial balance + FAILED reconcile positions, followed by Day 2 activity.
            TrialBalance tbConv = LedgerService.trialBalance(conn, ctx.run(), Book.CONV, ctx.period().businessDate());
            PeriodService.recordCloseStep(
                conn, ctx.run(), ctx.period().id(), Book.CONV,
                PeriodService.STEP_VERIFY_TRIAL_BALANCE, "COMPLETED",
                "through:" + ctx.period().businessDate(), tbConv.digest(),
                ctx.actor(), UUID.randomUUID()
            );
            PeriodService.recordCloseStep(
                conn, ctx.run(), ctx.period().id(), Book.CONV,
                PeriodService.STEP_RECONCILE_POSITIONS, "FAILED",
                "interrupted", null,
                ctx.actor(), UUID.randomUUID()
            );
            conn.commit();

            // Day 2 activity before resuming interrupted close.
            UUID day2Acct = UUID.randomUUID();
            PositionService.createPosition(conn, ctx.run(), day2Acct, Book.CONV, 0L, null, ctx.actor(), UUID.randomUUID());
            LedgerService.post(conn, PostingRequest.ordinary(
                ctx.run(), "ci-step-d2-dep", "J02:v1", rolled.nextOpenPeriod().id(), rolled.nextOpenPeriod().businessDate(),
                cutoff.plusSeconds(50), "d2-dep", ctx.actor(), UUID.randomUUID(),
                List.of(
                    PostingLine.forCashUnit("1020", Book.CONV, ctx.branchA(), ctx.cashA(), Side.D, 4_000L),
                    PostingLine.forAccount("2010", Book.CONV, ctx.branchA(), day2Acct, Side.C, 4_000L)
                )
            ));
            conn.commit();

            // Resume interrupted close: FAILED step recovers to COMPLETED and period seals.
            PeriodRecord.CloseReport sealed = PeriodService.closeAndSealPeriod(
                conn, ctx.run(), ctx.period().id(), List.of(Book.CONV, Book.ISL),
                cutoff.plusSeconds(120), ctx.actor(), UUID.randomUUID()
            );
            conn.commit();
            assertEquals(PeriodState.SEALED, sealed.sealedPeriod().state());
            assertEquals(8, sealed.steps().size());
            assertTrue(sealed.steps().stream().allMatch(s -> "COMPLETED".equals(s.state())));

            Map<String, Long> versionsAfterSeal = closeStepVersions(conn, ctx.run(), ctx.period().id());

            // Guard 1: API recordCloseStep on existing step after seal -> PERIOD_CLOSED.
            AccountingException apiModify = assertThrows(AccountingException.class, () ->
                PeriodService.recordCloseStep(
                    conn, ctx.run(), ctx.period().id(), Book.CONV,
                    PeriodService.STEP_SEAL_DIGEST, "COMPLETED", "tampered",
                    AccountingTestSupport.DEFAULT_DIGEST, ctx.actor(), UUID.randomUUID()
                )
            );
            assertEquals(AccountingException.ErrorCode.PERIOD_CLOSED, apiModify.errorCode());
            conn.rollback();

            // Guard 2: API recordCloseStep adding a new step after seal -> PERIOD_CLOSED.
            AccountingException apiAdd = assertThrows(AccountingException.class, () ->
                PeriodService.recordCloseStep(
                    conn, ctx.run(), ctx.period().id(), Book.CONV,
                    "EXTRA_POST_SEAL_STEP", "COMPLETED", "extra",
                    AccountingTestSupport.DEFAULT_DIGEST, ctx.actor(), UUID.randomUUID()
                )
            );
            assertEquals(AccountingException.ErrorCode.PERIOD_CLOSED, apiAdd.errorCode());
            conn.rollback();

            // Guard 3: Raw SQL INSERT into ledger.close_step after seal -> 55000.
            SQLException sqlInsert = assertThrows(SQLException.class, () -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO ledger.close_step
                        (run, id, period, step, book, state, checkpoint, digest, actor, correlation)
                    VALUES (?, ?, ?, 'POST_SEAL_EXTRA', 'ISL', 'COMPLETED', 'extra', ?, ?, ?)
                    """)) {
                    ps.setObject(1, ctx.run());
                    ps.setObject(2, UUID.randomUUID());
                    ps.setObject(3, ctx.period().id());
                    ps.setString(4, AccountingTestSupport.DEFAULT_DIGEST);
                    ps.setObject(5, ctx.actor());
                    ps.setObject(6, UUID.randomUUID());
                    ps.executeUpdate();
                }
            });
            assertEquals("55000", sqlInsert.getSQLState());
            conn.rollback();

            // Guard 4: Raw SQL UPDATE on ledger.close_step after seal -> 55000.
            SQLException sqlUpdate = assertThrows(SQLException.class, () -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE ledger.close_step SET digest = ? WHERE run = ? AND period = ? AND book = 'CONV' AND step = 'SEAL_DIGEST'
                    """)) {
                    ps.setString(1, AccountingTestSupport.DEFAULT_DIGEST);
                    ps.setObject(2, ctx.run());
                    ps.setObject(3, ctx.period().id());
                    ps.executeUpdate();
                }
            });
            assertEquals("55000", sqlUpdate.getSQLState());
            conn.rollback();

            // Guard 5: Raw SQL DELETE on ledger.close_step after seal -> 55000.
            SQLException sqlDelete = assertThrows(SQLException.class, () -> {
                try (PreparedStatement ps = conn.prepareStatement(
                    "DELETE FROM ledger.close_step WHERE run = ? AND period = ?"
                )) {
                    ps.setObject(1, ctx.run());
                    ps.setObject(2, ctx.period().id());
                    ps.executeUpdate();
                }
            });
            assertEquals("55000", sqlDelete.getSQLState());
            conn.rollback();

            // Post-seal retry still works cleanly without touching ledger.close_step or ledger.period!
            PeriodRecord.CloseReport retry = PeriodService.closeAndSealPeriod(
                conn, ctx.run(), ctx.period().id(), List.of(Book.CONV, Book.ISL),
                cutoff.plusSeconds(999), ctx.actor(), UUID.randomUUID()
            );
            conn.commit();
            assertEquals(sealed.consolidatedDigest(), retry.consolidatedDigest());
            assertEquals(sealed.sealedPeriod().version(), retry.sealedPeriod().version());
            assertEquals(versionsAfterSeal, closeStepVersions(conn, ctx.run(), ctx.period().id()));
        }
    }

    @Test
    void staleCompletedCheckpointDetectedAfterLateCloseAdjustment() throws Exception {
        try (Connection conn = AccountingTestSupport.openConnection()) {
            AccountingTestSupport.RunContext ctx = AccountingTestSupport.createRun(conn);
            UUID convAcct = UUID.randomUUID();
            PositionService.createPosition(conn, ctx.run(), convAcct, Book.CONV, 0L, null, ctx.actor(), ctx.correlation());
            conn.commit();
            AccountingTestSupport.depositCash(conn, ctx, convAcct, 20_000L, "ci-stale-d1-dep");

            Instant cutoff = AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(3600);
            PeriodService.rollDate(
                conn, ctx.run(), ctx.period().id(), ctx.period().businessDate().plusDays(1),
                cutoff, ctx.actor(), UUID.randomUUID()
            );
            conn.commit();

            // Commit a COMPLETED trial-balance checkpoint BEFORE posting a close adjustment.
            TrialBalance preAdjTb = LedgerService.trialBalance(conn, ctx.run(), Book.CONV, ctx.period().businessDate());
            PeriodService.recordCloseStep(
                conn, ctx.run(), ctx.period().id(), Book.CONV,
                PeriodService.STEP_VERIFY_TRIAL_BALANCE, "COMPLETED",
                "through:" + ctx.period().businessDate(), preAdjTb.digest(),
                ctx.actor(), UUID.randomUUID()
            );
            conn.commit();

            // Post a close adjustment that changes Day 1's dated trial balance.
            UUID feeEv = LedgerService.createEvidence(
                conn, ctx.run(), "PRICED_EVENT", "ci-stale-fee", 1,
                MoneyMath.sha256Hex("ci-stale-fee"), "close", ctx.actor(), ctx.correlation()
            );
            LedgerService.post(conn, new PostingRequest(
                ctx.run(), "ci-stale-adj", JournalKind.CLOSE_ADJUSTMENT, "J11:v1", ctx.period().id(), null, null,
                ctx.period().businessDate(), cutoff.plusSeconds(100), "stale-adj", "EGP",
                ctx.actor(), UUID.randomUUID(),
                List.of(
                    PostingLine.forAccount("2010", Book.CONV, ctx.branchA(), convAcct, Side.D, 500L),
                    PostingLine.forGl("4040", Book.CONV, ctx.branchA(), Side.C, 500L, LineDetailRef.evidence(feeEv))
                )
            ));
            conn.commit();

            // Attempting to seal must fail with EFFECT_CONFLICT rather than reusing the stale digest.
            AccountingException conflict = assertThrows(AccountingException.class, () ->
                PeriodService.closeAndSealPeriod(
                    conn, ctx.run(), ctx.period().id(), List.of(Book.CONV, Book.ISL),
                    cutoff.plusSeconds(200), ctx.actor(), UUID.randomUUID()
                )
            );
            assertEquals(AccountingException.ErrorCode.EFFECT_CONFLICT, conflict.errorCode());
            conn.rollback();
            assertEquals(PeriodState.CLOSING, PeriodService.getPeriod(conn, ctx.run(), ctx.period().id()).orElseThrow().state());
        }
    }

    private static void recordDummyCompletedSteps(
        Connection conn,
        UUID run,
        UUID periodId,
        List<Book> books,
        UUID actor
    ) {
        List<String> steps = List.of(
            PeriodService.STEP_VERIFY_TRIAL_BALANCE,
            PeriodService.STEP_RECONCILE_POSITIONS,
            PeriodService.STEP_RECONCILE_RECIPROCALS,
            PeriodService.STEP_SEAL_DIGEST
        );
        for (Book book : books) {
            for (String step : steps) {
                PeriodService.recordCloseStep(
                    conn, run, periodId, book, step, "COMPLETED", "dummy",
                    AccountingTestSupport.DEFAULT_DIGEST, actor, UUID.randomUUID()
                );
            }
        }
    }

    private static Map<String, Long> closeStepVersions(Connection conn, UUID run, UUID periodId) throws SQLException {
        Map<String, Long> versions = new HashMap<>();
        try (PreparedStatement ps = conn.prepareStatement("""
            SELECT book, step, version
            FROM ledger.close_step
            WHERE run = ? AND period = ?
            """)) {
            ps.setObject(1, run);
            ps.setObject(2, periodId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    versions.put(rs.getString("book") + ":" + rs.getString("step"), rs.getLong("version"));
                }
            }
        }
        return versions;
    }
}
