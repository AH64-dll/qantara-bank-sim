package bank.payments.day;

import static bank.payments.day.PaymentsAcceptanceTest.*;
import static org.junit.jupiter.api.Assertions.*;

import bank.accounting.Book;
import bank.contracts.Money;
import bank.payments.day.PaymentModels.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Properties;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class CashReviewRestartTest {
    private static final String NOTE = "تمت مراجعة فرق النقدية وإحالته للتحقيق";
    private final Properties state = new Properties();
    private UUID id(String name) { return UUID.fromString(state.getProperty(name)); }

    @Test void recountDoesNotErasePendingShortageAndReviewEvidenceSurvivesRestart() throws Exception {
        var ds = requireProvisionedDb();
        var file = Path.of(System.getenv("BANK_DAY_STATE")).resolveSibling("counts.properties");
        if (!"yes".equals(System.getenv("BANK_DAY_REPLAY"))) {
            var env = seedEnvironment(ds);
            var service = env.payments();
            var till = service.openCashUnit(PaymentContext.of(env.run(), env.tellerB(), T0, "open"),
                    new OpenCashUnitRequest(env.branchB(), CashUnitKind.TILL, "B", Book.CONV, env.tellerB()));
            service.fundOpeningCash(PaymentContext.of(env.run(), env.tellerB(), T0.plusSeconds(1), "fund"),
                    new OpeningCashRequest("opening", till.id(), new Money("EGP","450000"), "B-opening"));
            var counter = PaymentContext.of(env.run(), env.tellerB(), T0.plusSeconds(2), "count");
            var shortage = service.recordCashCount(counter, new CashCountRequest(till.id(), DAY_1, 1, 445000));
            assertEquals(-5000, shortage.variancePiastres());
            var recount = service.recordCashCount(PaymentContext.of(env.run(), env.tellerB(),
                    T0.plusSeconds(3), "recount"), new CashCountRequest(till.id(), DAY_1, 2, 450000));
            assertEquals("MATCHED", recount.status());
            var reviewer = PaymentContext.of(env.run(), env.branchManagerB(), T0.plusSeconds(4), "confirm-recount");
            service.reviewCashCount(reviewer, new CashCountReviewRequest(recount.id(), "🧾".repeat(500)));
            assertTrue(service.hasOpenCashVariances(env.run(), DAY_1));
            state.setProperty("run", env.run().toString());
            state.setProperty("counter", env.tellerB().toString());
            state.setProperty("manager", env.branchManagerB().toString());
            state.setProperty("measurement", counter.correlationId().toString());
            state.setProperty("shortage", shortage.id().toString());
            state.setProperty("case", shortage.discrepancyCaseId().toString());
            state.setProperty("review", reviewer.correlationId().toString());
            try (var out = Files.newOutputStream(file)) { state.store(out,"Synthetic count references"); }
            return;
        }
        try (var in = Files.newInputStream(file)) { state.load(in); }
        var service = new PaymentService(ds);
        assertTrue(service.hasOpenCashVariances(id("run"), DAY_1));
        var ctx = PaymentContext.of(id("run"), id("manager"), T0.plusSeconds(10), "review");
        for (String bad : new String[]{null,"","  ","\t\u00a0","x".repeat(501),"a\0b","\ud800"}) {
            assertEquals(PaymentErrorCode.INVALID_INPUT, assertThrows(PaymentException.class, () ->
                    service.reviewCashCount(ctx,new CashCountReviewRequest(id("shortage"),bad))).code());
        }
        try (var db = ds.getConnection(); var ps = db.prepareStatement("""
                UPDATE payments.cash_count SET status='REVIEWED',reviewer=(SELECT person
                    FROM organization.actor WHERE run=? AND id=?),version=version+1 WHERE run=? AND id=?
                """)) {
            ps.setObject(1,id("run"));
            ps.setObject(2,id("manager"));
            ps.setObject(3,id("run"));
            ps.setObject(4,id("shortage"));
            assertEquals("23514",assertThrows(SQLException.class,ps::executeUpdate).getSQLState());
        }
        assertTrue(service.hasOpenCashVariances(id("run"), DAY_1));
        var request = new CashCountReviewRequest(id("shortage"), NOTE);
        var result = service.reviewCashCount(ctx,request);
        assertEquals(result,service.reviewCashCount(ctx,request));
        assertEquals(PaymentErrorCode.KEY_REUSED,assertThrows(PaymentException.class, () ->
                service.reviewCashCount(ctx,new CashCountReviewRequest(id("shortage"),"changed"))).code());
        assertFalse(service.hasOpenCashVariances(id("run"), DAY_1));
        try (var db = ds.getConnection(); var ps = db.prepareStatement("""
                SELECT actor,correlation,review_actor,review_correlation,reviewed_at,review_note,
                       discrepancy_case,variance,version FROM payments.cash_count
                WHERE run=? AND unit=? ORDER BY attempt
                """)) {
            ps.setObject(1,id("run"));
            ps.setObject(2,result.cashUnitId());
            try (var rows = ps.executeQuery()) {
                assertTrue(rows.next());
                assertEquals(id("counter"),rows.getObject("actor"));
                assertEquals(id("measurement"),rows.getObject("correlation"));
                assertEquals(id("manager"),rows.getObject("review_actor"));
                assertEquals(ctx.correlationId(),rows.getObject("review_correlation"));
                assertEquals(ctx.asOf(),rows.getTimestamp("reviewed_at").toInstant());
                assertEquals(NOTE,rows.getString("review_note"));
                assertEquals(id("case"),rows.getObject("discrepancy_case"));
                assertEquals(-5000,rows.getLong("variance"));
                assertEquals(2,rows.getLong("version"));
                assertTrue(rows.next());
                assertEquals(id("review"),rows.getObject("review_correlation"));
                assertEquals("🧾".repeat(500),rows.getString("review_note"));
                assertFalse(rows.next());
            }
            try (var claim = db.prepareStatement("SELECT status FROM controls.case_record WHERE run=? AND id=?")) {
                claim.setObject(1,id("run"));
                claim.setObject(2,id("case"));
                try (var rows = claim.executeQuery()) {
                    assertTrue(rows.next());
                    assertEquals("OPEN",rows.getString(1));
                }
            }
            try (var event = db.prepareStatement("""
                    SELECT payload::text FROM integration.outbox
                    WHERE run=? AND aggregate=? AND kind='cash_count.reviewed.v1'
                    """)) {
                event.setObject(1,id("run"));
                event.setObject(2,id("shortage"));
                try (var rows = event.executeQuery()) {
                    assertTrue(rows.next());
                    assertFalse(rows.getString(1).contains(NOTE));
                    assertFalse(rows.next());
                }
            }
        }
    }
}
