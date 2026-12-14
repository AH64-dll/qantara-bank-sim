package bank.products.common;

import bank.access.AccessDenialCode;
import bank.access.AccessService;
import bank.access.ScopedPrincipal;
import bank.accounting.AccountingException;
import bank.accounting.Book;
import bank.accounting.JournalKind;
import bank.accounting.LedgerService;
import bank.accounting.LineDetailRef;
import bank.accounting.PeriodRecord;
import bank.accounting.PostingLine;
import bank.accounting.PostingRequest;
import bank.accounting.PostingResult;
import bank.accounting.Side;
import bank.products.common.ProductModels.ContractView;
import bank.products.common.ProductModels.ProductContext;
import bank.products.common.ProductModels.WriteOffView;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * SV02 Collections and Credit Servicing (Book B: CONV & ISL, posting rules J07-J09).
 * - Ages overdue installments and computes days_past_due.
 * - Reviews hardship and amends future unpaid installments prospectively while preserving
 *   an immutable digest of the original schedule.
 * - Adjusts credit loss allowance via J09 (5030 -> 1290 / 1290 -> 5030).
 * - Approves full write-off with independent approver and case history:
 *     CONV: 1290 -> principal (1200/1210/1220/1230)
 *     ISL (IS01): 1290 (allowance) + 1320 (remaining deferred profit) -> 1310 (gross sale receivable)
 * - Records linked post-write-off recovery (1100 -> 4050).
 */
public final class CollectionsService {

    private final ProductGovernance gov;

    public CollectionsService(AccessService accessService) {
        this.gov = new ProductGovernance(Objects.requireNonNull(accessService, "accessService"));
    }

