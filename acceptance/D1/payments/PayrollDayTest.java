package bank.accounts;

import static bank.accounts.AccountsTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

import bank.access.*;
import bank.accounting.Book;
import bank.accounting.PositionService;
import bank.contracts.*;
import bank.payments.day.*;
import bank.payments.day.PaymentModels.*;
import java.math.BigDecimal;
import java.nio.file.*;
import java.sql.Connection;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

class PayrollDayTest {
    private final AccessService access = newAccessService();
    private final Properties state = new Properties();

    private UUID id(String name) { return UUID.fromString(state.getProperty(name)); }

    private PaymentContext ctx(String login, String key) {
        return PaymentContext.of(id("run"), id(login), BASE_INSTANT, key);
    }

    private UUID provision(Connection db, TestEnv env, String login, String role, UUID account, String... actions)
            throws Exception {
        var org = access.organization();
        UUID person = org.createPerson(db, env.runId(), UUID.randomUUID(), login, "ACTIVE", "sim-" + login);
        UUID actor = org.createActor(db, env.runId(), UUID.randomUUID(), login, person, ActorKind.HUMAN, "ACTIVE");
        state.setProperty(login, actor.toString());
        for (String action : actions) {
            access.issueRoleGrant(db, new RoleGrantSpec(env.runId(), UUID.randomUUID(), person, role, action,
                    role.equals("PAYMENT_OPERATOR") ? "PAYMENT_OPERATIONS" :
                    account == null ? "BRANCH_CASH_OPERATIONS" : "CORPORATE_PAYMENTS", "ORG-1", GrantEffect.ALLOW,
                    account == null ? ScopeKind.INSTITUTION : ScopeKind.ACCOUNT, null,
                    account == null ? null : bank.access.Book.CONV, account, 2_000_000L,
                    switch (action) {
                        case "CASH_DEPOSIT" -> 1_000_000L;
                        case "APPROVE_PAYROLL" -> 600_000L;
                        default -> null;
                    }, false, null,
                    BASE_INSTANT, null, env.issuerPerson(), env.reviewerPerson(), UUID.randomUUID(), null));
        }
        return person;
    }

