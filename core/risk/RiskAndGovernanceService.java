package bank.risk;

import bank.access.AccessDeniedException;
import bank.access.AccessRequest;
import bank.access.AccessService;
import bank.access.CaseRecord;
import bank.access.ScopedPrincipal;
import bank.accounting.Book;
import bank.accounting.PeriodRecord;
import bank.accounting.PeriodService;
import bank.risk.RiskModels.*;
import bank.treasury.TreasuryModels.MaturityLadderBucket;
import bank.treasury.TreasuryModels.TreasuryMaturityLadder;
import bank.treasury.TreasuryService;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Institutional Risk, Liquidity (EG11), Board Limit Publishing (EG03), Governance & External Audit
 * Independence (EG03/EG05), Concentration & Solvency Stress Detection, and Supervisory Recovery
 * with anti-executive-suppression and independent retest (EG08).
 */
public final class RiskAndGovernanceService {

    public static final String ACTION_PUBLISH_BOARD_LIMIT = "PUBLISH_BOARD_LIMIT";
    public static final String ACTION_CHARTER_COMMITTEE = "CHARTER_BOARD_COMMITTEE";
    public static final String ACTION_APPOINT_AUDITOR = "APPOINT_EXTERNAL_AUDITOR";
    public static final String ACTION_EVALUATE_RISK = "EVALUATE_RISK_METRICS";
    public static final String ACTION_TRIGGER_ESCALATION = "TRIGGER_RECOVERY_ESCALATION";
    public static final String ACTION_RECORD_RECOVERY = "RECORD_RECOVERY_ACTION";
    public static final String ACTION_RETEST_RECOVERY = "RETEST_RECOVERY_SCENARIO";
    public static final String PURPOSE_BOARD_GOVERNANCE = "GOVERNANCE_OVERSIGHT";
    public static final String PURPOSE_RISK = "RISK_MONITORING";
    public static final String PURPOSE_SUPERVISION = "SUPERVISORY_OVERSIGHT";

    private static final Set<String> NON_EXEC_ROLES = Set.of("NON_EXECUTIVE_DIRECTOR", "COMMITTEE_MEMBER");
    private static final Set<String> EXEC_ROLES = Set.of("CEO", "TREASURY_DEALER", "FINANCE_ACCOUNTANT");
    private static final Set<String> INDEPENDENT_RETEST_ROLES = Set.of(
            "EXTERNAL_AUDITOR", "INTERNAL_AUDITOR", "SUPERVISOR", "HEAD_OF_RISK");

    private final AccessService accessService;
    private final TreasuryService treasuryService;

    public RiskAndGovernanceService(AccessService accessService, TreasuryService treasuryService) {
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.treasuryService = Objects.requireNonNull(treasuryService, "treasuryService");
    }

    /**
     * Publishes a versioned Board Risk Limit (single-writer board governance).
     * Strictly rejects executives, treasury dealers, or risk officers attempting to raise/alter limits.
     */
    public BoardLimitView publishBoardLimit(
            Connection conn,
            RiskContext ctx,
            String policyVersion,
            String limitCode,
            String bookLabel,
            LimitKind limitKind,
            long thresholdValue,
            String unit,
            LocalDate effectiveDate,
            UUID boardMeetingId) throws SQLException {
        Objects.requireNonNull(limitKind, "limitKind");
        Objects.requireNonNull(effectiveDate, "effectiveDate");
        Objects.requireNonNull(boardMeetingId, "boardMeetingId");
        if (policyVersion == null || policyVersion.isBlank() || limitCode == null || limitCode.isBlank()
                || (!"CONV".equals(bookLabel) && !"ISL".equals(bookLabel) && !"CONSOLIDATED".equals(bookLabel))
                || (!"BPS".equals(unit) && !"PIASTRES".equals(unit))) {
            throw new RiskException(RiskErrorCode.INVALID_INPUT, ctx.correlationId(), "limitCode",
                    "Valid policyVersion, limitCode, bookLabel, and unit (BPS|PIASTRES) required");
        }

        ScopedPrincipal boardMember = requireActiveHuman(conn, ctx);
        Set<String> activeRoles = loadActiveRoles(conn, ctx.runId(), boardMember.personId(), ctx.asOf());
        boolean isBoard = activeRoles.stream().anyMatch(NON_EXEC_ROLES::contains);
        boolean isExec = activeRoles.stream().anyMatch(EXEC_ROLES::contains);
        if (!isBoard || isExec) {
            throw new RiskException(RiskErrorCode.BOARD_AUTHORITY_REQUIRED, ctx.correlationId(), "actorId",
                    "Only non-conflicted board/non-executive committee directors may publish risk limits");
        }
        authorize(conn, ctx, ACTION_PUBLISH_BOARD_LIMIT, PURPOSE_BOARD_GOVERNANCE, "MEETING", boardMeetingId, null, null);

        // Supersede any prior ACTIVE version of the same (limitCode, bookLabel) with a different policyVersion.
        try (PreparedStatement sup = conn.prepareStatement("""
                UPDATE controls.board_limit
                SET status = 'SUPERSEDED', superseded_date = ?, version = version + 1,
                    updated_at = now(), correlation = ?
                WHERE run = ? AND limit_code = ? AND book = ? AND status = 'ACTIVE' AND policy_version <> ?
                """)) {
            sup.setDate(1, Date.valueOf(effectiveDate));
            sup.setObject(2, ctx.correlationId());
            sup.setObject(3, ctx.runId());
            sup.setString(4, limitCode);
            sup.setString(5, bookLabel);
            sup.setString(6, policyVersion);
            sup.executeUpdate();
        } catch (SQLException ex) {
            throw RiskException.fromSql(ex, ctx.correlationId(), "publishBoardLimit.supersede");
        }

        UUID limitId = UUID.nameUUIDFromBytes(("board-limit:" + ctx.runId() + ":" + limitCode + ":" + policyVersion)
                .getBytes(StandardCharsets.UTF_8));
        try (PreparedStatement ins = conn.prepareStatement("""
                INSERT INTO controls.board_limit
                    (run, id, policy_version, limit_code, book, limit_kind, threshold_value, unit,
                     effective_date, board_meeting, approved_by_person, published_actor, status, correlation)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'ACTIVE', ?)
                ON CONFLICT (run, limit_code, policy_version) DO NOTHING
                """)) {
            ins.setObject(1, ctx.runId());
            ins.setObject(2, limitId);
            ins.setString(3, policyVersion);
            ins.setString(4, limitCode);
            ins.setString(5, bookLabel);
            ins.setString(6, limitKind.name());
            ins.setLong(7, thresholdValue);
            ins.setString(8, unit);
            ins.setDate(9, Date.valueOf(effectiveDate));
            ins.setObject(10, boardMeetingId);
            ins.setObject(11, boardMember.personId());
            ins.setObject(12, ctx.actorId());
            ins.setObject(13, ctx.correlationId());
            ins.executeUpdate();
        } catch (SQLException ex) {
            throw RiskException.fromSql(ex, ctx.correlationId(), "publishBoardLimit.insert");
        }

        return findBoardLimit(conn, ctx.runId(), limitCode, policyVersion).orElseThrow();
    }

