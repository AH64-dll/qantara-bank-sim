package bank.payments.day;

import static org.junit.jupiter.api.Assertions.*;

import bank.access.AccessDenialCode;
import bank.access.AccessDeniedException;
import bank.accounting.AccountingException;
import bank.contracts.ApiError;
import bank.contracts.Money;
import bank.contracts.PaymentPosted;
import bank.contracts.PayrollItem;
import bank.integration.CommandStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Pure Java unit verification for D1 payments DTO validation, canonical digest determinism,
 * F0 contract payload compatibility, and safe F2/F3/CommandStore error mapping.
 */
final class PaymentsUnitTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void validatesMoneyAndPayrollItemsStrictly() {
        UUID corr = UUID.randomUUID();
        assertEquals(300_000L, PaymentService.parsePositiveMoney(new Money("EGP", "300000"), corr, "amount"));

        PaymentException frac = assertThrows(PaymentException.class, () ->
                PaymentService.parsePositiveMoney(new Money("EGP", "300.50"), corr, "amount"));
        assertEquals(PaymentErrorCode.INVALID_AMOUNT, frac.code());
        assertEquals(400, frac.httpStatus());

        PaymentException zero = assertThrows(PaymentException.class, () ->
                PaymentService.parsePositiveMoney(new Money("EGP", "0"), corr, "amount"));
        assertEquals(PaymentErrorCode.INVALID_AMOUNT, zero.code());

        PaymentException usd = assertThrows(PaymentException.class, () ->
                PaymentService.parsePositiveMoney(new Money("USD", "100"), corr, "amount"));
        assertEquals(PaymentErrorCode.INVALID_CURRENCY, usd.code());

        PaymentException empty = assertThrows(PaymentException.class, () ->
                PaymentService.validatePayrollItems(List.of(), "company-a", corr));
        assertEquals(PaymentErrorCode.INVALID_INPUT, empty.code());

        PaymentException dupKey = assertThrows(PaymentException.class, () ->
                PaymentService.validatePayrollItems(List.of(
                        new PayrollItem("s1", "emp-1", new Money("EGP", "100")),
                        new PayrollItem("s1", "emp-2", new Money("EGP", "200"))
                ), "company-a", corr));
        assertEquals(PaymentErrorCode.INVALID_INPUT, dupKey.code());

        PaymentException selfDest = assertThrows(PaymentException.class, () ->
                PaymentService.validatePayrollItems(List.of(
                        new PayrollItem("s1", "company-a", new Money("EGP", "100"))
                ), "company-a", corr));
        assertEquals(PaymentErrorCode.INVALID_INPUT, selfDest.code());

