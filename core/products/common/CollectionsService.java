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
import bank.accounting.PositionService;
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
        requireCreditContract(c, ctx.correlationId());
        gov.requireGrant(conn, ctx, ProductGovernance.ACTION_SERVICE_CONTRACT, ProductGovernance.PURPOSE_PRODUCT_SERVICING,
                "ACCOUNT", c.accountId(), c.branchId(), c.book(), null);
        if (!"ACTIVE".equals(c.state())) {
            throw new ProductException(ProductErrorCode.INVALID_STATE, ctx.correlationId(), "state",
                    "Only ACTIVE credit contracts can age arrears (state=" + c.state() + ")");
        }

        int maxDpd = 0;
        if ("CD02".equals(c.productCode())) {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE products.revolving_statement
                    SET status = 'OVERDUE', version = version + 1, updated_at = now(), actor = ?, correlation = ?
                    WHERE run = ? AND contract = ? AND due_date < ? AND status = 'ISSUED'
                    """)) {
                ps.setObject(1, ctx.actorId());
                ps.setObject(2, ctx.correlationId());
                ps.setObject(3, ctx.runId());
                ps.setObject(4, contractId);
                ps.setDate(5, Date.valueOf(asOfDate));
                ps.executeUpdate();
            }
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT MIN(due_date) FROM products.revolving_statement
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
        } else {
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
        return recordHardshipAmendment(
                conn, ctx, contractId, "HARDSHIP-" + contractId + "-" + shiftDays, shiftDays, reasonDigest);
    }

    public UUID recordHardshipAmendment(
            Connection conn,
            ProductContext ctx,
            UUID contractId,
            String amendmentRef,
            int shiftDays,
            String reasonDigest) throws SQLException {
        if (amendmentRef == null || amendmentRef.isBlank() || shiftDays <= 0) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "shiftDays",
                    "amendmentRef and positive hardship extension shiftDays are required");
        }
        ContractView c = ProductGovernance.requireContract(conn, ctx.runId(), contractId, ctx.correlationId(), true);
        requireCreditContract(c, ctx.correlationId());
        ScopedPrincipal approver = gov.requireHumanActor(conn, ctx);
        gov.requireGrant(conn, ctx, ProductGovernance.ACTION_AMEND_CONTRACT, ProductGovernance.PURPOSE_PRODUCT_SERVICING,
                "ACCOUNT", c.accountId(), c.branchId(), c.book(), null);

        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id FROM products.contract_amendment
                WHERE run = ? AND contract = ? AND amendment_ref = ?
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, contractId);
            ps.setString(3, amendmentRef);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getObject(1, UUID.class);
                }
            }
        }

        if (!"ACTIVE".equals(c.state())) {
            throw new ProductException(ProductErrorCode.INVALID_STATE, ctx.correlationId(), "state",
                    "Only ACTIVE credit contracts can be amended");
        }
        UUID creatorPerson = findPersonForActor(conn, ctx.runId(), c.createdByActorId());
        if (creatorPerson != null && creatorPerson.equals(approver.personId())) {
            gov.accessService().audit().recordDenial(conn, ctx.runId(), approver.actorId(), approver.personId(), null,
                    ProductGovernance.ACTION_AMEND_CONTRACT, "CONTRACT", contractId,
                    ProductGovernance.PURPOSE_PRODUCT_SERVICING, ctx.policy(), AccessDenialCode.SELF_APPROVAL,
                    ctx.asOf(), ctx.correlationId(), Map.of("reason", "amendment_self_approval_denied"));
            throw new ProductException(ProductErrorCode.SELF_APPROVAL, ctx.correlationId(), "approver",
                    "Hardship amendment requires independent approver distinct from contract originator");
        }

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
                : ProductGovernance.sha256Hex("hardship|" + contractId + "|" + amendmentRef + "|" + shiftDays + "|" + ctx.asOf());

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
        UUID amendId = UUID.nameUUIDFromBytes(("amend:" + ctx.runId() + ":" + contractId + ":" + amendmentRef)
                .getBytes(StandardCharsets.UTF_8));
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO products.contract_amendment
                    (run, id, contract, seq, amendment_ref, kind, reason_digest, original_schedule_digest, approver, actor, correlation)
                VALUES (?, ?, ?, ?, ?, 'HARDSHIP_EXTENSION', ?, ?, ?, ?, ?)
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, amendId);
            ps.setObject(3, contractId);
            ps.setInt(4, nextSeq);
            ps.setString(5, amendmentRef);
            ps.setString(6, cleanReasonDigest);
            ps.setString(7, originalScheduleDigest);
            ps.setObject(8, approver.personId());
            ps.setObject(9, ctx.actorId());
            ps.setObject(10, ctx.correlationId());
            ps.executeUpdate();
        }

        LocalDate asOfCairoDate = ctx.asOf().atZone(ProductGovernance.CAIRO_ZONE).toLocalDate();
        // Shift only unpaid/overdue future installments; only clear OVERDUE if new due >= asOfCairoDate.
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE products.installment
                SET due = (due + (? * INTERVAL '1 day'))::date,
                    status = CASE
                        WHEN status = 'OVERDUE' AND (due + (? * INTERVAL '1 day'))::date >= ? THEN 'SCHEDULED'
                        ELSE status
                    END,
                    version = version + 1, updated_at = now(), actor = ?, correlation = ?
                WHERE run = ? AND contract = ? AND status IN ('SCHEDULED', 'PARTIAL', 'OVERDUE')
                """)) {
            ps.setInt(1, shiftDays);
            ps.setInt(2, shiftDays);
            ps.setDate(3, Date.valueOf(asOfCairoDate));
            ps.setObject(4, ctx.actorId());
            ps.setObject(5, ctx.correlationId());
            ps.setObject(6, ctx.runId());
            ps.setObject(7, contractId);
            ps.executeUpdate();
        }

        int recomputedDpd = 0;
        LocalDate maxDue = null;
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT MIN(CASE WHEN status = 'OVERDUE' THEN due ELSE NULL END), MAX(due)
                FROM products.installment
                WHERE run = ? AND contract = ?
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, contractId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    Date earliestOverdue = rs.getDate(1);
                    if (earliestOverdue != null) {
                        recomputedDpd = (int) Math.max(0, ChronoUnit.DAYS.between(earliestOverdue.toLocalDate(), asOfCairoDate));
                    }
                    Date maxD = rs.getDate(2);
                    if (maxD != null) {
                        maxDue = maxD.toLocalDate();
                    }
                }
            }
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE products.contract
                SET days_past_due = ?, ends = COALESCE(?, ends), version = version + 1, updated_at = now(),
                    actor = ?, correlation = ?
                WHERE run = ? AND id = ?
                """)) {
            ps.setInt(1, recomputedDpd);
            ps.setDate(2, maxDue == null ? null : Date.valueOf(maxDue));
            ps.setObject(3, ctx.actorId());
            ps.setObject(4, ctx.correlationId());
            ps.setObject(5, ctx.runId());
            ps.setObject(6, contractId);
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
        requireCreditContract(c, ctx.correlationId());
        var grant = gov.requireGrant(conn, ctx, ProductGovernance.ACTION_ADJUST_ALLOWANCE,
                ProductGovernance.PURPOSE_PRODUCT_SERVICING, "ACCOUNT", c.accountId(), c.branchId(), c.book(),
                Math.abs(deltaPiastres));

        String effect = "j09:allowance:" + contractId + ":" + adjustmentRef;
        boolean alreadyPosted = journalExists(conn, ctx.runId(), effect);
        long newAllowance = c.allowanceBalancePiastres() + deltaPiastres;
        if (!alreadyPosted && newAllowance < 0) {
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
                    ctx.runId(), effect,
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
     * - Requires independent approver distinct from immutable contract originator across all logins.
     * - Requires existing case history in controls.case_record.
     * - For CONV: D 1290 -> C principal leaf (1200/1210/1220/1230) + optional C 1240 (accrued interest).
     * - For ISL (IS01): D 1290 (carrying principal = gross - deferred profit) + D 1320 (deferred profit) -> C 1310 (gross sale receivable).
     * - Releases any active EG04 group exposure reservations and closes CR03/CD02 facilities cleanly.
     */
    public WriteOffView approveWriteOff(
            Connection conn,
            ProductContext ctx,
            UUID contractId,
            UUID caseId,
            String reasonDigest) throws SQLException {
        Objects.requireNonNull(caseId, "caseId");
        ContractView c = ProductGovernance.requireContract(conn, ctx.runId(), contractId, ctx.correlationId(), true);
        requireCreditContract(c, ctx.correlationId());
        ScopedPrincipal approver = gov.requireHumanActor(conn, ctx);
        long maxEstimate = Math.max(c.principalPiastres(), c.limitPiastres()) + c.accruedIncomePiastres();
        var grant = gov.requireGrant(conn, ctx, ProductGovernance.ACTION_APPROVE_WRITEOFF,
                ProductGovernance.PURPOSE_PRODUCT_SERVICING, "ACCOUNT", c.accountId(), c.branchId(), c.book(),
                maxEstimate);

        Optional<WriteOffView> existing = findWriteOff(conn, ctx.runId(), contractId);
        if (existing.isPresent()) {
            return existing.get();
        }
        if ("WRITTEN_OFF".equals(c.state()) || "CLOSED".equals(c.state())) {
            throw new ProductException(ProductErrorCode.INVALID_STATE, ctx.correlationId(), "contractId",
                    "Contract is already " + c.state());
        }

        // Verify approver is distinct from immutable contract creator person (across all logins).
        UUID creatorPerson = findPersonForActor(conn, ctx.runId(), c.createdByActorId());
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
        long accruedToWriteOff = "IS01".equals(c.productCode()) ? 0L : c.accruedIncomePiastres();
        if (remainingGross <= 0 && accruedToWriteOff <= 0) {
            throw new ProductException(ProductErrorCode.INVALID_STATE, ctx.correlationId(), "contractId",
                    "No remaining principal or accrued balance to write off");
        }

        long deferredToReverse = "IS01".equals(c.productCode()) ? c.deferredProfitPiastres() : 0L;
        long carryingPrincipal = remainingGross - deferredToReverse;
        if (carryingPrincipal < 0 || (carryingPrincipal == 0 && accruedToWriteOff == 0)) {
            throw new ProductException(ProductErrorCode.INVALID_STATE, ctx.correlationId(), "contractId",
                    "Invalid carrying principal for write-off");
        }
        long totalAllowanceNeeded = carryingPrincipal + accruedToWriteOff;
        if (c.allowanceBalancePiastres() < totalAllowanceNeeded) {
            throw new ProductException(ProductErrorCode.INSUFFICIENT_ALLOWANCE, ctx.correlationId(), "allowance",
                    "Full write-off requires allowance (" + c.allowanceBalancePiastres()
                            + ") >= carrying balance (" + totalAllowanceNeeded + ")");
        }

        PeriodRecord period = gov.requireOpenPeriod(conn, ctx);
        String evDigest = (reasonDigest != null && reasonDigest.matches("^[a-f0-9]{64}$"))
                ? reasonDigest
                : ProductGovernance.sha256Hex("j09:writeoff|" + contractId + "|" + caseId + "|" + remainingGross);
        UUID evId = LedgerService.createEvidence(conn, ctx.runId(), "WRITEOFF_APPROVAL",
                c.contractRef(), 1, evDigest, "SV02_COLLECTIONS", ctx.actorId(), ctx.correlationId());

        List<PostingLine> lines = new ArrayList<>();
        if ("IS01".equals(c.productCode())) {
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
            lines.add(PostingLine.forGl("1290", Book.CONV, c.branchId(), Side.D, totalAllowanceNeeded,
                    LineDetailRef.evidence(evId), LineDetailRef.caseRef(caseId), LineDetailRef.contract(contractId)));
            if (carryingPrincipal > 0) {
                LineDetailRef principalRef = "CR03".equals(c.productCode())
                        ? LineDetailRef.facility(contractId)
                        : LineDetailRef.contract(contractId);
                lines.add(PostingLine.forGl(principalGl, Book.CONV, c.branchId(), Side.C, carryingPrincipal,
                        principalRef, LineDetailRef.caseRef(caseId)));
            }
            if (accruedToWriteOff > 0) {
                lines.add(PostingLine.forGl("1240", Book.CONV, c.branchId(), Side.C, accruedToWriteOff,
                        LineDetailRef.contract(contractId), LineDetailRef.caseRef(caseId)));
            }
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

        if (!posted.idempotentReplay()) {
            gov.reserveDailyCapIfPresent(conn, ctx, grant, ProductGovernance.ACTION_APPROVE_WRITEOFF,
                    ProductGovernance.PURPOSE_PRODUCT_SERVICING, totalAllowanceNeeded);
        }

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
            ps.setLong(6, totalAllowanceNeeded);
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
                    accrued_income = 0,
                    written_off_principal = written_off_principal + ?,
                    reserved_limit = 0,
                    principal = CASE WHEN product_code = 'CD02' THEN 0 ELSE principal END,
                    version = version + 1, updated_at = now(), actor = ?, correlation = ?
                WHERE run = ? AND id = ?
                """)) {
            ps.setLong(1, totalAllowanceNeeded);
            ps.setLong(2, deferredToReverse);
            ps.setLong(3, carryingPrincipal);
            ps.setObject(4, ctx.actorId());
            ps.setObject(5, ctx.correlationId());
            ps.setObject(6, ctx.runId());
            ps.setObject(7, contractId);
            ps.executeUpdate();
        }
        if ("CR03".equals(c.productCode())) {
            try {
                PositionService.updateOverdraftFacility(conn, ctx.runId(), c.accountId(), 0L, null,
                        ctx.actorId(), ctx.correlationId());
            } catch (AccountingException ex) {
                throw ProductGovernance.mapAccounting(ex, ctx.correlationId());
            }
        }
        if ("CD02".equals(c.productCode())) {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE products.revolving_hold
                    SET status = 'RELEASED', version = version + 1, updated_at = now(), actor = ?, correlation = ?
                    WHERE run = ? AND contract = ? AND status = 'ACTIVE'
                    """)) {
                ps.setObject(1, ctx.actorId());
                ps.setObject(2, ctx.correlationId());
                ps.setObject(3, ctx.runId());
                ps.setObject(4, contractId);
                ps.executeUpdate();
            }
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
        new ExposureControlService(gov.accessService()).releaseAllGroupExposuresForContract(conn, ctx, contractId);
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
        requireCreditContract(c, ctx.correlationId());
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
                                    LineDetailRef.evidence(evId), LineDetailRef.caseRef(wo.caseId()), LineDetailRef.contract(contractId)),
                            PostingLine.forGl("4050", c.book(), c.branchId(), Side.C, recoveryPiastres,
                                    LineDetailRef.evidence(evId), LineDetailRef.caseRef(wo.caseId()), LineDetailRef.contract(contractId))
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

    private static void requireCreditContract(ContractView c, UUID correlationId) {
        switch (c.productCode()) {
            case "CR01", "CR02", "CR03", "CD02", "IS01" -> {}
            default -> throw new ProductException(ProductErrorCode.INVALID_INPUT, correlationId, "contractId",
                    "SV02 collections/write-off applies only to financing contracts, not " + c.productCode());
        }
    }

    private long computeRemainingPrincipal(Connection conn, UUID runId, ContractView c) throws SQLException {
        if ("CR03".equals(c.productCode())) {
            return PositionService.getPosition(conn, runId, c.accountId())
                    .map(p -> p.overdraftUtilized())
                    .orElse(0L);
        }
        if ("CD02".equals(c.productCode())) {
            return c.principalPiastres();
        }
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

    private UUID findPersonForActor(Connection conn, UUID runId, UUID actorId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT person FROM organization.actor WHERE run = ? AND id = ?
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, actorId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getObject(1, UUID.class) : null;
            }
        }
    }

    private boolean journalExists(Connection conn, UUID runId, String effect) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT 1 FROM ledger.journal WHERE run = ? AND effect = ?
                """)) {
            ps.setObject(1, runId);
            ps.setString(2, effect);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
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
