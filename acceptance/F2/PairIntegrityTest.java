package bank.accounting;

import java.math.BigInteger;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * EG02/EG06 ORG-1 acceptance coverage for reciprocal pair single-use lifecycle,
 * direct clearing rejection, detail GL restriction, race serialization and
 * savepoint-atomic rollback on caught posting failures.
 */
final class PairIntegrityTest {

    @Test
    void singleUseOpeningRejectedOnSecondOpenViaApiAndDbBypass() throws Exception {
        try (Connection c = AccountingTestSupport.openConnection()) {
            var ctx = AccountingTestSupport.createRun(c);
            UUID convAcct = UUID.randomUUID(), islAcct = UUID.randomUUID();
            PositionService.createPosition(c, ctx.run(), convAcct, Book.CONV, 0L, null, ctx.actor(), ctx.correlation());
            PositionService.createPosition(c, ctx.run(), islAcct, Book.ISL, 0L, null, ctx.actor(), ctx.correlation());
            c.commit();
            AccountingTestSupport.depositCash(c, ctx, convAcct, 100_000L, "pair-single-dep");

            UUID pairId = UUID.randomUUID();
            LedgerService.createReciprocalPair(
                c, ctx.run(), pairId, UUID.randomUUID(), Book.CONV, Book.ISL, 10_000L, null, ctx.actor(), ctx.correlation()
            );
            LedgerService.post(c, j03Open(ctx, "pair-open-1", pairId, convAcct, islAcct, 10_000L, AccountingTestSupport.DEFAULT_INSTANT));
            c.commit();

            // Second ordinary opening via API must fail immediately.
            AccountingException dupApi = assertThrows(AccountingException.class, () ->
                LedgerService.post(c, j03Open(ctx, "pair-open-2", pairId, convAcct, islAcct, 10_000L,
                    AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(10)))
            );
            assertEquals(AccountingException.ErrorCode.RECIPROCAL_MISMATCH, dupApi.errorCode());
            c.rollback();

            // Second ordinary opening in the same transaction as the first must also fail,
            // while leaving the first opening intact via savepoint rollback.
            UUID pairSameTx = UUID.randomUUID();
            LedgerService.createReciprocalPair(
                c, ctx.run(), pairSameTx, UUID.randomUUID(), Book.CONV, Book.ISL, 5_000L, null, ctx.actor(), ctx.correlation()
            );
            LedgerService.post(c, j03Open(ctx, "pair-sametx-open-1", pairSameTx, convAcct, islAcct, 5_000L,
                AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(15)));
            AccountingException dupSameTx = assertThrows(AccountingException.class, () ->
                LedgerService.post(c, j03Open(ctx, "pair-sametx-open-2", pairSameTx, convAcct, islAcct, 5_000L,
                    AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(16)))
            );
            assertEquals(AccountingException.ErrorCode.RECIPROCAL_MISMATCH, dupSameTx.errorCode());
            c.commit();
            assertEquals(1, countPairJournals(c, ctx.run(), pairSameTx));

            // Direct DB bypass attempting a second opening journal for pairId must fail at commit.
            insertRawPairJournal(c, ctx, "raw-open-dup", "ORDINARY", null, pairId, 10_000L,
                true, "1020", "1020", null);
            SQLException dupDb = assertThrows(SQLException.class, c::commit);
            assertEquals("23514", dupDb.getSQLState());
            c.rollback();

            assertEquals(1, countPairJournals(c, ctx.run(), pairId));
            assertEquals("OPEN", pairState(c, ctx.run(), pairId));
            assertEquals(BigInteger.valueOf(10_000L), pairNet2120(c, ctx.run(), pairId));
            assertEquals(BigInteger.valueOf(10_000L), pairNet1120(c, ctx.run(), pairId));
        }
    }

    @Test
    void directOrdinaryClearingRejectedEvenWithSameTxReopen() throws Exception {
        try (Connection c = AccountingTestSupport.openConnection()) {
            var ctx = AccountingTestSupport.createRun(c);
            UUID convAcct = UUID.randomUUID(), islAcct = UUID.randomUUID();
            PositionService.createPosition(c, ctx.run(), convAcct, Book.CONV, 0L, null, ctx.actor(), ctx.correlation());
            PositionService.createPosition(c, ctx.run(), islAcct, Book.ISL, 0L, null, ctx.actor(), ctx.correlation());
            UUID settleEv = LedgerService.createEvidence(
                c, ctx.run(), "SETTLEMENT_STATEMENT", "pair-clear-stmt", 1,
                MoneyMath.sha256Hex("pair-clear-stmt"), "clearing", ctx.actor(), ctx.correlation()
            );
            c.commit();
            AccountingTestSupport.depositCash(c, ctx, convAcct, 100_000L, "pair-clear-dep");

            UUID pairId = UUID.randomUUID();
            LedgerService.createReciprocalPair(
                c, ctx.run(), pairId, UUID.randomUUID(), Book.CONV, Book.ISL, 20_000L, null, ctx.actor(), ctx.correlation()
            );
            LedgerService.post(c, j03Open(ctx, "pair-clear-open", pairId, convAcct, islAcct, 20_000L,
                AccountingTestSupport.DEFAULT_INSTANT));
            c.commit();

            // 1. Direct ordinary clearing against 1020 via LedgerService.post must fail immediately.
            PostingRequest directCashClear = PostingRequest.ordinary(
                ctx.run(), "direct-clear-1020", "J03:v1", ctx.period().id(), ctx.period().businessDate(),
                AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(20), "direct-clear-1020",
                ctx.actor(), UUID.randomUUID(),
                List.of(
                    PostingLine.forGl("2120", Book.CONV, ctx.branchA(), Side.D, 20_000L, LineDetailRef.pair(pairId)),
                    PostingLine.forCashUnit("1020", Book.CONV, ctx.branchA(), ctx.cashA(), Side.C, 20_000L),
                    PostingLine.forCashUnit("1020", Book.ISL, ctx.branchB(), ctx.cashB(), Side.D, 20_000L),
                    PostingLine.forGl("1120", Book.ISL, ctx.branchB(), Side.C, 20_000L, LineDetailRef.pair(pairId))
                )
            );
            assertEquals(AccountingException.ErrorCode.RECIPROCAL_MISMATCH,
                assertThrows(AccountingException.class, () -> LedgerService.post(c, directCashClear)).errorCode());
            c.rollback();

            // 2. Direct ordinary clearing against 1100 via LedgerService.post (skipping settleReciprocalPair) must also fail.
            PostingRequest direct1100Clear = j03Settle(ctx, "direct-clear-1100", pairId, settleEv, 20_000L,
                AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(25));
            assertEquals(AccountingException.ErrorCode.RECIPROCAL_MISMATCH,
                assertThrows(AccountingException.class, () -> LedgerService.post(c, direct1100Clear)).errorCode());
            c.rollback();

            // 3. Wash 1100 settlement (gross 1100 >= amount but net 1100 = 0, actually clearing against 1020)
            // must fail via settleReciprocalPair AND via DB bypass.
            PostingRequest wash1100 = PostingRequest.ordinary(
                ctx.run(), "wash-1100-settle", "J03:v1", ctx.period().id(), ctx.period().businessDate(),
                AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(30), "wash-1100",
                ctx.actor(), UUID.randomUUID(),
                List.of(
                    PostingLine.forGl("2120", Book.CONV, ctx.branchA(), Side.D, 20_000L, LineDetailRef.pair(pairId)),
                    PostingLine.forGl("1100", Book.CONV, ctx.branchA(), Side.C, 20_000L, LineDetailRef.evidence(settleEv)),
                    PostingLine.forGl("1100", Book.CONV, ctx.branchA(), Side.D, 20_000L, LineDetailRef.evidence(settleEv)),
                    PostingLine.forCashUnit("1020", Book.CONV, ctx.branchA(), ctx.cashA(), Side.C, 20_000L),
                    PostingLine.forCashUnit("1020", Book.ISL, ctx.branchB(), ctx.cashB(), Side.D, 20_000L),
                    PostingLine.forGl("1100", Book.ISL, ctx.branchB(), Side.C, 20_000L, LineDetailRef.evidence(settleEv)),
                    PostingLine.forGl("1100", Book.ISL, ctx.branchB(), Side.D, 20_000L, LineDetailRef.evidence(settleEv)),
                    PostingLine.forGl("1120", Book.ISL, ctx.branchB(), Side.C, 20_000L, LineDetailRef.pair(pairId))
                )
            );
            assertEquals(AccountingException.ErrorCode.RECIPROCAL_MISMATCH,
                assertThrows(AccountingException.class,
                    () -> LedgerService.settleReciprocalPair(c, ctx.run(), pairId, wash1100)).errorCode());
            c.rollback();

            // 4. DB bypass: ordinary clearing 2120 D / 1120 C against 1020 without transition must fail at commit.
            insertRawPairJournal(c, ctx, "raw-clear-1020", "ORDINARY", null, pairId, 20_000L,
                false, "1020", "1020", null);
            SQLException rawClearEx = assertThrows(SQLException.class, c::commit);
            assertEquals("23514", rawClearEx.getSQLState());
            c.rollback();

            // 5. DB bypass: ordinary clearing against 1020 PLUS subsequent reopen in the SAME transaction
            // (restoring net = +amount while pair stays OPEN) must fail at commit.
            insertRawPairJournal(c, ctx, "raw-clear-then-reopen-1", "ORDINARY", null, pairId, 20_000L,
                false, "1020", "1020", null);
            insertRawPairJournal(c, ctx, "raw-clear-then-reopen-2", "ORDINARY", null, pairId, 20_000L,
                true, "1020", "1020", null);
            SQLException clearReopenEx = assertThrows(SQLException.class, c::commit);
            assertEquals("23514", clearReopenEx.getSQLState());
            c.rollback();

            // 6. DB bypass: wash 1100 settlement + manual state='SETTLED' must fail at commit.
            insertRawWash1100Settlement(c, ctx, "raw-wash-1100", pairId, settleEv, 20_000L);
            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE ledger.reciprocal_pair SET state='SETTLED', version=version+1 WHERE run=? AND id=?")) {
                ps.setObject(1, ctx.run());
                ps.setObject(2, pairId);
                ps.executeUpdate();
            }
            SQLException rawWashEx = assertThrows(SQLException.class, c::commit);
            assertEquals("23514", rawWashEx.getSQLState());
            c.rollback();

            // 7. Unopened pair cannot be settled via API or DB bypass.
            UUID unopenedPair = UUID.randomUUID();
            LedgerService.createReciprocalPair(
                c, ctx.run(), unopenedPair, UUID.randomUUID(), Book.CONV, Book.ISL, 7_000L, null, ctx.actor(), ctx.correlation()
            );
            c.commit();
            PostingRequest settleUnopened = j03Settle(ctx, "settle-unopened", unopenedPair, settleEv, 7_000L,
                AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(35));
            assertEquals(AccountingException.ErrorCode.RECIPROCAL_MISMATCH,
                assertThrows(AccountingException.class,
                    () -> LedgerService.settleReciprocalPair(c, ctx.run(), unopenedPair, settleUnopened)).errorCode());
            c.rollback();

            insertRawPairJournal(c, ctx, "raw-settle-unopened", "ORDINARY", null, unopenedPair, 7_000L,
                false, "1100", "1100", settleEv);
            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE ledger.reciprocal_pair SET state='SETTLED', version=version+1 WHERE run=? AND id=?")) {
                ps.setObject(1, ctx.run());
                ps.setObject(2, unopenedPair);
                ps.executeUpdate();
            }
            assertEquals("23514", assertThrows(SQLException.class, c::commit).getSQLState());
            c.rollback();