    /**
     * Charters one of the four required EG03 board committees with maxTermYears <= 3.
     */
    public CommitteeCharterView charterCommittee(
            Connection conn,
            RiskContext ctx,
            UUID committeeId,
            CommitteeType committeeType,
            int maxTermYears,
            int minNonExecutive,
            UUID approvedMeetingId) throws SQLException {
        Objects.requireNonNull(committeeId, "committeeId");
        Objects.requireNonNull(committeeType, "committeeType");
        Objects.requireNonNull(approvedMeetingId, "approvedMeetingId");
        if (maxTermYears < 1 || maxTermYears > 3 || minNonExecutive < 0) {
            throw new RiskException(RiskErrorCode.COMMITTEE_COMPLIANCE_FAILED, ctx.correlationId(), "maxTermYears",
                    "EG03 committee membership terms cannot exceed 3 years");
        }
        authorize(conn, ctx, ACTION_CHARTER_COMMITTEE, PURPOSE_BOARD_GOVERNANCE, "COMMITTEE", committeeId, null, null);
        UUID id = UUID.nameUUIDFromBytes(("charter:" + ctx.runId() + ":" + committeeType.name()).getBytes(StandardCharsets.UTF_8));
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO controls.committee_charter
                    (run, id, committee, committee_type, max_term_years, min_non_executive, approved_meeting, actor, correlation)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (run, committee_type) DO NOTHING
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, id);
            ps.setObject(3, committeeId);
            ps.setString(4, committeeType.name());
            ps.setInt(5, maxTermYears);
            ps.setInt(6, minNonExecutive);
            ps.setObject(7, approvedMeetingId);
            ps.setObject(8, ctx.actorId());
            ps.setObject(9, ctx.correlationId());
            ps.executeUpdate();
        } catch (SQLException ex) {
            throw RiskException.fromSql(ex, ctx.correlationId(), "charterCommittee");
        }
        return new CommitteeCharterView(id, ctx.runId(), committeeId, committeeType, maxTermYears, minNonExecutive, approvedMeetingId);
    }

    /**
     * Appoints an external auditor under EG05 (max 3-year term, zero internal-auditor overlap,
     * zero direct or indirect shareholding in the bank).
     */
    public ExternalAuditorView appointExternalAuditor(
            Connection conn,
            RiskContext ctx,
            UUID auditorPersonId,
            UUID bankCompanyId,
            UUID auditCommitteeId,
            String firmRef,
            LocalDate appointedDate,
            LocalDate termUntil,
            UUID auditMeetingId) throws SQLException {
        Objects.requireNonNull(auditorPersonId, "auditorPersonId");
        Objects.requireNonNull(bankCompanyId, "bankCompanyId");
        Objects.requireNonNull(auditCommitteeId, "auditCommitteeId");
        Objects.requireNonNull(appointedDate, "appointedDate");
        Objects.requireNonNull(termUntil, "termUntil");
        Objects.requireNonNull(auditMeetingId, "auditMeetingId");
        if (firmRef == null || firmRef.isBlank() || termUntil.isBefore(appointedDate)
                || termUntil.isAfter(appointedDate.plusYears(3))) {
            throw new RiskException(RiskErrorCode.COMMITTEE_COMPLIANCE_FAILED, ctx.correlationId(), "termUntil",
                    "External auditor term must be 1..3 years (EG03/EG05)");
        }
        authorize(conn, ctx, ACTION_APPOINT_AUDITOR, PURPOSE_BOARD_GOVERNANCE, "COMMITTEE", auditCommitteeId, null, null);

        if (accessService.organization().hasShareholderConflict(conn, ctx.runId(), auditorPersonId, bankCompanyId, appointedDate)) {
            throw new RiskException(RiskErrorCode.AUDITOR_INDEPENDENCE_VIOLATION, ctx.correlationId(), "auditorPersonId",
                    "External auditor holds direct or indirect bank shareholding (EG05)");
        }
        Set<String> roles = loadActiveRoles(conn, ctx.runId(), auditorPersonId, ctx.asOf());
        if (roles.contains("INTERNAL_AUDITOR") || EXEC_ROLES.stream().anyMatch(roles::contains)) {
            throw new RiskException(RiskErrorCode.AUDITOR_INDEPENDENCE_VIOLATION, ctx.correlationId(), "auditorPersonId",
                    "External auditor cannot hold INTERNAL_AUDITOR or executive roles (EG05)");
        }

        UUID existingId = null;
        try (PreparedStatement chk = conn.prepareStatement("""
                SELECT id, bank_company, committee, firm_ref, term_until, status
                FROM controls.auditor_appointment
                WHERE run = ? AND person = ? AND appointed_date = ?
                """)) {
            chk.setObject(1, ctx.runId());
            chk.setObject(2, auditorPersonId);
            chk.setDate(3, Date.valueOf(appointedDate));
            try (ResultSet rs = chk.executeQuery()) {
                if (rs.next()) {
                    existingId = rs.getObject("id", UUID.class);
                    UUID exCompany = rs.getObject("bank_company", UUID.class);
                    UUID exCommittee = rs.getObject("committee", UUID.class);
                    String exFirm = rs.getString("firm_ref");
                    LocalDate exTerm = rs.getDate("term_until").toLocalDate();
                    String exStatus = rs.getString("status");
                    if (!bankCompanyId.equals(exCompany) || !auditCommitteeId.equals(exCommittee)
                            || !firmRef.equals(exFirm) || !termUntil.equals(exTerm) || !"ACTIVE".equals(exStatus)) {
                        throw new RiskException(RiskErrorCode.DATA_INTEGRITY, ctx.correlationId(), "auditorPersonId",
                                "External auditor appointment already exists with mismatched terms or status");
                    }
                    return new ExternalAuditorView(existingId, ctx.runId(), auditorPersonId, bankCompanyId, auditCommitteeId,
                            firmRef, appointedDate, termUntil, "ACTIVE");
                }
            }
        }

        UUID id = UUID.nameUUIDFromBytes(("ext-auditor:" + ctx.runId() + ":" + auditorPersonId + ":" + appointedDate)
                .getBytes(StandardCharsets.UTF_8));
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO controls.auditor_appointment
                    (run, id, person, bank_company, committee, firm_ref, appointed_date, term_until, status, audit_meeting, actor, correlation)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'ACTIVE', ?, ?, ?)
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, id);
            ps.setObject(3, auditorPersonId);
            ps.setObject(4, bankCompanyId);
            ps.setObject(5, auditCommitteeId);
            ps.setString(6, firmRef);
            ps.setDate(7, Date.valueOf(appointedDate));
            ps.setDate(8, Date.valueOf(termUntil));
            ps.setObject(9, auditMeetingId);
            ps.setObject(10, ctx.actorId());
            ps.setObject(11, ctx.correlationId());
            ps.executeUpdate();
        } catch (SQLException ex) {
            throw RiskException.fromSql(ex, ctx.correlationId(), "appointExternalAuditor");
        }
        return new ExternalAuditorView(id, ctx.runId(), auditorPersonId, bankCompanyId, auditCommitteeId,
                firmRef, appointedDate, termUntil, "ACTIVE");
    }

    /**
     * Full EG03 + EG05 institutional governance verification:
     * - All 4 required committees chartered (AUDIT, RISK, NOMINATION_REMUNERATION, COMPLIANCE_ETHICS).
     * - All memberships capped at <= 3 years.
     * - Audit Committee has >= 3 active NON_EXECUTIVE_DIRECTORs.
     * - At least 2 distinct independent non-shareholder external auditors appointed & verified.
     */
    public GovernanceComplianceReport verifyInstitutionalGovernance(
            Connection conn,
            UUID runId,
            UUID auditCommitteeId,
            UUID bankCompanyId,
            LocalDate asOfDate,
            List<UUID> attendingAuditorActorIds,
            java.time.Instant asOf,
            UUID correlationId) throws SQLException {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(auditCommitteeId, "auditCommitteeId");
        Objects.requireNonNull(bankCompanyId, "bankCompanyId");
        Objects.requireNonNull(asOfDate, "asOfDate");

        EnumSet<CommitteeType> seen = EnumSet.noneOf(CommitteeType.class);
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT committee_type FROM controls.committee_charter WHERE run = ?
                """)) {
            ps.setObject(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    seen.add(CommitteeType.valueOf(rs.getString(1)));
                }
            }
        }
        if (seen.size() < 4) {
            throw new RiskException(RiskErrorCode.COMMITTEE_COMPLIANCE_FAILED, correlationId, "committees",
                    "EG03 requires all 4 board committees (found " + seen.size() + ": " + seen + ")");
        }

        boolean allTermsOk = true;
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT COUNT(*) FROM organization.membership
                WHERE run = ? AND status = 'ACTIVE' AND ends > (starts + interval '3 years')::date
                """)) {
            ps.setObject(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next() && rs.getInt(1) > 0) {
                    allTermsOk = false;
                }
            }
        }
        if (!allTermsOk) {
            throw new RiskException(RiskErrorCode.COMMITTEE_COMPLIANCE_FAILED, correlationId, "membership",
                    "EG03 committee membership exceeds 3-year term limit");
        }

        int nedCount = 0;
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT COUNT(DISTINCT m.person)
                FROM organization.membership m
                WHERE m.run = ? AND m.committee = ? AND m.role = 'NON_EXECUTIVE_DIRECTOR'
                  AND m.status = 'ACTIVE' AND m.starts <= ? AND m.ends >= ?
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, auditCommitteeId);
            ps.setDate(3, Date.valueOf(asOfDate));
            ps.setDate(4, Date.valueOf(asOfDate));
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    nedCount = rs.getInt(1);
                }
            }
        }

        Set<UUID> extAuditors;
        try {
            extAuditors = accessService.verifyAuditCommitteeAndExternalAuditors(
                    conn, runId, auditCommitteeId, bankCompanyId, asOfDate,
                    attendingAuditorActorIds, asOf, correlationId);
        } catch (AccessDeniedException ex) {
            throw RiskException.mapAccess(ex, correlationId);
        }

        int appointedCount = 0;
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT DISTINCT person FROM controls.auditor_appointment
                WHERE run = ? AND bank_company = ? AND committee = ? AND status = 'ACTIVE'
                  AND appointed_date <= ? AND term_until >= ?
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, bankCompanyId);
            ps.setObject(3, auditCommitteeId);
            ps.setDate(4, Date.valueOf(asOfDate));
            ps.setDate(5, Date.valueOf(asOfDate));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    if (extAuditors.contains(rs.getObject(1, UUID.class))) {
                        appointedCount++;
                    }
                }
            }
        }
        if (appointedCount < 2) {
            throw new RiskException(RiskErrorCode.AUDITOR_INDEPENDENCE_VIOLATION, correlationId, "auditorAppointment",
                    "EG05 requires at least 2 active external auditor appointments");
        }

        return new GovernanceComplianceReport(runId, asOfDate, seen.size(), nedCount, extAuditors, allTermsOk, true);
    }

    /**
     * Evaluates and persists a dated EG11 + EG08 risk, liquidity, and solvency snapshot
     * from committed dated ledger entries through asOfDate (never mutable live positions),
     * strictly separating illiquidity from negative-equity insolvency even with positive cash.
     */
    public RiskSnapshotView evaluateAndRecordRisk(
            Connection conn,
            RiskContext ctx,
            Book bookOrNullForConsolidated,
            LocalDate asOfDate,
            String policyVersion) throws SQLException {
        Objects.requireNonNull(asOfDate, "asOfDate");
        String bookLabel = bookOrNullForConsolidated == null ? "CONSOLIDATED" : bookOrNullForConsolidated.name();
        String effPolicy = (policyVersion == null || policyVersion.isBlank()) ? ctx.policy() : policyVersion;

        authorize(conn, ctx, ACTION_EVALUATE_RISK, PURPOSE_RISK, "RUN", ctx.runId(), null, bookOrNullForConsolidated);

        PeriodRecord period = PeriodService.getPeriodByDate(conn, ctx.runId(), asOfDate)
                .or(() -> PeriodService.getOpenPeriod(conn, ctx.runId()))
                .orElseThrow(() -> new RiskException(RiskErrorCode.NOT_FOUND, ctx.correlationId(), "period",
                        "No ledger period found for date " + asOfDate));

        TreasuryMaturityLadder ladder = treasuryService.computeMaturityLadder(conn, ctx.runId(), asOfDate);

        // Compute dated accounting position (assets = ASSET + CONTRA_ASSET net debit, liabilities = LIABILITY net credit,
        // comprehensive equity = EQUITY net credit + INCOME net credit - EXPENSE net debit).
        long totalAssets = 0L;
        long totalLiabilities = 0L;
        long totalEquity = 0L;
        long rawCashAndReserves = 0L;
        long govSecurities = 0L;
        long loanAssets = 0L;
        long matched1120 = 0L;
        long matched2120 = 0L;

        String sql = """
                SELECT g.code, g.class,
                       COALESCE(SUM(CASE WHEN l.side = 'D' THEN l.amount ELSE 0 END), 0) AS deb,
                       COALESCE(SUM(CASE WHEN l.side = 'C' THEN l.amount ELSE 0 END), 0) AS cred
                FROM ledger.line l
                JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
                JOIN ledger.journal j ON j.run = l.run AND j.id = l.journal
                JOIN ledger.period p ON p.run = j.run AND p.id = j.period
                WHERE l.run = ? AND p.business_date <= ?
                  AND (? = 'CONSOLIDATED' OR l.book = ?)
                GROUP BY g.code, g.class
                ORDER BY g.code ASC
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, ctx.runId());
            ps.setDate(2, Date.valueOf(asOfDate));
            ps.setString(3, bookLabel);
            ps.setString(4, bookLabel);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String code = rs.getString("code");
                    String cls = rs.getString("class");
                    long deb = rs.getLong("deb");
                    long cred = rs.getLong("cred");
                    long netDebit = deb - cred;
                    long netCredit = cred - deb;

                    switch (cls) {
                        case "ASSET", "CONTRA_ASSET" -> {
                            totalAssets += netDebit;
                            if ("1010".equals(code) || "1020".equals(code) || "1030".equals(code)
                                    || "1100".equals(code) || "1110".equals(code)) {
                                rawCashAndReserves += netDebit;
                            } else if ("1140".equals(code)) {
                                govSecurities += netDebit;
                            } else if ("1120".equals(code)) {
                                matched1120 += netDebit;
                            } else if ("1200".equals(code) || "1210".equals(code) || "1220".equals(code)
                                    || "1230".equals(code) || "1310".equals(code)) {
                                loanAssets += netDebit;
                            }
                        }
                        case "LIABILITY" -> {
                            totalLiabilities += netCredit;
                            if ("2120".equals(code)) {
                                matched2120 += netCredit;
                            }
                        }
                        case "EQUITY", "INCOME" -> totalEquity += netCredit;
                        case "EXPENSE" -> totalEquity -= netDebit;
                        default -> throw new RiskException(RiskErrorCode.DATA_INTEGRITY, ctx.correlationId(), "glClass",
                                "Unsupported GL class " + cls);
                    }
                }
            }
        }

        if ("CONSOLIDATED".equals(bookLabel)) {
            long elim = Math.min(Math.max(0L, matched1120), Math.max(0L, matched2120));
            totalAssets -= elim;
            totalLiabilities -= elim;
        }

        // Subtract encumbered pledged collateral eligible value from unencumbered HQLA.
        long encumberedHqla = 0L;
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT COALESCE(SUM(cp.eligible_value), 0)
                FROM controls.collateral_pledge cp
                JOIN controls.collateral_asset ca ON ca.run = cp.run AND ca.id = cp.asset
                WHERE cp.run = ? AND cp.status = 'PLEDGED'
                  AND (? = 'CONSOLIDATED' OR ca.book = ?)
                  AND ca.kind IN ('GOVERNMENT_SECURITY', 'CASH_MARGIN', 'INTERBANK_PLACEMENT')
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setString(2, bookLabel);
            ps.setString(3, bookLabel);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    encumberedHqla = rs.getLong(1);
                }
            }
        }

        long liquidAssets = Math.max(0L, rawCashAndReserves + Math.max(0L, govSecurities - encumberedHqla));

        long inflows30d = 0L;
        long outflows30d = 0L;
        long gap30d = 0L;
        for (MaturityLadderBucket b : ladder.buckets()) {
            if (!b.bookLabel().equals(bookLabel)) {
                continue;
            }
            if ("OVERNIGHT".equals(b.bucketCode()) || "D2_7".equals(b.bucketCode()) || "D8_30".equals(b.bucketCode())) {
                inflows30d += b.assetInflowsPiastres();
                outflows30d += b.liabilityOutflowsPiastres();
                gap30d += b.netGapPiastres();
            }
        }
        long cappedInflows = Math.min(inflows30d, (outflows30d * 75L) / 100L);
        long netOutflows30d = Math.max(0L, outflows30d - cappedInflows);
        long lcrBps = netOutflows30d == 0L
                ? 100_000L
                : BigDecimal.valueOf(liquidAssets).multiply(BigDecimal.valueOf(10_000L))
                        .divide(BigDecimal.valueOf(netOutflows30d), 0, RoundingMode.HALF_UP).longValue();

        long asf = Math.max(0L, totalEquity) + ((totalLiabilities * 70L) / 100L);
        long rsf = Math.max(1L, ((Math.max(0L, loanAssets) * 85L) / 100L)
                + ((Math.max(0L, govSecurities) * 15L) / 100L));
        long nsfrBps = BigDecimal.valueOf(asf).multiply(BigDecimal.valueOf(10_000L))
                .divide(BigDecimal.valueOf(rsf), 0, RoundingMode.HALF_UP).longValue();

        long capitalRatioBps = totalAssets <= 0L
                ? (totalEquity >= 0L ? 10_000L : -10_000L)
                : BigDecimal.valueOf(totalEquity).multiply(BigDecimal.valueOf(10_000L))
                        .divide(BigDecimal.valueOf(totalAssets), 0, RoundingMode.HALF_UP).longValue();

        Map<LimitKind, Long> activeLimits = loadEffectiveLimits(conn, ctx.runId(), bookLabel, asOfDate);
        long minLcrBps = activeLimits.getOrDefault(LimitKind.MIN_LCR_BPS, 10_000L);       // 100% default synthetic floor
        long minNsfrBps = activeLimits.getOrDefault(LimitKind.MIN_NSFR_BPS, 10_000L);     // 100% default synthetic floor
        long minCapBps = activeLimits.getOrDefault(LimitKind.MIN_CAPITAL_RATIO_BPS, 800L); // 8% default synthetic floor
        long equityFloor = activeLimits.getOrDefault(LimitKind.INSOLVENCY_EQUITY_FLOOR, 1L);

        // Distinct classification of illiquidity vs insolvency (EG08):
        // Positive cash / high LCR does NOT prevent NEGATIVE_EQUITY_INSOLVENT when totalEquity <= 0!
        String solvencyStatus;
        if (totalEquity < equityFloor) {
            solvencyStatus = "NEGATIVE_EQUITY_INSOLVENT";
        } else if (capitalRatioBps < minCapBps) {
            solvencyStatus = "WARNING";
        } else {
            solvencyStatus = "SOLVENT";
        }

        String liquidityStatus;
        if (lcrBps < minLcrBps || nsfrBps < minNsfrBps) {
            liquidityStatus = (lcrBps < (minLcrBps * 80L) / 100L || nsfrBps < (minNsfrBps * 80L) / 100L)
                    ? "BREACH"
                    : "ILLIQUID_WARNING";
        } else {
            liquidityStatus = "HEALTHY";
        }

        String overallStatus;
        if ("NEGATIVE_EQUITY_INSOLVENT".equals(solvencyStatus)) {
            overallStatus = "INSOLVENT_ESCALATED";
        } else if ("BREACH".equals(liquidityStatus) || "ILLIQUID_WARNING".equals(liquidityStatus)) {
            overallStatus = "LIQUIDITY_STRESS";
        } else if ("WARNING".equals(solvencyStatus)) {
            overallStatus = "ELEVATED";
        } else {
            overallStatus = "NORMAL";
        }

        String digestInput = String.join("|",
                ctx.runId().toString(), asOfDate.toString(), bookLabel, effPolicy,
                String.valueOf(liquidAssets), String.valueOf(netOutflows30d), String.valueOf(lcrBps),
                String.valueOf(nsfrBps), String.valueOf(gap30d), String.valueOf(totalAssets),
                String.valueOf(totalLiabilities), String.valueOf(totalEquity),
                liquidityStatus, solvencyStatus, overallStatus);
        String reportDigest = sha256Hex(digestInput);
        UUID snapshotId = UUID.nameUUIDFromBytes(("risk-snap:" + digestInput).getBytes(StandardCharsets.UTF_8));

        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO controls.risk_snapshot
                    (run, id, as_of_date, book, period, liquid_assets, net_cash_outflows_30d, lcr_bps,
                     available_stable_funding, required_stable_funding, nsfr_bps, maturity_gap_30d,
                     total_assets, total_liabilities, total_equity, capital_ratio_bps,
                     liquidity_status, solvency_status, overall_status, policy_version, report_digest, actor, correlation)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (run, as_of_date, book, report_digest) DO NOTHING
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, snapshotId);
            ps.setDate(3, Date.valueOf(asOfDate));
            ps.setString(4, bookLabel);
            ps.setObject(5, period.id());
            ps.setLong(6, liquidAssets);
            ps.setLong(7, netOutflows30d);
            ps.setLong(8, lcrBps);
            ps.setLong(9, asf);
            ps.setLong(10, rsf);
            ps.setLong(11, nsfrBps);
            ps.setLong(12, gap30d);
            ps.setLong(13, totalAssets);
            ps.setLong(14, totalLiabilities);
            ps.setLong(15, totalEquity);
            ps.setLong(16, capitalRatioBps);
            ps.setString(17, liquidityStatus);
            ps.setString(18, solvencyStatus);
            ps.setString(19, overallStatus);
            ps.setString(20, effPolicy);
            ps.setString(21, reportDigest);
            ps.setObject(22, ctx.actorId());
            ps.setObject(23, ctx.correlationId());
            ps.executeUpdate();
        }

        for (MaturityLadderBucket b : ladder.buckets()) {
            if (!b.bookLabel().equals(bookLabel)) {
                continue;
            }
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO controls.maturity_bucket
                        (run, snapshot, book, bucket_code, asset_inflows, liability_outflows, net_gap, cumulative_gap)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT (run, snapshot, book, bucket_code) DO NOTHING
                    """)) {
                ps.setObject(1, ctx.runId());
                ps.setObject(2, snapshotId);
                ps.setString(3, b.bookLabel());
                ps.setString(4, b.bucketCode());
                ps.setLong(5, b.assetInflowsPiastres());
                ps.setLong(6, b.liabilityOutflowsPiastres());
                ps.setLong(7, b.netGapPiastres());
                ps.setLong(8, b.cumulativeGapPiastres());
                ps.executeUpdate();
            }
        }

        return findRiskSnapshot(conn, ctx.runId(), asOfDate, bookLabel, reportDigest).orElseThrow();
    }

    /**
     * Evaluates consolidated credit concentration against a Board CONCENTRATION_CAP_BPS limit (EG04/EG11).
     */
    public boolean checkGroupConcentrationWithinLimit(
            Connection conn, UUID runId, UUID groupRef, LocalDate asOfDate, UUID correlationId)
            throws SQLException {
        long capitalBase = Math.max(1L, TreasuryService.totalPaidUpCapitalPiastres(conn, runId));
        Map<LimitKind, Long> limits = loadEffectiveLimits(conn, runId, "CONSOLIDATED", asOfDate);
        long maxBps = limits.getOrDefault(LimitKind.CONCENTRATION_CAP_BPS, 1_500L); // 15% single-group cap default

        long reserved = 0L;
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT COALESCE(SUM(r.amount), 0)
                FROM controls.exposure_reservation r
                WHERE r.run = ? AND r.group_ref = ? AND r.status = 'ACTIVE'
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, groupRef);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    reserved = rs.getLong(1);
                }
            }
        }
        long ratioBps = BigDecimal.valueOf(reserved).multiply(BigDecimal.valueOf(10_000L))
                .divide(BigDecimal.valueOf(capitalBase), 0, RoundingMode.UP).longValue();
        if (ratioBps > maxBps) {
            throw new RiskException(RiskErrorCode.CONCENTRATION_BREACH, correlationId, "groupRef",
                    "Group exposure " + reserved + " (" + ratioBps + " bps) breaches board cap (" + maxBps + " bps)");
        }
        return true;
    }

    /**
     * Triggers an automatic EG08 board + supervisory escalation from a stressed or insolvent risk snapshot.
     */
    public RecoveryEscalationView triggerRecoveryEscalation(
            Connection conn,
            RiskContext ctx,
            String escalationRef,
            UUID snapshotId,
            UUID supervisorActorId,
            UUID committeeMeetingId,
            String recoveryPlanDigest) throws SQLException {
        Objects.requireNonNull(snapshotId, "snapshotId");
        Objects.requireNonNull(supervisorActorId, "supervisorActorId");
        if (escalationRef == null || escalationRef.isBlank()
                || recoveryPlanDigest == null || !recoveryPlanDigest.matches("^[a-f0-9]{64}$")) {
            throw new RiskException(RiskErrorCode.INVALID_INPUT, ctx.correlationId(), "escalationRef",
                    "escalationRef and 64-hex recoveryPlanDigest required");
        }
        authorize(conn, ctx, ACTION_TRIGGER_ESCALATION, PURPOSE_RISK, "RUN", ctx.runId(), null, null);

        RiskSnapshotView snap = requireRiskSnapshot(conn, ctx.runId(), snapshotId, ctx.correlationId());
        if ("NORMAL".equals(snap.overallStatus())) {
            throw new RiskException(RiskErrorCode.INVALID_INPUT, ctx.correlationId(), "snapshotId",
                    "Cannot trigger crisis escalation on a NORMAL risk snapshot");
        }

        Optional<RecoveryEscalationView> existing = findEscalationByRef(conn, ctx.runId(), escalationRef);
        if (existing.isPresent()) {
            return existing.get();
        }

        String triggerKind;
        if ("NEGATIVE_EQUITY_INSOLVENT".equals(snap.solvencyStatus()) && !"HEALTHY".equals(snap.liquidityStatus())) {
            triggerKind = "COMBINED_CRISIS";
        } else if ("NEGATIVE_EQUITY_INSOLVENT".equals(snap.solvencyStatus())) {
            triggerKind = "NEGATIVE_EQUITY_INSOLVENCY";
        } else if (!"HEALTHY".equals(snap.liquidityStatus())) {
            triggerKind = "LIQUIDITY_SHORTFALL";
        } else {
            triggerKind = "CAPITAL_DEFICIENCY";
        }
        String severity = ("NEGATIVE_EQUITY_INSOLVENT".equals(snap.solvencyStatus()) || "BREACH".equals(snap.liquidityStatus()))
                ? "SUPERVISORY_ESCALATION"
                : "RED";

        UUID caseId = UUID.nameUUIDFromBytes(("recovery-case:" + ctx.runId() + ":" + escalationRef)
                .getBytes(StandardCharsets.UTF_8));
        CaseRecord cr = accessService.organization().openCase(
                conn, ctx.runId(), caseId, "SUPERVISION", snap.id(), supervisorActorId,
                PURPOSE_SUPERVISION, "OPEN", ctx.asOf(), ctx.asOf().plusSeconds(86400L * 7),
                ctx.correlationId());

        UUID escId = UUID.nameUUIDFromBytes(("escalation:" + ctx.runId() + ":" + escalationRef)
                .getBytes(StandardCharsets.UTF_8));
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO controls.recovery_escalation
                    (run, id, escalation_ref, case_id, snapshot, trigger_kind, severity,
                     board_notified, supervisor_notified, supervisor_actor, executive_suppression_blocked,
                     resolution_status, committee_meeting, recovery_plan_digest, actor, correlation)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, true, 'RECOVERY_PLAN_ACTIVE', ?, ?, ?, ?)
                ON CONFLICT (run, escalation_ref) DO NOTHING
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, escId);
            ps.setString(3, escalationRef);
            ps.setObject(4, cr.id());
            ps.setObject(5, snap.id());
            ps.setString(6, triggerKind);
            ps.setString(7, severity);
            ps.setTimestamp(8, Timestamp.from(ctx.asOf()));
            ps.setTimestamp(9, Timestamp.from(ctx.asOf()));
            ps.setObject(10, supervisorActorId);
            ps.setObject(11, committeeMeetingId);
            ps.setString(12, recoveryPlanDigest);
            ps.setObject(13, ctx.actorId());
            ps.setObject(14, ctx.correlationId());
            ps.executeUpdate();
        } catch (SQLException ex) {
            throw RiskException.fromSql(ex, ctx.correlationId(), "triggerRecoveryEscalation");
        }
        return findEscalationByRef(conn, ctx.runId(), escalationRef).orElseThrow();
    }

    /**
     * Records a recovery step (capital injection reference, liquidity raise, supervisory directive)
     * in controls.recovery_action.
     */
    public RecoveryActionView recordRecoveryAction(
            Connection conn,
            RiskContext ctx,
            UUID escalationId,
            String actionKind,
            long amountPiastres,
            UUID journalId,
            UUID evidenceId,
            String notesEn,
            String notesAr) throws SQLException {
        Objects.requireNonNull(escalationId, "escalationId");
        authorize(conn, ctx, ACTION_RECORD_RECOVERY, PURPOSE_RISK, "ESCALATION", escalationId, null, null);
        requireEscalationForUpdate(conn, ctx.runId(), escalationId, ctx.correlationId());

        int nextSeq = 1;
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT COALESCE(MAX(seq), 0) + 1 FROM controls.recovery_action WHERE run = ? AND escalation = ?
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, escalationId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    nextSeq = rs.getInt(1);
                }
            }
        }

        UUID actionId = UUID.nameUUIDFromBytes(("rec-act:" + escalationId + ":" + nextSeq).getBytes(StandardCharsets.UTF_8));
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO controls.recovery_action
                    (run, id, escalation, seq, action_kind, amount, journal, evidence, notes_en, notes_ar, executed_at, actor, correlation)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, actionId);
            ps.setObject(3, escalationId);
            ps.setInt(4, nextSeq);
            ps.setString(5, actionKind);
            ps.setLong(6, amountPiastres);
            ps.setObject(7, journalId);
            ps.setObject(8, evidenceId);
            ps.setString(9, notesEn);
            ps.setString(10, notesAr);
            ps.setTimestamp(11, Timestamp.from(ctx.asOf()));
            ps.setObject(12, ctx.actorId());
            ps.setObject(13, ctx.correlationId());
            ps.executeUpdate();
        } catch (SQLException ex) {
            throw RiskException.fromSql(ex, ctx.correlationId(), "recordRecoveryAction");
        }
        return new RecoveryActionView(actionId, ctx.runId(), escalationId, nextSeq, actionKind,
                amountPiastres, journalId, notesEn, notesAr, ctx.asOf());
    }

    /**
     * Independent EG08 recovery retest and escalation closure.
     * Strictly rejects executives (anti-executive-suppression EG03/EG08), self-retests across logins,
     * or snapshots still showing insolvency or illiquidity.
     */
    public RecoveryEscalationView performIndependentRetest(
            Connection conn,
            RiskContext independentCtx,
            UUID escalationId,
            UUID retestSnapshotId) throws SQLException {
        Objects.requireNonNull(escalationId, "escalationId");
        Objects.requireNonNull(retestSnapshotId, "retestSnapshotId");

        RecoveryEscalationView esc = requireEscalationForUpdate(conn, independentCtx.runId(), escalationId, independentCtx.correlationId());
        ScopedPrincipal retestActor = requireActiveHuman(conn, independentCtx);
        Set<String> roles = loadActiveRoles(conn, independentCtx.runId(), retestActor.personId(), independentCtx.asOf());
        if (roles.stream().anyMatch(EXEC_ROLES::contains)) {
            throw new RiskException(RiskErrorCode.EXECUTIVE_SUPPRESSION_BLOCKED, independentCtx.correlationId(), "actorId",
                    "Executive personnel cannot suppress, waive, or clear supervisory recovery escalation (EG03/EG08)");
        }
        if (roles.stream().noneMatch(INDEPENDENT_RETEST_ROLES::contains)) {
            throw new RiskException(RiskErrorCode.UNAUTHORIZED, independentCtx.correlationId(), "actorId",
                    "Recovery retest requires independent auditor, supervisor, or head of risk");
        }
        authorize(conn, independentCtx, ACTION_RETEST_RECOVERY, PURPOSE_BOARD_GOVERNANCE, "ESCALATION", escalationId, null, null);

        RiskSnapshotView retest = requireRiskSnapshot(conn, independentCtx.runId(), retestSnapshotId, independentCtx.correlationId());
        if (retest.totalEquityPiastres() <= 0 || !"SOLVENT".equals(retest.solvencyStatus())
                || "ILLIQUID_WARNING".equals(retest.liquidityStatus()) || "BREACH".equals(retest.liquidityStatus())) {
            throw new RiskException(RiskErrorCode.RETEST_VERIFICATION_FAILED, independentCtx.correlationId(), "retestSnapshotId",
                    "Retest snapshot does not show restored solvency and healthy liquidity (equity="
                            + retest.totalEquityPiastres() + ", sol=" + retest.solvencyStatus() + ", liq=" + retest.liquidityStatus() + ")");
        }

        try (PreparedStatement upd = conn.prepareStatement("""
                UPDATE controls.recovery_escalation
                SET resolution_status = 'CLOSED', retest_snapshot = ?, retest_auditor_actor = ?,
                    retest_passed = true, closed_at = ?, version = version + 1, updated_at = now(), correlation = ?
                WHERE run = ? AND id = ?
                """)) {
            upd.setObject(1, retestSnapshotId);
            upd.setObject(2, independentCtx.actorId());
            upd.setTimestamp(3, Timestamp.from(independentCtx.asOf()));
            upd.setObject(4, independentCtx.correlationId());
            upd.setObject(5, independentCtx.runId());
            upd.setObject(6, escalationId);
            upd.executeUpdate();
        } catch (SQLException ex) {
            throw RiskException.fromSql(ex, independentCtx.correlationId(), "performIndependentRetest");
        }

        return findEscalationByRef(conn, independentCtx.runId(), esc.escalationRef()).orElseThrow();
    }

    private void authorize(
            Connection conn,
            RiskContext ctx,
            String action,
            String purpose,
            String resourceType,
            UUID resourceId,
            UUID branchId,
            Book book) throws SQLException {
        try {
            accessService.requireCommandAuthority(conn, AccessRequest.of(
                    ctx.runId(), ctx.actorId(), action, purpose, ctx.policy(),
                    resourceType, resourceId, branchId,
                    book == null ? null : bank.access.Book.valueOf(book.name()),
                    null, ctx.asOf(),
                    ctx.correlationId(), false));
        } catch (AccessDeniedException ex) {
            throw RiskException.mapAccess(ex, ctx.correlationId());
        }
    }

    private ScopedPrincipal requireActiveHuman(Connection conn, RiskContext ctx) throws SQLException {
        Optional<ScopedPrincipal> opt = accessService.organization().resolveActorById(conn, ctx.runId(), ctx.actorId(), null);
        if (opt.isEmpty() || !opt.get().isActive() || opt.get().personId() == null) {
            throw new RiskException(RiskErrorCode.UNAUTHORIZED, ctx.correlationId(), "actorId",
                    "Active human actor required");
        }
        return opt.get();
    }

    private static Set<String> loadActiveRoles(Connection conn, UUID runId, UUID personId, java.time.Instant asOf) throws SQLException {
        List<String> roles = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT DISTINCT role FROM organization.role_grant
                WHERE run = ? AND person = ? AND effect = 'ALLOW' AND revoked IS NULL
                  AND effective <= ? AND (until IS NULL OR until > ?)
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, personId);
            ps.setTimestamp(3, Timestamp.from(asOf));
            ps.setTimestamp(4, Timestamp.from(asOf));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    roles.add(rs.getString(1));
                }
            }
        }
        return Set.copyOf(roles);
    }

    private static Map<LimitKind, Long> loadEffectiveLimits(
            Connection conn, UUID runId, String bookLabel, LocalDate asOfDate) throws SQLException {
        Map<LimitKind, Long> map = new LinkedHashMap<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT limit_kind, threshold_value
                FROM controls.board_limit
                WHERE run = ? AND status = 'ACTIVE' AND effective_date <= ?
                  AND (superseded_date IS NULL OR superseded_date > ?)
                  AND (book = ? OR book = 'CONSOLIDATED')
                ORDER BY CASE WHEN book = ? THEN 1 ELSE 2 END, effective_date DESC, version DESC
                """)) {
            ps.setObject(1, runId);
            ps.setDate(2, Date.valueOf(asOfDate));
            ps.setDate(3, Date.valueOf(asOfDate));
            ps.setString(4, bookLabel);
            ps.setString(5, bookLabel);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    LimitKind lk = LimitKind.valueOf(rs.getString("limit_kind"));
                    map.putIfAbsent(lk, rs.getLong("threshold_value"));
                }
            }
        }
        return map;
    }

    private Optional<BoardLimitView> findBoardLimit(Connection conn, UUID runId, String limitCode, String policyVersion)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, run, policy_version, limit_code, book, limit_kind, threshold_value, unit,
                       effective_date, superseded_date, board_meeting, approved_by_person, status, version
                FROM controls.board_limit
                WHERE run = ? AND limit_code = ? AND policy_version = ?
                """)) {
            ps.setObject(1, runId);
            ps.setString(2, limitCode);
            ps.setString(3, policyVersion);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                Date sup = rs.getDate("superseded_date");
                return Optional.of(new BoardLimitView(
                        rs.getObject("id", UUID.class),
                        rs.getObject("run", UUID.class),
                        rs.getString("policy_version"),
                        rs.getString("limit_code"),
                        rs.getString("book"),
                        LimitKind.valueOf(rs.getString("limit_kind")),
                        rs.getLong("threshold_value"),
                        rs.getString("unit"),
                        rs.getDate("effective_date").toLocalDate(),
                        sup != null ? sup.toLocalDate() : null,
                        rs.getObject("board_meeting", UUID.class),
                        rs.getObject("approved_by_person", UUID.class),
                        rs.getString("status"),
                        rs.getLong("version")));
            }
        }
    }

    private Optional<RiskSnapshotView> findRiskSnapshot(
            Connection conn, UUID runId, LocalDate asOfDate, String bookLabel, String digest) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, run, as_of_date, book, period, liquid_assets, net_cash_outflows_30d, lcr_bps,
                       available_stable_funding, required_stable_funding, nsfr_bps, maturity_gap_30d,
                       total_assets, total_liabilities, total_equity, capital_ratio_bps,
                       liquidity_status, solvency_status, overall_status, policy_version, report_digest
                FROM controls.risk_snapshot
                WHERE run = ? AND as_of_date = ? AND book = ? AND report_digest = ?
                """)) {
            ps.setObject(1, runId);
            ps.setDate(2, Date.valueOf(asOfDate));
            ps.setString(3, bookLabel);
            ps.setString(4, digest);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapRiskSnapshot(rs)) : Optional.empty();
            }
        }
    }

    private RiskSnapshotView requireRiskSnapshot(Connection conn, UUID runId, UUID snapshotId, UUID corr)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, run, as_of_date, book, period, liquid_assets, net_cash_outflows_30d, lcr_bps,
                       available_stable_funding, required_stable_funding, nsfr_bps, maturity_gap_30d,
                       total_assets, total_liabilities, total_equity, capital_ratio_bps,
                       liquidity_status, solvency_status, overall_status, policy_version, report_digest
                FROM controls.risk_snapshot
                WHERE run = ? AND id = ?
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, snapshotId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new RiskException(RiskErrorCode.NOT_FOUND, corr, "snapshotId",
                            "Risk snapshot not found: " + snapshotId);
                }
                return mapRiskSnapshot(rs);
            }
        }
    }

    private Optional<RecoveryEscalationView> findEscalationByRef(Connection conn, UUID runId, String ref)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, run, escalation_ref, case_id, snapshot, trigger_kind, severity,
                       board_notified, supervisor_notified, supervisor_actor, executive_suppression_blocked,
                       resolution_status, recovery_plan_digest, retest_snapshot, retest_auditor_actor,
                       retest_passed, closed_at, version
                FROM controls.recovery_escalation
                WHERE run = ? AND escalation_ref = ?
                """)) {
            ps.setObject(1, runId);
            ps.setString(2, ref);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapEscalation(rs)) : Optional.empty();
            }
        }
    }

    private RecoveryEscalationView requireEscalationForUpdate(Connection conn, UUID runId, UUID escalationId, UUID corr)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, run, escalation_ref, case_id, snapshot, trigger_kind, severity,
                       board_notified, supervisor_notified, supervisor_actor, executive_suppression_blocked,
                       resolution_status, recovery_plan_digest, retest_snapshot, retest_auditor_actor,
                       retest_passed, closed_at, version
                FROM controls.recovery_escalation
                WHERE run = ? AND id = ?
                FOR UPDATE
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, escalationId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new RiskException(RiskErrorCode.NOT_FOUND, corr, "escalationId",
                            "Recovery escalation not found: " + escalationId);
                }
                return mapEscalation(rs);
            }
        }
    }

    private static RiskSnapshotView mapRiskSnapshot(ResultSet rs) throws SQLException {
        return new RiskSnapshotView(
                rs.getObject("id", UUID.class),
                rs.getObject("run", UUID.class),
                rs.getDate("as_of_date").toLocalDate(),
                rs.getString("book"),
                rs.getObject("period", UUID.class),
                rs.getLong("liquid_assets"),
                rs.getLong("net_cash_outflows_30d"),
                rs.getLong("lcr_bps"),
                rs.getLong("available_stable_funding"),
                rs.getLong("required_stable_funding"),
                rs.getLong("nsfr_bps"),
                rs.getLong("maturity_gap_30d"),
                rs.getLong("total_assets"),
                rs.getLong("total_liabilities"),
                rs.getLong("total_equity"),
                rs.getLong("capital_ratio_bps"),
                rs.getString("liquidity_status"),
                rs.getString("solvency_status"),
                rs.getString("overall_status"),
                rs.getString("policy_version"),
                rs.getString("report_digest"));
    }

    private static RecoveryEscalationView mapEscalation(ResultSet rs) throws SQLException {
        Timestamp supTs = rs.getTimestamp("supervisor_notified");
        Timestamp closedTs = rs.getTimestamp("closed_at");
        Boolean retPassed = rs.getObject("retest_passed", Boolean.class);
        return new RecoveryEscalationView(
                rs.getObject("id", UUID.class),
                rs.getObject("run", UUID.class),
                rs.getString("escalation_ref"),
                rs.getObject("case_id", UUID.class),
                rs.getObject("snapshot", UUID.class),
                rs.getString("trigger_kind"),
                rs.getString("severity"),
                rs.getTimestamp("board_notified").toInstant(),
                supTs != null ? supTs.toInstant() : null,
                rs.getObject("supervisor_actor", UUID.class),
                rs.getBoolean("executive_suppression_blocked"),
                rs.getString("resolution_status"),
                rs.getString("recovery_plan_digest"),
                rs.getObject("retest_snapshot", UUID.class),
                rs.getObject("retest_auditor_actor", UUID.class),
                retPassed,
                closedTs != null ? closedTs.toInstant() : null,
                rs.getLong("version"));
    }

    private static String sha256Hex(String input) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