    /**
     * Ages unpaid installments whose due date precedes {@code asOfDate}, marking them OVERDUE
     * and updating contract.days_past_due.
     */
    public ContractView ageArrears(Connection conn, ProductContext ctx, UUID contractId, LocalDate asOfDate)
            throws SQLException {
        Objects.requireNonNull(asOfDate, "asOfDate");
        ContractView c = ProductGovernance.requireContract(conn, ctx.runId(), contractId, ctx.correlationId(), true);
        gov.requireGrant(conn, ctx, ProductGovernance.ACTION_SERVICE_CONTRACT, ProductGovernance.PURPOSE_PRODUCT_SERVICING,
                "ACCOUNT", c.accountId(), c.branchId(), c.book(), null);

        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE products.installment
                SET status = 'OVERDUE', version = version + 1, updated_at = now(), actor = ?, correlation = ?
                WHERE run = ? AND contract = ? AND due < ? AND status IN ('SCHEDULED', 'PARTIAL')
                """)) {
            ps.setObject(1, ctx.actorId());
            ps.setObject(2, ctx.correlationId());
            ps.setObject(3, ctx.runId());
            ps.setObject(4, contractId);
            ps.setDate(5, Date.valueOf(asOfDate));
            ps.executeUpdate();
        }

        int maxDpd = 0;
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT MIN(due) FROM products.installment
                WHERE run = ? AND contract = ? AND status = 'OVERDUE'
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, contractId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    Date earliest = rs.getDate(1);
                    if (earliest != null) {
                        maxDpd = (int) Math.max(0, ChronoUnit.DAYS.between(earliest.toLocalDate(), asOfDate));
                    }
                }
            }
        }

        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE products.contract
                SET days_past_due = ?, version = version + 1, updated_at = now(), actor = ?, correlation = ?
                WHERE run = ? AND id = ?
                """)) {
            ps.setInt(1, maxDpd);
            ps.setObject(2, ctx.actorId());
            ps.setObject(3, ctx.correlationId());
            ps.setObject(4, ctx.runId());
            ps.setObject(5, contractId);
            ps.executeUpdate();
        }
        return ProductGovernance.requireContract(conn, ctx.runId(), contractId, ctx.correlationId(), false);
    }

    /**
     * Records a prospectively approved hardship amendment shifting unpaid installment due dates by
     * {@code shiftDays} while preserving an immutable digest of the original schedule in products.contract_amendment.
     */
    public UUID recordHardshipAmendment(
            Connection conn,
            ProductContext ctx,
            UUID contractId,
            int shiftDays,
            String reasonDigest) throws SQLException {
        if (shiftDays <= 0) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "shiftDays",
                    "Hardship extension shiftDays must be positive");
        }
        ContractView c = ProductGovernance.requireContract(conn, ctx.runId(), contractId, ctx.correlationId(), true);
        ScopedPrincipal approver = gov.requireHumanActor(conn, ctx);
        gov.requireGrant(conn, ctx, ProductGovernance.ACTION_AMEND_CONTRACT, ProductGovernance.PURPOSE_PRODUCT_SERVICING,
                "ACCOUNT", c.accountId(), c.branchId(), c.book(), null);

        // Snapshot current schedule deterministically before prospective extension.
        StringBuilder sb = new StringBuilder();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT seq, due, principal, income, paid_principal, paid_income, status
                FROM products.installment
                WHERE run = ? AND contract = ?
                ORDER BY seq ASC
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, contractId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    sb.append(rs.getInt("seq")).append('|')
                      .append(rs.getDate("due")).append('|')
                      .append(rs.getLong("principal")).append('|')
                      .append(rs.getLong("income")).append('|')
                      .append(rs.getLong("paid_principal")).append('|')
                      .append(rs.getLong("paid_income")).append('|')
                      .append(rs.getString("status")).append('\n');
                }
            }
        }
        String originalScheduleDigest = ProductGovernance.sha256Hex(sb.toString());
        String cleanReasonDigest = (reasonDigest != null && reasonDigest.matches("^[a-f0-9]{64}$"))
                ? reasonDigest
                : ProductGovernance.sha256Hex("hardship|" + contractId + "|" + shiftDays + "|" + ctx.asOf());

        int nextSeq;
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT COALESCE(MAX(seq), 0) + 1 FROM products.contract_amendment WHERE run = ? AND contract = ?
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, contractId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                nextSeq = rs.getInt(1);
            }
        }
        UUID amendId = UUID.randomUUID();
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO products.contract_amendment
                    (run, id, contract, seq, kind, reason_digest, original_schedule_digest, approver, actor, correlation)
                VALUES (?, ?, ?, ?, 'HARDSHIP_EXTENSION', ?, ?, ?, ?, ?)
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, amendId);
            ps.setObject(3, contractId);
            ps.setInt(4, nextSeq);
            ps.setString(5, cleanReasonDigest);
            ps.setString(6, originalScheduleDigest);
            ps.setObject(7, approver.personId());
            ps.setObject(8, ctx.actorId());
            ps.setObject(9, ctx.correlationId());
            ps.executeUpdate();
        }

        // Shift only unpaid/overdue future installments; never alter PAID installments.
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE products.installment
                SET due = due + (? * INTERVAL '1 day'),
                    status = CASE WHEN status = 'OVERDUE' THEN 'SCHEDULED' ELSE status END,
                    version = version + 1, updated_at = now(), actor = ?, correlation = ?
                WHERE run = ? AND contract = ? AND status IN ('SCHEDULED', 'PARTIAL', 'OVERDUE')
                """)) {
            ps.setInt(1, shiftDays);
            ps.setObject(2, ctx.actorId());
            ps.setObject(3, ctx.correlationId());
            ps.setObject(4, ctx.runId());
            ps.setObject(5, contractId);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE products.contract
                SET days_past_due = 0, version = version + 1, updated_at = now(), actor = ?, correlation = ?
                WHERE run = ? AND id = ?
                """)) {
            ps.setObject(1, ctx.actorId());
            ps.setObject(2, ctx.correlationId());
            ps.setObject(3, ctx.runId());
            ps.setObject(4, contractId);
            ps.executeUpdate();
        }
        return amendId;
    }

    /**
     * Adjusts credit loss allowance via J09:
     * - Positive delta: increase allowance (5030 D / 1290 C)
     * - Negative delta: release allowance (1290 D / 5030 C)
     * Idempotent on (run, contractId, adjustmentRef).
     */
    public UUID adjustAllowance(
            Connection conn,
            ProductContext ctx,
            UUID contractId,
            String adjustmentRef,
            long deltaPiastres,
            String modelRunRef) throws SQLException {
        if (adjustmentRef == null || adjustmentRef.isBlank() || deltaPiastres == 0
                || modelRunRef == null || modelRunRef.isBlank()) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "deltaPiastres",
                    "adjustmentRef, non-zero deltaPiastres, and modelRunRef are required");
        }
        ContractView c = ProductGovernance.requireContract(conn, ctx.runId(), contractId, ctx.correlationId(), true);
        var grant = gov.requireGrant(conn, ctx, ProductGovernance.ACTION_ADJUST_ALLOWANCE,
                ProductGovernance.PURPOSE_PRODUCT_SERVICING, "ACCOUNT", c.accountId(), c.branchId(), c.book(),
                Math.abs(deltaPiastres));

        long newAllowance = c.allowanceBalancePiastres() + deltaPiastres;
        if (newAllowance < 0) {
            throw new ProductException(ProductErrorCode.INSUFFICIENT_ALLOWANCE, ctx.correlationId(), "deltaPiastres",
                    "Allowance release exceeds current allowance balance " + c.allowanceBalancePiastres());
        }

        PeriodRecord period = gov.requireOpenPeriod(conn, ctx);
        String evDigest = ProductGovernance.sha256Hex("j09:allowance|" + contractId + "|" + adjustmentRef + "|" + modelRunRef);
        UUID evId = LedgerService.createEvidence(conn, ctx.runId(), "IMPAIRMENT_MODEL_RUN",
                modelRunRef + ":" + adjustmentRef, 1, evDigest, "RISK_IMPAIRMENT", ctx.actorId(), ctx.correlationId());

        long absAmt = Math.abs(deltaPiastres);
        List<PostingLine> lines = deltaPiastres > 0
                ? List.of(
                        PostingLine.forGl("5030", c.book(), c.branchId(), Side.D, absAmt, LineDetailRef.evidence(evId), LineDetailRef.contract(contractId)),
                        PostingLine.forGl("1290", c.book(), c.branchId(), Side.C, absAmt, LineDetailRef.evidence(evId), LineDetailRef.contract(contractId)))
                : List.of(
                        PostingLine.forGl("1290", c.book(), c.branchId(), Side.D, absAmt, LineDetailRef.evidence(evId), LineDetailRef.contract(contractId)),
                        PostingLine.forGl("5030", c.book(), c.branchId(), Side.C, absAmt, LineDetailRef.evidence(evId), LineDetailRef.contract(contractId)));

        PostingResult posted;
        try {
            posted = LedgerService.post(conn, new PostingRequest(
                    ctx.runId(), "j09:allowance:" + contractId + ":" + adjustmentRef,
                    JournalKind.ORDINARY, "J09", period.id(), null, null,
                    period.businessDate(), ctx.asOf(), "J09:ALLOWANCE:" + c.contractRef(), "EGP",
                    ctx.actorId(), ctx.correlationId(), lines));
        } catch (AccountingException ex) {
            throw ProductGovernance.mapAccounting(ex, ctx.correlationId());
        }

        if (!posted.idempotentReplay()) {
            gov.reserveDailyCapIfPresent(conn, ctx, grant, ProductGovernance.ACTION_ADJUST_ALLOWANCE,
                    ProductGovernance.PURPOSE_PRODUCT_SERVICING, absAmt);
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE products.contract
                    SET allowance_balance = ?, version = version + 1, updated_at = now(), actor = ?, correlation = ?
                    WHERE run = ? AND id = ?
                    """)) {
                ps.setLong(1, newAllowance);
                ps.setObject(2, ctx.actorId());
                ps.setObject(3, ctx.correlationId());
                ps.setObject(4, ctx.runId());
                ps.setObject(5, contractId);
                ps.executeUpdate();
            }
        }
        return posted.journalId();
    }

    /**
     * Approves full write-off of a fully-covered financing contract via J09.
     * - Requires independent approver distinct from contract originator (no self-approval).
     * - Requires existing case history in controls.case_record.
     * - For CONV: D 1290 -> C principal leaf (1200/1210/1220/1230).
     * - For ISL (IS01): D 1290 (carrying principal = gross - deferred profit) + D 1320 (deferred profit) -> C 1310 (gross receivable).
     */
    public WriteOffView approveWriteOff(
            Connection conn,
            ProductContext ctx,
            UUID contractId,
            UUID caseId,
            String reasonDigest) throws SQLException {
        Objects.requireNonNull(caseId, "caseId");
        ContractView c = ProductGovernance.requireContract(conn, ctx.runId(), contractId, ctx.correlationId(), true);
        ScopedPrincipal approver = gov.requireHumanActor(conn, ctx);
        var grant = gov.requireGrant(conn, ctx, ProductGovernance.ACTION_APPROVE_WRITEOFF,
                ProductGovernance.PURPOSE_PRODUCT_SERVICING, "ACCOUNT", c.accountId(), c.branchId(), c.book(),
                c.principalPiastres());

        Optional<WriteOffView> existing = findWriteOff(conn, ctx.runId(), contractId);
        if (existing.isPresent()) {
            return existing.get();
        }
        if ("WRITTEN_OFF".equals(c.state()) || "CLOSED".equals(c.state())) {
            throw new ProductException(ProductErrorCode.INVALID_STATE, ctx.correlationId(), "contractId",
                    "Contract is already " + c.state());
        }

        // Verify approver is distinct from contract creator person.
        UUID creatorPerson = findContractCreatorPerson(conn, ctx.runId(), contractId);
        if (creatorPerson != null && creatorPerson.equals(approver.personId())) {
            gov.accessService().audit().recordDenial(conn, ctx.runId(), approver.actorId(), approver.personId(), null,
                    ProductGovernance.ACTION_APPROVE_WRITEOFF, "CONTRACT", contractId,
                    ProductGovernance.PURPOSE_PRODUCT_SERVICING, ctx.policy(), AccessDenialCode.SELF_APPROVAL,
                    ctx.asOf(), ctx.correlationId(), Map.of("reason", "writeoff_self_approval_denied"));
            throw new ProductException(ProductErrorCode.SELF_APPROVAL, ctx.correlationId(), "approver",
                    "Write-off requires independent approver distinct from contract originator");
        }

        // Verify case history exists in controls.case_record in the same run.
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT 1 FROM controls.case_record WHERE run = ? AND id = ?
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, caseId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new ProductException(ProductErrorCode.NOT_FOUND, ctx.correlationId(), "caseId",
                            "Write-off requires an existing collections case_record in run (CHART.md J09)");
                }
            }
        }

        long remainingGross = computeRemainingPrincipal(conn, ctx.runId(), c);
        if (remainingGross <= 0) {
            throw new ProductException(ProductErrorCode.INVALID_STATE, ctx.correlationId(), "contractId",
                    "No remaining principal to write off");
        }

        long deferredToReverse = "IS01".equals(c.productCode()) ? c.deferredProfitPiastres() : 0L;
        long carryingPrincipal = remainingGross - deferredToReverse;
        if (carryingPrincipal <= 0) {
            throw new ProductException(ProductErrorCode.INVALID_STATE, ctx.correlationId(), "contractId",
                    "Invalid carrying principal for write-off");
        }
        if (c.allowanceBalancePiastres() < carryingPrincipal) {
            throw new ProductException(ProductErrorCode.INSUFFICIENT_ALLOWANCE, ctx.correlationId(), "allowance",
                    "Full write-off requires allowance (" + c.allowanceBalancePiastres()
                            + ") >= carrying principal (" + carryingPrincipal + ")");
        }

        PeriodRecord period = gov.requireOpenPeriod(conn, ctx);
        String evDigest = (reasonDigest != null && reasonDigest.matches("^[a-f0-9]{64}$"))
                ? reasonDigest
                : ProductGovernance.sha256Hex("j09:writeoff|" + contractId + "|" + caseId + "|" + remainingGross);
        UUID evId = LedgerService.createEvidence(conn, ctx.runId(), "WRITEOFF_APPROVAL",
                c.contractRef(), 1, evDigest, "SV02_COLLECTIONS", ctx.actorId(), ctx.correlationId());

        List<PostingLine> lines = new ArrayList<>();
        if ("IS01".equals(c.productCode())) {
            // CHART.md J09: "For fully written-off sale also debit remaining 1320 and credit gross 1310 for allowance plus deferred profit."
            lines.add(PostingLine.forGl("1290", Book.ISL, c.branchId(), Side.D, carryingPrincipal,
                    LineDetailRef.evidence(evId), LineDetailRef.caseRef(caseId), LineDetailRef.contract(contractId)));
            if (deferredToReverse > 0) {
                lines.add(PostingLine.forGl("1320", Book.ISL, c.branchId(), Side.D, deferredToReverse,
                        LineDetailRef.contract(contractId), LineDetailRef.caseRef(caseId)));
            }
            lines.add(PostingLine.forGl("1310", Book.ISL, c.branchId(), Side.C, remainingGross,
                    LineDetailRef.contract(contractId), LineDetailRef.caseRef(caseId)));
        } else {
            String principalGl = principalGlForProduct(c.productCode());
            lines.add(PostingLine.forGl("1290", Book.CONV, c.branchId(), Side.D, carryingPrincipal,
                    LineDetailRef.evidence(evId), LineDetailRef.caseRef(caseId), LineDetailRef.contract(contractId)));
            lines.add(PostingLine.forGl(principalGl, Book.CONV, c.branchId(), Side.C, carryingPrincipal,
                    LineDetailRef.contract(contractId), LineDetailRef.caseRef(caseId)));
        }

        PostingResult posted;
        try {
            posted = LedgerService.post(conn, new PostingRequest(
                    ctx.runId(), "j09:writeoff:" + contractId,
                    JournalKind.ORDINARY, "J09", period.id(), null, null,
                    period.businessDate(), ctx.asOf(), "J09:WRITEOFF:" + c.contractRef(), "EGP",
                    ctx.actorId(), ctx.correlationId(), lines));
        } catch (AccountingException ex) {
            throw ProductGovernance.mapAccounting(ex, ctx.correlationId());
        }

        gov.reserveDailyCapIfPresent(conn, ctx, grant, ProductGovernance.ACTION_APPROVE_WRITEOFF,
                ProductGovernance.PURPOSE_PRODUCT_SERVICING, carryingPrincipal);

        UUID woId = UUID.nameUUIDFromBytes(("writeoff:" + ctx.runId() + ":" + contractId).getBytes(StandardCharsets.UTF_8));
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO products.writeoff_record (
                    run, id, contract, principal_written_off, deferred_profit_reversed,
                    allowance_used, journal, case_id, approver, actor, correlation
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, woId);
            ps.setObject(3, contractId);
            ps.setLong(4, carryingPrincipal);
            ps.setLong(5, deferredToReverse);
            ps.setLong(6, carryingPrincipal);
            ps.setObject(7, posted.journalId());
            ps.setObject(8, caseId);
            ps.setObject(9, approver.personId());
            ps.setObject(10, ctx.actorId());
            ps.setObject(11, ctx.correlationId());
            ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE products.contract
                SET state = 'WRITTEN_OFF',
                    allowance_balance = allowance_balance - ?,
                    deferred_profit = deferred_profit - ?,
                    written_off_principal = written_off_principal + ?,
                    version = version + 1, updated_at = now(), actor = ?, correlation = ?
                WHERE run = ? AND id = ?
                """)) {
            ps.setLong(1, carryingPrincipal);
            ps.setLong(2, deferredToReverse);
            ps.setLong(3, carryingPrincipal);
            ps.setObject(4, ctx.actorId());
            ps.setObject(5, ctx.correlationId());
            ps.setObject(6, ctx.runId());
            ps.setObject(7, contractId);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE products.installment
                SET status = 'WRITTEN_OFF', version = version + 1, updated_at = now(), actor = ?, correlation = ?
                WHERE run = ? AND contract = ? AND status IN ('SCHEDULED', 'PARTIAL', 'OVERDUE')
                """)) {
            ps.setObject(1, ctx.actorId());
            ps.setObject(2, ctx.correlationId());
            ps.setObject(3, ctx.runId());
            ps.setObject(4, contractId);
            ps.executeUpdate();
        }
        return findWriteOff(conn, ctx.runId(), contractId).orElseThrow();
    }

    /**
     * Records a post-write-off recovery linked to prior writeoff_record via J09 (1100 -> 4050).
     * Idempotent on (run, contractId, recoveryRef).
     */
    public WriteOffView recordRecovery(
            Connection conn,
            ProductContext ctx,
            UUID contractId,
            String recoveryRef,
            long recoveryPiastres) throws SQLException {
        if (recoveryRef == null || recoveryRef.isBlank() || recoveryPiastres <= 0) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "recoveryRef",
                    "recoveryRef and positive recoveryPiastres are required");
        }
        ContractView c = ProductGovernance.requireContract(conn, ctx.runId(), contractId, ctx.correlationId(), true);
        var grant = gov.requireGrant(conn, ctx, ProductGovernance.ACTION_RECORD_RECOVERY,
                ProductGovernance.PURPOSE_PRODUCT_SERVICING, "ACCOUNT", c.accountId(), c.branchId(), c.book(),
                recoveryPiastres);

        WriteOffView wo = findWriteOff(conn, ctx.runId(), contractId)
                .orElseThrow(() -> new ProductException(ProductErrorCode.INVALID_STATE, ctx.correlationId(), "contractId",
                        "Recovery requires a linked prior write-off record (SV02)"));

        PeriodRecord period = gov.requireOpenPeriod(conn, ctx);
        String evDigest = ProductGovernance.sha256Hex("j09:recovery|" + wo.id() + "|" + recoveryRef + "|" + recoveryPiastres);
        UUID evId = LedgerService.createEvidence(conn, ctx.runId(), "PRIOR_WRITEOFF_RECOVERY",
                wo.id() + ":" + recoveryRef, 1, evDigest, "SV02_COLLECTIONS", ctx.actorId(), ctx.correlationId());

        PostingResult posted;
        try {
            posted = LedgerService.post(conn, new PostingRequest(
                    ctx.runId(), "j09:recovery:" + contractId + ":" + recoveryRef,
                    JournalKind.ORDINARY, "J09", period.id(), null, null,
                    period.businessDate(), ctx.asOf(), "J09:RECOVERY:" + c.contractRef(), "EGP",
                    ctx.actorId(), ctx.correlationId(),
                    List.of(
                            PostingLine.forGl("1100", c.book(), c.branchId(), Side.D, recoveryPiastres,
                                    LineDetailRef.evidence(evId), LineDetailRef.caseRef(wo.caseId())),
                            PostingLine.forGl("4050", c.book(), c.branchId(), Side.C, recoveryPiastres,
                                    LineDetailRef.evidence(evId), LineDetailRef.caseRef(wo.caseId()))
                    )));
        } catch (AccountingException ex) {
            throw ProductGovernance.mapAccounting(ex, ctx.correlationId());
        }

        if (!posted.idempotentReplay()) {
            gov.reserveDailyCapIfPresent(conn, ctx, grant, ProductGovernance.ACTION_RECORD_RECOVERY,
                    ProductGovernance.PURPOSE_PRODUCT_SERVICING, recoveryPiastres);
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE products.writeoff_record
                    SET recovered_total = recovered_total + ?, version = version + 1, updated_at = now(),
                        actor = ?, correlation = ?
                    WHERE run = ? AND id = ?
                    """)) {
                ps.setLong(1, recoveryPiastres);
                ps.setObject(2, ctx.actorId());
                ps.setObject(3, ctx.correlationId());
                ps.setObject(4, ctx.runId());
                ps.setObject(5, wo.id());
                ps.executeUpdate();
            }
        }
        return findWriteOff(conn, ctx.runId(), contractId).orElseThrow();
    }

    private long computeRemainingPrincipal(Connection conn, UUID runId, ContractView c) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT COUNT(*), COALESCE(SUM(principal - paid_principal), 0)
                FROM products.installment
                WHERE run = ? AND contract = ?
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, c.id());
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                if (rs.getInt(1) > 0) {
                    return rs.getLong(2);
                }
            }
        }
        return c.principalPiastres() - c.writtenOffPrincipalPiastres();
    }

    private static String principalGlForProduct(String productCode) {
        return switch (productCode) {
            case "CR01" -> "1200";
            case "CR02" -> "1210";
            case "CR03" -> "1220";
            case "CD02" -> "1230";
            default -> throw new IllegalArgumentException("Unsupported conventional write-off product: " + productCode);
        };
    }

    private UUID findContractCreatorPerson(Connection conn, UUID runId, UUID contractId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT a.person
                FROM products.contract c
                JOIN organization.actor a ON a.run = c.run AND a.id = c.actor
                WHERE c.run = ? AND c.id = ?
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, contractId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getObject(1, UUID.class) : null;
            }
        }
    }

    public Optional<WriteOffView> findWriteOff(Connection conn, UUID runId, UUID contractId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, contract, principal_written_off, deferred_profit_reversed,
                       allowance_used, journal, case_id, approver, recovered_total
                FROM products.writeoff_record
                WHERE run = ? AND contract = ?
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, contractId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(new WriteOffView(
                        rs.getObject("id", UUID.class),
                        rs.getObject("contract", UUID.class),
                        rs.getLong("principal_written_off"),
                        rs.getLong("deferred_profit_reversed"),
                        rs.getLong("allowance_used"),
                        rs.getObject("journal", UUID.class),
                        rs.getObject("case_id", UUID.class),
                        rs.getObject("approver", UUID.class),
                        rs.getLong("recovered_total")));
            }
        }
    }
}
