package bank.accounting;

import java.math.BigInteger;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static bank.accounting.AccountingTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

final class PeriodSnapshotTest {
    private static final Instant CUTOFF = DEFAULT_INSTANT.plusSeconds(3600);

    private static UUID account(Connection writer, RunContext ctx) throws SQLException {
        UUID account = UUID.randomUUID();
        PositionService.createPosition(writer, ctx.run(), account, Book.CONV, 0L, null, ctx.actor(), ctx.correlation());
        writer.commit();
        return account;
    }

    private static void roll(Connection db, RunContext ctx, Instant cutoff) {
        PeriodService.rollDate(db, ctx.run(), ctx.period().id(), DEFAULT_DATE.plusDays(1),
                cutoff, ctx.actor(), UUID.randomUUID());
    }

    private static PeriodRecord.CloseReport seal(Connection db, RunContext ctx) {
        return PeriodService.closeAndSealPeriod(db, ctx.run(), ctx.period().id(),
                List.of(Book.CONV, Book.ISL), CUTOFF.plusSeconds(600), ctx.actor(), UUID.randomUUID());
    }

    private static void assertRetry(AccountingException ex) {
        assertEquals(AccountingException.ErrorCode.SERIALIZATION_FAILURE, ex.errorCode());
        assertEquals("40001", assertInstanceOf(SQLException.class, ex.getCause()).getSQLState());
    }

    @ParameterizedTest
    @ValueSource(ints = {Connection.TRANSACTION_REPEATABLE_READ, Connection.TRANSACTION_SERIALIZABLE})
    void staleRollCannotExcludeCommittedDepositFromCutoff(int isolation) throws Exception {
        try (var writer = openConnection(); var closer = openConnection()) {
            var ctx = createRun(writer);
            UUID customer = account(writer, ctx);
            closer.setTransactionIsolation(isolation);
            assertTrue(PeriodService.getOpenPeriod(closer, ctx.run()).isPresent());
            depositCash(writer, ctx, customer, 10000, "before-roll");
            assertRetry(assertThrows(AccountingException.class, () ->
                    roll(closer, ctx, DEFAULT_INSTANT.minusSeconds(1))));
            closer.rollback();
            assertTrue(PeriodService.getOpenPeriod(closer, ctx.run()).isPresent());
            assertThrows(AccountingException.class, () -> roll(closer, ctx, DEFAULT_INSTANT.minusSeconds(1)));
            closer.rollback();
            roll(closer, ctx, CUTOFF);
            closer.commit();
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {Connection.TRANSACTION_REPEATABLE_READ, Connection.TRANSACTION_SERIALIZABLE})
    void staleSealCannotOmitNewlyCommittedClosingFee(int isolation) throws Exception {
        try (var writer = openConnection(); var closer = openConnection()) {
            var ctx = createRun(writer);
            UUID customer = account(writer, ctx);
            depositCash(writer, ctx, customer, 10000, "deposit");
            roll(writer, ctx, CUTOFF);
            writer.commit();
            closer.setTransactionIsolation(isolation);
            assertEquals(PeriodState.CLOSING, PeriodService.getPeriod(closer, ctx.run(), ctx.period().id())
                    .orElseThrow().state());
            var evidence = LedgerService.createEvidence(writer, ctx.run(), "PRICED_EVENT", "fee-1", 1,
                    MoneyMath.sha256Hex("fee-1"), "close", ctx.actor(), ctx.correlation());
            LedgerService.post(writer, new PostingRequest(ctx.run(), "fee", JournalKind.CLOSE_ADJUSTMENT,
                    "J11:v1", ctx.period().id(), null, null, DEFAULT_DATE, CUTOFF.plusSeconds(5),
                    "fee-1", "EGP", ctx.actor(), UUID.randomUUID(), List.of(
                    PostingLine.forAccount("2010", Book.CONV, ctx.branchA(), customer, Side.D, 500L),
                    PostingLine.forGl("4040", Book.CONV, ctx.branchA(), Side.C, 500L, LineDetailRef.evidence(evidence)))));
            writer.commit();
            assertRetry(assertThrows(AccountingException.class, () -> seal(closer, ctx)));
            closer.rollback();
            assertTrue(PeriodService.listCloseSteps(closer, ctx.run(), ctx.period().id()).isEmpty());
            var report = seal(closer, ctx);
            closer.commit();
            var totals = report.trialBalances().getFirst();
            assertEquals(Book.CONV, totals.book());
            assertEquals(BigInteger.valueOf(10500), totals.grossDebits());
            assertEquals(totals.grossDebits(), totals.grossCredits());
            assertEquals(report.consolidatedDigest(), seal(writer, ctx).consolidatedDigest());
        }
    }
}
