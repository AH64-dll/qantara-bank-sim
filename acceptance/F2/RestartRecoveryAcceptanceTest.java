package bank.accounting;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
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

    private static final Instant CUTOFF = AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(3600);
    private static final Instant SEALED_AT = CUTOFF.plusSeconds(60);
    private static final String EFFECT_DEBIT_80 = "f2-recovery-debit-80";

    @Test
    void restartRetriesDebitOnceAndResumesDatedCloseAfterNextDayPosting() throws Exception {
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

            // Compute the uninterrupted reference on the exact same journals.
            // Roll back only the uncommitted seal, then persist one checkpoint.
            PeriodService.rollDate(conn, ctx.run(), ctx.period().id(), ctx.period().businessDate().plusDays(1),
                    CUTOFF, ctx.actor(), UUID.randomUUID());
            conn.commit();
            var reference = PeriodService.closeAndSealPeriod(conn, ctx.run(), ctx.period().id(),
                    List.of(Book.CONV, Book.ISL), SEALED_AT, ctx.actor(), UUID.randomUUID());
            checkClose(reference);
            p.setProperty("closeDigest", reference.consolidatedDigest());
            conn.rollback();
            var checkpoint = PeriodService.recordCloseStep(conn, ctx.run(), ctx.period().id(), Book.CONV,
                    PeriodService.STEP_VERIFY_TRIAL_BALANCE, "COMPLETED", "through:" + ctx.period().businessDate(),
                    tb.digest(), ctx.actor(), UUID.randomUUID());
            p.setProperty("checkpoint", checkpoint.id().toString());
            conn.commit();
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
            assertEquals(PeriodState.CLOSING, PeriodService.getPeriod(conn, run, periodId).orElseThrow().state());
            var checkpoints = PeriodService.listCloseSteps(conn, run, periodId);
            assertEquals(1, checkpoints.size());
            assertEquals(state.getProperty("checkpoint"), checkpoints.getFirst().id().toString());

            var next = PeriodService.getOpenPeriod(conn, run).orElseThrow();
            assertEquals(businessDate.plusDays(1), next.businessDate());
            LedgerService.post(conn, PostingRequest.ordinary(run, "next-deposit", "J02:v1", next.id(),
                    next.businessDate(), AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(86400),
                    "next-day", actor, UUID.randomUUID(), List.of(
                    PostingLine.forCashUnit("1020", Book.CONV, branchB, cashB, Side.D, 600L),
                    PostingLine.forAccount("2010", Book.CONV, branchB, customer, Side.C, 600L))));
            conn.commit();
            assertEquals(2600, PositionService.getPosition(conn, run, customer).orElseThrow().booked());
            var resumed = PeriodService.closeAndSealPeriod(conn, run, periodId,
                    List.of(Book.ISL, Book.CONV), SEALED_AT, actor, UUID.randomUUID());
            conn.commit();
            checkClose(resumed);
            assertTrue(resumed.steps().contains(checkpoints.getFirst()));
            assertEquals(state.getProperty("closeDigest"), resumed.consolidatedDigest());
            var replay = PeriodService.closeAndSealPeriod(conn, run, periodId,
                    List.of(Book.CONV, Book.ISL), SEALED_AT.plusSeconds(10), actor, UUID.randomUUID());
            assertEquals(resumed, replay);
            if ("verify".equals(System.getenv("BANK_RECOVERY_PHASE"))) {
                new ObjectMapper().writerWithDefaultPrettyPrinter().writeValue(
                        Path.of(System.getenv("EVIDENCE"), "report.json").toFile(), Map.of(
                                "policy", "ORG-1", "control", "EG06",
                                "uninterruptedDigest", state.getProperty("closeDigest"),
                                "resumedDigest", resumed.consolidatedDigest(),
                                "sealedReplayDigest", replay.consolidatedDigest(),
                                "cutoff", resumed.sealedPeriod().cutoff().toString(),
                                "sealedDepositPiastres", resumed.trialBalances().getFirst().byCode("2010")
                                        .netNormalBalance().toString(),
                                "liveDepositPiastres", Long.toString(PositionService.getPosition(conn, run, customer)
                                        .orElseThrow().booked()),
                                "steps", resumed.steps().size()));
            }
            assertEquals(2600, PositionService.getPosition(conn, run, customer).orElseThrow().booked());
            assertTrue(PositionService.verifyPositions(conn, run).isClean());
        }
    }

    private static void checkClose(PeriodRecord.CloseReport report) {
        assertEquals(PeriodState.SEALED, report.sealedPeriod().state());
        assertEquals(CUTOFF, report.sealedPeriod().cutoff());
        assertEquals(SEALED_AT, report.sealedPeriod().sealed());
        assertEquals(8, report.steps().size());
        assertEquals(List.of(Book.CONV, Book.ISL), report.trialBalances().stream().map(TrialBalance::book).toList());
        var conv = report.trialBalances().getFirst();
        assertEquals(BigInteger.valueOf(18000), conv.grossDebits());
        assertEquals(BigInteger.valueOf(18000), conv.grossCredits());
        assertEquals(BigInteger.valueOf(2000), conv.byCode("2010").netNormalBalance());
        assertEquals(BigInteger.valueOf(2000), conv.byCode("1020").netNormalBalance());
        assertEquals(BigInteger.ZERO, report.trialBalances().getLast().grossDebits());
        assertEquals(BigInteger.ZERO, report.trialBalances().getLast().grossCredits());
        var seals = report.steps().stream().filter(s -> s.step().equals(PeriodService.STEP_SEAL_DIGEST)).toList();
        assertEquals(2, seals.size());
        for (var seal : seals) {
            assertEquals("sealed:" + report.sealedPeriod().businessDate() +
                    ":journals=" + (seal.book() == Book.CONV ? 2 : 0), seal.checkpoint());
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