    private void prepare(Connection db, PaymentService payments) throws Exception {
        TestEnv env = bootstrapRun(db, access);
        UUID run = env.runId(), officer = env.officerActor(), branch = env.branchA();
        state.setProperty("run", run.toString());
        var templates = new TemplateService(access);
        var parties = new PartyService(access);
        var accounts = new AccountService(access, templates, parties);
        var individual = createApprovedCurrentTemplate(templates, db, env, "AC01", 1, Book.CONV,
                OwnerType.INDIVIDUAL, Set.of(branch), BUSINESS_DATE, BUSINESS_DATE.plusYears(1), null);
        var corporate = createApprovedCurrentTemplate(templates, db, env, "AC02", 1, Book.CONV,
                OwnerType.COMPANY, Set.of(branch), BUSINESS_DATE, BUSINESS_DATE.plusYears(1), null);
        UUID company = parties.createCompany(db, run, UUID.randomUUID(), "REG-DAY", "Nile", branch,
                officer, BASE_INSTANT, UUID.randomUUID());
        UUID employee = parties.createPerson(db, run, UUID.randomUUID(), "Employee", "EMP-DAY", branch,
                officer, BASE_INSTANT, UUID.randomUUID());
        UUID owner = parties.createPerson(db, run, UUID.randomUUID(), "Owner", "OWN-DAY", branch,
                officer, BASE_INSTANT, UUID.randomUUID());
        parties.recordPersonOwnership(db, run, UUID.randomUUID(), company, owner, BigDecimal.ONE,
                BUSINESS_DATE, null, branch, officer, BASE_INSTANT, UUID.randomUUID());
        UUID source = UUID.randomUUID(), target = UUID.randomUUID();
        accounts.openCompanyAccount(db, run, source, "CORP-A-001", branch, Book.CONV, corporate.id(), company,
                BUSINESS_DATE, officer, env.verifierActor(), BASE_INSTANT, UUID.randomUUID());
        accounts.openIndividualAccount(db, run, target, "EMP-B-001", branch, Book.CONV, individual.id(), employee,
                BUSINESS_DATE, officer, env.verifierActor(), BASE_INSTANT, UUID.randomUUID());
        state.setProperty("company", source.toString());
        state.setProperty("employee", target.toString());
        provision(db, env, "cash", "HEAD_TELLER", null,
                "OPEN_CASH_UNIT", "OPENING_CASH", "CASH_DEPOSIT", "CASH_WITHDRAWAL");
        provision(db, env, "operator", "PAYMENT_OPERATOR", null, "REQUEST_REVERSAL", "PLACE_HOLD", "CAPTURE_HOLD");
        provision(db, env, "reviewer", "PAYMENT_OPERATOR", null, "APPROVE_REVERSAL");
        provision(db, env, "maker", "COMPANY_PREPARER", source, "SUBMIT_PAYROLL");
        UUID signer = provision(db, env, "signer", "COMPANY_SIGNATORY", source, "APPROVE_PAYROLL");
        parties.linkPersonToAccount(db, run, UUID.randomUUID(), source, signer, PartyCapacity.SIGNATORY,
                BASE_INSTANT, officer, BASE_INSTANT, UUID.randomUUID());
        access.issueMandate(db, new MandateSpec(run, UUID.randomUUID(), company, signer, source,
                bank.access.Book.CONV, "APPROVE_PAYROLL", "ORG-1", 1, 300_000, 1, 1_000_000L,
                BASE_INSTANT, null, env.verifierPerson(), UUID.randomUUID()));
        db.commit();
        var a = payments.openCashUnit(ctx("cash", "open-a"), new OpenCashUnitRequest(branch,
                CashUnitKind.TILL, "TILL-A", Book.CONV, id("cash")));
        var b = payments.openCashUnit(ctx("cash", "open-b"), new OpenCashUnitRequest(env.branchB(),
                CashUnitKind.TILL, "TILL-B", Book.CONV, id("cash")));
        state.setProperty("cashA", a.id().toString());
        state.setProperty("cashB", b.id().toString());
        payments.fundOpeningCash(ctx("cash", "capital"), new OpeningCashRequest("initial", b.id(),
                new Money("EGP", "500000"), "capital-001"));
        payments.depositCash(ctx("cash", "deposit"), new CashDepositRequest("dep-001", a.id(),
                "CORP-A-001", new Money("EGP", "1000000")));
        for (String key : List.of("deposit", "deposit-retry")) {
            payments.depositCash(ctx("cash", key), new CashDepositRequest("dep-001", a.id(),
                    "CORP-A-001", new Money("EGP", "1000000")));
        }
        assertEquals(PaymentErrorCode.DAILY_CAP_EXCEEDED, assertThrows(PaymentException.class, () -> payments.depositCash(ctx("cash", "over-budget"),
                new CashDepositRequest("dep-002", a.id(), "CORP-A-001", new Money("EGP", "1")))).code());
        var payroll = new PayrollRequest("pay-001", "CORP-A-001",
                List.of(new PayrollItem("item-001", "EMP-B-001", new Money("EGP", "300000"))));
        var submitted = payments.submitPayroll(ctx("maker", "submit"), payroll);
        assertFalse(submitted.posted());
        state.setProperty("instruction", submitted.instructionId());
        assertEquals(submitted.instructionId(), payments.submitPayroll(ctx("maker", "fresh"), payroll).instructionId());
        assertEquals(PaymentErrorCode.SELF_APPROVAL, assertThrows(PaymentException.class, () ->
                payments.approvePayroll(ctx("maker", "self"), id("instruction"), new ApprovalRequest(1, "APPROVE"))).code());
        assertEquals(PaymentErrorCode.STALE_REVISION, assertThrows(PaymentException.class, () ->
                payments.approvePayroll(ctx("signer", "stale"), id("instruction"), new ApprovalRequest(2, "APPROVE"))).code());
        payments.approvePayroll(ctx("signer", "approve"), id("instruction"), new ApprovalRequest(1, "APPROVE"));
    }

