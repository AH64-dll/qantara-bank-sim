package bank.products.common;

import bank.access.AccessDecision;
import bank.access.AccessDenialCode;
import bank.access.AccessService;
import bank.products.common.ProductModels.ProductContext;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * EG04 Credit governance service:
 * - Current simulated credit report requirement prior to credit approval.
 * - Transitive indirect ownership resolution across organization.ownership to detect related parties / insiders.
 * - Insider credit prohibition unless an explicit documented statutory exception resolution is provided.
 * - Serialized group exposure limit reservation via controls.exposure_group_limit FOR UPDATE.
 */
public final class ExposureControlService {

    private final ProductGovernance gov;

    public ExposureControlService(AccessService accessService) {
        this.gov = new ProductGovernance(Objects.requireNonNull(accessService, "accessService"));
    }

    public UUID recordCreditReport(
            Connection conn,
            ProductContext ctx,
            UUID obligorPersonId,
            UUID obligorCompanyId,
            String reportRef,
            int score,
            LocalDate validUntil,
            String reportDigest) throws SQLException {
        if ((obligorPersonId == null) == (obligorCompanyId == null)) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "obligor",
                    "Exactly one of obligorPersonId or obligorCompanyId is required");
        }
        if (reportRef == null || reportRef.isBlank() || score < 300 || score > 850 || validUntil == null) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "reportRef",
                    "Valid reportRef, score [300..850] and validUntil are required");
        }
        gov.requireGrant(conn, ctx, ProductGovernance.ACTION_MANAGE_EXPOSURE, ProductGovernance.PURPOSE_CREDIT_RISK,
                "RUN", ctx.runId(), null, null, null);

        UUID id = UUID.nameUUIDFromBytes(("credit-report:" + ctx.runId() + ":" + reportRef).getBytes(StandardCharsets.UTF_8));
        String digest = (reportDigest != null && reportDigest.matches("^[a-f0-9]{64}$"))
                ? reportDigest
                : ProductGovernance.sha256Hex("credit-report|" + ctx.runId() + "|" + reportRef + "|" + score + "|" + validUntil);
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO products.credit_report
                    (run, id, obligor_person, obligor_company, report_ref, score, valid_until, report_digest, actor, correlation)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (run, report_ref) DO NOTHING
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, id);
            ps.setObject(3, obligorPersonId);
            ps.setObject(4, obligorCompanyId);
            ps.setString(5, reportRef);
            ps.setInt(6, score);
            ps.setDate(7, Date.valueOf(validUntil));
            ps.setString(8, digest);
            ps.setObject(9, ctx.actorId());
            ps.setObject(10, ctx.correlationId());
            ps.executeUpdate();
        }
        return id;
    }

    public UUID registerRelatedParty(
            Connection conn,
            ProductContext ctx,
            UUID personId,
            String relationship,
            boolean insider,
            LocalDate effective,
            LocalDate until) throws SQLException {
        Objects.requireNonNull(personId, "personId");
        Objects.requireNonNull(relationship, "relationship");
        Objects.requireNonNull(effective, "effective");
        gov.requireGrant(conn, ctx, ProductGovernance.ACTION_MANAGE_EXPOSURE, ProductGovernance.PURPOSE_CREDIT_RISK,
                "RUN", ctx.runId(), null, null, null);

        UUID id = UUID.nameUUIDFromBytes(("rel-party:" + ctx.runId() + ":" + personId + ":" + relationship + ":" + effective)
                .getBytes(StandardCharsets.UTF_8));
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO products.related_party
                    (run, id, person, relationship, insider, effective, until, actor, correlation)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (run, person, relationship, effective) DO NOTHING
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, id);
            ps.setObject(3, personId);
            ps.setString(4, relationship);
            ps.setBoolean(5, insider);
            ps.setDate(6, Date.valueOf(effective));
            ps.setDate(7, until == null ? null : Date.valueOf(until));
            ps.setObject(8, ctx.actorId());
            ps.setObject(9, ctx.correlationId());
            ps.executeUpdate();
        }
        return id;
    }

    public void setExposureGroupLimit(Connection conn, ProductContext ctx, UUID groupRef, long capPiastres)
            throws SQLException {
        Objects.requireNonNull(groupRef, "groupRef");
        if (capPiastres < 0) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "cap", "cap must be nonnegative");
        }
        gov.requireGrant(conn, ctx, ProductGovernance.ACTION_MANAGE_EXPOSURE, ProductGovernance.PURPOSE_CREDIT_RISK,
                "RUN", ctx.runId(), null, null, null);
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO controls.exposure_group_limit (run, group_ref, cap, actor, correlation)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (run, group_ref) DO UPDATE
                SET cap = EXCLUDED.cap, version = controls.exposure_group_limit.version + 1,
                    updated_at = now(), actor = EXCLUDED.actor, correlation = EXCLUDED.correlation
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, groupRef);
            ps.setLong(3, capPiastres);
            ps.setObject(4, ctx.actorId());
            ps.setObject(5, ctx.correlationId());
            ps.executeUpdate();
        }
    }

    /**
     * Enforces EG04 current simulated credit report check prior to credit approval.
     */
    public void requireCurrentCreditReport(
            Connection conn, UUID runId, UUID obligorPersonId, UUID obligorCompanyId, LocalDate businessDate, UUID correlationId)
            throws SQLException {
        String sql = obligorPersonId != null
                ? "SELECT 1 FROM products.credit_report WHERE run = ? AND obligor_person = ? AND valid_until >= ? LIMIT 1"
                : "SELECT 1 FROM products.credit_report WHERE run = ? AND obligor_company = ? AND valid_until >= ? LIMIT 1";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, obligorPersonId != null ? obligorPersonId : obligorCompanyId);
            ps.setDate(3, Date.valueOf(businessDate));
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new ProductException(ProductErrorCode.CREDIT_REPORT_MISSING_OR_EXPIRED, correlationId,
                            "creditReport", "Current simulated credit report is required before credit approval (EG04)");
                }
            }
        }
    }

    /**
     * Resolves direct AND indirect (multi-tier corporate ownership) related-party / insider links (EG04).
     * Blocks restricted insider credit unless an explicit documented statutory exception resolution,
     * governance case record, and independent approver (distinct from originator across all logins)
     * are provided and authorized.
     */
    public Optional<UUID> checkRelatedPartyAndInsiderRestriction(
            Connection conn,
            ProductContext ctx,
            UUID obligorPersonId,
            UUID obligorCompanyId,
            LocalDate businessDate,
            UUID originatorPersonId,
            boolean statutoryExceptionApproved,
            UUID exceptionCaseId,
            UUID exceptionApproverActorId,
            String exceptionResolutionDigest) throws SQLException {
        Set<UUID> personsToCheck = new HashSet<>();
        if (obligorPersonId != null) {
            personsToCheck.add(obligorPersonId);
        }
        if (obligorCompanyId != null) {
            // Cycle-safe recursive walk across organization.ownership using UNION deduplication.
            try (PreparedStatement ps = conn.prepareStatement("""
                    WITH RECURSIVE chain(company_id) AS (
                        SELECT ?::uuid
                        UNION
                        SELECT o.parent
                        FROM chain c
                        JOIN organization.ownership o
                          ON o.run = ? AND o.company = c.company_id
                         AND o.parent IS NOT NULL
                         AND o.effective <= ?
                         AND (o.until IS NULL OR o.until >= ?)
                    )
                    SELECT DISTINCT o.owner
                    FROM chain c
                    JOIN organization.ownership o
                      ON o.run = ? AND o.company = c.company_id
                     AND o.owner IS NOT NULL
                     AND o.effective <= ?
                     AND (o.until IS NULL OR o.until >= ?)
                    """)) {
                Date sqlDate = Date.valueOf(businessDate);
                ps.setObject(1, obligorCompanyId);
                ps.setObject(2, ctx.runId());
                ps.setDate(3, sqlDate);
                ps.setDate(4, sqlDate);
                ps.setObject(5, ctx.runId());
                ps.setDate(6, sqlDate);
                ps.setDate(7, sqlDate);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        personsToCheck.add(rs.getObject(1, UUID.class));
                    }
                }
            }
        }

        boolean isRestrictedInsider = false;
        for (UUID personId : personsToCheck) {
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT 1 FROM products.related_party
                    WHERE run = ? AND person = ? AND insider = true
                      AND effective <= ? AND (until IS NULL OR until >= ?)
                    LIMIT 1
                    """)) {
                Date sqlDate = Date.valueOf(businessDate);
                ps.setObject(1, ctx.runId());
                ps.setObject(2, personId);
                ps.setDate(3, sqlDate);
                ps.setDate(4, sqlDate);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        isRestrictedInsider = true;
                        break;
                    }
                }
            }
        }

        if (isRestrictedInsider) {
            if (!statutoryExceptionApproved
                    || exceptionCaseId == null
                    || exceptionApproverActorId == null
                    || exceptionResolutionDigest == null
                    || !exceptionResolutionDigest.matches("^[a-f0-9]{64}$")) {
                throw new ProductException(ProductErrorCode.RELATED_PARTY_BREACH, ctx.correlationId(), "obligor",
                        "Insider/related-party credit (including indirect ownership) is prohibited without documented statutory exception case and independent approver (EG04)");
            }
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT 1 FROM controls.case_record WHERE run = ? AND id = ?
                    """)) {
                ps.setObject(1, ctx.runId());
                ps.setObject(2, exceptionCaseId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        throw new ProductException(ProductErrorCode.NOT_FOUND, ctx.correlationId(), "exceptionCaseId",
                                "Insider statutory exception case_record not found in run");
                    }
                }
            }
            ProductContext approverCtx = new ProductContext(
                    ctx.runId(), exceptionApproverActorId, ctx.correlationId(), ctx.policy(), ctx.asOf());
            AccessDecision approverDecision = gov.requireGrant(
                    conn, approverCtx,
                    ProductGovernance.ACTION_APPROVE_INSIDER_EXCEPTION,
                    ProductGovernance.PURPOSE_CREDIT_RISK,
                    "CASE", exceptionCaseId, null, null, null);
            if (approverDecision.personId() == null) {
                throw new ProductException(ProductErrorCode.FORBIDDEN, ctx.correlationId(), "exceptionApproverActorId",
                        "Statutory insider exception requires an active human approver");
            }
            if (originatorPersonId != null && originatorPersonId.equals(approverDecision.personId())) {
                gov.accessService().audit().recordDenial(
                        conn, ctx.runId(), approverDecision.actorId(), approverDecision.personId(), null,
                        ProductGovernance.ACTION_APPROVE_INSIDER_EXCEPTION, "CASE", exceptionCaseId,
                        ProductGovernance.PURPOSE_CREDIT_RISK, ctx.policy(), AccessDenialCode.SELF_APPROVAL,
                        ctx.asOf(), ctx.correlationId(), Map.of("reason", "insider_exception_self_approval"));
                throw new ProductException(ProductErrorCode.SELF_APPROVAL, ctx.correlationId(), "exceptionApproverActorId",
                        "Statutory insider exception approver must be distinct from contract originator (EG04)");
            }
            return Optional.of(approverDecision.personId());
        }
        return Optional.empty();
    }

    /**
     * Atomically reserves consolidated exposure capacity under group-limit lock (FOR UPDATE).
     * Concurrent approvals for related facilities serialize on controls.exposure_group_limit so
     * aggregate exposure can never exceed the configured cap. Automatically expires past-due reservations.
     */
    public UUID reserveGroupExposure(
            Connection conn,
            ProductContext ctx,
            UUID groupRef,
            UUID contractId,
            long amountPiastres,
            Instant expiry) throws SQLException {
        Objects.requireNonNull(groupRef, "groupRef");
        Objects.requireNonNull(contractId, "contractId");
        Objects.requireNonNull(expiry, "expiry");
        if (amountPiastres <= 0) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "amount",
                    "Exposure reservation amount must be positive");
        }
        if (!expiry.isAfter(ctx.asOf())) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "expiry",
                    "Exposure reservation expiry must be after ctx.asOf()");
        }

        long cap;
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT cap FROM controls.exposure_group_limit
                WHERE run = ? AND group_ref = ?
                FOR UPDATE
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, groupRef);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new ProductException(ProductErrorCode.NOT_FOUND, ctx.correlationId(), "groupRef",
                            "Exposure group limit not configured for group " + groupRef);
                }
                cap = rs.getLong(1);
            }
        }

        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE controls.exposure_reservation
                SET status = 'EXPIRED', version = version + 1, updated_at = now(), actor = ?, correlation = ?
                WHERE run = ? AND group_ref = ? AND status = 'ACTIVE' AND expiry <= ?
                """)) {
            ps.setObject(1, ctx.actorId());
            ps.setObject(2, ctx.correlationId());
            ps.setObject(3, ctx.runId());
            ps.setObject(4, groupRef);
            ps.setTimestamp(5, Timestamp.from(ctx.asOf()));
            ps.executeUpdate();
        }

        long activeSum;
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT COALESCE(SUM(amount), 0) FROM controls.exposure_reservation
                WHERE run = ? AND group_ref = ? AND status = 'ACTIVE' AND contract <> ?
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, groupRef);
            ps.setObject(3, contractId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                activeSum = rs.getLong(1);
            }
        }

        if (amountPiastres > cap - activeSum) {
            throw new ProductException(ProductErrorCode.EXPOSURE_LIMIT_EXCEEDED, ctx.correlationId(), "exposure",
                    "Consolidated group exposure (" + (activeSum + amountPiastres) + ") exceeds limit " + cap + " (EG04)");
        }

        UUID resId = UUID.nameUUIDFromBytes(("exp-res:" + ctx.runId() + ":" + groupRef + ":" + contractId)
                .getBytes(StandardCharsets.UTF_8));
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO controls.exposure_reservation
                    (run, id, group_ref, contract, amount, status, expiry, actor, correlation)
                VALUES (?, ?, ?, ?, ?, 'ACTIVE', ?, ?, ?)
                ON CONFLICT (run, group_ref, contract) DO UPDATE
                SET amount = EXCLUDED.amount, status = 'ACTIVE', expiry = EXCLUDED.expiry,
                    version = controls.exposure_reservation.version + 1, updated_at = now(),
                    actor = EXCLUDED.actor, correlation = EXCLUDED.correlation
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, resId);
            ps.setObject(3, groupRef);
            ps.setObject(4, contractId);
            ps.setLong(5, amountPiastres);
            ps.setTimestamp(6, Timestamp.from(expiry));
            ps.setObject(7, ctx.actorId());
            ps.setObject(8, ctx.correlationId());
            ps.executeUpdate();
        }
        return resId;
    }

    public void releaseGroupExposure(Connection conn, ProductContext ctx, UUID groupRef, UUID contractId)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT 1 FROM controls.exposure_group_limit
                WHERE run = ? AND group_ref = ?
                FOR UPDATE
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, groupRef);
            ps.executeQuery().close();
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE controls.exposure_reservation
                SET status = 'RELEASED', version = version + 1, updated_at = now(), actor = ?, correlation = ?
                WHERE run = ? AND group_ref = ? AND contract = ? AND status = 'ACTIVE'
                """)) {
            ps.setObject(1, ctx.actorId());
            ps.setObject(2, ctx.correlationId());
            ps.setObject(3, ctx.runId());
            ps.setObject(4, groupRef);
            ps.setObject(5, contractId);
            ps.executeUpdate();
        }
    }

    public void releaseAllGroupExposuresForContract(Connection conn, ProductContext ctx, UUID contractId)
            throws SQLException {
        List<UUID> groups = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT DISTINCT group_ref
                FROM controls.exposure_reservation
                WHERE run = ? AND contract = ? AND status = 'ACTIVE'
                ORDER BY group_ref ASC
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, contractId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    groups.add(rs.getObject(1, UUID.class));
                }
            }
        }
        for (UUID groupRef : groups) {
            releaseGroupExposure(conn, ctx, groupRef, contractId);
        }
    }
}
