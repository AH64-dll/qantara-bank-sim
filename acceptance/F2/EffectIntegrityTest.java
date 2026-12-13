package bank.accounting;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class EffectIntegrityTest {
    @Test
    void terminalPairStateRequiresMatchingJournal() throws Exception {
        try (Connection c = AccountingTestSupport.openConnection()) {
            var ctx = AccountingTestSupport.createRun(c);
            UUID pair = UUID.randomUUID();
            LedgerService.createReciprocalPair(c, ctx.run(), pair, UUID.randomUUID(),
                Book.CONV, Book.ISL, 100, null, ctx.actor(), ctx.correlation());
            c.commit();
            for (String state : List.of("SETTLED", "REVERSED")) {
                try (var update = c.prepareStatement(
                        "UPDATE ledger.reciprocal_pair SET state=? WHERE run=? AND id=? AND state='OPEN'")) {
                    update.setString(1, state);
                    update.setObject(2, ctx.run());
                    update.setObject(3, pair);
                    assertEquals(1, update.executeUpdate());
                }
                var failure = assertThrows(SQLException.class, c::commit);
                assertEquals("23514", failure.getSQLState());
                assertTrue(failure.getMessage().contains("Reciprocal pair"));
                c.rollback();
            }
        }
    }

    @Test
    void reversalPreservesServicingBranchAndInstruction() throws Exception {
        try (Connection c = AccountingTestSupport.openConnection()) {
            var ctx = AccountingTestSupport.createRun(c);
            UUID account = UUID.randomUUID(), instruction = UUID.randomUUID();
            PositionService.createPosition(c, ctx.run(), account, Book.CONV, 0, null, ctx.actor(), ctx.correlation());
            var lines = List.of(
                PostingLine.forCashUnit("1020", Book.CONV, ctx.branchA(), ctx.cashA(), Side.D, 100),
                new PostingLine("2010", Book.CONV, ctx.branchA(), ctx.branchB(), account, null,
                    Side.C, 100, List.of(LineDetailRef.instruction(instruction))));
            var deposit = PostingRequest.ordinary(ctx.run(), "deposit", "J01:v1", ctx.period().id(),
                ctx.period().businessDate(), AccountingTestSupport.DEFAULT_INSTANT, "deposit",
                ctx.actor(), ctx.correlation(), lines);
            var original = LedgerService.post(c, deposit);
            c.commit();
            for (String variant : List.of("branch", "instruction", "valid")) {
                var reversal = new PostingRequest(ctx.run(), variant, JournalKind.REVERSAL, "J01:v1",
                    ctx.period().id(), null, original.journalId(), ctx.period().businessDate(),
                    AccountingTestSupport.DEFAULT_INSTANT, variant, "EGP", ctx.actor(), UUID.randomUUID(),
                    List.of(PostingLine.forCashUnit("1020", Book.CONV, ctx.branchA(), ctx.cashA(), Side.C, 100),
                        new PostingLine("2010", Book.CONV, ctx.branchA(),
                            variant.equals("branch") ? ctx.branchA() : ctx.branchB(), account, null, Side.D, 100,
                            List.of(LineDetailRef.instruction(variant.equals("instruction") ? UUID.randomUUID() : instruction)))));
                if (!variant.equals("valid")) {
                    assertEquals(AccountingException.ErrorCode.REVERSAL_EXCEEDED,
                        assertThrows(AccountingException.class, () -> LedgerService.post(c, reversal)).errorCode());
                    c.rollback();
                    assertEquals(100, PositionService.getPosition(c, ctx.run(), account).orElseThrow().booked());
                    continue;
                }
                var reversed = LedgerService.post(c, reversal);
                c.commit();
                var nested = new PostingRequest(ctx.run(), "nested", JournalKind.REVERSAL, "J01:v1",
                    ctx.period().id(), null, reversed.journalId(), ctx.period().businessDate(),
                    AccountingTestSupport.DEFAULT_INSTANT, "nested", "EGP", ctx.actor(), UUID.randomUUID(), lines);
                assertEquals(AccountingException.ErrorCode.INVALID_REQUEST,
                    assertThrows(AccountingException.class, () -> LedgerService.post(c, nested)).errorCode());
                c.rollback();
                assertEquals(0, PositionService.getPosition(c, ctx.run(), account).orElseThrow().booked());
            }
        }
    }

    @Test
    void staleSerializableSnapshotRetriesSameEffectExactlyOnce() throws Exception {
        try (Connection winner = AccountingTestSupport.openConnection();
             Connection stale = AccountingTestSupport.openConnection()) {
            var ctx = AccountingTestSupport.createRun(winner);
            var evidence = LedgerService.createEvidence(winner, ctx.run(), "OPENING_ALLOCATION",
                "opening", 1, MoneyMath.sha256Hex("opening"), "bootstrap", ctx.actor(), ctx.correlation());
            winner.commit();
            stale.setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);
            // Establish the old snapshot before the other transaction commits.
            try (var st = stale.createStatement()) {
                st.execute("SELECT pg_current_snapshot()");
            }
            var req = PostingRequest.ordinary(ctx.run(), "capital", "J01:v1", ctx.period().id(),
                ctx.period().businessDate(), AccountingTestSupport.DEFAULT_INSTANT, "capital",
                ctx.actor(), ctx.correlation(), List.of(
                    PostingLine.forCashUnit("1020", Book.CONV, ctx.branchB(), ctx.cashB(), Side.D, 100),
                    PostingLine.forGl("3010", Book.CONV, ctx.branchB(), Side.C, 100, LineDetailRef.evidence(evidence))));
            var committed = LedgerService.post(winner, req);
            winner.commit();
            var failure = assertThrows(AccountingException.class, () -> LedgerService.post(stale, req));
            assertTrue(failure.isRetryable());
            assertEquals("40001", assertInstanceOf(SQLException.class, failure.getCause()).getSQLState());
            stale.rollback();
            var replay = LedgerService.post(stale, req);
            assertTrue(replay.idempotentReplay());
            assertEquals(committed.journalId(), replay.journalId());
            stale.commit();
        }
    }

    @Test
    void savingsCannotDrawCurrentAccountOverdraft() throws Exception {
        try (Connection c = AccountingTestSupport.openConnection()) {
            var ctx = AccountingTestSupport.createRun(c);
            UUID account = UUID.randomUUID();
            PositionService.createPosition(c, ctx.run(), account, Book.CONV, 100, UUID.randomUUID(),
                ctx.actor(), ctx.correlation());
            c.commit();
            var req = PostingRequest.ordinary(ctx.run(), "draw", "J02:v1", ctx.period().id(),
                ctx.period().businessDate(), AccountingTestSupport.DEFAULT_INSTANT, "draw",
                ctx.actor(), ctx.correlation(), List.of(
                    PostingLine.forAccount("2020", Book.CONV, ctx.branchA(), account, Side.D, 100),
                    PostingLine.forCashUnit("1020", Book.CONV, ctx.branchA(), ctx.cashA(), Side.C, 100)));
            assertEquals(AccountingException.ErrorCode.INVALID_REQUEST, assertThrows(AccountingException.class,
                () -> LedgerService.postWithOverdraftDraw(c, req, account, ctx.branchA())).errorCode());
            assertEquals(0, PositionService.getPosition(c, ctx.run(), account).orElseThrow().overdraftUtilized());
        }
    }
}
