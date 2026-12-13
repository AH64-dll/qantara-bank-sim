package bank.accounting;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * F2 Recovery check (TICKETS.md):
 * Commit 100 deposit + 80 debit (leaving 20), restart PostgreSQL via bank_stack restart,
 * retry the original 80-debit effect and verify idempotent replay with balance remaining 20.
 */
final class RestartRecoveryAcceptanceTest {

    private static final String EFFECT_DEBIT_80 = "f2-recovery-debit-80";

    @Test
    void restartAfterCommitAndRetryOriginalEffectKeepsBalanceAt20() throws Exception {
        String phase = System.getenv("BANK_RECOVERY_PHASE");
        String statePathStr = System.getenv("BANK_RECOVERY_STATE");

        if ("prepare".equals(phase)) {
            assertNotNull(statePathStr, "BANK_RECOVERY_STATE required when BANK_RECOVERY_PHASE=prepare");
            Properties state = prepareCommittedState();
            try (OutputStream out = Files.newOutputStream(Path.of(statePathStr))) {
                state.store(out, "F2 restart recovery checkpoint");
            }
        } else if ("verify".equals(phase)) {
            assertNotNull(statePathStr, "BANK_RECOVERY_STATE required when BANK_RECOVERY_PHASE=verify");
            Properties state = new Properties();
            try (InputStream in = Files.newInputStream(Path.of(statePathStr))) {
                state.load(in);
            }
            verifyPostRestartRetry(state);
        } else {
            // Standalone Gradle run: execute prepare and fresh-connection retry in sequence.
            Properties state = prepareCommittedState();
            verifyPostRestartRetry(state);
        }
    }

    private static Properties prepareCommittedState() throws Exception {
        try (Connection conn = AccountingTestSupport.openConnection()) {
            AccountingTestSupport.RunContext ctx = AccountingTestSupport.createRun(conn);
            UUID customer = UUID.randomUUID();
            PositionService.createPosition(conn, ctx.run(), customer, Book.CONV, 0L, null, ctx.actor(), ctx.correlation());
            conn.commit();

            AccountingTestSupport.depositCash(conn, ctx, customer, 10_000L, "f2-recovery-deposit-100");

            PostingRequest debit80 = buildDebit80(
                ctx.run(), ctx.period().id(), ctx.period().businessDate(),
                ctx.branchB(), ctx.cashB(), customer, ctx.actor(),
                AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(30)
            );
            PostingResult committed = LedgerService.post(conn, debit80);
            conn.commit();

            assertFalse(committed.idempotentReplay());
            AccountPosition pos = PositionService.getPosition(conn, ctx.run(), customer).orElseThrow();
            assertEquals(2_000L, pos.booked(), "Pre-restart balance must be 20 EGP (2,000 piastres)");
            TrialBalance tb = LedgerService.trialBalance(conn, ctx.run(), Book.CONV, ctx.period().businessDate());
            assertTrue(tb.isBalanced());

            Properties p = new Properties();
            p.setProperty("run", ctx.run().toString());
            p.setProperty("period", ctx.period().id().toString());
            p.setProperty("businessDate", ctx.period().businessDate().toString());
            p.setProperty("branchB", ctx.branchB().toString());
            p.setProperty("cashB", ctx.cashB().toString());
            p.setProperty("customer", customer.toString());
            p.setProperty("actor", ctx.actor().toString());
            p.setProperty("journalId", committed.journalId().toString());
            p.setProperty("trialDigest", tb.digest());
            return p;
        }
    }

    private static void verifyPostRestartRetry(Properties state) throws Exception {
        UUID run = UUID.fromString(state.getProperty("run"));
        UUID periodId = UUID.fromString(state.getProperty("period"));
        LocalDate businessDate = LocalDate.parse(state.getProperty("businessDate"));
        UUID branchB = UUID.fromString(state.getProperty("branchB"));
        UUID cashB = UUID.fromString(state.getProperty("cashB"));
        UUID customer = UUID.fromString(state.getProperty("customer"));
        UUID actor = UUID.fromString(state.getProperty("actor"));
        UUID expectedJournalId = UUID.fromString(state.getProperty("journalId"));
        String expectedDigest = state.getProperty("trialDigest");

        try (Connection conn = AccountingTestSupport.openConnection()) {
            // Retry the exact same economic effect with a fresh timestamp and correlation ID after DB restart.
            PostingRequest retryReq = buildDebit80(
                run, periodId, businessDate, branchB, cashB, customer, actor,
                Instant.parse("2026-03-01T09:00:00Z")
            );
            PostingResult replayed = LedgerService.post(conn, retryReq);
            conn.commit();

            assertTrue(replayed.idempotentReplay(), "Post-restart retry must replay idempotently");
            assertEquals(expectedJournalId, replayed.journalId(), "Post-restart journalId must match original");

            AccountPosition pos = PositionService.getPosition(conn, run, customer).orElseThrow();
            assertEquals(2_000L, pos.booked(), "Post-restart balance must remain 20 EGP (2,000 piastres)");
            assertEquals(2_000L, pos.available());

            assertTrue(PositionService.verifyPositions(conn, run).isClean(), "Rebuild must remain clean after restart");
            TrialBalance tb = LedgerService.trialBalance(conn, run, Book.CONV, businessDate);
            assertEquals(expectedDigest, tb.digest(), "Trial balance digest must be identical across restart");
        }
    }

    private static PostingRequest buildDebit80(
        UUID run,
        UUID periodId,
        LocalDate businessDate,
        UUID branchB,
        UUID cashB,
        UUID customer,
        UUID actor,
        Instant postedAt
    ) {
        return PostingRequest.ordinary(
            run, EFFECT_DEBIT_80, "J02:v1", periodId, businessDate, postedAt,
            "recovery-withdraw-80", actor, UUID.randomUUID(),
            List.of(
                PostingLine.forAccount("2010", Book.CONV, branchB, customer, Side.D, 8_000L),
                PostingLine.forCashUnit("1020", Book.CONV, branchB, cashB, Side.C, 8_000L)
            )
        );
    }
}