        PaymentException overflow = assertThrows(PaymentException.class, () ->
                PaymentService.validatePayrollItems(List.of(
                        new PayrollItem("s1", "emp-1", new Money("EGP", Long.toString(Long.MAX_VALUE))),
                        new PayrollItem("s2", "emp-2", new Money("EGP", "1"))
                ), "company-a", corr));
        assertEquals(PaymentErrorCode.INVALID_AMOUNT, overflow.code());
    }

    @Test
    void payrollCanonicalHashIsDeterministicAndSensitiveToEconomicChanges() {
        UUID corr = UUID.randomUUID();
        var v1 = PaymentService.validatePayrollItems(
                List.of(new PayrollItem("salary-01", "employee-b", new Money("EGP", "300000"))),
                "company-a", corr);
        var v2 = PaymentService.validatePayrollItems(
                List.of(new PayrollItem("salary-01", "employee-b", new Money("EGP", "300000"))),
                "company-a", corr);
        var vChanged = PaymentService.validatePayrollItems(
                List.of(new PayrollItem("salary-01", "employee-b", new Money("EGP", "300001"))),
                "company-a", corr);

        ObjectNode n1 = PaymentService.payrollCanonicalInput("corp-payroll-007", "company-a", v1);
        ObjectNode n2 = PaymentService.payrollCanonicalInput("corp-payroll-007", "company-a", v2);
        ObjectNode n3 = PaymentService.payrollCanonicalInput("corp-payroll-007", "company-a", vChanged);

        String h1 = CommandStore.digest(n1);
        String h2 = CommandStore.digest(n2);
        String h3 = CommandStore.digest(n3);
        assertEquals(h1, h2);
        assertEquals(64, h1.length());
        assertNotEquals(h1, h3);
    }

    @Test
    void mapsAccessAccountingAndCommandStoreErrorsToSafeApiErrors() {
        UUID corr = UUID.randomUUID();

        PaymentException selfApproval = PaymentException.fromAccess(
                new AccessDeniedException(AccessDenialCode.SELF_APPROVAL, corr, "approver", "self"), corr);
        assertEquals(PaymentErrorCode.SELF_APPROVAL, selfApproval.code());
        assertEquals(403, selfApproval.httpStatus());
        assertEquals(AccessDenialCode.SELF_APPROVAL, selfApproval.accessDenialCode().orElseThrow());
        ApiError err = selfApproval.toApiError();
        assertEquals("SELF_APPROVAL", err.code());
        assertEquals(corr.toString(), err.correlationId());
        assertFalse(err.retryable());
        assertEquals(List.of("approver"), err.fields());

        PaymentException stale = PaymentException.fromAccess(
                new AccessDeniedException(AccessDenialCode.STALE_REVISION, corr, "revision", "stale"), corr);
        assertEquals(PaymentErrorCode.STALE_REVISION, stale.code());
        assertEquals(409, stale.httpStatus());

        PaymentException dailyCap = PaymentException.fromAccess(
                new AccessDeniedException(AccessDenialCode.DAILY_CAP_EXCEEDED, corr, "amount", "cap"), corr);
        assertEquals(PaymentErrorCode.DAILY_CAP_EXCEEDED, dailyCap.code());
        assertEquals(422, dailyCap.httpStatus());

        PaymentException insufficient = PaymentException.fromAccounting(
                new AccountingException(AccountingException.ErrorCode.INSUFFICIENT_FUNDS, "low"), corr);
        assertEquals(PaymentErrorCode.INSUFFICIENT_FUNDS, insufficient.code());
        assertEquals(422, insufficient.httpStatus());
        assertEquals(AccountingException.ErrorCode.INSUFFICIENT_FUNDS, insufficient.accountingErrorCode().orElseThrow());

        PaymentException holdInactive = PaymentException.fromAccounting(
                new AccountingException(AccountingException.ErrorCode.HOLD_NOT_ACTIVE, "captured"), corr);
        assertEquals(PaymentErrorCode.HOLD_NOT_ACTIVE, holdInactive.code());
        assertEquals(409, holdInactive.httpStatus());

        PaymentException keyReused = PaymentException.fromKeyReused(new CommandStore.KeyReused(), corr);
        assertEquals(PaymentErrorCode.KEY_REUSED, keyReused.code());
        assertEquals(409, keyReused.httpStatus());
        assertFalse(keyReused.isRetryable());

        PaymentException serial = PaymentException.fromAccounting(
                new AccountingException(AccountingException.ErrorCode.SERIALIZATION_FAILURE, "retry"), corr);
        assertEquals(PaymentErrorCode.CONCURRENCY_CONFLICT, serial.code());
        assertTrue(serial.isRetryable());
    }

    @Test
    void paymentPostedContractShapeMatchesF0SchemaAndCairoDayStartIsDeterministic() throws Exception {
        UUID run = UUID.randomUUID();
        UUID agg = UUID.randomUUID();
        UUID corr = UUID.randomUUID();
        UUID post = UUID.randomUUID();
        UUID evt = UUID.randomUUID();
        Instant at = Instant.parse("2026-03-01T08:00:00Z");

        PaymentPosted posted = new PaymentPosted(
                evt.toString(), "payment.posted.v1", run.toString(), agg.toString(),
                2L, corr.toString(), post.toString(), at.toString(), "2026-03-01");
        JsonNode tree = MAPPER.valueToTree(posted);
        PaymentPosted decoded = MAPPER.treeToValue(tree, PaymentPosted.class);
        assertEquals(posted, decoded);
        assertEquals(9, tree.size());
        assertTrue(decoded.occurredAt().endsWith("Z"));

        // 2026-03-01 in Africa/Cairo (UTC+2) starts at 2026-02-28T22:00:00Z.
        assertEquals(Instant.parse("2026-02-28T22:00:00Z"),
                PaymentAuthorization.cairoBusinessDayStart(LocalDate.of(2026, 3, 1)));
    }

    @Test
    void contextRequiresValidRequestKeyForMutatingCommands() {
        PaymentContext readOnly = PaymentContext.readOnly(UUID.randomUUID(), UUID.randomUUID(), Instant.now());
        PaymentException missing = assertThrows(PaymentException.class, readOnly::requireRequestKey);
        assertEquals(PaymentErrorCode.INVALID_INPUT, missing.code());

        PaymentContext mutating = PaymentContext.of(UUID.randomUUID(), UUID.randomUUID(), Instant.now(), "req-key-1");
        assertEquals("req-key-1", mutating.requireRequestKey());
        assertEquals("ORG-1", mutating.policy());
    }
}