    @Test void payrollSurvivesLostApprovalResponse() throws Exception {
        var ds = new PGSimpleDataSource();
        ds.setURL(System.getenv("BANK_DB_URL"));
        ds.setUser(System.getenv("BANK_DB_USER"));
        ds.setPassword(System.getenv("BANK_DB_PASSWORD"));
        var payments = new PaymentService(ds);
        Path file = Path.of(System.getenv("BANK_DAY_STATE"));
        try (var db = openConnection()) {
            if (!"yes".equals(System.getenv("BANK_DAY_REPLAY"))) {
                prepare(db, payments);
                try (var out = Files.newOutputStream(file)) { state.store(out, "Synthetic D1 references"); }
                return;
            }
            try (var in = Files.newInputStream(file)) { state.load(in); }
            var replay = payments.approvePayroll(ctx("signer", "approve"), id("instruction"), new ApprovalRequest(1, "APPROVE"));
            assertTrue(replay.posted());
            assertEquals(1, replay.postingIds().size());
            assertEquals(PaymentErrorCode.INSUFFICIENT_CASH, assertThrows(PaymentException.class, () ->
                    payments.withdrawCash(ctx("cash", "short"), new CashWithdrawalRequest("wd-short",
                            id("cashB"), "CORP-A-001", new Money("EGP", "500001")))).code());
            payments.withdrawCash(ctx("cash", "withdraw"), new CashWithdrawalRequest("wd-001",
                    id("cashB"), "EMP-B-001", new Money("EGP", "50000")));
            var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            var actual = new TreeMap<String, String>();
            var closing = mapper
                    .readTree(Path.of("acceptance/fixtures/payroll.json").toFile()).required("closing");
            for (String key : List.of("company", "employee")) {
                actual.put(key, Long.toString(PositionService.getPosition(db, id("run"), id(key)).orElseThrow().booked()));
            }
            for (String key : List.of("cashA", "cashB")) {
                assertTrue(payments.verifyCashUnitBalance(id("run"), id(key)));
                try (var ps = db.prepareStatement("SELECT balance FROM payments.cash_unit WHERE run=? AND id=?")) {
                    ps.setObject(1, id("run"));
                    ps.setObject(2, id(key));
                    try (var rs = ps.executeQuery()) {
                        assertTrue(rs.next());
                        actual.put(key, rs.getString(1));
                    }
                }
            }
            try (var ps = db.prepareStatement("SELECT side,sum(amount),count(distinct journal) FROM ledger.line WHERE run=? GROUP BY side")) {
                ps.setObject(1, id("run"));
                try (var rs = ps.executeQuery()) {
                    int sides = 0;
                    while (rs.next()) {
                        sides++;
                        assertEquals(4, rs.getInt(3));
                        actual.put("D".equals(rs.getString(1)) ? "grossDebits" : "grossCredits", rs.getString(2));
                    }
                    assertEquals(2, sides);
                }
            }

            try (var ps = db.prepareStatement("""
                    SELECT g.code, sum(CASE WHEN l.side='D' THEN l.amount ELSE -l.amount END)
                    FROM ledger.line l JOIN ledger.gl_account g ON g.run=l.run AND g.id=l.gl
                    WHERE l.run=? AND g.code IN ('1020','3010') GROUP BY g.code
                    """)) {
                ps.setObject(1, id("run"));
                try (var rs = ps.executeQuery()) {
                    while (rs.next()) {
                        boolean cash = "1020".equals(rs.getString(1));
                        actual.put(cash ? "totalCash" : "capital",
                                (cash ? rs.getBigDecimal(2) : rs.getBigDecimal(2).negate()).toPlainString());
                    }
                }
            }
            assertEquals(closing, mapper.valueToTree(actual));
            // Further exercises run after proving the immutable golden closing balances.
            var reversal = payments.requestReversal(ctx("operator", "reverse"), id("instruction"),
                    new ReversalRequest("rev-001", new Money("EGP", "10000"), "تصحيح"), "item-001");
            assertFalse(reversal.posted());
            assertTrue(payments.decideReversal(ctx("reviewer", "confirm-reversal"), reversal.instructionId(),
                    new ApprovalRequest(1, "APPROVE")).posted());
            assertEquals(710000, PositionService.getPosition(db, id("run"), id("company")).orElseThrow().booked());
            assertEquals(240000, PositionService.getPosition(db, id("run"), id("employee")).orElseThrow().booked());

            var hold = payments.placeHold(ctx("operator", "hold"), new PlaceHoldRequest(
                    "hold-001", "CORP-A-001", new Money("EGP", "10000"), BASE_INSTANT.plusSeconds(3600)));
            var capture = new CaptureHoldRequest(hold.instructionId(), hold.holdId(), "EMP-B-001",
                    new Money("EGP", "10000"), true);
            var result = payments.captureHold(ctx("operator", "capture"), capture);
            assertEquals(result, payments.captureHold(ctx("operator", "capture"), capture));
            assertEquals(PaymentErrorCode.HOLD_NOT_ACTIVE, assertThrows(PaymentException.class, () ->
                    payments.captureHold(ctx("operator", "second-capture"), capture)).code());
            assertEquals(700000, PositionService.getPosition(db, id("run"), id("company")).orElseThrow().booked());
            var second = payments.submitPayroll(ctx("maker", "new-submit"), new PayrollRequest("pay-002",
                    "CORP-A-001", List.of(new PayrollItem("item-001", "EMP-B-001", new Money("EGP", "300000")))));
            assertNotEquals(id("instruction").toString(), second.instructionId());
            assertTrue(payments.approvePayroll(ctx("signer", "second-approval"), UUID.fromString(second.instructionId()),
                    new ApprovalRequest(1, "APPROVE")).posted());
            assertTrue(payments.approvePayroll(ctx("signer", "second-approval"), UUID.fromString(second.instructionId()),
                    new ApprovalRequest(1, "APPROVE")).posted());
            assertEquals(400000, PositionService.getPosition(db, id("run"), id("company")).orElseThrow().booked());
            assertEquals(550000, PositionService.getPosition(db, id("run"), id("employee")).orElseThrow().booked());
            mapper.writerWithDefaultPrettyPrinter().writeValue(file.resolveSibling("report.json").toFile(),
                    Map.of("expectedPiastres", closing, "actualPiastres", actual,
                            "approvalPostingCountAfterRestart", replay.postingIds().size(),
                            "policy", "ORG-1", "controls", List.of("EG04", "EG07", "EG09"),
                            "skippedChecks", List.of()));
        }
    }
}
