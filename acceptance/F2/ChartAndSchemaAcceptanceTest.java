package bank.accounting;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class ChartAndSchemaAcceptanceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void chartCatalogAndDatabaseMatchIndependentChartFixture() throws Exception {
        JsonNode fixture = MAPPER.readTree(Path.of("acceptance/fixtures/chart.json").toFile());
        assertTrue(fixture.isArray());
        assertEquals(50, fixture.size(), "Expected 50 posting leaf codes in independent chart fixture");

        try (Connection conn = AccountingTestSupport.openConnection()) {
            Map<String, String[]> dbRules = new HashMap<>();
            try (PreparedStatement ps = conn.prepareStatement(
                "SELECT code, name, normal_side, book_eligibility, class, required_detail_kind FROM ledger.chart_rule"
            ); ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    dbRules.put(rs.getString("code"), new String[] {
                        rs.getString("name"),
                        rs.getString("normal_side"),
                        rs.getString("book_eligibility")
                    });
                }
            }
            assertEquals(50, dbRules.size(), "ledger.chart_rule must hold all 50 canonical GL codes");
            assertEquals(50, ChartCatalog.rules().size(), "ChartCatalog must hold all 50 canonical GL codes");

            int expectedSeeded = 0;
            for (JsonNode item : fixture) {
                String code = item.get("code").asText();
                String name = item.get("name").asText();
                String expectedNormal = "Cr".equals(item.get("normal").asText()) ? "C" : "D";
                String expectedBook = item.get("book").asText();
                expectedSeeded += "B".equals(expectedBook) ? 2 : 1;

                String[] dbRow = dbRules.get(code);
                assertNotNull(dbRow, "Missing DB chart rule for " + code);
                assertEquals(name, dbRow[0], "DB name mismatch for " + code);
                assertEquals(expectedNormal, dbRow[1], "DB normal side mismatch for " + code);
                assertEquals(expectedBook, dbRow[2], "DB book eligibility mismatch for " + code);

                ChartCatalog.ChartRule javaRule = ChartCatalog.rules().get(code);
                assertNotNull(javaRule, "Missing Java chart rule for " + code);
                assertEquals(name, javaRule.name(), "Java name mismatch for " + code);
                assertEquals(expectedNormal, javaRule.normalSide().name(), "Java normal side mismatch for " + code);
                assertEquals(expectedBook, javaRule.bookEligibility().name(), "Java book eligibility mismatch for " + code);
            }
            assertEquals(79, expectedSeeded);

            AccountingTestSupport.RunContext ctx = AccountingTestSupport.createRun(conn);
            try (PreparedStatement ps = conn.prepareStatement("SELECT count(*) FROM ledger.gl_account WHERE run = ?")) {
                ps.setObject(1, ctx.run());
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    assertEquals(expectedSeeded, rs.getInt(1), "Seeded GL account count mismatch");
                }
            }
        }
    }

    @Test
    void databaseEnforcesChartEligibilityOverlapAndRetirement() throws Exception {
        try (Connection conn = AccountingTestSupport.openConnection()) {
            AccountingTestSupport.RunContext ctx = AccountingTestSupport.createRun(conn);

            // 1. Unlisted GL code rejected in DB (BEFORE INSERT chart rule trigger raises 23514)
            SQLException unlistedEx = assertThrows(SQLException.class, () -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO ledger.gl_account
                        (run, id, code, book, normal_side, class, line_mapping, active_from, actor, correlation)
                    VALUES (?, ?, '9999', 'CONV', 'D', 'ASSET', 'INVALID', ?, ?, ?)
                    """)) {
                    ps.setObject(1, ctx.run());
                    ps.setObject(2, UUID.randomUUID());
                    ps.setDate(3, Date.valueOf(ctx.period().businessDate()));
                    ps.setObject(4, ctx.actor());
                    ps.setObject(5, ctx.correlation());
                    ps.executeUpdate();
                }
            });
            assertEquals("23514", unlistedEx.getSQLState());
            assertTrue(unlistedEx.getMessage().contains("Unlisted GL code"));
            conn.rollback();

            // 1b. Wrong normal_side rejected in DB
            SQLException wrongSideEx = assertThrows(SQLException.class, () -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO ledger.gl_account
                        (run, id, code, book, normal_side, class, line_mapping, active_from, actor, correlation)
                    VALUES (?, ?, '1020', 'CONV', 'C', 'ASSET', 'ASSETS.CASH.TELLER', ?, ?, ?)
                    """)) {
                    ps.setObject(1, ctx.run());
                    ps.setObject(2, UUID.randomUUID());
                    ps.setDate(3, Date.valueOf(ctx.period().businessDate().plusYears(1)));
                    ps.setObject(4, ctx.actor());
                    ps.setObject(5, ctx.correlation());
                    ps.executeUpdate();
                }
            });
            assertEquals("23514", wrongSideEx.getSQLState());
            conn.rollback();

            // 2. Islamic GL 1300 rejected in CONV book in DB
            SQLException islInConv = assertThrows(SQLException.class, () -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO ledger.gl_account
                        (run, id, code, book, normal_side, class, line_mapping, active_from, actor, correlation)
                    VALUES (?, ?, '1300', 'CONV', 'D', 'ASSET', 'ASSETS.ISLAMIC.INVENTORY', ?, ?, ?)
                    """)) {
                    ps.setObject(1, ctx.run());
                    ps.setObject(2, UUID.randomUUID());
                    ps.setDate(3, Date.valueOf(ctx.period().businessDate()));
                    ps.setObject(4, ctx.actor());
                    ps.setObject(5, ctx.correlation());
                    ps.executeUpdate();
                }
            });
            assertEquals("23514", islInConv.getSQLState());
            conn.rollback();

            // 3. Conventional GL 1220 rejected in ISL book via API and DB
            AccountingException apiEx = assertThrows(AccountingException.class, () -> ChartCatalog.requireRule("1220", Book.ISL));
            assertEquals(AccountingException.ErrorCode.CHART_INELIGIBLE, apiEx.errorCode());

            SQLException convInIsl = assertThrows(SQLException.class, () -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO ledger.gl_account
                        (run, id, code, book, normal_side, class, line_mapping, active_from, actor, correlation)
                    VALUES (?, ?, '1220', 'ISL', 'D', 'ASSET', 'ASSETS.CREDIT.OVERDRAFT', ?, ?, ?)
                    """)) {
                    ps.setObject(1, ctx.run());
                    ps.setObject(2, UUID.randomUUID());
                    ps.setDate(3, Date.valueOf(ctx.period().businessDate()));
                    ps.setObject(4, ctx.actor());
                    ps.setObject(5, ctx.correlation());
                    ps.executeUpdate();
                }
            });
            assertEquals("23514", convInIsl.getSQLState());
            conn.rollback();

            // 4. Overlapping validity window rejected in DB
            SQLException overlap = assertThrows(SQLException.class, () -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO ledger.gl_account
                        (run, id, code, book, normal_side, class, line_mapping, active_from, actor, correlation)
                    VALUES (?, ?, '1020', 'CONV', 'D', 'ASSET', 'ASSETS.CASH.TELLER', ?, ?, ?)
                    """)) {
                    ps.setObject(1, ctx.run());
                    ps.setObject(2, UUID.randomUUID());
                    ps.setDate(3, Date.valueOf(ctx.period().businessDate().plusDays(1)));
                    ps.setObject(4, ctx.actor());
                    ps.setObject(5, ctx.correlation());
                    ps.executeUpdate();
                }
            });
            assertEquals("23P01", overlap.getSQLState());
            conn.rollback();

            // 5. Mutating ledger.chart_rule rejected in DB
            SQLException chartMut = assertThrows(SQLException.class, () -> {
                try (PreparedStatement ps = conn.prepareStatement("DELETE FROM ledger.chart_rule WHERE code = '1020'")) {
                    ps.executeUpdate();
                }
            });
            assertEquals("55000", chartMut.getSQLState());
            conn.rollback();

            // 6. Posting to a retired GL account on a later business date is rejected by API and DB
            try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE ledger.gl_account SET retired = ?, version = version + 1, updated_at = now()
                WHERE run = ? AND code = '4040' AND book = 'CONV'
                """)) {
                ps.setDate(1, Date.valueOf(ctx.period().businessDate()));
                ps.setObject(2, ctx.run());
                assertEquals(1, ps.executeUpdate());
            }
            PeriodRecord.RollResult rolled = PeriodService.rollDate(
                conn, ctx.run(), ctx.period().id(), ctx.period().businessDate().plusDays(1),
                AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(3600), ctx.actor(), UUID.randomUUID()
            );
            UUID acct = UUID.randomUUID();
            PositionService.createPosition(conn, ctx.run(), acct, Book.CONV, 0L, null, ctx.actor(), ctx.correlation());
            UUID feeEv = LedgerService.createEvidence(
                conn, ctx.run(), "PRICED_EVENT", "ret-fee", 1,
                MoneyMath.sha256Hex("ret-fee"), "test", ctx.actor(), ctx.correlation()
            );
            conn.commit();

            PostingRequest retiredReq = PostingRequest.ordinary(
                ctx.run(), "retired-gl-api", "J11:v1", rolled.nextOpenPeriod().id(), rolled.nextOpenPeriod().businessDate(),
                AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(7200), "ret-fee", ctx.actor(), UUID.randomUUID(),
                List.of(
                    PostingLine.forCashUnit("1020", Book.CONV, ctx.branchA(), ctx.cashA(), Side.D, 100L),
                    PostingLine.forGl("4040", Book.CONV, ctx.branchA(), Side.C, 100L, LineDetailRef.evidence(feeEv))
                )
            );
            AccountingException retApiEx = assertThrows(AccountingException.class, () -> LedgerService.post(conn, retiredReq));
            assertEquals(AccountingException.ErrorCode.CHART_INELIGIBLE, retApiEx.errorCode());
            conn.rollback();

            UUID gl4040 = ChartCatalog.deterministicGlId(ctx.run(), "4040", Book.CONV, ctx.period().businessDate());
            UUID retJ = UUID.randomUUID();
            try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO ledger.journal
                    (run, id, effect, payload_digest, kind, rule, period, value_date, posted, source_ref, currency, actor, correlation)
                VALUES (?, ?, 'retired-gl-sql', ?, 'ORDINARY', 'J11:v1', ?, ?, ?, 'ret-sql', 'EGP', ?, ?)
                """)) {
                ps.setObject(1, ctx.run());
                ps.setObject(2, retJ);
                ps.setString(3, AccountingTestSupport.DEFAULT_DIGEST);
                ps.setObject(4, rolled.nextOpenPeriod().id());
                ps.setDate(5, Date.valueOf(rolled.nextOpenPeriod().businessDate()));
                ps.setTimestamp(6, Timestamp.from(AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(7200)));
                ps.setObject(7, ctx.actor());
                ps.setObject(8, ctx.correlation());
                ps.executeUpdate();
            }
            SQLException retDbEx = assertThrows(SQLException.class, () ->
                insertRawLine(conn, ctx, retJ, 1, gl4040, "CONV", null, null, "C", 100L, null)
            );
            assertEquals("23514", retDbEx.getSQLState());
            assertTrue(retDbEx.getMessage().contains("not active on business date"));
            conn.rollback();
        }
    }

    @Test
    void deferredPerBookBalanceRejectsUnbalancedBookDespiteGlobalBalance() throws Exception {
        try (Connection conn = AccountingTestSupport.openConnection()) {
            AccountingTestSupport.RunContext ctx = AccountingTestSupport.createRun(conn);
            UUID acctConv = UUID.randomUUID();
            UUID acctIsl = UUID.randomUUID();
            PositionService.createPosition(conn, ctx.run(), acctConv, Book.CONV, 0L, null, ctx.actor(), ctx.correlation());
            PositionService.createPosition(conn, ctx.run(), acctIsl, Book.ISL, 0L, null, ctx.actor(), ctx.correlation());
            conn.commit();

            // API check: CONV D=100, C=90; ISL D=90, C=100 (global D=190 == C=190, but each book unbalanced)
            PostingRequest unbalanced = PostingRequest.ordinary(
                ctx.run(),
                "unbalanced-book-api",
                "J03:v1",
                ctx.period().id(),
                ctx.period().businessDate(),
                AccountingTestSupport.DEFAULT_INSTANT,
                "unbalanced-api",
                ctx.actor(),
                UUID.randomUUID(),
                List.of(
                    PostingLine.forCashUnit("1020", Book.CONV, ctx.branchA(), ctx.cashA(), Side.D, 100L),
                    PostingLine.forAccount("2010", Book.CONV, ctx.branchA(), acctConv, Side.C, 90L),
                    PostingLine.forCashUnit("1020", Book.ISL, ctx.branchB(), ctx.cashB(), Side.D, 90L),
                    PostingLine.forAccount("2010", Book.ISL, ctx.branchB(), acctIsl, Side.C, 100L)
                )
            );
            AccountingException apiEx = assertThrows(AccountingException.class, () -> LedgerService.post(conn, unbalanced));
            assertEquals(AccountingException.ErrorCode.UNBALANCED_BOOK, apiEx.errorCode());
            conn.rollback();

            // Direct SQL check: bypass Java and verify PostgreSQL deferred constraint trigger rejects at COMMIT
            UUID gl1020Conv = ChartCatalog.deterministicGlId(ctx.run(), "1020", Book.CONV, ctx.period().businessDate());
            UUID gl2010Conv = ChartCatalog.deterministicGlId(ctx.run(), "2010", Book.CONV, ctx.period().businessDate());
            UUID gl1020Isl = ChartCatalog.deterministicGlId(ctx.run(), "1020", Book.ISL, ctx.period().businessDate());
            UUID gl2010Isl = ChartCatalog.deterministicGlId(ctx.run(), "2010", Book.ISL, ctx.period().businessDate());
            UUID jId = UUID.randomUUID();

            insertRawJournal(conn, ctx, jId, "unbalanced-book-sql");
            insertRawLine(conn, ctx, jId, 1, gl1020Conv, "CONV", null, ctx.cashA(), "D", 100L, null);
            insertRawLine(conn, ctx, jId, 2, gl2010Conv, "CONV", acctConv, null, "C", 90L, 1);
            insertRawLine(conn, ctx, jId, 3, gl1020Isl, "ISL", null, ctx.cashB(), "D", 90L, null);
            insertRawLine(conn, ctx, jId, 4, gl2010Isl, "ISL", acctIsl, null, "C", 100L, 1);

            SQLException commitEx = assertThrows(SQLException.class, conn::commit);
            assertEquals("23514", commitEx.getSQLState());
            assertTrue(commitEx.getMessage().contains("unbalanced"), commitEx.getMessage());

            // Verify rollback left ZERO partial effects
            try (PreparedStatement ps = conn.prepareStatement("SELECT count(*) FROM ledger.journal WHERE run = ?")) {
                ps.setObject(1, ctx.run());
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    assertEquals(0, rs.getInt(1), "Failed commit must leave zero journals");
                }
            }
            try (PreparedStatement ps = conn.prepareStatement("SELECT count(*) FROM ledger.line WHERE run = ?")) {
                ps.setObject(1, ctx.run());
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    assertEquals(0, rs.getInt(1), "Failed commit must leave zero lines");
                }
            }
        }
    }

    @Test
    void databaseEnforcesMissingSubsidiaryDetailImmutabilitySequenceUniquenessAndRunIsolation() throws Exception {
        try (Connection conn = AccountingTestSupport.openConnection()) {
            AccountingTestSupport.RunContext ctx = AccountingTestSupport.createRun(conn);
            AccountingTestSupport.RunContext otherRun = AccountingTestSupport.createRun(conn);
            UUID acct = UUID.randomUUID();
            PositionService.createPosition(conn, ctx.run(), acct, Book.CONV, 0L, null, ctx.actor(), ctx.correlation());
            conn.commit();

            // 1. Missing subsidiary detail rejected by API (3010 without evidence, 1300 without asset)
            PostingRequest missingEv = PostingRequest.ordinary(
                ctx.run(), "missing-ev-api", "J01:v1", ctx.period().id(), ctx.period().businessDate(),
                AccountingTestSupport.DEFAULT_INSTANT, "missing-ev", ctx.actor(), UUID.randomUUID(),
                List.of(
                    PostingLine.forCashUnit("1020", Book.CONV, ctx.branchA(), ctx.cashA(), Side.D, 1000L),
                    PostingLine.forGl("3010", Book.CONV, ctx.branchA(), Side.C, 1000L)
                )
            );
            AccountingException missingApi = assertThrows(AccountingException.class, () -> LedgerService.post(conn, missingEv));
            assertEquals(AccountingException.ErrorCode.MISSING_SUBSIDIARY_DETAIL, missingApi.errorCode());
            conn.rollback();

            // 2. Missing subsidiary detail rejected by PostgreSQL deferred trigger (direct SQL)
            UUID gl1020 = ChartCatalog.deterministicGlId(ctx.run(), "1020", Book.CONV, ctx.period().businessDate());
            UUID gl3010 = ChartCatalog.deterministicGlId(ctx.run(), "3010", Book.CONV, ctx.period().businessDate());
            UUID missingJ = UUID.randomUUID();
            insertRawJournal(conn, ctx, missingJ, "missing-ev-sql");
            insertRawLine(conn, ctx, missingJ, 1, gl1020, "CONV", null, ctx.cashA(), "D", 1000L, null);
            insertRawLine(conn, ctx, missingJ, 2, gl3010, "CONV", null, null, "C", 1000L, null);
            SQLException missingDb = assertThrows(SQLException.class, conn::commit);
            assertEquals("23514", missingDb.getSQLState());
            assertTrue(missingDb.getMessage().contains("missing required subsidiary detail"));

            // 3. Post a valid journal and verify immutability (UPDATE, DELETE, and late APPEND all blocked)
            UUID validJournalId = AccountingTestSupport.depositCash(conn, ctx, acct, 5000L, "immutable-seed");

            SQLException updJ = assertThrows(SQLException.class, () -> {
                try (PreparedStatement ps = conn.prepareStatement("UPDATE ledger.journal SET source_ref = 'tampered' WHERE run = ? AND id = ?")) {
                    ps.setObject(1, ctx.run());
                    ps.setObject(2, validJournalId);
                    ps.executeUpdate();
                }
            });
            assertEquals("55000", updJ.getSQLState());
            conn.rollback();

            SQLException delJ = assertThrows(SQLException.class, () -> {
                try (PreparedStatement ps = conn.prepareStatement("DELETE FROM ledger.journal WHERE run = ? AND id = ?")) {
                    ps.setObject(1, ctx.run());
                    ps.setObject(2, validJournalId);
                    ps.executeUpdate();
                }
            });
            assertEquals("55000", delJ.getSQLState());
            conn.rollback();

            SQLException updL = assertThrows(SQLException.class, () -> {
                try (PreparedStatement ps = conn.prepareStatement("UPDATE ledger.line SET amount = 9999 WHERE run = ? AND journal = ?")) {
                    ps.setObject(1, ctx.run());
                    ps.setObject(2, validJournalId);
                    ps.executeUpdate();
                }
            });
            assertEquals("55000", updL.getSQLState());
            conn.rollback();

            SQLException appendL = assertThrows(SQLException.class, () -> {
                insertRawLine(conn, ctx, validJournalId, 99, gl1020, "CONV", null, ctx.cashA(), "D", 100L, null);
            });
            assertEquals("55000", appendL.getSQLState());
            assertTrue(appendL.getMessage().contains("already-committed"));
            conn.rollback();

            // 4. Account sequence uniqueness enforced in DB
            UUID gl2010 = ChartCatalog.deterministicGlId(ctx.run(), "2010", Book.CONV, ctx.period().businessDate());
            UUID dupSeqJ = UUID.randomUUID();
            insertRawJournal(conn, ctx, dupSeqJ, "dup-seq-sql");
            insertRawLine(conn, ctx, dupSeqJ, 1, gl1020, "CONV", null, ctx.cashA(), "D", 100L, null);
            SQLException dupSeqEx = assertThrows(SQLException.class, () ->
                insertRawLine(conn, ctx, dupSeqJ, 2, gl2010, "CONV", acct, null, "C", 100L, 1)
            );
            assertEquals("23505", dupSeqEx.getSQLState());
            conn.rollback();

            // 5. Cross-run foreign key isolation enforced in DB
            SQLException crossRunEx = assertThrows(SQLException.class, () -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO ledger.journal
                        (run, id, effect, payload_digest, kind, rule, period, value_date, posted, source_ref, currency, actor, correlation)
                    VALUES (?, ?, 'cross-run', ?, 'ORDINARY', 'J02:v1', ?, ?, ?, 'cross', 'EGP', ?, ?)
                    """)) {
                    ps.setObject(1, otherRun.run());
                    ps.setObject(2, UUID.randomUUID());
                    ps.setString(3, AccountingTestSupport.DEFAULT_DIGEST);
                    ps.setObject(4, ctx.period().id()); // period belongs to ctx.run(), NOT otherRun.run()!
                    ps.setDate(5, Date.valueOf(ctx.period().businessDate()));
                    ps.setTimestamp(6, Timestamp.from(AccountingTestSupport.DEFAULT_INSTANT));
                    ps.setObject(7, otherRun.actor());
                    ps.setObject(8, otherRun.correlation());
                    ps.executeUpdate();
                }
            });
            assertEquals("23503", crossRunEx.getSQLState());
            conn.rollback();

            // 6. Transaction participation: caller rollback leaves zero partial effects & autoCommit rejected
            PostingRequest rollbackReq = PostingRequest.ordinary(
                ctx.run(), "caller-rollback-test", "J02:v1", ctx.period().id(), ctx.period().businessDate(),
                AccountingTestSupport.DEFAULT_INSTANT, "rollback-test", ctx.actor(), UUID.randomUUID(),
                List.of(
                    PostingLine.forCashUnit("1020", Book.CONV, ctx.branchA(), ctx.cashA(), Side.D, 2500L),
                    PostingLine.forAccount("2010", Book.CONV, ctx.branchA(), acct, Side.C, 2500L)
                )
            );
            LedgerService.post(conn, rollbackReq);
            conn.rollback();
            assertEquals(5000L, PositionService.getPosition(conn, ctx.run(), acct).orElseThrow().booked());

            conn.setAutoCommit(true);
            AccountingException autoEx = assertThrows(AccountingException.class, () -> LedgerService.post(conn, rollbackReq));
            assertEquals(AccountingException.ErrorCode.TRANSACTION_REQUIRED, autoEx.errorCode());
        }
    }

    private static void insertRawJournal(
        Connection conn,
        AccountingTestSupport.RunContext ctx,
        UUID journalId,
        String effect
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
            INSERT INTO ledger.journal
                (run, id, effect, payload_digest, kind, rule, period, value_date, posted, source_ref, currency, actor, correlation)
            VALUES (?, ?, ?, ?, 'ORDINARY', 'J02:v1', ?, ?, ?, 'raw-sql', 'EGP', ?, ?)
            """)) {
            ps.setObject(1, ctx.run());
            ps.setObject(2, journalId);
            ps.setString(3, effect);
            ps.setString(4, AccountingTestSupport.DEFAULT_DIGEST);
            ps.setObject(5, ctx.period().id());
            ps.setDate(6, Date.valueOf(ctx.period().businessDate()));
            ps.setTimestamp(7, Timestamp.from(AccountingTestSupport.DEFAULT_INSTANT));
            ps.setObject(8, ctx.actor());
            ps.setObject(9, ctx.correlation());
            ps.executeUpdate();
        }
    }

    private static void insertRawLine(
        Connection conn,
        AccountingTestSupport.RunContext ctx,
        UUID journalId,
        int seq,
        UUID glId,
        String book,
        UUID accountId,
        UUID cashUnitId,
        String side,
        long amount,
        Integer accountSeq
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
            INSERT INTO ledger.line
                (run, journal, seq, gl, book, branch, account, cash_unit, side, amount, account_seq, actor, correlation)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """)) {
            ps.setObject(1, ctx.run());
            ps.setObject(2, journalId);
            ps.setInt(3, seq);
            ps.setObject(4, glId);
            ps.setString(5, book);
            ps.setObject(6, ctx.branchA());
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
            ps.setObject(13, ctx.correlation());
            ps.executeUpdate();
        }
    }
}
