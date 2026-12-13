package bank.accounting;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

final class AccountingTestSupport {

    static final LocalDate DEFAULT_DATE = LocalDate.of(2026, 3, 1);
    static final Instant DEFAULT_INSTANT = Instant.parse("2026-03-01T08:00:00Z");
    static final String DEFAULT_DIGEST = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    private AccountingTestSupport() {}

    static Connection openConnection() throws SQLException {
        String url = requireEnv("BANK_DB_URL");
        String user = requireEnv("BANK_DB_USER");
        String password = requireEnv("BANK_DB_PASSWORD");
        Connection conn = DriverManager.getConnection(url, user, password);
        conn.setAutoCommit(false);
        return conn;
    }

    private static String requireEnv(String key) {
        String val = System.getenv(key);
        if (val == null || val.isBlank()) {
            throw new IllegalStateException("UNPROVISIONED: missing required environment variable " + key);
        }
        return val;
    }

    static RunContext createRun(Connection conn, LocalDate businessDate) throws SQLException {
        UUID run = UUID.randomUUID();
        UUID actor = UUID.randomUUID();
        UUID correlation = UUID.randomUUID();
        UUID branchA = UUID.randomUUID();
        UUID branchB = UUID.randomUUID();
        UUID cashA = UUID.randomUUID();
        UUID cashB = UUID.randomUUID();

        try (PreparedStatement ps = conn.prepareStatement("""
            INSERT INTO integration.run (id, entity, calendar, policy, fixture_digest)
            VALUES (?, 'EGBANK-SIM', 'Africa/Cairo', 'ORG-1', ?)
            """)) {
            ps.setObject(1, run);
            ps.setString(2, DEFAULT_DIGEST);
            ps.executeUpdate();
        }

        ChartCatalog.seedChart(conn, run, businessDate, actor, correlation);
        PeriodRecord period = PeriodService.openInitialPeriod(conn, run, businessDate, actor, correlation);
        conn.commit();
        return new RunContext(run, period, actor, correlation, branchA, branchB, cashA, cashB);
    }

    static RunContext createRun(Connection conn) throws SQLException {
        return createRun(conn, DEFAULT_DATE);
    }

    static UUID depositCash(
        Connection conn,
        RunContext ctx,
        UUID accountId,
        long amount,
        String effect
    ) throws SQLException {
        PostingRequest req = PostingRequest.ordinary(
            ctx.run(),
            effect,
            "J02:v1",
            ctx.period().id(),
            ctx.period().businessDate(),
            DEFAULT_INSTANT,
            "dep:" + effect,
            ctx.actor(),
            UUID.randomUUID(),
            java.util.List.of(
                PostingLine.forCashUnit("1020", Book.CONV, ctx.branchA(), ctx.cashA(), Side.D, amount),
                PostingLine.forAccount("2010", Book.CONV, ctx.branchA(), accountId, Side.C, amount)
            )
        );
        PostingResult res = LedgerService.post(conn, req);
        conn.commit();
        return res.journalId();
    }

    record RunContext(
        UUID run,
        PeriodRecord period,
        UUID actor,
        UUID correlation,
        UUID branchA,
        UUID branchB,
        UUID cashA,
        UUID cashB
    ) {}
}
