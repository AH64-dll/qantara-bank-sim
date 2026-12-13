package bank.accounting;

import java.math.BigInteger;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class ConcurrencyHoldsAndCloseAcceptanceTest {

    @Test
    void raceTwo80DebitsAgainst100NoOverdraftExactlyOneCommits() throws Exception {
        AccountingTestSupport.RunContext ctx;
        UUID customer = UUID.randomUUID();
        try (Connection setup = AccountingTestSupport.openConnection()) {
            ctx = AccountingTestSupport.createRun(setup);
            PositionService.createPosition(setup, ctx.run(), customer, Book.CONV, 0L, null, ctx.actor(), ctx.correlation());
            setup.commit();
            AccountingTestSupport.depositCash(setup, ctx, customer, 10_000L, "race-deposit-100");
        }

        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Callable<String>> tasks = List.of(
                () -> attemptWithdraw(ctx, customer, 8_000L, "race-debit-A", barrier),
                () -> attemptWithdraw(ctx, customer, 8_000L, "race-debit-B", barrier)
            );
            List<Future<String>> futures = pool.invokeAll(tasks);
            List<String> outcomes = new ArrayList<>();
            for (Future<String> f : futures) {
                outcomes.add(f.get());
            }
            long committed = outcomes.stream().filter("COMMITTED"::equals).count();
            long rejected = outcomes.stream().filter("INSUFFICIENT_FUNDS"::equals).count();
            assertEquals(1, committed, "Exactly one 80-EGP debit must commit: " + outcomes);
            assertEquals(1, rejected, "Exactly one 80-EGP debit must fail with INSUFFICIENT_FUNDS: " + outcomes);
        } finally {
            pool.shutdownNow();
        }

        try (Connection verify = AccountingTestSupport.openConnection()) {
            AccountPosition pos = PositionService.getPosition(verify, ctx.run(), customer).orElseThrow();
            assertEquals(2_000L, pos.booked(), "Remaining balance must be exactly 20 EGP (2,000 piastres)");
            assertEquals(2_000L, pos.available());
            assertTrue(PositionService.verifyPositions(verify, ctx.run()).isClean());
            try (PreparedStatement ps = verify.prepareStatement("SELECT count(*) FROM ledger.journal WHERE run = ?")) {
                ps.setObject(1, ctx.run());
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    assertEquals(2, rs.getInt(1), "Must contain only deposit + 1 winning debit");
                }
            }
        }
    }

    @Test
    void concurrentDuplicateEffectRaceAndPayloadConflictDetection() throws Exception {
        AccountingTestSupport.RunContext ctx;
        UUID customer = UUID.randomUUID();
        try (Connection setup = AccountingTestSupport.openConnection()) {
            ctx = AccountingTestSupport.createRun(setup);
            PositionService.createPosition(setup, ctx.run(), customer, Book.CONV, 0L, null, ctx.actor(), ctx.correlation());
            setup.commit();
            AccountingTestSupport.depositCash(setup, ctx, customer, 10_000L, "idem-deposit");
        }

        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<PostingResult> task = () -> {
                try (Connection c = AccountingTestSupport.openConnection()) {
                    barrier.await();
                    PostingRequest req = PostingRequest.ordinary(
                        ctx.run(), "same-effect-80", "J02:v1", ctx.period().id(), ctx.period().businessDate(),
                        AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(10), "withdraw-80", ctx.actor(), UUID.randomUUID(),
                        List.of(
                            PostingLine.forAccount("2010", Book.CONV, ctx.branchB(), customer, Side.D, 8_000L),
                            PostingLine.forCashUnit("1020", Book.CONV, ctx.branchB(), ctx.cashB(), Side.C, 8_000L)
                        )
                    );
                    PostingResult res = LedgerService.post(c, req);
                    c.commit();
                    return res;
                }
            };
            List<Future<PostingResult>> futures = pool.invokeAll(List.of(task, task));
            PostingResult r1 = futures.get(0).get();
            PostingResult r2 = futures.get(1).get();
            assertEquals(r1.journalId(), r2.journalId(), "Concurrent identical effects must resolve to one journalId");
            assertTrue(r1.idempotentReplay() ^ r2.idempotentReplay(), "Exactly one caller must be fresh and one replay");
        } finally {
            pool.shutdownNow();
        }

        try (Connection verify = AccountingTestSupport.openConnection()) {
            assertEquals(2_000L, PositionService.getPosition(verify, ctx.run(), customer).orElseThrow().booked());

            // Reusing the same effect ID with a changed amount must throw EFFECT_CONFLICT
            PostingRequest conflictReq = PostingRequest.ordinary(
                ctx.run(), "same-effect-80", "J02:v1", ctx.period().id(), ctx.period().businessDate(),
                AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(20), "withdraw-80", ctx.actor(), UUID.randomUUID(),
                List.of(
                    PostingLine.forAccount("2010", Book.CONV, ctx.branchB(), customer, Side.D, 5_000L),
                    PostingLine.forCashUnit("1020", Book.CONV, ctx.branchB(), ctx.cashB(), Side.C, 5_000L)
                )
            );
            AccountingException conflict = assertThrows(AccountingException.class, () -> LedgerService.post(verify, conflictReq));
            assertEquals(AccountingException.ErrorCode.EFFECT_CONFLICT, conflict.errorCode());
            verify.rollback();
        }
    }

    @Test
    void overdraftJ07HeadroomConcurrentRaceAndRepaymentReconciliation() throws Exception {
        AccountingTestSupport.RunContext ctx;
        UUID customer = UUID.randomUUID();
        UUID payee = UUID.randomUUID();
        UUID facility = UUID.randomUUID();

        try (Connection conn = AccountingTestSupport.openConnection()) {
            ctx = AccountingTestSupport.createRun(conn);
            // Positive overdraft without facility must be rejected
            assertThrows(AccountingException.class, () ->
                PositionService.createPosition(conn, ctx.run(), customer, Book.CONV, 10_000L, null, ctx.actor(), ctx.correlation())
            );
            conn.rollback();

            PositionService.createPosition(conn, ctx.run(), customer, Book.CONV, 10_000L, facility, ctx.actor(), ctx.correlation());
            PositionService.createPosition(conn, ctx.run(), payee, Book.CONV, 0L, null, ctx.actor(), ctx.correlation());
            conn.commit();

            // Spend 80 EGP (8,000 piastres) from 0 deposit with 100 EGP overdraft via J07
            PostingRequest spend80 = PostingRequest.ordinary(
                ctx.run(), "od-spend-80", "J07:v1", ctx.period().id(), ctx.period().businessDate(),
                AccountingTestSupport.DEFAULT_INSTANT, "od-pay-80", ctx.actor(), UUID.randomUUID(),
                List.of(
                    PostingLine.forAccount("2010", Book.CONV, ctx.branchA(), customer, Side.D, 8_000L),
                    PostingLine.forAccount("2010", Book.CONV, ctx.branchA(), payee, Side.C, 8_000L)
                )
            );
            PostingResult res80 = LedgerService.postWithOverdraftDraw(conn, spend80, customer, ctx.branchA());
            conn.commit();
            assertFalse(res80.idempotentReplay());

            // Retry same baseRequest idempotently after commit
            assertEquals(AccountingException.ErrorCode.EFFECT_CONFLICT,
                assertThrows(AccountingException.class, () -> LedgerService.post(conn, spend80)).errorCode());
            assertThrows(AccountingException.class, () ->
                LedgerService.postWithOverdraftDraw(conn, spend80, customer, ctx.branchB()));
            PostingResult replay80 = LedgerService.postWithOverdraftDraw(conn, spend80, customer, ctx.branchA());
            conn.commit();
            assertTrue(replay80.idempotentReplay());
            assertEquals(res80.journalId(), replay80.journalId());

            AccountPosition after80 = PositionService.getPosition(conn, ctx.run(), customer).orElseThrow();
            assertEquals(0L, after80.booked());
            assertEquals(8_000L, after80.overdraftUtilized());
            assertEquals(2_000L, after80.available());

            // Reject 21 EGP (2,100 piastres) beyond remaining 20 EGP headroom
            PostingRequest spend21 = PostingRequest.ordinary(
                ctx.run(), "od-spend-21", "J07:v1", ctx.period().id(), ctx.period().businessDate(),
                AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(10), "od-pay-21", ctx.actor(), UUID.randomUUID(),
                List.of(
                    PostingLine.forAccount("2010", Book.CONV, ctx.branchA(), customer, Side.D, 2_100L),
                    PostingLine.forAccount("2010", Book.CONV, ctx.branchA(), payee, Side.C, 2_100L)
                )
            );
            AccountingException overEx = assertThrows(AccountingException.class,
                () -> LedgerService.postWithOverdraftDraw(conn, spend21, customer, ctx.branchA()));
            assertEquals(AccountingException.ErrorCode.OVERDRAFT_EXCEEDED, overEx.errorCode());
            conn.rollback();
        }

        // Race two concurrent 20 EGP (2,000 piastres) draws against the remaining 20 EGP headroom
        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<String> draw20A = () -> attemptOverdraftDraw(ctx, customer, payee, 2_000L, "od-race-20-A", barrier);
            Callable<String> draw20B = () -> attemptOverdraftDraw(ctx, customer, payee, 2_000L, "od-race-20-B", barrier);
            List<Future<String>> futures = pool.invokeAll(List.of(draw20A, draw20B));
            List<String> outcomes = List.of(futures.get(0).get(), futures.get(1).get());
            assertEquals(1, outcomes.stream().filter("COMMITTED"::equals).count(), "Outcomes: " + outcomes);
            assertEquals(1, outcomes.stream().filter("OVERDRAFT_EXCEEDED"::equals).count(), "Outcomes: " + outcomes);
        } finally {
            pool.shutdownNow();
        }

        try (Connection conn = AccountingTestSupport.openConnection()) {
            AccountPosition maxed = PositionService.getPosition(conn, ctx.run(), customer).orElseThrow();
            assertEquals(10_000L, maxed.overdraftUtilized());
            assertEquals(0L, maxed.available());

            // Deposit 4,000 and sweep 2010 -> 1220 to restore only the principal actually repaid
            AccountingTestSupport.depositCash(conn, ctx, customer, 4_000L, "od-repay-deposit");
            LedgerService.post(conn, PostingRequest.ordinary(
                ctx.run(), "od-sweep-4000", "J07:v1", ctx.period().id(), ctx.period().businessDate(),
                AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(30), "od-sweep", ctx.actor(), UUID.randomUUID(),
                List.of(
                    PostingLine.forAccount("2010", Book.CONV, ctx.branchA(), customer, Side.D, 4_000L),
                    PostingLine.forGl("1220", Book.CONV, ctx.branchA(), Side.C, 4_000L, LineDetailRef.facility(facility))
                )
            ));
            conn.commit();

            AccountPosition afterRepay = PositionService.getPosition(conn, ctx.run(), customer).orElseThrow();
            assertEquals(0L, afterRepay.booked());
            assertEquals(6_000L, afterRepay.overdraftUtilized());
            assertEquals(4_000L, afterRepay.available());
            assertTrue(PositionService.verifyPositions(conn, ctx.run()).isClean());
        }
    }

    @Test
    void holdsLifecyclePartialCaptureReleaseExpiryOverdraftCaptureAndCompetingRace() throws Exception {
        AccountingTestSupport.RunContext ctx;
        UUID customer = UUID.randomUUID();
        UUID odCustomer = UUID.randomUUID();
        UUID odFacility = UUID.randomUUID();
        UUID instr1 = UUID.randomUUID();
        UUID instr2 = UUID.randomUUID();
        UUID instrRace = UUID.randomUUID();
        UUID instrOd = UUID.randomUUID();

        try (Connection conn = AccountingTestSupport.openConnection()) {
            ctx = AccountingTestSupport.createRun(conn);
            PositionService.createPosition(conn, ctx.run(), customer, Book.CONV, 0L, null, ctx.actor(), ctx.correlation());
            PositionService.createPosition(conn, ctx.run(), odCustomer, Book.CONV, 10_000L, odFacility, ctx.actor(), ctx.correlation());
            conn.commit();
            AccountingTestSupport.depositCash(conn, ctx, customer, 10_000L, "hold-seed-100");

            // 1. Place hold 100 EGP -> available becomes 0
            Instant expires = AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(3600);
            HoldRecord h1 = HoldService.placeHold(conn, ctx.run(), customer, instr1, 10_000L, expires, ctx.actor(), UUID.randomUUID());
            conn.commit();
            assertEquals(HoldState.ACTIVE, h1.state());
            assertEquals(0L, PositionService.getPosition(conn, ctx.run(), customer).orElseThrow().available());

            // 2. Partial capture 70 EGP (leaving 30 EGP reserved)
            PostingRequest cap70 = PostingRequest.ordinary(
                ctx.run(), "hold-cap-70", "J05:v1", ctx.period().id(), ctx.period().businessDate(),
                AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(60), "capture-70", ctx.actor(), UUID.randomUUID(),
                List.of(
                    PostingLine.forAccount("2010", Book.CONV, ctx.branchA(), customer, Side.D, 7_000L),
                    PostingLine.forGl("2110", Book.CONV, ctx.branchA(), Side.C, 7_000L, LineDetailRef.instruction(instr1))
                )
            );
            assertEquals(AccountingException.ErrorCode.INVALID_AMOUNT,
                assertThrows(AccountingException.class, () ->
                    HoldService.captureHold(conn, ctx.run(), h1.id(), 6_999L, false, cap70)).errorCode());
            assertEquals(AccountingException.ErrorCode.INVALID_REQUEST,
                assertThrows(AccountingException.class, () ->
                    HoldService.captureHold(conn, UUID.randomUUID(), h1.id(), 7_000L, false, cap70)).errorCode());
            assertEquals(10_000L, HoldService.getHold(conn, ctx.run(), h1.id()).orElseThrow().remaining());
            for (boolean missing : List.of(true, false)) {
                PostingRequest invalid = PostingRequest.ordinary(
                    ctx.run(), "invalid-capture", "J05:v1", ctx.period().id(), ctx.period().businessDate(),
                    AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(60), "invalid", ctx.actor(), UUID.randomUUID(),
                    List.of(
                        PostingLine.forAccount("2010", Book.CONV, ctx.branchA(), customer, Side.D, 7_000L),
                        missing ? PostingLine.forCashUnit("1020", Book.CONV, ctx.branchA(), ctx.cashA(), Side.C, 7_000L)
                                : PostingLine.forGl("2110", Book.CONV, ctx.branchA(), Side.C, 6_999L, LineDetailRef.instruction(instr1))
                    )
                );
                var ex = assertThrows(AccountingException.class, () ->
                    HoldService.captureHold(conn, ctx.run(), h1.id(), 7_000L, false, invalid));
                assertEquals(missing ? AccountingException.ErrorCode.MISSING_SUBSIDIARY_DETAIL
                    : AccountingException.ErrorCode.UNBALANCED_BOOK, ex.errorCode());
                conn.commit();
                assertEquals(10_000L, HoldService.getHold(conn, ctx.run(), h1.id()).orElseThrow().remaining());
                assertEquals(10_000L, PositionService.getPosition(conn, ctx.run(), customer).orElseThrow().reserved());
            }
            HoldRecord.CaptureResult capRes = HoldService.captureHold(conn, ctx.run(), h1.id(), 7_000L, false, cap70);
            conn.commit();
            assertFalse(capRes.posting().idempotentReplay());
            assertEquals(HoldState.ACTIVE, capRes.hold().state());
            assertEquals(3_000L, capRes.hold().remaining());

            // Retry capture idempotently -> no double capture!
            HoldRecord.CaptureResult capReplay = HoldService.captureHold(conn, ctx.run(), h1.id(), 7_000L, false, cap70);
            conn.commit();
            assertTrue(capReplay.posting().idempotentReplay());
            assertEquals(AccountingException.ErrorCode.EFFECT_CONFLICT,
                assertThrows(AccountingException.class, () ->
                    HoldService.captureHold(conn, ctx.run(), h1.id(), 7_000L, true, cap70)).errorCode());
            assertEquals(3_000L, PositionService.getPosition(conn, ctx.run(), customer).orElseThrow().booked());
            assertEquals(3_000L, PositionService.getPosition(conn, ctx.run(), customer).orElseThrow().reserved());

            // 3. Release unused remainder 30 EGP -> available becomes 30 EGP, hold RELEASED
            HoldRecord released = HoldService.releaseHold(conn, ctx.run(), h1.id(), 3_000L, ctx.actor(), UUID.randomUUID());
            conn.commit();
            assertEquals(HoldState.RELEASED, released.state());
            assertEquals(3_000L, PositionService.getPosition(conn, ctx.run(), customer).orElseThrow().available());

            // Duplicate capture after release must fail
            PostingRequest dupCap = PostingRequest.ordinary(
                ctx.run(), "hold-cap-dup", "J05:v1", ctx.period().id(), ctx.period().businessDate(),
                AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(90), "capture-dup", ctx.actor(), UUID.randomUUID(),
                List.of(
                    PostingLine.forAccount("2010", Book.CONV, ctx.branchA(), customer, Side.D, 1_000L),
                    PostingLine.forGl("2110", Book.CONV, ctx.branchA(), Side.C, 1_000L, LineDetailRef.instruction(instr1))
                )
            );
            AccountingException termEx = assertThrows(AccountingException.class,
                () -> HoldService.captureHold(conn, ctx.run(), h1.id(), 1_000L, true, dupCap));
            assertEquals(AccountingException.ErrorCode.HOLD_NOT_ACTIVE, termEx.errorCode());
            conn.rollback();

            // 4. Expired hold rejects capture and frees only unused remainder on expireHold
            HoldRecord hExp = HoldService.placeHold(
                conn, ctx.run(), customer, instr2, 2_000L,
                AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(100), ctx.actor(), UUID.randomUUID()
            );
            conn.commit();

            PostingRequest lateCap = PostingRequest.ordinary(
                ctx.run(), "hold-cap-expired", "J05:v1", ctx.period().id(), ctx.period().businessDate(),
                AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(120), "capture-late", ctx.actor(), UUID.randomUUID(),
                List.of(
                    PostingLine.forAccount("2010", Book.CONV, ctx.branchA(), customer, Side.D, 2_000L),
                    PostingLine.forGl("2110", Book.CONV, ctx.branchA(), Side.C, 2_000L, LineDetailRef.instruction(instr2))
                )
            );
            AccountingException expEx = assertThrows(AccountingException.class,
                () -> HoldService.captureHold(conn, ctx.run(), hExp.id(), 2_000L, true, lateCap));
            assertEquals(AccountingException.ErrorCode.HOLD_EXPIRED, expEx.errorCode());
            conn.rollback();

            HoldRecord expired = HoldService.expireHold(
                conn, ctx.run(), hExp.id(), AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(120), ctx.actor(), UUID.randomUUID()
            );
            conn.commit();
            assertEquals(HoldState.EXPIRED, expired.state());
            assertEquals(3_000L, PositionService.getPosition(conn, ctx.run(), customer).orElseThrow().available());

            // 5. Overdraft-backed hold capture (0 deposit, 100 overdraft, hold 80 -> capture 70 + release 10)
            HoldRecord hOd = HoldService.placeHold(conn, ctx.run(), odCustomer, instrOd, 8_000L, expires, ctx.actor(), UUID.randomUUID());
            conn.commit();
            assertEquals(2_000L, PositionService.getPosition(conn, ctx.run(), odCustomer).orElseThrow().available());

            PostingRequest odCapReq = PostingRequest.ordinary(
                ctx.run(), "od-hold-cap-70", "J07:v1", ctx.period().id(), ctx.period().businessDate(),
                AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(150), "od-cap", ctx.actor(), UUID.randomUUID(),
                List.of(
                    PostingLine.forAccount("2010", Book.CONV, ctx.branchA(), odCustomer, Side.D, 7_000L),
                    PostingLine.forGl("2110", Book.CONV, ctx.branchA(), Side.C, 7_000L, LineDetailRef.instruction(instrOd))
                )
            );
            HoldService.captureHoldWithOverdraft(conn, ctx.run(), hOd.id(), 7_000L, true, odCapReq, ctx.branchA());
            conn.commit();
            AccountPosition odAfter = PositionService.getPosition(conn, ctx.run(), odCustomer).orElseThrow();
            assertEquals(0L, odAfter.booked());
            assertEquals(0L, odAfter.reserved());
            assertEquals(7_000L, odAfter.overdraftUtilized());
            assertEquals(3_000L, odAfter.available());

            // 6. Competing race between captureHold and releaseHold on the same active hold
            HoldRecord hRace = HoldService.placeHold(conn, ctx.run(), customer, instrRace, 3_000L, expires, ctx.actor(), UUID.randomUUID());
            conn.commit();

            CyclicBarrier barrier = new CyclicBarrier(2);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Callable<String> captureTask = () -> {
                    try (Connection c = AccountingTestSupport.openConnection()) {
                        barrier.await();
                        PostingRequest r = PostingRequest.ordinary(
                            ctx.run(), "race-hold-cap", "J05:v1", ctx.period().id(), ctx.period().businessDate(),
                            AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(200), "race-cap", ctx.actor(), UUID.randomUUID(),
                            List.of(
                                PostingLine.forAccount("2010", Book.CONV, ctx.branchA(), customer, Side.D, 3_000L),
                                PostingLine.forGl("2110", Book.CONV, ctx.branchA(), Side.C, 3_000L, LineDetailRef.instruction(instrRace))
                            )
                        );
                        HoldService.captureHold(c, ctx.run(), hRace.id(), 3_000L, true, r);
                        c.commit();
                        return "CAPTURED";
                    } catch (AccountingException ex) {
                        return ex.errorCode().name();
                    }
                };
                Callable<String> releaseTask = () -> {
                    try (Connection c = AccountingTestSupport.openConnection()) {
                        barrier.await();
                        HoldService.releaseHold(c, ctx.run(), hRace.id(), 3_000L, ctx.actor(), UUID.randomUUID());
                        c.commit();
                        return "RELEASED";
                    } catch (AccountingException ex) {
                        return ex.errorCode().name();
                    }
                };
                List<Future<String>> results = pool.invokeAll(List.of(captureTask, releaseTask));
                List<String> outcomes = List.of(results.get(0).get(), results.get(1).get());
                long winners = outcomes.stream().filter(s -> "CAPTURED".equals(s) || "RELEASED".equals(s)).count();
                long losers = outcomes.stream().filter("HOLD_NOT_ACTIVE"::equals).count();
                assertEquals(1, winners, "Exactly one hold transition must win: " + outcomes);
                assertEquals(1, losers, "Competing transition must see HOLD_NOT_ACTIVE: " + outcomes);
            } finally {
                pool.shutdownNow();
            }

            assertTrue(PositionService.verifyPositions(conn, ctx.run()).isClean());
        }
    }

    @Test
    void reciprocalCrossBookPairsReversalsAndResumablePeriodClose() throws Exception {
        try (Connection conn = AccountingTestSupport.openConnection()) {
            AccountingTestSupport.RunContext ctx = AccountingTestSupport.createRun(conn);
            UUID convAcct = UUID.randomUUID();
            UUID islAcct = UUID.randomUUID();
            PositionService.createPosition(conn, ctx.run(), convAcct, Book.CONV, 0L, null, ctx.actor(), ctx.correlation());
            PositionService.createPosition(conn, ctx.run(), islAcct, Book.ISL, 0L, null, ctx.actor(), ctx.correlation());
            conn.commit();
            AccountingTestSupport.depositCash(conn, ctx, convAcct, 100_000L, "xbook-seed");

            UUID settleEv = LedgerService.createEvidence(
                conn, ctx.run(), "SETTLEMENT_STATEMENT", "stmt-1", 1,
                MoneyMath.sha256Hex("stmt-1"), "clearing", ctx.actor(), ctx.correlation()
            );

            // 1. Cross-book transfer 30,000 piastres (300 EGP) CONV -> ISL via matched 2120/1120 pair
            UUID pairId = UUID.randomUUID();
            UUID instrId = UUID.randomUUID();
            LedgerService.createReciprocalPair(conn, ctx.run(), pairId, instrId, Book.CONV, Book.ISL, 30_000L, null, ctx.actor(), ctx.correlation());

            PostingRequest openXbook = PostingRequest.ordinary(
                ctx.run(), "xbook-open-300", "J03:v1", ctx.period().id(), ctx.period().businessDate(),
                AccountingTestSupport.DEFAULT_INSTANT, "xbook-open", ctx.actor(), UUID.randomUUID(),
                List.of(
                    PostingLine.forAccount("2010", Book.CONV, ctx.branchA(), convAcct, Side.D, 30_000L),
                    PostingLine.forGl("2120", Book.CONV, ctx.branchA(), Side.C, 30_000L, LineDetailRef.pair(pairId)),
                    PostingLine.forGl("1120", Book.ISL, ctx.branchB(), Side.D, 30_000L, LineDetailRef.pair(pairId)),
                    PostingLine.forAccount("2010", Book.ISL, ctx.branchB(), islAcct, Side.C, 30_000L)
                )
            );
            LedgerService.post(conn, openXbook);
            conn.commit();

            // Settle pair (2120 -> 1100 in CONV, 1100 -> 1120 in ISL)
            PostingRequest settleXbook = PostingRequest.ordinary(
                ctx.run(), "xbook-settle-300", "J03:v1", ctx.period().id(), ctx.period().businessDate(),
                AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(60), "xbook-settle", ctx.actor(), UUID.randomUUID(),
                List.of(
                    PostingLine.forGl("2120", Book.CONV, ctx.branchA(), Side.D, 30_000L, LineDetailRef.pair(pairId)),
                    PostingLine.forGl("1100", Book.CONV, ctx.branchA(), Side.C, 30_000L, LineDetailRef.evidence(settleEv)),
                    PostingLine.forGl("1100", Book.ISL, ctx.branchB(), Side.D, 30_000L, LineDetailRef.evidence(settleEv)),
                    PostingLine.forGl("1120", Book.ISL, ctx.branchB(), Side.C, 30_000L, LineDetailRef.pair(pairId))
                )
            );
            assertEquals(AccountingException.ErrorCode.EFFECT_CONFLICT,
                assertThrows(AccountingException.class, () ->
                    LedgerService.settleReciprocalPair(conn, ctx.run(), pairId, openXbook)).errorCode());
            LedgerService.settleReciprocalPair(conn, ctx.run(), pairId, settleXbook);
            assertTrue(LedgerService.settleReciprocalPair(conn, ctx.run(), pairId, settleXbook).idempotentReplay());
            assertThrows(AccountingException.class, () ->
                LedgerService.settleReciprocalPair(conn, ctx.run(), UUID.randomUUID(), settleXbook));
            conn.commit();

            // A reversal retains the pair identity. The settled pair must
            // remain closed while an independent open pair can be unwound.
            for (boolean settled : List.of(true, false)) {
                UUID pair = settled ? pairId : UUID.randomUUID();
                UUID original = LedgerService.deterministicJournalId(ctx.run(), openXbook.effect());
                if (!settled) {
                    LedgerService.createReciprocalPair(conn, ctx.run(), pair, UUID.randomUUID(),
                            Book.CONV, Book.ISL, 30_000L, null, ctx.actor(), ctx.correlation());
                    original = LedgerService.post(conn, PostingRequest.ordinary(ctx.run(), "unwind-open",
                            "J03:v1", ctx.period().id(), ctx.period().businessDate(),
                            AccountingTestSupport.DEFAULT_INSTANT, "unwind-open", ctx.actor(), UUID.randomUUID(),
                            List.of(openXbook.lines().get(0),
                                PostingLine.forGl("2120", Book.CONV, ctx.branchA(), Side.C, 30_000L, LineDetailRef.pair(pair)),
                                PostingLine.forGl("1120", Book.ISL, ctx.branchB(), Side.D, 30_000L, LineDetailRef.pair(pair)),
                                openXbook.lines().get(3)))).journalId();
                    conn.commit();
                }
                var unwind = new PostingRequest(ctx.run(), "unwind-" + pair, JournalKind.REVERSAL, "J03:v1",
                        ctx.period().id(), null, original, ctx.period().businessDate(),
                        AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(65), "unwind", "EGP",
                        ctx.actor(), UUID.randomUUID(), List.of(
                            PostingLine.forAccount("2010", Book.CONV, ctx.branchA(), convAcct, Side.C, 30_000L),
                            PostingLine.forGl("2120", Book.CONV, ctx.branchA(), Side.D, 30_000L, LineDetailRef.pair(pair)),
                            PostingLine.forGl("1120", Book.ISL, ctx.branchB(), Side.C, 30_000L, LineDetailRef.pair(pair)),
                            PostingLine.forAccount("2010", Book.ISL, ctx.branchB(), islAcct, Side.D, 30_000L)));
                if (settled) {
                    assertEquals(AccountingException.ErrorCode.RECIPROCAL_MISMATCH,
                            assertThrows(AccountingException.class, () -> LedgerService.post(conn, unwind)).errorCode());
                    conn.rollback();
                } else {
                    LedgerService.post(conn, unwind);
                    conn.commit();
                    try (var query = conn.prepareStatement("SELECT state FROM ledger.reciprocal_pair WHERE run=? AND id=?")) {
                        query.setObject(1, ctx.run());
                        query.setObject(2, pair);
                        try (var rs = query.executeQuery()) {
                            assertTrue(rs.next());
                            assertEquals("REVERSED", rs.getString(1));
                        }
                    }
                }
            }

            // Adversarial: unmatched reciprocal pair (only 2120 leg without 1120) must fail at DB commit
            UUID badPair = UUID.randomUUID();
            LedgerService.createReciprocalPair(conn, ctx.run(), badPair, UUID.randomUUID(), Book.CONV, Book.ISL, 5_000L, null, ctx.actor(), ctx.correlation());
            LedgerService.post(conn, PostingRequest.ordinary(
                ctx.run(), "xbook-bad-leg", "J03:v1", ctx.period().id(), ctx.period().businessDate(),
                AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(70), "bad-leg", ctx.actor(), UUID.randomUUID(),
                List.of(
                    PostingLine.forAccount("2010", Book.CONV, ctx.branchA(), convAcct, Side.D, 5_000L),
                    PostingLine.forGl("2120", Book.CONV, ctx.branchA(), Side.C, 5_000L, LineDetailRef.pair(badPair))
                )
            ));
            assertThrows(java.sql.SQLException.class, conn::commit);

            // 2. Reversals capped at original amount
            UUID origPayId = LedgerService.post(conn, PostingRequest.ordinary(
                ctx.run(), "rev-orig-10000", "J02:v1", ctx.period().id(), ctx.period().businessDate(),
                AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(80), "orig", ctx.actor(), UUID.randomUUID(),
                List.of(
                    PostingLine.forAccount("2010", Book.CONV, ctx.branchA(), convAcct, Side.D, 10_000L),
                    PostingLine.forCashUnit("1020", Book.CONV, ctx.branchA(), ctx.cashA(), Side.C, 10_000L)
                )
            )).journalId();
            conn.commit();

            // Reversing to an unrelated cash unit cannot pass just because totals match.
            assertEquals(AccountingException.ErrorCode.REVERSAL_EXCEEDED,
                assertThrows(AccountingException.class, () -> LedgerService.post(conn, new PostingRequest(
                ctx.run(), "rev-wrong-unit", JournalKind.REVERSAL, "J02:v1", ctx.period().id(), null, origPayId,
                ctx.period().businessDate(), AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(89), "wrong-unit",
                "EGP", ctx.actor(), UUID.randomUUID(),
                List.of(
                    PostingLine.forCashUnit("1020", Book.CONV, ctx.branchA(), UUID.randomUUID(), Side.D, 6_000L),
                    PostingLine.forAccount("2010", Book.CONV, ctx.branchA(), convAcct, Side.C, 6_000L)
                )
            ))).errorCode());
            conn.rollback();
            // Partial reversal 6,000 succeeds
            LedgerService.post(conn, new PostingRequest(
                ctx.run(), "rev-part-1", JournalKind.REVERSAL, "J02:v1", ctx.period().id(), null, origPayId,
                ctx.period().businessDate(), AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(90), "rev1",
                "EGP", ctx.actor(), UUID.randomUUID(),
                List.of(
                    PostingLine.forCashUnit("1020", Book.CONV, ctx.branchA(), ctx.cashA(), Side.D, 6_000L),
                    PostingLine.forAccount("2010", Book.CONV, ctx.branchA(), convAcct, Side.C, 6_000L)
                )
            ));
            conn.commit();

            // Second partial reversal 5,000 (total 11,000 > 10,000) rejected!
            AccountingException capEx = assertThrows(AccountingException.class, () -> LedgerService.post(conn, new PostingRequest(
                ctx.run(), "rev-part-over", JournalKind.REVERSAL, "J02:v1", ctx.period().id(), null, origPayId,
                ctx.period().businessDate(), AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(100), "rev-over",
                "EGP", ctx.actor(), UUID.randomUUID(),
                List.of(
                    PostingLine.forCashUnit("1020", Book.CONV, ctx.branchA(), ctx.cashA(), Side.D, 5_000L),
                    PostingLine.forAccount("2010", Book.CONV, ctx.branchA(), convAcct, Side.C, 5_000L)
                )
            )));
            assertEquals(AccountingException.ErrorCode.REVERSAL_EXCEEDED, capEx.errorCode());
            conn.rollback();

            // Final partial reversal 4,000 (total 10,000 == 10,000) succeeds
            LedgerService.post(conn, new PostingRequest(
                ctx.run(), "rev-part-2", JournalKind.REVERSAL, "J02:v1", ctx.period().id(), null, origPayId,
                ctx.period().businessDate(), AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(110), "rev2",
                "EGP", ctx.actor(), UUID.randomUUID(),
                List.of(
                    PostingLine.forCashUnit("1020", Book.CONV, ctx.branchA(), ctx.cashA(), Side.D, 4_000L),
                    PostingLine.forAccount("2010", Book.CONV, ctx.branchA(), convAcct, Side.C, 4_000L)
                )
            ));
            conn.commit();

            // 3. Period roll (OPEN -> CLOSING + next OPEN), freeze ordinary postings, allow close adjustment, resumable close & seal
            PeriodRecord.RollResult rolled = PeriodService.rollDate(
                conn, ctx.run(), ctx.period().id(), ctx.period().businessDate().plusDays(1),
                AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(3600), ctx.actor(), UUID.randomUUID()
            );
            conn.commit();
            assertEquals(PeriodState.CLOSING, rolled.closingPeriod().state());
            assertEquals(PeriodState.OPEN, rolled.nextOpenPeriod().state());

            // Ordinary posting to CLOSING period rejected
            PostingRequest ordinaryInClosing = PostingRequest.ordinary(
                ctx.run(), "ord-in-closing", "J02:v1", ctx.period().id(), ctx.period().businessDate(),
                AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(3700), "late-ord", ctx.actor(), UUID.randomUUID(),
                List.of(
                    PostingLine.forCashUnit("1020", Book.CONV, ctx.branchA(), ctx.cashA(), Side.D, 1_000L),
                    PostingLine.forAccount("2010", Book.CONV, ctx.branchA(), convAcct, Side.C, 1_000L)
                )
            );
            AccountingException closedEx = assertThrows(AccountingException.class, () -> LedgerService.post(conn, ordinaryInClosing));
            assertEquals(AccountingException.ErrorCode.PERIOD_CLOSED, closedEx.errorCode());
            conn.rollback();

            // Close adjustment to CLOSING period succeeds
            UUID feeEv = LedgerService.createEvidence(
                conn, ctx.run(), "PRICED_EVENT", "close-fee-1", 1,
                MoneyMath.sha256Hex("close-fee-1"), "close", ctx.actor(), ctx.correlation()
            );
            LedgerService.post(conn, new PostingRequest(
                ctx.run(), "close-adj-fee", JournalKind.CLOSE_ADJUSTMENT, "J11:v1", ctx.period().id(), null, null,
                ctx.period().businessDate(), AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(3800), "close-fee",
                "EGP", ctx.actor(), UUID.randomUUID(),
                List.of(
                    PostingLine.forAccount("2010", Book.CONV, ctx.branchA(), convAcct, Side.D, 500L),
                    PostingLine.forGl("4040", Book.CONV, ctx.branchA(), Side.C, 500L, LineDetailRef.evidence(feeEv))
                )
            ));
            conn.commit();

            // Simulate partial close step committed before interruption, then resume closeAndSealPeriod
            TrialBalance preCloseConv = LedgerService.trialBalance(conn, ctx.run(), Book.CONV, ctx.period().businessDate());
            PeriodService.recordCloseStep(
                conn, ctx.run(), ctx.period().id(), Book.CONV,
                PeriodService.STEP_VERIFY_TRIAL_BALANCE, "COMPLETED",
                "through:" + ctx.period().businessDate(), preCloseConv.digest(),
                ctx.actor(), UUID.randomUUID()
            );
            conn.commit();

            assertThrows(AccountingException.class, () -> PeriodService.closeAndSealPeriod(
                conn, ctx.run(), ctx.period().id(), List.of(Book.CONV),
                AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(3999), ctx.actor(), UUID.randomUUID()));
            conn.rollback();
            PeriodRecord.CloseReport report1 = PeriodService.closeAndSealPeriod(
                conn, ctx.run(), ctx.period().id(), List.of(Book.CONV, Book.ISL),
                AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(4000), ctx.actor(), UUID.randomUUID()
            );
            conn.commit();
            assertEquals(PeriodState.SEALED, report1.sealedPeriod().state());
            assertEquals(8, report1.steps().size());

            PositionService.createPosition(conn, ctx.run(), UUID.randomUUID(), Book.CONV, 0L, null, ctx.actor(), ctx.correlation());
            conn.commit();
            LedgerService.post(conn, PostingRequest.ordinary(
                ctx.run(), "next-day-deposit", "J02:v1", rolled.nextOpenPeriod().id(), rolled.nextOpenPeriod().businessDate(),
                AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(86400), "next-day", ctx.actor(), UUID.randomUUID(),
                List.of(PostingLine.forCashUnit("1020", Book.CONV, ctx.branchA(), ctx.cashA(), Side.D, 500L),
                        PostingLine.forAccount("2010", Book.CONV, ctx.branchA(), convAcct, Side.C, 500L))));
            conn.commit();
            try (var update = conn.prepareStatement("UPDATE ledger.close_step SET digest = digest WHERE run = ?")) {
                update.setObject(1, ctx.run());
                assertEquals("55000", assertThrows(java.sql.SQLException.class, update::executeUpdate).getSQLState());
            }
            conn.rollback();
            // Re-running closeAndSealPeriod after seal is idempotent with identical consolidated digest
            PeriodRecord.CloseReport report2 = PeriodService.closeAndSealPeriod(
                conn, ctx.run(), ctx.period().id(), List.of(Book.CONV, Book.ISL),
                AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(4100), ctx.actor(), UUID.randomUUID()
            );
            conn.commit();
            assertEquals(report1.consolidatedDigest(), report2.consolidatedDigest());

            // SEALED period rejects even CLOSE_ADJUSTMENT
            PostingRequest adjInSealed = new PostingRequest(
                ctx.run(), "adj-in-sealed", JournalKind.CLOSE_ADJUSTMENT, "J11:v1", ctx.period().id(), null, null,
                ctx.period().businessDate(), AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(4200), "late-adj",
                "EGP", ctx.actor(), UUID.randomUUID(),
                List.of(
                    PostingLine.forAccount("2010", Book.CONV, ctx.branchA(), convAcct, Side.D, 100L),
                    PostingLine.forGl("4040", Book.CONV, ctx.branchA(), Side.C, 100L, LineDetailRef.evidence(feeEv))
                )
            );
            AccountingException sealedEx = assertThrows(AccountingException.class, () -> LedgerService.post(conn, adjInSealed));
            assertEquals(AccountingException.ErrorCode.PERIOD_CLOSED, sealedEx.errorCode());
            conn.rollback();

            // Verify both books remain balanced after full close
            assertEquals(BigInteger.ZERO,
                LedgerService.trialBalance(conn, ctx.run(), Book.CONV, ctx.period().businessDate()).byCode("2120").netNormalBalance());
            assertEquals(BigInteger.ZERO,
                LedgerService.trialBalance(conn, ctx.run(), Book.ISL, ctx.period().businessDate()).byCode("1120").netNormalBalance());
            assertTrue(PositionService.verifyPositions(conn, ctx.run()).isClean());
        }
    }

    private static String attemptWithdraw(
        AccountingTestSupport.RunContext ctx,
        UUID customer,
        long amount,
        String effect,
        CyclicBarrier barrier
    ) throws Exception {
        try (Connection c = AccountingTestSupport.openConnection()) {
            barrier.await();
            PostingRequest req = PostingRequest.ordinary(
                ctx.run(), effect, "J02:v1", ctx.period().id(), ctx.period().businessDate(),
                AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(5), effect, ctx.actor(), UUID.randomUUID(),
                List.of(
                    PostingLine.forAccount("2010", Book.CONV, ctx.branchB(), customer, Side.D, amount),
                    PostingLine.forCashUnit("1020", Book.CONV, ctx.branchB(), ctx.cashB(), Side.C, amount)
                )
            );
            LedgerService.post(c, req);
            c.commit();
            return "COMMITTED";
        } catch (AccountingException ex) {
            return ex.errorCode().name();
        }
    }

    private static String attemptOverdraftDraw(
        AccountingTestSupport.RunContext ctx,
        UUID customer,
        UUID payee,
        long amount,
        String effect,
        CyclicBarrier barrier
    ) throws Exception {
        try (Connection c = AccountingTestSupport.openConnection()) {
            barrier.await();
            PostingRequest req = PostingRequest.ordinary(
                ctx.run(), effect, "J07:v1", ctx.period().id(), ctx.period().businessDate(),
                AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(20), effect, ctx.actor(), UUID.randomUUID(),
                List.of(
                    PostingLine.forAccount("2010", Book.CONV, ctx.branchA(), customer, Side.D, amount),
                    PostingLine.forAccount("2010", Book.CONV, ctx.branchA(), payee, Side.C, amount)
                )
            );
            LedgerService.postWithOverdraftDraw(c, req, customer, ctx.branchA());
            c.commit();
            return "COMMITTED";
        } catch (AccountingException ex) {
            return ex.errorCode().name();
        }
    }
}
