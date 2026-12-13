package bank.accounting;

import bank.contracts.Position;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class PayrollAndRebuildAcceptanceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void goldenPayrollFixtureTotalsAndPositionRebuild() throws Exception {
        JsonNode fixture = MAPPER.readTree(Path.of("acceptance/fixtures/payroll.json").toFile());
        JsonNode events = fixture.get("events");
        JsonNode closing = fixture.get("closing");

        try (Connection conn = AccountingTestSupport.openConnection()) {
            AccountingTestSupport.RunContext ctx = AccountingTestSupport.createRun(conn);
            UUID companyAccount = UUID.randomUUID();
            UUID employeeAccount = UUID.randomUUID();
            PositionService.createPosition(conn, ctx.run(), companyAccount, Book.CONV, 0L, null, ctx.actor(), ctx.correlation());
            PositionService.createPosition(conn, ctx.run(), employeeAccount, Book.CONV, 0L, null, ctx.actor(), ctx.correlation());

            UUID openingEvidence = LedgerService.createEvidence(
                conn, ctx.run(), "OPENING_ALLOCATION", "opening-v1", 1,
                MoneyMath.sha256Hex("opening:500000"), "bootstrap", ctx.actor(), ctx.correlation()
            );

            // Event 1: Opening 500,000 piastres (Branch B cash -> Capital)
            long openingAmt = Long.parseLong(events.get(0).get("amountPiastres").asText());
            LedgerService.post(conn, PostingRequest.ordinary(
                ctx.run(), "payroll-opening", "J01:v1", ctx.period().id(), ctx.period().businessDate(),
                AccountingTestSupport.DEFAULT_INSTANT, "opening", ctx.actor(), UUID.randomUUID(),
                List.of(
                    PostingLine.forCashUnit("1020", Book.CONV, ctx.branchB(), ctx.cashB(), Side.D, openingAmt),
                    PostingLine.forGl("3010", Book.CONV, ctx.branchB(), Side.C, openingAmt, LineDetailRef.evidence(openingEvidence))
                )
            ));

            // Event 2: Deposit 1,000,000 piastres (Branch A cash -> Company deposit)
            long depositAmt = Long.parseLong(events.get(1).get("amountPiastres").asText());
            LedgerService.post(conn, PostingRequest.ordinary(
                ctx.run(), "payroll-deposit", "J02:v1", ctx.period().id(), ctx.period().businessDate(),
                AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(60), "deposit", ctx.actor(), UUID.randomUUID(),
                List.of(
                    PostingLine.forCashUnit("1020", Book.CONV, ctx.branchA(), ctx.cashA(), Side.D, depositAmt),
                    PostingLine.forAccount("2010", Book.CONV, ctx.branchA(), companyAccount, Side.C, depositAmt)
                )
            ));

            // Event 3: Approved payroll 300,000 piastres (Company deposit -> Employee deposit)
            long payrollAmt = Long.parseLong(events.get(2).get("amountPiastres").asText());
            LedgerService.post(conn, PostingRequest.ordinary(
                ctx.run(), "payroll-approved", "J02:v1", ctx.period().id(), ctx.period().businessDate(),
                AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(120), "payroll", ctx.actor(), UUID.randomUUID(),
                List.of(
                    PostingLine.forAccount("2010", Book.CONV, ctx.branchA(), companyAccount, Side.D, payrollAmt),
                    PostingLine.forAccount("2010", Book.CONV, ctx.branchB(), employeeAccount, Side.C, payrollAmt)
                )
            ));

            // Event 4: Withdrawal 50,000 piastres (Employee deposit -> Branch B cash)
            long withdrawAmt = Long.parseLong(events.get(3).get("amountPiastres").asText());
            LedgerService.post(conn, PostingRequest.ordinary(
                ctx.run(), "payroll-withdrawal", "J02:v1", ctx.period().id(), ctx.period().businessDate(),
                AccountingTestSupport.DEFAULT_INSTANT.plusSeconds(180), "withdrawal", ctx.actor(), UUID.randomUUID(),
                List.of(
                    PostingLine.forAccount("2010", Book.CONV, ctx.branchB(), employeeAccount, Side.D, withdrawAmt),
                    PostingLine.forCashUnit("1020", Book.CONV, ctx.branchB(), ctx.cashB(), Side.C, withdrawAmt)
                )
            ));
            conn.commit();

            // Independent raw SQL sum of ledger.line (18,500 EGP = 1,850,000 piastres per side)
            try (PreparedStatement ps = conn.prepareStatement("""
                SELECT
                    SUM(CASE WHEN side = 'D' THEN amount::numeric ELSE 0 END) AS gross_d,
                    SUM(CASE WHEN side = 'C' THEN amount::numeric ELSE 0 END) AS gross_c
                FROM ledger.line
                WHERE run = ?
                """)) {
                ps.setObject(1, ctx.run());
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    assertEquals(new BigInteger(closing.get("grossDebits").asText()), rs.getBigDecimal("gross_d").toBigIntegerExact());
                    assertEquals(new BigInteger(closing.get("grossCredits").asText()), rs.getBigDecimal("gross_c").toBigIntegerExact());
                }
            }

            // Independent raw SQL check of Branch A & Branch B cash unit balances
            assertEquals(Long.parseLong(closing.get("cashA").asText()), rawCashUnitNetDebit(conn, ctx.run(), ctx.cashA()));
            assertEquals(Long.parseLong(closing.get("cashB").asText()), rawCashUnitNetDebit(conn, ctx.run(), ctx.cashB()));

            // Customer positions and contract conversion check
            AccountPosition companyPos = PositionService.getPosition(conn, ctx.run(), companyAccount).orElseThrow();
            AccountPosition employeePos = PositionService.getPosition(conn, ctx.run(), employeeAccount).orElseThrow();
            assertEquals(Long.parseLong(closing.get("company").asText()), companyPos.booked());
            assertEquals(Long.parseLong(closing.get("employee").asText()), employeePos.booked());
            assertEquals(2, companyPos.lastSeq());
            assertEquals(2, employeePos.lastSeq());

            Position contractPos = companyPos.toContractPosition(AccountingTestSupport.DEFAULT_INSTANT);
            assertEquals(closing.get("company").asText(), contractPos.booked());
            assertEquals(closing.get("company").asText(), contractPos.available());
            assertEquals("EGP", contractPos.currency());

            // Repeatable cursor-paginated account statement entries
            List<AccountEntry> page1 = PositionService.getAccountEntries(conn, ctx.run(), companyAccount, 0, 1);
            List<AccountEntry> page2 = PositionService.getAccountEntries(conn, ctx.run(), companyAccount, page1.get(0).accountSeq(), 10);
            assertEquals(1, page1.size());
            assertEquals(1, page1.get(0).accountSeq());
            assertEquals(Side.C, page1.get(0).side());
            assertEquals(1, page2.size());
            assertEquals(2, page2.get(0).accountSeq());
            assertEquals(Side.D, page2.get(0).side());

            // Trial balance verification (1020=1,450,000, 2010=950,000, 3010=500,000)
            TrialBalance tb = LedgerService.trialBalance(conn, ctx.run(), Book.CONV, ctx.period().businessDate());
            assertTrue(tb.isBalanced());
            assertEquals(new BigInteger(closing.get("grossDebits").asText()), tb.grossDebits());
            assertEquals(new BigInteger(closing.get("totalCash").asText()), tb.byCode("1020").netNormalBalance());
            assertEquals(new BigInteger("950000"), tb.byCode("2010").netNormalBalance());
            assertEquals(new BigInteger(closing.get("capital").asText()), tb.byCode("3010").netNormalBalance());

            // Verify clean rebuild, then inject simulated position corruption and prove exact rebuild from journal
            assertTrue(PositionService.verifyPositions(conn, ctx.run()).isClean());

            try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE accounts.position SET booked = 999999, last_seq = 0
                WHERE run = ? AND account = ?
                """)) {
                ps.setObject(1, ctx.run());
                ps.setObject(2, companyAccount);
                ps.executeUpdate();
            }
            conn.commit();

            RebuildReport detected = PositionService.verifyPositions(conn, ctx.run());
            assertFalse(detected.isClean());
            assertEquals(1, detected.driftedAccounts());
            assertEquals(700000L, detected.drifts().get(0).expectedBooked());
            assertEquals(999999L, detected.drifts().get(0).actualBooked());

            RebuildReport repaired = PositionService.rebuildPositions(conn, ctx.run(), ctx.actor(), UUID.randomUUID());
            conn.commit();
            assertTrue(repaired.repaired());
            assertEquals(1, repaired.driftedAccounts());
            assertTrue(PositionService.verifyPositions(conn, ctx.run()).isClean());
            assertEquals(700000L, PositionService.getPosition(conn, ctx.run(), companyAccount).orElseThrow().booked());
            assertEquals(2, PositionService.getPosition(conn, ctx.run(), companyAccount).orElseThrow().lastSeq());
        }
    }

    @Test
    void exactDecimalAccrualAndCheckedMoneyMath() {
        // 10,000 EGP (1,000,000 piastres) at 10% simple actual/365 for 73 days = 200 EGP (20,000 piastres)
        long delta = MoneyMath.cumulativeSimpleAccrualDelta(
            1_000_000L, new BigDecimal("10"), 73, 365, 0L
        );
        assertEquals(20_000L, delta);
        // Repeating on day 73 produces zero delta
        assertEquals(0L, MoneyMath.cumulativeSimpleAccrualDelta(1_000_000L, new BigDecimal("10"), 73, 365, 20_000L));

        // Reject fractional piastres, non-EGP, zero, and overflow
        assertThrows(AccountingException.class, () -> MoneyMath.parsePositivePiastres("100.50", "amt"));
        assertThrows(AccountingException.class, () -> MoneyMath.parsePositivePiastres("0", "amt"));
        assertThrows(AccountingException.class, () -> MoneyMath.requireEgp("USD"));
        assertThrows(AccountingException.class, () -> MoneyMath.addExact(Long.MAX_VALUE, 1L, "overflow"));
    }

    private static long rawCashUnitNetDebit(Connection conn, UUID run, UUID cashUnitId) throws Exception {
        try (PreparedStatement ps = conn.prepareStatement("""
            SELECT COALESCE(SUM(CASE WHEN side = 'D' THEN amount ELSE -amount END), 0)
            FROM ledger.line
            WHERE run = ? AND cash_unit = ?
            """)) {
            ps.setObject(1, run);
            ps.setObject(2, cashUnitId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getBigDecimal(1).longValueExact();
            }
        }
    }
}