            assertEquals("OPEN", pairState(c, ctx.run(), pairId));
            assertEquals(1, countPairJournals(c, ctx.run(), pairId));
            assertEquals(BigInteger.valueOf(20_000L), pairNet2120(c, ctx.run(), pairId));
        }
    }

    @Test
    void validSettlementAndReversalRegressionsAndNoTerminalReuse() throws Exception {
        try (Connection c = AccountingTestSupport.openConnection()) {
            var ctx = AccountingTestSupport.createRun(c);
            UUID convAcct = UUID.randomUUID(), islAcct = UUID.randomUUID();
            PositionService.createPosition(c, ctx.run(), convAcct, Book.CONV, 0L, null, ctx.actor(), ctx.correlation());
            PositionService.createPosition(c, ctx.run(), islAcct, Book.ISL, 0L, null, ctx.actor(), ctx.correlation());
            UUID settleEv = LedgerService.createEvidence(
                c, ctx.run(), "SETTLEMENT_STATEMENT", "pair-term-stmt", 1,
                MoneyMath.sha256Hex("pair-term-stmt"), "clearing", ctx.actor(), ctx.correlation()
            );
            c.commit();
            AccountingTestSupport.depositCash(c, ctx, convAcct, 100_000L, "pair-term-dep");

            // --- Valid Settlement + Terminal Reuse Rejection ---
            UUID settledPair = UUID.randomUUID();
            LedgerService.createReciprocalPair(
                c, ctx.run(), settledPair, UUID.randomUUID(), Book.CONV, Book.ISL, 25_000L, null, ctx.actor(), ctx.correlation()
            );
            PostingResult openSettled = LedgerService.post(c, j03Open(
                ctx, "term-settle-open", settledPair, convAcct, islAcct, 25_000L, AccountingTestSupport.DEFAULT_INSTANT));
            c.commit();

            PostingRequest settleReq = j03Settle(
                ctx, "term-settle-clear", settledPair, settleEv, 25_000L, AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(30));
            PostingResult settledRes = LedgerService.settleReciprocalPair(c, ctx.run(), settledPair, settleReq);
            c.commit();
            assertFalse(settledRes.idempotentReplay());
            assertEquals("SETTLED", pairState(c, ctx.run(), settledPair));
            assertEquals(BigInteger.ZERO, pairNet2120(c, ctx.run(), settledPair));
            assertEquals(BigInteger.ZERO, pairNet1120(c, ctx.run(), settledPair));
            assertEquals(2, countPairJournals(c, ctx.run(), settledPair));

            // Idempotent settlement replay still succeeds.
            PostingResult settledReplay = LedgerService.settleReciprocalPair(c, ctx.run(), settledPair, settleReq);
            assertTrue(settledReplay.idempotentReplay());
            assertEquals(settledRes.journalId(), settledReplay.journalId());
            c.commit();

            // Reusing SETTLED pair via API fails.
            assertEquals(AccountingException.ErrorCode.RECIPROCAL_MISMATCH,
                assertThrows(AccountingException.class, () ->
                    LedgerService.post(c, j03Open(ctx, "settled-reuse-api", settledPair, convAcct, islAcct, 25_000L,
                        AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(40)))).errorCode());
            c.rollback();

            // Reversing either the opening journal or the settlement journal of a SETTLED pair fails.
            assertEquals(AccountingException.ErrorCode.RECIPROCAL_MISMATCH,
                assertThrows(AccountingException.class, () ->
                    LedgerService.post(c, j03Reverse(ctx, "settled-rev-open", openSettled.journalId(),
                        settledPair, convAcct, islAcct, 25_000L, AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(42)))).errorCode());
            c.rollback();

            PostingRequest revSettlement = new PostingRequest(
                ctx.run(), "settled-rev-settle", JournalKind.REVERSAL, "J03:v1",
                ctx.period().id(), null, settledRes.journalId(), ctx.period().businessDate(),
                AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(43), "rev-settle", "EGP",
                ctx.actor(), UUID.randomUUID(),
                List.of(
                    PostingLine.forGl("2120", Book.CONV, ctx.branchA(), Side.C, 25_000L, LineDetailRef.pair(settledPair)),
                    PostingLine.forGl("1100", Book.CONV, ctx.branchA(), Side.D, 25_000L, LineDetailRef.evidence(settleEv)),
                    PostingLine.forGl("1100", Book.ISL, ctx.branchB(), Side.C, 25_000L, LineDetailRef.evidence(settleEv)),
                    PostingLine.forGl("1120", Book.ISL, ctx.branchB(), Side.D, 25_000L, LineDetailRef.pair(settledPair))
                )
            );
            assertEquals(AccountingException.ErrorCode.RECIPROCAL_MISMATCH,
                assertThrows(AccountingException.class, () -> LedgerService.post(c, revSettlement)).errorCode());
            c.rollback();

            // DB bypass: open + clear in SAME tx on SETTLED pair (keeping net = 0!) must fail at commit.
            insertRawPairJournal(c, ctx, "settled-reuse-db-1", "ORDINARY", null, settledPair, 25_000L,
                true, "1020", "1020", null);
            insertRawPairJournal(c, ctx, "settled-reuse-db-2", "ORDINARY", null, settledPair, 25_000L,
                false, "1020", "1020", null);
            assertEquals("23514", assertThrows(SQLException.class, c::commit).getSQLState());
            c.rollback();

            // Metadata mutation on terminal SETTLED pair rejected.
            assertEquals("23514", assertThrows(SQLException.class, () -> {
                try (PreparedStatement ps = c.prepareStatement(
                        "UPDATE ledger.reciprocal_pair SET version = version + 1 WHERE run = ? AND id = ?")) {
                    ps.setObject(1, ctx.run());
                    ps.setObject(2, settledPair);
                    ps.executeUpdate();
                }
            }).getSQLState());
            c.rollback();

            // --- Valid Full Reversal + Terminal Reuse Rejection ---
            UUID revPair = UUID.randomUUID();
            LedgerService.createReciprocalPair(
                c, ctx.run(), revPair, UUID.randomUUID(), Book.CONV, Book.ISL, 15_000L, null, ctx.actor(), ctx.correlation()
            );
            PostingResult openRev = LedgerService.post(c, j03Open(
                ctx, "term-rev-open", revPair, convAcct, islAcct, 15_000L, AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(50)));
            c.commit();

            // Partial reversal of reciprocal pair fails immediately.
            assertEquals(AccountingException.ErrorCode.RECIPROCAL_MISMATCH,
                assertThrows(AccountingException.class, () ->
                    LedgerService.post(c, j03Reverse(ctx, "term-rev-partial", openRev.journalId(),
                        revPair, convAcct, islAcct, 5_000L, AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(52)))).errorCode());
            c.rollback();

            // DB bypass: inserting a full reversal journal WITHOUT transitioning pair state to REVERSED fails at commit.
            insertRawJ03Reversal(c, ctx, "raw-rev-no-state", openRev.journalId(), revPair, convAcct, islAcct, 15_000L);
            assertEquals("23514", assertThrows(SQLException.class, c::commit).getSQLState());
            c.rollback();

            // Valid full reversal via LedgerService.post transitions pair OPEN -> REVERSED with zero net.
            PostingRequest fullRevReq = j03Reverse(
                ctx, "term-rev-full", openRev.journalId(), revPair, convAcct, islAcct, 15_000L,
                AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(55));
            PostingResult revRes = LedgerService.post(c, fullRevReq);
            c.commit();
            assertEquals("REVERSED", pairState(c, ctx.run(), revPair));
            assertEquals(BigInteger.ZERO, pairNet2120(c, ctx.run(), revPair));
            assertEquals(BigInteger.ZERO, pairNet1120(c, ctx.run(), revPair));
            assertEquals(2, countPairJournals(c, ctx.run(), revPair));
            assertEquals(75_000L, PositionService.getPosition(c, ctx.run(), convAcct).orElseThrow().booked());
            assertEquals(25_000L, PositionService.getPosition(c, ctx.run(), islAcct).orElseThrow().booked());

            // Idempotent replay of full reversal succeeds.
            PostingResult revReplay = LedgerService.post(c, fullRevReq);
            assertTrue(revReplay.idempotentReplay());
            assertEquals(revRes.journalId(), revReplay.journalId());
            c.commit();

            // Terminal reuse of REVERSED pair via API or DB bypass (zero net same-tx open+clear) fails.
            assertEquals(AccountingException.ErrorCode.RECIPROCAL_MISMATCH,
                assertThrows(AccountingException.class, () ->
                    LedgerService.post(c, j03Open(ctx, "rev-reuse-api", revPair, convAcct, islAcct, 15_000L,
                        AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(60)))).errorCode());
            c.rollback();

            insertRawPairJournal(c, ctx, "rev-reuse-db-1", "ORDINARY", null, revPair, 15_000L,
                true, "1020", "1020", null);
            insertRawPairJournal(c, ctx, "rev-reuse-db-2", "ORDINARY", null, revPair, 15_000L,
                false, "1020", "1020", null);
            assertEquals("23514", assertThrows(SQLException.class, c::commit).getSQLState());
            c.rollback();

            // Settling a REVERSED pair fails.
            assertEquals(AccountingException.ErrorCode.RECIPROCAL_MISMATCH,
                assertThrows(AccountingException.class, () ->
                    LedgerService.settleReciprocalPair(c, ctx.run(), revPair,
                        j03Settle(ctx, "rev-then-settle", revPair, settleEv, 15_000L,
                            AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(62)))).errorCode());
            c.rollback();
        }
    }

    @Test
    void unrelatedPairDetailsRejectedOnNonReciprocalGlsIncludingDbBypass() throws Exception {
        try (Connection c = AccountingTestSupport.openConnection()) {
            var ctx = AccountingTestSupport.createRun(c);
            UUID convAcct = UUID.randomUUID(), islAcct = UUID.randomUUID();
            PositionService.createPosition(c, ctx.run(), convAcct, Book.CONV, 0L, null, ctx.actor(), ctx.correlation());
            PositionService.createPosition(c, ctx.run(), islAcct, Book.ISL, 0L, null, ctx.actor(), ctx.correlation());
            UUID feeEv = LedgerService.createEvidence(
                c, ctx.run(), "FEE_SCHEDULE", "fee-1", 1,
                MoneyMath.sha256Hex("fee-1"), "pricing", ctx.actor(), ctx.correlation()
            );
            c.commit();
            AccountingTestSupport.depositCash(c, ctx, convAcct, 50_000L, "detail-guard-dep");

            UUID openPair = UUID.randomUUID();
            LedgerService.createReciprocalPair(
                c, ctx.run(), openPair, UUID.randomUUID(), Book.CONV, Book.ISL, 10_000L, null, ctx.actor(), ctx.correlation()
            );
            LedgerService.post(c, j03Open(ctx, "detail-guard-open", openPair, convAcct, islAcct, 10_000L,
                AccountingTestSupport.DEFAULT_INSTANT));
            c.commit();

            // 1. API rejects PAIR detail attached to 2010.
            PostingRequest pairOn2010 = PostingRequest.ordinary(
                ctx.run(), "pair-on-2010", "J11:v1", ctx.period().id(), ctx.period().businessDate(),
                AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(10), "pair-on-2010",
                ctx.actor(), UUID.randomUUID(),
                List.of(
                    new PostingLine("2010", Book.CONV, ctx.branchA(), null, convAcct, null, Side.D, 500L,
                        List.of(LineDetailRef.pair(openPair))),
                    PostingLine.forGl("4040", Book.CONV, ctx.branchA(), Side.C, 500L, LineDetailRef.evidence(feeEv))
                )
            );
            assertEquals(AccountingException.ErrorCode.RECIPROCAL_MISMATCH,
                assertThrows(AccountingException.class, () -> LedgerService.post(c, pairOn2010)).errorCode());
            c.rollback();

            // 2. API rejects PAIR detail attached to 4040.
            PostingRequest pairOn4040 = PostingRequest.ordinary(
                ctx.run(), "pair-on-4040", "J11:v1", ctx.period().id(), ctx.period().businessDate(),
                AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(11), "pair-on-4040",
                ctx.actor(), UUID.randomUUID(),
                List.of(
                    PostingLine.forAccount("2010", Book.CONV, ctx.branchA(), convAcct, Side.D, 500L),
                    new PostingLine("4040", Book.CONV, ctx.branchA(), null, null, null, Side.C, 500L,
                        List.of(LineDetailRef.evidence(feeEv), LineDetailRef.pair(openPair)))
                )
            );
            assertEquals(AccountingException.ErrorCode.RECIPROCAL_MISMATCH,
                assertThrows(AccountingException.class, () -> LedgerService.post(c, pairOn4040)).errorCode());
            c.rollback();

            // 3. API rejects duplicate PAIR details on a single 2120 line.
            UUID otherPair = UUID.randomUUID();
            LedgerService.createReciprocalPair(
                c, ctx.run(), otherPair, UUID.randomUUID(), Book.CONV, Book.ISL, 1_000L, null, ctx.actor(), ctx.correlation()
            );
            c.commit();
            PostingRequest dupPairDetails = PostingRequest.ordinary(
                ctx.run(), "dup-pair-detail", "J03:v1", ctx.period().id(), ctx.period().businessDate(),
                AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(12), "dup-pair-detail",
                ctx.actor(), UUID.randomUUID(),
                List.of(
                    PostingLine.forAccount("2010", Book.CONV, ctx.branchA(), convAcct, Side.D, 1_000L),
                    new PostingLine("2120", Book.CONV, ctx.branchA(), null, null, null, Side.C, 1_000L,
                        List.of(
                            LineDetailRef.pair(otherPair),
                            new LineDetailRef("SECONDARY_PAIR", LineDetailRef.TargetKind.PAIR, openPair)
                        )),
                    PostingLine.forGl("1120", Book.ISL, ctx.branchB(), Side.D, 1_000L, LineDetailRef.pair(otherPair)),
                    PostingLine.forAccount("2010", Book.ISL, ctx.branchB(), islAcct, Side.C, 1_000L)
                )
            );
            assertEquals(AccountingException.ErrorCode.RECIPROCAL_MISMATCH,
                assertThrows(AccountingException.class, () -> LedgerService.post(c, dupPairDetails)).errorCode());
            c.rollback();

            // 4. DB bypass: inserting PAIR detail on 2010 or 4040 fails immediately on BEFORE INSERT trigger.
            for (String glCode : List.of("2010", "4040")) {
                UUID rawJournalId = insertRawJournalHeader(c, ctx, "raw-pair-on-" + glCode, "ORDINARY", null);
                UUID gl2010 = lookupGl(c, ctx.run(), "2010", Book.CONV);
                UUID gl4040 = lookupGl(c, ctx.run(), "4040", Book.CONV);
                insertRawLine(c, ctx, rawJournalId, 1, gl2010, Book.CONV, ctx.branchA(), convAcct, null, "D", 500L, 99);
                insertRawLine(c, ctx, rawJournalId, 2, gl4040, Book.CONV, ctx.branchA(), null, null, "C", 500L, null);
                insertRawEvidenceDetail(c, ctx, rawJournalId, 2, "EVIDENCE", feeEv);
                int targetSeq = "2010".equals(glCode) ? 1 : 2;
                SQLException ex = assertThrows(SQLException.class,
                    () -> insertRawPairDetail(c, ctx, rawJournalId, targetSeq, "EXTRA_PAIR", openPair));
                assertEquals("23514", ex.getSQLState());
                assertTrue(ex.getMessage().contains("Reciprocal pair"));
                c.rollback();
            }

            // 5. DB bypass: inserting a second PAIR detail on a 2120 line fails immediately.
            UUID rawDupDetailJournal = insertRawJournalHeader(c, ctx, "raw-dup-pair-detail", "ORDINARY", null);
            UUID gl2120 = lookupGl(c, ctx.run(), "2120", Book.CONV);
            insertRawLine(c, ctx, rawDupDetailJournal, 1, gl2120, Book.CONV, ctx.branchA(), null, null, "C", 1_000L, null);
            insertRawPairDetail(c, ctx, rawDupDetailJournal, 1, "RECIPROCAL_PAIR", otherPair);
            SQLException dupDetailEx = assertThrows(SQLException.class,
                () -> insertRawPairDetail(c, ctx, rawDupDetailJournal, 1, "EXTRA_PAIR", openPair));
            assertEquals("23514", dupDetailEx.getSQLState());
            c.rollback();

            // 6. Reversing an ordinary 2010/4040 fee journal leaves unrelated openPair untouched.
            PostingResult feeOrig = LedgerService.post(c, PostingRequest.ordinary(
                ctx.run(), "clean-fee-orig", "J11:v1", ctx.period().id(), ctx.period().businessDate(),
                AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(20), "clean-fee",
                ctx.actor(), UUID.randomUUID(),
                List.of(
                    PostingLine.forAccount("2010", Book.CONV, ctx.branchA(), convAcct, Side.D, 500L),
                    PostingLine.forGl("4040", Book.CONV, ctx.branchA(), Side.C, 500L, LineDetailRef.evidence(feeEv))
                )
            ));
            c.commit();

            LedgerService.post(c, new PostingRequest(
                ctx.run(), "clean-fee-rev", JournalKind.REVERSAL, "J11:v1",
                ctx.period().id(), null, feeOrig.journalId(), ctx.period().businessDate(),
                AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(25), "clean-fee-rev", "EGP",
                ctx.actor(), UUID.randomUUID(),
                List.of(
                    PostingLine.forAccount("2010", Book.CONV, ctx.branchA(), convAcct, Side.C, 500L),
                    PostingLine.forGl("4040", Book.CONV, ctx.branchA(), Side.D, 500L, LineDetailRef.evidence(feeEv))
                )
            ));
            c.commit();

            assertEquals("OPEN", pairState(c, ctx.run(), openPair));
            assertEquals(BigInteger.valueOf(10_000L), pairNet2120(c, ctx.run(), openPair));
        }
    }

    @Test
    void concurrentPairRacesSerializeStrictly() throws Exception {
        AccountingTestSupport.RunContext ctx;
        UUID convAcct = UUID.randomUUID(), islAcct = UUID.randomUUID();
        UUID settleEv;
        UUID raceOpenApiPair = UUID.randomUUID();
        UUID raceOpenRrPair = UUID.randomUUID();
        UUID raceSettleVsRevPair = UUID.randomUUID();
        UUID raceDoubleSettlePair = UUID.randomUUID();
        UUID openSettleVsRevJournal;

        try (Connection setup = AccountingTestSupport.openConnection()) {
            ctx = AccountingTestSupport.createRun(setup);
            PositionService.createPosition(setup, ctx.run(), convAcct, Book.CONV, 0L, null, ctx.actor(), ctx.correlation());
            PositionService.createPosition(setup, ctx.run(), islAcct, Book.ISL, 0L, null, ctx.actor(), ctx.correlation());
            settleEv = LedgerService.createEvidence(
                setup, ctx.run(), "SETTLEMENT_STATEMENT", "race-stmt", 1,
                MoneyMath.sha256Hex("race-stmt"), "clearing", ctx.actor(), ctx.correlation()
            );
            setup.commit();
            AccountingTestSupport.depositCash(setup, ctx, convAcct, 200_000L, "race-dep");

            LedgerService.createReciprocalPair(setup, ctx.run(), raceOpenApiPair, UUID.randomUUID(),
                Book.CONV, Book.ISL, 10_000L, null, ctx.actor(), ctx.correlation());
            LedgerService.createReciprocalPair(setup, ctx.run(), raceOpenRrPair, UUID.randomUUID(),
                Book.CONV, Book.ISL, 10_000L, null, ctx.actor(), ctx.correlation());
            LedgerService.createReciprocalPair(setup, ctx.run(), raceSettleVsRevPair, UUID.randomUUID(),
                Book.CONV, Book.ISL, 10_000L, null, ctx.actor(), ctx.correlation());
            LedgerService.createReciprocalPair(setup, ctx.run(), raceDoubleSettlePair, UUID.randomUUID(),
                Book.CONV, Book.ISL, 10_000L, null, ctx.actor(), ctx.correlation());

            openSettleVsRevJournal = LedgerService.post(setup, j03Open(
                ctx, "race-svr-open", raceSettleVsRevPair, convAcct, islAcct, 10_000L,
                AccountingTestSupport.DEFAULT_INSTANT)).journalId();
            LedgerService.post(setup, j03Open(
                ctx, "race-ds-open", raceDoubleSettlePair, convAcct, islAcct, 10_000L,
                AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(1)));
            setup.commit();
        }

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            // Race A: Two concurrent API openings on the same OPEN pair (READ COMMITTED).
            CyclicBarrier b1 = new CyclicBarrier(2);
            List<Future<Boolean>> openApiResults = pool.invokeAll(List.of(
                raceWorker(b1, Connection.TRANSACTION_READ_COMMITTED, c -> {
                    LedgerService.post(c, j03Open(ctx, "race-open-api-1", raceOpenApiPair, convAcct, islAcct,
                        10_000L, AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(10)));
                    c.commit();
                }),
                raceWorker(b1, Connection.TRANSACTION_READ_COMMITTED, c -> {
                    LedgerService.post(c, j03Open(ctx, "race-open-api-2", raceOpenApiPair, convAcct, islAcct,
                        10_000L, AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(10)));
                    c.commit();
                })
            ));
            assertEquals(1, countSuccesses(openApiResults));

            // Race B: Two concurrent raw SQL DB-bypass openings under REPEATABLE READ.
            CyclicBarrier b2 = new CyclicBarrier(2);
            List<Future<Boolean>> openRrResults = pool.invokeAll(List.of(
                raceWorker(b2, Connection.TRANSACTION_REPEATABLE_READ, c -> {
                    insertRawPairJournal(c, ctx, "race-open-rr-1", "ORDINARY", null, raceOpenRrPair,
                        10_000L, true, "1020", "1020", null);
                    c.commit();
                }),
                raceWorker(b2, Connection.TRANSACTION_REPEATABLE_READ, c -> {
                    insertRawPairJournal(c, ctx, "race-open-rr-2", "ORDINARY", null, raceOpenRrPair,
                        10_000L, true, "1020", "1020", null);
                    c.commit();
                })
            ));
            assertEquals(1, countSuccesses(openRrResults));

            // Race C: Concurrent settlement vs full reversal on the same opened pair.
            CyclicBarrier b3 = new CyclicBarrier(2);
            List<Future<Boolean>> settleVsRevResults = pool.invokeAll(List.of(
                raceWorker(b3, Connection.TRANSACTION_READ_COMMITTED, c -> {
                    LedgerService.settleReciprocalPair(c, ctx.run(), raceSettleVsRevPair,
                        j03Settle(ctx, "race-svr-settle", raceSettleVsRevPair, settleEv, 10_000L,
                            AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(20)));
                    c.commit();
                }),
                raceWorker(b3, Connection.TRANSACTION_READ_COMMITTED, c -> {
                    LedgerService.post(c, j03Reverse(ctx, "race-svr-rev", openSettleVsRevJournal,
                        raceSettleVsRevPair, convAcct, islAcct, 10_000L,
                        AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(20)));
                    c.commit();
                })
            ));
            assertEquals(1, countSuccesses(settleVsRevResults));

            // Race D: Two concurrent settlements with distinct effects on the same opened pair.
            CyclicBarrier b4 = new CyclicBarrier(2);
            List<Future<Boolean>> doubleSettleResults = pool.invokeAll(List.of(
                raceWorker(b4, Connection.TRANSACTION_READ_COMMITTED, c -> {
                    LedgerService.settleReciprocalPair(c, ctx.run(), raceDoubleSettlePair,
                        j03Settle(ctx, "race-ds-1", raceDoubleSettlePair, settleEv, 10_000L,
                            AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(30)));
                    c.commit();
                }),
                raceWorker(b4, Connection.TRANSACTION_READ_COMMITTED, c -> {
                    LedgerService.settleReciprocalPair(c, ctx.run(), raceDoubleSettlePair,
                        j03Settle(ctx, "race-ds-2", raceDoubleSettlePair, settleEv, 10_000L,
                            AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(30)));
                    c.commit();
                })
            ));
            assertEquals(1, countSuccesses(doubleSettleResults));
        } finally {
            pool.shutdownNow();
        }

        try (Connection verify = AccountingTestSupport.openConnection()) {
            assertEquals(1, countPairJournals(verify, ctx.run(), raceOpenApiPair));
            assertEquals(BigInteger.valueOf(10_000L), pairNet2120(verify, ctx.run(), raceOpenApiPair));
            assertEquals(BigInteger.valueOf(10_000L), pairNet1120(verify, ctx.run(), raceOpenApiPair));

            assertEquals(1, countPairJournals(verify, ctx.run(), raceOpenRrPair));
            assertEquals(BigInteger.valueOf(10_000L), pairNet2120(verify, ctx.run(), raceOpenRrPair));
            assertEquals(BigInteger.valueOf(10_000L), pairNet1120(verify, ctx.run(), raceOpenRrPair));

            String svrState = pairState(verify, ctx.run(), raceSettleVsRevPair);
            assertTrue("SETTLED".equals(svrState) || "REVERSED".equals(svrState));
            assertEquals(2, countPairJournals(verify, ctx.run(), raceSettleVsRevPair));
            assertEquals(BigInteger.ZERO, pairNet2120(verify, ctx.run(), raceSettleVsRevPair));
            assertEquals(BigInteger.ZERO, pairNet1120(verify, ctx.run(), raceSettleVsRevPair));

            assertEquals("SETTLED", pairState(verify, ctx.run(), raceDoubleSettlePair));
            assertEquals(2, countPairJournals(verify, ctx.run(), raceDoubleSettlePair));
            assertEquals(BigInteger.ZERO, pairNet2120(verify, ctx.run(), raceDoubleSettlePair));
            assertEquals(BigInteger.ZERO, pairNet1120(verify, ctx.run(), raceDoubleSettlePair));

            RebuildReport report = PositionService.verifyPositions(verify, ctx.run());
            assertTrue(report.isClean(), "Positions must match ledger after concurrent pair races");
        }
    }

    @Test
    void caughtPostingFailureRollsBackSavepointAtomicallyWithoutOrphanJournal() throws Exception {
        try (Connection c = AccountingTestSupport.openConnection()) {
            var ctx = AccountingTestSupport.createRun(c);
            UUID convAcct = UUID.randomUUID(), islAcct = UUID.randomUUID();
            PositionService.createPosition(c, ctx.run(), convAcct, Book.CONV, 0L, null, ctx.actor(), ctx.correlation());
            PositionService.createPosition(c, ctx.run(), islAcct, Book.ISL, 0L, null, ctx.actor(), ctx.correlation());
            UUID settleEv = LedgerService.createEvidence(
                c, ctx.run(), "SETTLEMENT_STATEMENT", "sp-stmt", 1,
                MoneyMath.sha256Hex("sp-stmt"), "clearing", ctx.actor(), ctx.correlation()
            );
            c.commit();

            // Post an original deposit with a specific servicing branch so a reversal with
            // the wrong servicing branch inserts journal+lines+details and then fails in verify_reversal
            // BEFORE step 10 updates accounts.position.
            PostingResult origDeposit = LedgerService.post(c, PostingRequest.ordinary(
                ctx.run(), "sp-orig-dep", "J02:v1", ctx.period().id(), ctx.period().businessDate(),
                AccountingTestSupport.DEFAULT_INSTANT, "sp-orig-dep", ctx.actor(), UUID.randomUUID(),
                List.of(
                    PostingLine.forCashUnit("1020", Book.CONV, ctx.branchA(), ctx.cashA(), Side.D, 10_000L),
                    new PostingLine("2010", Book.CONV, ctx.branchA(), ctx.branchB(), convAcct, null, Side.C, 10_000L, List.of())
                )
            ));
            c.commit();

            // 1. Inside a single caller transaction: post valid work, catch a mid-posting failure
            // (after insertJournal, before updatePositions), DO NOT rollback the caller connection,
            // post additional valid work, and commit.
            LedgerService.post(c, PostingRequest.ordinary(
                ctx.run(), "sp-before-valid", "J02:v1", ctx.period().id(), ctx.period().businessDate(),
                AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(10), "sp-before", ctx.actor(), UUID.randomUUID(),
                List.of(
                    PostingLine.forCashUnit("1020", Book.CONV, ctx.branchA(), ctx.cashA(), Side.D, 3_000L),
                    PostingLine.forAccount("2010", Book.CONV, ctx.branchA(), convAcct, Side.C, 3_000L)
                )
            ));

            String failedRevEffect = "sp-failed-rev-midpost";
            PostingRequest badReversal = new PostingRequest(
                ctx.run(), failedRevEffect, JournalKind.REVERSAL, "J02:v1",
                ctx.period().id(), null, origDeposit.journalId(), ctx.period().businessDate(),
                AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(12), "sp-bad-rev", "EGP",
                ctx.actor(), UUID.randomUUID(),
                List.of(
                    PostingLine.forCashUnit("1020", Book.CONV, ctx.branchA(), ctx.cashA(), Side.C, 10_000L),
                    // Wrong servicing branch (branchA instead of branchB) triggers verify_reversal failure after insertJournal.
                    new PostingLine("2010", Book.CONV, ctx.branchA(), ctx.branchA(), convAcct, null, Side.D, 10_000L, List.of())
                )
            );
            AccountingException caught = assertThrows(AccountingException.class, () -> LedgerService.post(c, badReversal));
            assertEquals(AccountingException.ErrorCode.REVERSAL_EXCEEDED, caught.errorCode());

            // Caller catches and commits unrelated valid work without calling c.rollback().
            LedgerService.post(c, PostingRequest.ordinary(
                ctx.run(), "sp-after-valid", "J02:v1", ctx.period().id(), ctx.period().businessDate(),
                AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(15), "sp-after", ctx.actor(), UUID.randomUUID(),
                List.of(
                    PostingLine.forCashUnit("1020", Book.CONV, ctx.branchA(), ctx.cashA(), Side.D, 2_000L),
                    PostingLine.forAccount("2010", Book.CONV, ctx.branchA(), convAcct, Side.C, 2_000L)
                )
            ));
            c.commit();

            // Verify zero orphan journal/line rows for the failed reversal and exact position parity.
            assertFalse(journalExists(c, ctx.run(), failedRevEffect),
                "Failed reversal journal must not survive in committed transaction");
            assertEquals(15_000L, PositionService.getPosition(c, ctx.run(), convAcct).orElseThrow().booked());
            RebuildReport report1 = PositionService.verifyPositions(c, ctx.run());
            assertTrue(report1.isClean(), "Accounts positions must have zero drift after caught posting failure");

            // 2. Caught failure during settleReciprocalPair must also leave zero journal and pair still OPEN.
            UUID pairId = UUID.randomUUID();
            LedgerService.createReciprocalPair(
                c, ctx.run(), pairId, UUID.randomUUID(), Book.CONV, Book.ISL, 5_000L, null, ctx.actor(), ctx.correlation()
            );
            LedgerService.post(c, j03Open(ctx, "sp-pair-open", pairId, convAcct, islAcct, 5_000L,
                AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(20)));
            c.commit();

            // Settlement with an insufficient-funds customer debit fails inside postInternal; caller catches and commits.
            String failedSettleEffect = "sp-failed-settle";
            PostingRequest badSettle = PostingRequest.ordinary(
                ctx.run(), failedSettleEffect, "J03:v1", ctx.period().id(), ctx.period().businessDate(),
                AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(25), "sp-bad-settle",
                ctx.actor(), UUID.randomUUID(),
                List.of(
                    PostingLine.forGl("2120", Book.CONV, ctx.branchA(), Side.D, 5_000L, LineDetailRef.pair(pairId)),
                    PostingLine.forGl("1100", Book.CONV, ctx.branchA(), Side.C, 5_000L, LineDetailRef.evidence(settleEv)),
                    PostingLine.forAccount("2010", Book.CONV, ctx.branchA(), convAcct, Side.D, 999_999L),
                    PostingLine.forCashUnit("1020", Book.CONV, ctx.branchA(), ctx.cashA(), Side.C, 999_999L),
                    PostingLine.forGl("1100", Book.ISL, ctx.branchB(), Side.D, 5_000L, LineDetailRef.evidence(settleEv)),
                    PostingLine.forGl("1120", Book.ISL, ctx.branchB(), Side.C, 5_000L, LineDetailRef.pair(pairId))
                )
            );
            assertEquals(AccountingException.ErrorCode.INSUFFICIENT_FUNDS,
                assertThrows(AccountingException.class,
                    () -> LedgerService.settleReciprocalPair(c, ctx.run(), pairId, badSettle)).errorCode());
            c.commit();

            assertFalse(journalExists(c, ctx.run(), failedSettleEffect));
            assertEquals("OPEN", pairState(c, ctx.run(), pairId));
            assertEquals(BigInteger.valueOf(5_000L), pairNet2120(c, ctx.run(), pairId));
            RebuildReport report2 = PositionService.verifyPositions(c, ctx.run());
            assertTrue(report2.isClean());
        }
    }

    // --- Helpers ---

    @FunctionalInterface
    private interface SqlAction {
        void run(Connection conn) throws Exception;
    }

    private static Callable<Boolean> raceWorker(CyclicBarrier barrier, int isolation, SqlAction action) {
        return () -> {
            try (Connection c = AccountingTestSupport.openConnection()) {
                c.setTransactionIsolation(isolation);
                // Anchor snapshot for REPEATABLE READ before barrier release.
                try (var st = c.createStatement()) {
                    st.execute("SELECT 1");
                }
                barrier.await();
                try {
                    action.run(c);
                    return true;
                } catch (AccountingException ex) {
                    try {
                        c.rollback();
                    } catch (SQLException ignored) {
                    }
                    assertTrue(
                        ex.errorCode() == AccountingException.ErrorCode.RECIPROCAL_MISMATCH
                            || ex.errorCode() == AccountingException.ErrorCode.SERIALIZATION_FAILURE
                            || ex.errorCode() == AccountingException.ErrorCode.REVERSAL_EXCEEDED,
                        "Unexpected race failure errorCode=" + ex.errorCode() + ": " + ex.getMessage()
                    );
                    return false;
                } catch (SQLException ex) {
                    try {
                        c.rollback();
                    } catch (SQLException ignored) {
                    }
                    assertTrue(
                        "23514".equals(ex.getSQLState()) || "40001".equals(ex.getSQLState()) || "40P01".equals(ex.getSQLState()),
                        "Unexpected race SQLState=" + ex.getSQLState() + ": " + ex.getMessage()
                    );
                    return false;
                }
            }
        };
    }

    private static int countSuccesses(List<Future<Boolean>> futures) throws Exception {
        int ok = 0;
        for (Future<Boolean> f : futures) {
            if (Boolean.TRUE.equals(f.get())) {
                ok++;
            }
        }
        return ok;
    }

    private static PostingRequest j03Open(
        AccountingTestSupport.RunContext ctx,
        String effect,
        UUID pairId,
        UUID convAcct,
        UUID islAcct,
        long amount,
        Instant postedAt
    ) {
        return PostingRequest.ordinary(
            ctx.run(), effect, "J03:v1", ctx.period().id(), ctx.period().businessDate(),
            postedAt, effect, ctx.actor(), UUID.randomUUID(),
            List.of(
                PostingLine.forAccount("2010", Book.CONV, ctx.branchA(), convAcct, Side.D, amount),
                PostingLine.forGl("2120", Book.CONV, ctx.branchA(), Side.C, amount, LineDetailRef.pair(pairId)),
                PostingLine.forGl("1120", Book.ISL, ctx.branchB(), Side.D, amount, LineDetailRef.pair(pairId)),
                PostingLine.forAccount("2010", Book.ISL, ctx.branchB(), islAcct, Side.C, amount)
            )
        );
    }

    private static PostingRequest j03Settle(
        AccountingTestSupport.RunContext ctx,
        String effect,
        UUID pairId,
        UUID settleEv,
        long amount,
        Instant postedAt
    ) {
        return PostingRequest.ordinary(
            ctx.run(), effect, "J03:v1", ctx.period().id(), ctx.period().businessDate(),
            postedAt, effect, ctx.actor(), UUID.randomUUID(),
            List.of(
                PostingLine.forGl("2120", Book.CONV, ctx.branchA(), Side.D, amount, LineDetailRef.pair(pairId)),
                PostingLine.forGl("1100", Book.CONV, ctx.branchA(), Side.C, amount, LineDetailRef.evidence(settleEv)),
                PostingLine.forGl("1100", Book.ISL, ctx.branchB(), Side.D, amount, LineDetailRef.evidence(settleEv)),
                PostingLine.forGl("1120", Book.ISL, ctx.branchB(), Side.C, amount, LineDetailRef.pair(pairId))
            )
        );
    }

    private static PostingRequest j03Reverse(
        AccountingTestSupport.RunContext ctx,
        String effect,
        UUID originalJournalId,
        UUID pairId,
        UUID convAcct,
        UUID islAcct,
        long amount,
        Instant postedAt
    ) {
        return new PostingRequest(
            ctx.run(), effect, JournalKind.REVERSAL, "J03:v1",
            ctx.period().id(), null, originalJournalId, ctx.period().businessDate(),
            postedAt, effect, "EGP", ctx.actor(), UUID.randomUUID(),
            List.of(
                PostingLine.forAccount("2010", Book.CONV, ctx.branchA(), convAcct, Side.C, amount),
                PostingLine.forGl("2120", Book.CONV, ctx.branchA(), Side.D, amount, LineDetailRef.pair(pairId)),
                PostingLine.forGl("1120", Book.ISL, ctx.branchB(), Side.C, amount, LineDetailRef.pair(pairId)),
                PostingLine.forAccount("2010", Book.ISL, ctx.branchB(), islAcct, Side.D, amount)
            )
        );
    }

    private static UUID insertRawJournalHeader(
        Connection c,
        AccountingTestSupport.RunContext ctx,
        String effect,
        String kind,
        UUID originalJournalId
    ) throws SQLException {
        UUID id = LedgerService.deterministicJournalId(ctx.run(), effect);
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO ledger.journal
                    (run, id, effect, payload_digest, kind, rule, period, original, value_date, posted, source_ref, currency, actor, correlation)
                VALUES (?, ?, ?, ?, ?, 'J03:v1', ?, ?, ?, ?, ?, 'EGP', ?, ?)
                """)) {
            ps.setObject(1, ctx.run());
            ps.setObject(2, id);
            ps.setString(3, effect);
            ps.setString(4, MoneyMath.sha256Hex("raw:" + effect));
            ps.setString(5, kind);
            ps.setObject(6, ctx.period().id());
            ps.setObject(7, originalJournalId);
            ps.setDate(8, java.sql.Date.valueOf(ctx.period().businessDate()));
            ps.setTimestamp(9, Timestamp.from(AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(120)));
            ps.setString(10, effect);
            ps.setObject(11, ctx.actor());
            ps.setObject(12, UUID.randomUUID());
            ps.executeUpdate();
        }
        return id;
    }

    private static void insertRawLine(
        Connection c,
        AccountingTestSupport.RunContext ctx,
        UUID journalId,
        int seq,
        UUID glId,
        Book book,
        UUID branchId,
        UUID accountId,
        UUID cashUnitId,
        String side,
        long amount,
        Integer accountSeq
    ) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO ledger.line
                    (run, journal, seq, gl, book, branch, account, cash_unit, side, amount, account_seq, actor, correlation)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """)) {
            ps.setObject(1, ctx.run());
            ps.setObject(2, journalId);
            ps.setInt(3, seq);
            ps.setObject(4, glId);
            ps.setString(5, book.name());
            ps.setObject(6, branchId);
            ps.setObject(7, accountId);
            ps.setObject(8, cashUnitId);
            ps.setString(9, side);
            ps.setLong(10, amount);
            if (accountSeq == null) {
                ps.setNull(11, java.sql.Types.INTEGER);
            } else {
                ps.setInt(11, accountSeq);
            }
            ps.setObject(12, ctx.actor());
            ps.setObject(13, UUID.randomUUID());
            ps.executeUpdate();
        }
    }

    private static void insertRawPairDetail(
        Connection c,
        AccountingTestSupport.RunContext ctx,
        UUID journalId,
        int seq,
        String role,
        UUID pairId
    ) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO ledger.line_detail (run, journal, seq, role, pair, actor, correlation)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """)) {
            ps.setObject(1, ctx.run());
            ps.setObject(2, journalId);
            ps.setInt(3, seq);
            ps.setString(4, role);
            ps.setObject(5, pairId);
            ps.setObject(6, ctx.actor());
            ps.setObject(7, UUID.randomUUID());
            ps.executeUpdate();
        }
    }

    private static void insertRawEvidenceDetail(
        Connection c,
        AccountingTestSupport.RunContext ctx,
        UUID journalId,
        int seq,
        String role,
        UUID evidenceId
    ) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO ledger.line_detail (run, journal, seq, role, evidence, actor, correlation)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """)) {
            ps.setObject(1, ctx.run());
            ps.setObject(2, journalId);
            ps.setInt(3, seq);
            ps.setString(4, role);
            ps.setObject(5, evidenceId);
            ps.setObject(6, ctx.actor());
            ps.setObject(7, UUID.randomUUID());
            ps.executeUpdate();
        }
    }

    private static void insertRawPairJournal(
        Connection c,
        AccountingTestSupport.RunContext ctx,
        String effect,
        String kind,
        UUID originalJournalId,
        UUID pairId,
        long amount,
        boolean openingDirection,
        String convCounterGl,
        String islCounterGl,
        UUID evidenceId
    ) throws SQLException {
        UUID jId = insertRawJournalHeader(c, ctx, effect, kind, originalJournalId);
        UUID gl2120 = lookupGl(c, ctx.run(), "2120", Book.CONV);
        UUID gl1120 = lookupGl(c, ctx.run(), "1120", Book.ISL);
        UUID glConvCounter = lookupGl(c, ctx.run(), convCounterGl, Book.CONV);
        UUID glIslCounter = lookupGl(c, ctx.run(), islCounterGl, Book.ISL);

        String side2120 = openingDirection ? "C" : "D";
        String sideConvCounter = openingDirection ? "D" : "C";
        String side1120 = openingDirection ? "D" : "C";
        String sideIslCounter = openingDirection ? "C" : "D";

        insertRawLine(c, ctx, jId, 1, gl2120, Book.CONV, ctx.branchA(), null, null, side2120, amount, null);
        insertRawPairDetail(c, ctx, jId, 1, "RECIPROCAL_PAIR", pairId);
        insertRawLine(c, ctx, jId, 2, glConvCounter, Book.CONV, ctx.branchA(), null,
            "1020".equals(convCounterGl) ? ctx.cashA() : null, sideConvCounter, amount, null);
        if (evidenceId != null) {
            insertRawEvidenceDetail(c, ctx, jId, 2, "EVIDENCE", evidenceId);
        }
        insertRawLine(c, ctx, jId, 3, glIslCounter, Book.ISL, ctx.branchB(), null,
            "1020".equals(islCounterGl) ? ctx.cashB() : null, sideIslCounter, amount, null);
        if (evidenceId != null) {
            insertRawEvidenceDetail(c, ctx, jId, 3, "EVIDENCE", evidenceId);
        }
        insertRawLine(c, ctx, jId, 4, gl1120, Book.ISL, ctx.branchB(), null, null, side1120, amount, null);
        insertRawPairDetail(c, ctx, jId, 4, "RECIPROCAL_PAIR", pairId);
    }

    private static void insertRawWash1100Settlement(
        Connection c,
        AccountingTestSupport.RunContext ctx,
        String effect,
        UUID pairId,
        UUID settleEv,
        long amount
    ) throws SQLException {
        UUID jId = insertRawJournalHeader(c, ctx, effect, "ORDINARY", null);
        UUID gl2120 = lookupGl(c, ctx.run(), "2120", Book.CONV);
        UUID gl1100Conv = lookupGl(c, ctx.run(), "1100", Book.CONV);
        UUID gl1020Conv = lookupGl(c, ctx.run(), "1020", Book.CONV);
        UUID gl1020Isl = lookupGl(c, ctx.run(), "1020", Book.ISL);
        UUID gl1100Isl = lookupGl(c, ctx.run(), "1100", Book.ISL);
        UUID gl1120 = lookupGl(c, ctx.run(), "1120", Book.ISL);

        insertRawLine(c, ctx, jId, 1, gl2120, Book.CONV, ctx.branchA(), null, null, "D", amount, null);
        insertRawPairDetail(c, ctx, jId, 1, "RECIPROCAL_PAIR", pairId);
        insertRawLine(c, ctx, jId, 2, gl1100Conv, Book.CONV, ctx.branchA(), null, null, "C", amount, null);
        insertRawEvidenceDetail(c, ctx, jId, 2, "EVIDENCE", settleEv);
        insertRawLine(c, ctx, jId, 3, gl1100Conv, Book.CONV, ctx.branchA(), null, null, "D", amount, null);
        insertRawEvidenceDetail(c, ctx, jId, 3, "EVIDENCE", settleEv);
        insertRawLine(c, ctx, jId, 4, gl1020Conv, Book.CONV, ctx.branchA(), null, ctx.cashA(), "C", amount, null);

        insertRawLine(c, ctx, jId, 5, gl1020Isl, Book.ISL, ctx.branchB(), null, ctx.cashB(), "D", amount, null);
        insertRawLine(c, ctx, jId, 6, gl1100Isl, Book.ISL, ctx.branchB(), null, null, "C", amount, null);
        insertRawEvidenceDetail(c, ctx, jId, 6, "EVIDENCE", settleEv);
        insertRawLine(c, ctx, jId, 7, gl1100Isl, Book.ISL, ctx.branchB(), null, null, "D", amount, null);
        insertRawEvidenceDetail(c, ctx, jId, 7, "EVIDENCE", settleEv);
        insertRawLine(c, ctx, jId, 8, gl1120, Book.ISL, ctx.branchB(), null, null, "C", amount, null);
        insertRawPairDetail(c, ctx, jId, 8, "RECIPROCAL_PAIR", pairId);
    }

    private static void insertRawJ03Reversal(
        Connection c,
        AccountingTestSupport.RunContext ctx,
        String effect,
        UUID originalJournalId,
        UUID pairId,
        UUID convAcct,
        UUID islAcct,
        long amount
    ) throws SQLException {
        UUID jId = insertRawJournalHeader(c, ctx, effect, "REVERSAL", originalJournalId);
        UUID gl2010Conv = lookupGl(c, ctx.run(), "2010", Book.CONV);
        UUID gl2120 = lookupGl(c, ctx.run(), "2120", Book.CONV);
        UUID gl1120 = lookupGl(c, ctx.run(), "1120", Book.ISL);
        UUID gl2010Isl = lookupGl(c, ctx.run(), "2010", Book.ISL);

        insertRawLine(c, ctx, jId, 1, gl2010Conv, Book.CONV, ctx.branchA(), convAcct, null, "C", amount, 501);
        insertRawLine(c, ctx, jId, 2, gl2120, Book.CONV, ctx.branchA(), null, null, "D", amount, null);
        insertRawPairDetail(c, ctx, jId, 2, "RECIPROCAL_PAIR", pairId);
        insertRawLine(c, ctx, jId, 3, gl1120, Book.ISL, ctx.branchB(), null, null, "C", amount, null);
        insertRawPairDetail(c, ctx, jId, 3, "RECIPROCAL_PAIR", pairId);
        insertRawLine(c, ctx, jId, 4, gl2010Isl, Book.ISL, ctx.branchB(), islAcct, null, "D", amount, 501);
    }

    private static UUID lookupGl(Connection c, UUID run, String code, Book book) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT id FROM ledger.gl_account WHERE run = ? AND code = ? AND book = ?")) {
            ps.setObject(1, run);
            ps.setString(2, code);
            ps.setString(3, book.name());
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next(), "Missing GL " + code + " in " + book);
                return rs.getObject(1, UUID.class);
            }
        }
    }

    private static String pairState(Connection c, UUID run, UUID pairId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT state FROM ledger.reciprocal_pair WHERE run = ? AND id = ?")) {
            ps.setObject(1, run);
            ps.setObject(2, pairId);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                return rs.getString(1);
            }
        }
    }

    private static int countPairJournals(Connection c, UUID run, UUID pairId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT COUNT(DISTINCT journal) FROM ledger.line_detail WHERE run = ? AND pair = ?")) {
            ps.setObject(1, run);
            ps.setObject(2, pairId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    private static BigInteger pairNet2120(Connection c, UUID run, UUID pairId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("""
                SELECT COALESCE(SUM(CASE WHEN l.side = 'C' THEN l.amount::numeric ELSE -l.amount::numeric END), 0)
                FROM ledger.line_detail d
                JOIN ledger.line l ON l.run = d.run AND l.journal = d.journal AND l.seq = d.seq
                JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
                WHERE d.run = ? AND d.pair = ? AND g.code = '2120'
                """)) {
            ps.setObject(1, run);
            ps.setObject(2, pairId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getBigDecimal(1).toBigIntegerExact();
            }
        }
    }

    private static BigInteger pairNet1120(Connection c, UUID run, UUID pairId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("""
                SELECT COALESCE(SUM(CASE WHEN l.side = 'D' THEN l.amount::numeric ELSE -l.amount::numeric END), 0)
                FROM ledger.line_detail d
                JOIN ledger.line l ON l.run = d.run AND l.journal = d.journal AND l.seq = d.seq
                JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
                WHERE d.run = ? AND d.pair = ? AND g.code = '1120'
                """)) {
            ps.setObject(1, run);
            ps.setObject(2, pairId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getBigDecimal(1).toBigIntegerExact();
            }
        }
    }

    private static boolean journalExists(Connection c, UUID run, String effect) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT 1 FROM ledger.journal WHERE run = ? AND effect = ?")) {
            ps.setObject(1, run);
            ps.setString(2, effect);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }
}
