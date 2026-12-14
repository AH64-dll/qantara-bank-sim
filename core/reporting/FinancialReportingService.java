package bank.reporting;

import bank.access.AccessDeniedException;
import bank.access.AccessRequest;
import bank.access.AccessService;
import bank.access.ScopedPrincipal;
import bank.accounting.AccountingException;
import bank.accounting.Book;
import bank.accounting.JournalKind;
import bank.accounting.LedgerService;
import bank.accounting.LineDetailRef;
import bank.accounting.PeriodRecord;
import bank.accounting.PeriodService;
import bank.accounting.PeriodState;
import bank.accounting.PostingLine;
import bank.accounting.PostingRequest;
import bank.accounting.PostingResult;
import bank.reporting.ReportingModels.*;
import bank.reporting.StatementVerifier.ComputedBookSummary;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Institutional Financial Reporting Service (EG02, EG05, EG06):
 * - Peer clearing statement reconciliation against dated ledger entries.
 * - Dual-control close adjustments (J11/J12), forbidding 2010/2020 and self-approval across logins.
 * - Immutable versioned statements (CONV, ISL, CONSOLIDATED with 1120/2120 elimination) read strictly
 *   from dated ledger lines and close adjustments through frozen cutoff, with SQL report_source drill-down.
 * - Independent EG06 supervisory and external-auditor inspection & retest.
 */
public final class FinancialReportingService {

    public static final String ACTION_RECONCILE_PEER = "POST_PEER_RECONCILIATION";
    public static final String ACTION_PROPOSE_ADJUSTMENT = "SUBMIT_CLOSE_ADJUSTMENT";
    public static final String ACTION_APPROVE_ADJUSTMENT = "APPROVE_CLOSE_ADJUSTMENT";
    public static final String ACTION_GENERATE_SNAPSHOT = "GENERATE_REPORTING_SNAPSHOT";
    public static final String ACTION_PUBLISH_SNAPSHOT = "PUBLISH_REPORTING_SNAPSHOT";
    public static final String ACTION_INSPECT_STATEMENTS = "INSPECT_FINANCIAL_STATEMENTS";
    public static final String PURPOSE_REPORTING = "FINANCIAL_REPORTING";
    public static final String PURPOSE_SUPERVISION = "SUPERVISORY_OVERSIGHT";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final AccessService accessService;

    public FinancialReportingService(AccessService accessService) {
        this.accessService = Objects.requireNonNull(accessService, "accessService");
    }

    /**
     * Reconciles an imported synthetic peer clearing statement balance against dated ledger clearing entries (1110 - 2110).
     */
    public PeerReconciliationView reconcilePeerClearingStatement(
            Connection conn,
            ReportingContext ctx,
            UUID periodId,
            String peerRef,
            long peerReportedNetBalancePiastres,
            String statementDigest) throws SQLException {
        Objects.requireNonNull(periodId, "periodId");
        if (peerRef == null || peerRef.isBlank() || statementDigest == null || !statementDigest.matches("^[a-f0-9]{64}$")) {
            throw new ReportingException(ReportingErrorCode.INVALID_INPUT, ctx.correlationId(), "peerRef",
                    "Valid peerRef and 64-hex statementDigest required");
        }
        authorize(conn, ctx, ACTION_RECONCILE_PEER, PURPOSE_REPORTING, "PERIOD", periodId);

        PeriodRecord period = PeriodService.getPeriod(conn, ctx.runId(), periodId)
                .orElseThrow(() -> new ReportingException(ReportingErrorCode.NOT_FOUND, ctx.correlationId(), "periodId",
                        "Period not found: " + periodId));

        long internalNet = 0L;
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT COALESCE(SUM(
                    CASE
                        WHEN g.code = '1110' AND l.side = 'D' THEN l.amount
                        WHEN g.code = '1110' AND l.side = 'C' THEN -l.amount
                        WHEN g.code = '2110' AND l.side = 'D' THEN l.amount
                        WHEN g.code = '2110' AND l.side = 'C' THEN -l.amount
                        ELSE 0
                    END
                ), 0)
                FROM ledger.line l
                JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
                JOIN ledger.journal j ON j.run = l.run AND j.id = l.journal
                JOIN ledger.period p ON p.run = j.run AND p.id = j.period
                WHERE l.run = ? AND p.business_date <= ? AND g.code IN ('1110', '2110')
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setDate(2, Date.valueOf(period.businessDate()));
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    internalNet = rs.getLong(1);
                }
            }
        }

        long variance = internalNet - peerReportedNetBalancePiastres;
        String status = variance == 0L ? "MATCHED" : "DISCREPANCY";
        UUID evId = LedgerService.createEvidence(conn, ctx.runId(), "PEER_CLEARING_STATEMENT",
                peerRef + ":" + period.businessDate() + ":" + statementDigest.substring(0, 16), 1,
                statementDigest, "REPORTING", ctx.actorId(), ctx.correlationId());
        UUID id = UUID.nameUUIDFromBytes(("peer-rec:" + ctx.runId() + ":" + periodId + ":" + peerRef + ":" + statementDigest)
                .getBytes(StandardCharsets.UTF_8));

        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO reporting.peer_reconciliation
                    (run, id, period, as_of_date, peer_ref, statement_digest, internal_clearing_balance,
                     peer_clearing_balance, variance, status, evidence, actor, correlation)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (run, period, peer_ref, statement_digest) DO NOTHING
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, id);
            ps.setObject(3, periodId);
            ps.setDate(4, Date.valueOf(period.businessDate()));
            ps.setString(5, peerRef);
            ps.setString(6, statementDigest);
            ps.setLong(7, internalNet);
            ps.setLong(8, peerReportedNetBalancePiastres);
            ps.setLong(9, variance);
            ps.setString(10, status);
            ps.setObject(11, evId);
            ps.setObject(12, ctx.actorId());
            ps.setObject(13, ctx.correlationId());
            ps.executeUpdate();
        }
        return new PeerReconciliationView(id, ctx.runId(), periodId, period.businessDate(), peerRef,
                statementDigest, internalNet, peerReportedNetBalancePiastres, variance, status);
    }

    /**
     * Proposes a balanced dual-control close adjustment (J11 tax/fee or J12 accrual/reserve).
     * Strictly rejects customer deposit GL codes (2010/2020) and unbalanced entries before posting.
     */
    public CloseAdjustmentView proposeCloseAdjustment(
            Connection conn,
            ReportingContext makerCtx,
            UUID periodId,
            String adjustmentRef,
            String adjustmentKind,
            String rule,
            Book book,
            String reasonDigest,
            List<PostingLine> lines) throws SQLException {
        Objects.requireNonNull(periodId, "periodId");
        Objects.requireNonNull(book, "book");
        if (adjustmentRef == null || adjustmentRef.isBlank() || lines == null || lines.size() < 2
                || reasonDigest == null || !reasonDigest.matches("^[a-f0-9]{64}$")) {
            throw new ReportingException(ReportingErrorCode.INVALID_INPUT, makerCtx.correlationId(), "lines",
                    "adjustmentRef, >= 2 lines, and 64-hex reasonDigest required");
        }
        validateAdjustmentLines(lines, book, makerCtx.correlationId());

        ScopedPrincipal maker = requireActiveHuman(conn, makerCtx);
        authorize(conn, makerCtx, ACTION_PROPOSE_ADJUSTMENT, PURPOSE_REPORTING, "PERIOD", periodId);
        PeriodRecord period = requireOpenOrClosingPeriod(conn, makerCtx.runId(), periodId, makerCtx.correlationId());

        String linesDigest = canonicalLinesDigest(lines);
        Optional<CloseAdjustmentView> existing = findAdjustmentByRef(conn, makerCtx.runId(), adjustmentRef);
        if (existing.isPresent()) {
            return existing.get();
        }

        UUID evId = LedgerService.createEvidence(conn, makerCtx.runId(), "CLOSE_ADJUSTMENT_PROPOSAL", adjustmentRef,
                1, reasonDigest, "REPORTING", makerCtx.actorId(), makerCtx.correlationId());
        UUID adjId = UUID.nameUUIDFromBytes(("close-adj:" + makerCtx.runId() + ":" + adjustmentRef).getBytes(StandardCharsets.UTF_8));

        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO reporting.close_adjustment
                    (run, id, adjustment_ref, period, adjustment_kind, rule, book, reason_digest, lines_digest,
                     maker_actor, maker_person, status, evidence, correlation)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'PROPOSED', ?, ?)
                ON CONFLICT (run, adjustment_ref) DO NOTHING
                """)) {
            ps.setObject(1, makerCtx.runId());
            ps.setObject(2, adjId);
            ps.setString(3, adjustmentRef);
            ps.setObject(4, period.id());
            ps.setString(5, adjustmentKind);
            ps.setString(6, rule);
            ps.setString(7, book.name());
            ps.setString(8, reasonDigest);
            ps.setString(9, linesDigest);
            ps.setObject(10, makerCtx.actorId());
            ps.setObject(11, maker.personId());
            ps.setObject(12, evId);
            ps.setObject(13, makerCtx.correlationId());
            ps.executeUpdate();
        } catch (SQLException ex) {
            throw ReportingException.fromSql(ex, makerCtx.correlationId(), "proposeCloseAdjustment");
        }
        return findAdjustmentByRef(conn, makerCtx.runId(), adjustmentRef).orElseThrow();
    }

    /**
     * Checker approves and posts a proposed close adjustment as JournalKind.CLOSE_ADJUSTMENT.
     * Rejects self-approval across all logins and protects 2010/2020 customer deposits.
     */
    public CloseAdjustmentView approveAndPostCloseAdjustment(
            Connection conn,
            ReportingContext checkerCtx,
            UUID adjustmentId,
            List<PostingLine> lines) throws SQLException {
        Objects.requireNonNull(adjustmentId, "adjustmentId");
        ScopedPrincipal checker = requireActiveHuman(conn, checkerCtx);
        authorize(conn, checkerCtx, ACTION_APPROVE_ADJUSTMENT, PURPOSE_REPORTING, "CLOSE_ADJUSTMENT", adjustmentId);

        UUID makerPersonId;
        String status;
        String adjRef;
        String rule;
        Book book;
        UUID periodId;
        String expectedLinesDigest;
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT adjustment_ref, period, rule, book, lines_digest, maker_person, status
                FROM reporting.close_adjustment
                WHERE run = ? AND id = ?
                FOR UPDATE
                """)) {
            ps.setObject(1, checkerCtx.runId());
            ps.setObject(2, adjustmentId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new ReportingException(ReportingErrorCode.NOT_FOUND, checkerCtx.correlationId(), "adjustmentId",
                            "Close adjustment not found: " + adjustmentId);
                }
                adjRef = rs.getString("adjustment_ref");
                periodId = rs.getObject("period", UUID.class);
                rule = rs.getString("rule");
                book = Book.valueOf(rs.getString("book"));
                expectedLinesDigest = rs.getString("lines_digest");
                makerPersonId = rs.getObject("maker_person", UUID.class);
                status = rs.getString("status");
            }
        }

        if ("POSTED".equals(status)) {
            return findAdjustmentByRef(conn, checkerCtx.runId(), adjRef).orElseThrow();
        }
        if (makerPersonId.equals(checker.personId())) {
            throw new ReportingException(ReportingErrorCode.CONFLICT_OF_INTEREST, checkerCtx.correlationId(), "checker",
                    "Close adjustment maker cannot approve own adjustment across any login");
        }

        validateAdjustmentLines(lines, book, checkerCtx.correlationId());
        if (!expectedLinesDigest.equals(canonicalLinesDigest(lines))) {
            throw new ReportingException(ReportingErrorCode.INVALID_INPUT, checkerCtx.correlationId(), "lines",
                    "Approved close adjustment lines do not match proposed lines_digest");
        }
        PeriodRecord period = requireOpenOrClosingPeriod(conn, checkerCtx.runId(), periodId, checkerCtx.correlationId());

        PostingResult posted;
        try {
            posted = LedgerService.post(conn, new PostingRequest(
                    checkerCtx.runId(), "i1:close-adj:" + adjRef, JournalKind.CLOSE_ADJUSTMENT, rule,
                    period.id(), null, null, period.businessDate(), checkerCtx.asOf(),
                    rule + ":ADJ:" + adjRef, "EGP", checkerCtx.actorId(), checkerCtx.correlationId(), lines));
        } catch (AccountingException ex) {
            throw ReportingException.mapAccounting(ex, checkerCtx.correlationId());
        }

        try (PreparedStatement upd = conn.prepareStatement("""
                UPDATE reporting.close_adjustment
                SET checker_actor = ?, checker_person = ?, status = 'POSTED', journal = ?,
                    version = version + 1, updated_at = now(), correlation = ?
                WHERE run = ? AND id = ?
                """)) {
            upd.setObject(1, checkerCtx.actorId());
            upd.setObject(2, checker.personId());
            upd.setObject(3, posted.journalId());
            upd.setObject(4, checkerCtx.correlationId());
            upd.setObject(5, checkerCtx.runId());
            upd.setObject(6, adjustmentId);
            upd.executeUpdate();
        } catch (SQLException ex) {
            throw ReportingException.fromSql(ex, checkerCtx.correlationId(), "approveAndPostCloseAdjustment");
        }
        return findAdjustmentByRef(conn, checkerCtx.runId(), adjRef).orElseThrow();
    }

    /**
     * Generates an immutable versioned financial snapshot and full CONV, ISL, and CONSOLIDATED statements
     * from dated ledger.line entries through (asOfDate, cutoff), preserving all prior statement versions
     * and full row-level drill-down in reporting.report_source.
     */
    public SnapshotBundle generateSnapshotAndStatements(
            Connection conn,
            ReportingContext ctx,
            UUID periodId,
            Instant cutoff,
            SnapshotPhase phase,
            UUID priorSnapshotId,
            String supersedesNote) throws SQLException {
        Objects.requireNonNull(periodId, "periodId");
        Objects.requireNonNull(cutoff, "cutoff");
        Objects.requireNonNull(phase, "phase");
        authorize(conn, ctx, ACTION_GENERATE_SNAPSHOT, PURPOSE_REPORTING, "PERIOD", periodId);

        PeriodRecord period = PeriodService.getPeriod(conn, ctx.runId(), periodId)
                .orElseThrow(() -> new ReportingException(ReportingErrorCode.NOT_FOUND, ctx.correlationId(), "periodId",
                        "Period not found: " + periodId));

        String tbConvDigest = computeCutoffTrialBalanceDigest(conn, ctx.runId(), Book.CONV, period.businessDate(), cutoff);
        String tbIslDigest = computeCutoffTrialBalanceDigest(conn, ctx.runId(), Book.ISL, period.businessDate(), cutoff);

        ComputedBookSummary convSum = StatementVerifier.recomputeFromLedgerLines(
                conn, ctx.runId(), "CONV", period.businessDate(), cutoff);
        ComputedBookSummary islSum = StatementVerifier.recomputeFromLedgerLines(
                conn, ctx.runId(), "ISL", period.businessDate(), cutoff);
        ComputedBookSummary consSum = StatementVerifier.recomputeFromLedgerLines(
                conn, ctx.runId(), "CONSOLIDATED", period.businessDate(), cutoff);

        String reciprocalDigest = sha256Hex("elim|" + consSum.eliminatedReciprocal() + "|" + period.businessDate() + "|" + cutoff);
        String snapshotDigest = sha256Hex(String.join("|",
                ctx.runId().toString(), period.id().toString(), phase.name(), cutoff.toString(),
                tbConvDigest, tbIslDigest, reciprocalDigest,
                String.valueOf(consSum.totalAssets()), String.valueOf(consSum.totalLiabilities()),
                String.valueOf(consSum.comprehensiveEquity()), String.valueOf(consSum.netIncome())));

        int nextVersion = 1;
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT COALESCE(MAX(version_no), 0) + 1
                FROM reporting.snapshot
                WHERE run = ? AND period = ? AND phase = ?
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, period.id());
            ps.setString(3, phase.name());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    nextVersion = rs.getInt(1);
                }
            }
        }

        UUID snapId = UUID.nameUUIDFromBytes(("rep-snap:" + ctx.runId() + ":" + period.id() + ":" + phase.name() + ":" + nextVersion)
                .getBytes(StandardCharsets.UTF_8));
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO reporting.snapshot
                    (run, id, period, as_of_date, cutoff, phase, version_no,
                     tb_conv_digest, tb_isl_digest, reciprocal_digest, snapshot_digest,
                     prior_snapshot, supersedes_note, published, sim_banner, actor, correlation)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, false, true, ?, ?)
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, snapId);
            ps.setObject(3, period.id());
            ps.setDate(4, Date.valueOf(period.businessDate()));
            ps.setTimestamp(5, Timestamp.from(cutoff));
            ps.setString(6, phase.name());
            ps.setInt(7, nextVersion);
            ps.setString(8, tbConvDigest);
            ps.setString(9, tbIslDigest);
            ps.setString(10, reciprocalDigest);
            ps.setString(11, snapshotDigest);
            ps.setObject(12, priorSnapshotId);
            ps.setString(13, supersedesNote);
            ps.setObject(14, ctx.actorId());
            ps.setObject(15, ctx.correlationId());
            ps.executeUpdate();
        } catch (SQLException ex) {
            throw ReportingException.fromSql(ex, ctx.correlationId(), "generateSnapshot");
        }

        List<StatementVersionView> statements = new ArrayList<>();
        for (ComputedBookSummary sum : List.of(convSum, islSum, consSum)) {
            for (StatementKind kind : List.of(StatementKind.BALANCE_SHEET, StatementKind.INCOME_STATEMENT, StatementKind.PRUDENTIAL_RETURN)) {
                StatementVersionView stmt = insertStatementAndSources(conn, ctx.runId(), snapId, kind, sum, period.businessDate(), cutoff);
                statements.add(stmt);
            }
        }

        StatementVerifier.verifySnapshotIntegrity(conn, ctx.runId(), snapId, period.businessDate(), cutoff, statements, ctx.correlationId());
        ReportingSnapshotView snap = requireSnapshot(conn, ctx.runId(), snapId, ctx.correlationId());
        return new SnapshotBundle(snap, List.copyOf(statements));
    }

    /**
     * Publishes a verified reporting snapshot once without modifying prior historical snapshots.
     */
    public ReportingSnapshotView publishSnapshot(Connection conn, ReportingContext ctx, UUID snapshotId)
            throws SQLException {
        Objects.requireNonNull(snapshotId, "snapshotId");
        authorize(conn, ctx, ACTION_PUBLISH_SNAPSHOT, PURPOSE_REPORTING, "SNAPSHOT", snapshotId);

        ReportingSnapshotView snap = requireSnapshot(conn, ctx.runId(), snapshotId, ctx.correlationId());
        if (snap.published()) {
            return snap;
        }
        try (PreparedStatement upd = conn.prepareStatement("""
                UPDATE reporting.snapshot
                SET published = true, published_at = ?
                WHERE run = ? AND id = ? AND published = false
                """)) {
            upd.setTimestamp(1, Timestamp.from(ctx.asOf()));
            upd.setObject(2, ctx.runId());
            upd.setObject(3, snapshotId);
            upd.executeUpdate();
        }
        return requireSnapshot(conn, ctx.runId(), snapshotId, ctx.correlationId());
    }

    /**
     * EG06 Supervisory or External Auditor inspection & independent recomputation of a reporting snapshot.
     */
    public SupervisoryInspectionView inspectAndRetestSnapshot(
            Connection conn,
            ReportingContext inspectorCtx,
            UUID snapshotId,
            String inspectorRole) throws SQLException {
        Objects.requireNonNull(snapshotId, "snapshotId");
        if (!"SUPERVISOR".equals(inspectorRole) && !"EXTERNAL_AUDITOR".equals(inspectorRole)
                && !"INTERNAL_AUDITOR".equals(inspectorRole)) {
            throw new ReportingException(ReportingErrorCode.INVALID_INPUT, inspectorCtx.correlationId(), "inspectorRole",
                    "inspectorRole must be SUPERVISOR, EXTERNAL_AUDITOR, or INTERNAL_AUDITOR");
        }
        String purpose = switch (inspectorRole) {
            case "SUPERVISOR" -> PURPOSE_SUPERVISION;
            case "EXTERNAL_AUDITOR" -> "EXTERNAL_AUDIT";
            default -> "INTERNAL_AUDITOR";
        };
        var grant = authorize(conn, inspectorCtx, ACTION_INSPECT_STATEMENTS, purpose, "SNAPSHOT", snapshotId);
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT role FROM organization.role_grant WHERE run = ? AND id = ? FOR SHARE
                """)) {
            ps.setObject(1, inspectorCtx.runId());
            ps.setObject(2, grant.grantId());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next() || !inspectorRole.equals(rs.getString(1))) {
                    throw new ReportingException(ReportingErrorCode.UNAUTHORIZED, inspectorCtx.correlationId(),
                            "inspectorRole", "Inspection requires a matching grant role");
                }
            }
        }
        if ("EXTERNAL_AUDITOR".equals(inspectorRole)) {
            var day = inspectorCtx.asOf().atZone(java.time.ZoneId.of("Africa/Cairo")).toLocalDate();
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT bank_company FROM controls.auditor_appointment
                    WHERE run = ? AND person = ? AND status = 'ACTIVE'
                      AND ? BETWEEN appointed_date AND term_until FOR SHARE
                    """)) {
                ps.setObject(1, inspectorCtx.runId());
                ps.setObject(2, grant.personId());
                ps.setObject(3, day);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        throw new ReportingException(ReportingErrorCode.UNAUTHORIZED, inspectorCtx.correlationId(),
                                "appointment", "Active external audit appointment required");
                    }
                    UUID company = rs.getObject(1, UUID.class);
                    if (rs.next() || accessService.organization().hasShareholderConflict(
                            conn, inspectorCtx.runId(), grant.personId(), company, day)) {
                        throw new ReportingException(ReportingErrorCode.CONFLICT_OF_INTEREST,
                                inspectorCtx.correlationId(), "appointment", "Cannot establish auditor independence");
                    }
                }
            }
        }

        ReportingSnapshotView snap = requireSnapshot(conn, inspectorCtx.runId(), snapshotId, inspectorCtx.correlationId());
        List<StatementVersionView> stmts = listStatementsForSnapshot(conn, inspectorCtx.runId(), snapshotId);
        StatementVerifier.verifySnapshotIntegrity(
                conn, inspectorCtx.runId(), snapshotId, snap.asOfDate(), snap.cutoff(), stmts, inspectorCtx.correlationId());

        ComputedBookSummary cons = StatementVerifier.recomputeFromLedgerLines(
                conn, inspectorCtx.runId(), "CONSOLIDATED", snap.asOfDate(), snap.cutoff());
        String recomputedDigest = sha256Hex("inspect|" + snapshotId + "|" + cons.totalAssets() + "|" + cons.totalLiabilities()
                + "|" + cons.comprehensiveEquity() + "|" + cons.eliminatedReciprocal());
        String findingsJson = "{\"simulationBanner\":true,\"consolidatedBalanced\":"
                + cons.isAccountingIdentityBalanced() + ",\"eliminatedReciprocalPiastres\":" + cons.eliminatedReciprocal() + "}";

        UUID id = UUID.nameUUIDFromBytes(("sup-insp:" + snapshotId + ":" + inspectorCtx.actorId() + ":" + inspectorCtx.asOf())
                .getBytes(StandardCharsets.UTF_8));
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO reporting.supervisory_inspection
                    (run, id, snapshot, inspector_actor, inspector_role, inspection_outcome,
                     recomputed_digest, findings_json, inspected_at, correlation)
                VALUES (?, ?, ?, ?, ?, 'PASSED', ?, ?::jsonb, ?, ?)
                """)) {
            ps.setObject(1, inspectorCtx.runId());
            ps.setObject(2, id);
            ps.setObject(3, snapshotId);
            ps.setObject(4, inspectorCtx.actorId());
            ps.setString(5, inspectorRole);
            ps.setString(6, recomputedDigest);
            ps.setString(7, findingsJson);
            ps.setTimestamp(8, Timestamp.from(inspectorCtx.asOf()));
            ps.setObject(9, inspectorCtx.correlationId());
            ps.executeUpdate();
        }
        return new SupervisoryInspectionView(id, inspectorCtx.runId(), snapshotId, inspectorCtx.actorId(),
                inspectorRole, "PASSED", recomputedDigest, findingsJson, inspectorCtx.asOf());
    }

    public List<ReportSourceRow> drillDownSourcesForGl(
            Connection conn, UUID runId, UUID statementId, String glCode) throws SQLException {
        List<ReportSourceRow> rows = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, statement, snapshot, book, gl, source_kind, journal, line_seq,
                       debit_amount, credit_amount, net_balance, eliminated
                FROM reporting.report_source
                WHERE run = ? AND statement = ? AND (? IS NULL OR gl = ?)
                ORDER BY gl ASC, journal ASC, line_seq ASC NULLS LAST
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, statementId);
            ps.setString(3, glCode);
            ps.setString(4, glCode);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Integer seq = rs.getObject("line_seq", Integer.class);
                    rows.add(new ReportSourceRow(
                            rs.getObject("id", UUID.class),
                            rs.getObject("statement", UUID.class),
                            rs.getObject("snapshot", UUID.class),
                            rs.getString("book"),
                            rs.getString("gl"),
                            rs.getString("source_kind"),
                            rs.getObject("journal", UUID.class),
                            seq,
                            rs.getLong("debit_amount"),
                            rs.getLong("credit_amount"),
                            rs.getLong("net_balance"),
                            rs.getBoolean("eliminated")));
                }
            }
        }
        return List.copyOf(rows);
    }

    public List<StatementVersionView> listStatementsForSnapshot(Connection conn, UUID runId, UUID snapshotId)
            throws SQLException {
        List<StatementVersionView> out = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, run, snapshot, statement_kind, book, total_assets, total_liabilities, total_equity,
                       total_income, total_expense, net_income, eliminated_reciprocal, statement_digest, content_json::text
                FROM reporting.statement_version
                WHERE run = ? AND snapshot = ?
                ORDER BY book ASC, statement_kind ASC
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, snapshotId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new StatementVersionView(
                            rs.getObject("id", UUID.class),
                            rs.getObject("run", UUID.class),
                            rs.getObject("snapshot", UUID.class),
                            StatementKind.valueOf(rs.getString("statement_kind")),
                            rs.getString("book"),
                            rs.getLong("total_assets"),
                            rs.getLong("total_liabilities"),
                            rs.getLong("total_equity"),
                            rs.getLong("total_income"),
                            rs.getLong("total_expense"),
                            rs.getLong("net_income"),
                            rs.getLong("eliminated_reciprocal"),
                            rs.getString("statement_digest"),
                            rs.getString("content_json")));
                }
            }
        }
        return List.copyOf(out);
    }

    private StatementVersionView insertStatementAndSources(
            Connection conn,
            UUID runId,
            UUID snapId,
            StatementKind kind,
            ComputedBookSummary sum,
            LocalDate asOfDate,
            Instant cutoff) throws SQLException {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("simulationBanner", "SIMULATION ONLY - ORG-1 - NON-STATUTORY");
        payload.put("book", sum.bookLabel());
        payload.put("statementKind", kind.name());
        payload.put("asOfDate", asOfDate.toString());
        payload.put("cutoff", cutoff.toString());
        payload.put("totalAssetsPiastres", sum.totalAssets());
        payload.put("totalLiabilitiesPiastres", sum.totalLiabilities());
        payload.put("statedEquityPiastres", sum.statedEquity());
        payload.put("totalEquityPiastres", sum.comprehensiveEquity());
        payload.put("totalIncomePiastres", sum.totalIncome());
        payload.put("totalExpensePiastres", sum.totalExpense());
        payload.put("netIncomePiastres", sum.netIncome());
        payload.put("eliminatedReciprocalPiastres", sum.eliminatedReciprocal());

        String contentJson;
        try {
            contentJson = MAPPER.writeValueAsString(payload);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("JSON serialization failed", ex);
        }
        String stmtDigest = sha256Hex("stmt|" + snapId + "|" + kind.name() + "|" + contentJson);
        UUID stmtId = UUID.nameUUIDFromBytes(("stmt:" + snapId + ":" + kind.name() + ":" + sum.bookLabel())
                .getBytes(StandardCharsets.UTF_8));

        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO reporting.statement_version
                    (run, id, snapshot, statement_kind, book, currency,
                     total_assets, total_liabilities, total_equity,
                     total_income, total_expense, net_income, eliminated_reciprocal,
                     statement_digest, content_json)
                VALUES (?, ?, ?, ?, ?, 'EGP', ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb)
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, stmtId);
            ps.setObject(3, snapId);
            ps.setString(4, kind.name());
            ps.setString(5, sum.bookLabel());
            ps.setLong(6, sum.totalAssets());
            ps.setLong(7, sum.totalLiabilities());
            ps.setLong(8, sum.comprehensiveEquity());
            ps.setLong(9, sum.totalIncome());
            ps.setLong(10, sum.totalExpense());
            ps.setLong(11, sum.netIncome());
            ps.setLong(12, sum.eliminatedReciprocal());
            ps.setString(13, stmtDigest);
            ps.setString(14, contentJson);
            ps.executeUpdate();
        }

        // Persist line-level report_source provenance for BALANCE_SHEET and INCOME_STATEMENT drill-down.
        if (kind == StatementKind.BALANCE_SHEET || kind == StatementKind.INCOME_STATEMENT) {
            try (PreparedStatement src = conn.prepareStatement("""
                    INSERT INTO reporting.report_source
                        (run, id, statement, snapshot, book, gl, source_kind, journal, line_seq,
                         debit_amount, credit_amount, net_balance, eliminated)
                    SELECT ?,
                           md5(? || ':' || l.journal::text || ':' || l.seq::text)::uuid,
                           ?, ?, l.book, g.code, 'LEDGER_LINE', l.journal, l.seq,
                           CASE WHEN l.side = 'D' THEN l.amount ELSE 0 END,
                           CASE WHEN l.side = 'C' THEN l.amount ELSE 0 END,
                           CASE WHEN l.side = 'D' THEN l.amount ELSE -l.amount END,
                           false
                    FROM ledger.line l
                    JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
                    JOIN ledger.journal j ON j.run = l.run AND j.id = l.journal
                    JOIN ledger.period p ON p.run = j.run AND p.id = j.period
                    WHERE l.run = ?
                      AND p.business_date <= ?
                      AND (j.kind IN ('CLOSE_ADJUSTMENT', 'YEAR_CLOSE') OR j.posted <= ?)
                      AND (? = 'CONSOLIDATED' OR l.book = ?)
                    """)) {
                src.setObject(1, runId);
                src.setString(2, stmtId.toString());
                src.setObject(3, stmtId);
                src.setObject(4, snapId);
                src.setObject(5, runId);
                src.setDate(6, Date.valueOf(asOfDate));
                src.setTimestamp(7, Timestamp.from(cutoff));
                src.setString(8, sum.bookLabel());
                src.setString(9, sum.bookLabel());
                src.executeUpdate();
            }

            if ("CONSOLIDATED".equals(sum.bookLabel()) && sum.eliminatedReciprocal() > 0L) {
                insertEliminationRow(conn, runId, stmtId, snapId, "1120", 0L, sum.eliminatedReciprocal(), -sum.eliminatedReciprocal());
                insertEliminationRow(conn, runId, stmtId, snapId, "2120", sum.eliminatedReciprocal(), 0L, sum.eliminatedReciprocal());
            }
        }

        return new StatementVersionView(stmtId, runId, snapId, kind, sum.bookLabel(),
                sum.totalAssets(), sum.totalLiabilities(), sum.comprehensiveEquity(),
                sum.totalIncome(), sum.totalExpense(), sum.netIncome(), sum.eliminatedReciprocal(),
                stmtDigest, contentJson);
    }

    private static void insertEliminationRow(
            Connection conn, UUID runId, UUID stmtId, UUID snapId, String glCode, long deb, long cred, long net)
            throws SQLException {
        UUID elimId = UUID.nameUUIDFromBytes(("elim:" + stmtId + ":" + glCode).getBytes(StandardCharsets.UTF_8));
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO reporting.report_source
                    (run, id, statement, snapshot, book, gl, source_kind, journal, line_seq,
                     debit_amount, credit_amount, net_balance, eliminated)
                VALUES (?, ?, ?, ?, 'CONSOLIDATED', ?, 'ELIMINATION', NULL, NULL, ?, ?, ?, true)
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, elimId);
            ps.setObject(3, stmtId);
            ps.setObject(4, snapId);
            ps.setString(5, glCode);
            ps.setLong(6, deb);
            ps.setLong(7, cred);
            ps.setLong(8, net);
            ps.executeUpdate();
        }
    }

    private static void validateAdjustmentLines(List<PostingLine> lines, Book book, UUID corr) {
        long sumD = 0L;
        long sumC = 0L;
        for (PostingLine line : lines) {
            if (line.book() != book) {
                throw new ReportingException(ReportingErrorCode.INVALID_INPUT, corr, "book",
                        "Close adjustment lines must belong strictly to book " + book);
            }
            if ("2010".equals(line.glCode()) || "2020".equals(line.glCode())) {
                throw new ReportingException(ReportingErrorCode.DEPOSIT_GL_FORBIDDEN, corr, "glCode",
                        "Close adjustments cannot touch customer deposit accounts (2010/2020)");
            }
            switch (line.side()) {
                case D -> sumD += line.amount();
                case C -> sumC += line.amount();
            }
        }
        if (sumD == 0L || sumD != sumC) {
            throw new ReportingException(ReportingErrorCode.UNBALANCED_ADJUSTMENT, corr, "lines",
                    "Close adjustment must balance cleanly (debits=" + sumD + ", credits=" + sumC + ")");
        }
    }

    private bank.access.AccessDecision authorize(Connection conn, ReportingContext ctx, String action, String purpose,
            String resourceType, UUID resourceId) throws SQLException {
        try {
            return accessService.requireCommandAuthority(conn, AccessRequest.of(
                    ctx.runId(), ctx.actorId(), action, purpose, ctx.policy(),
                    resourceType, resourceId, null, null, null, ctx.asOf(),
                    ctx.correlationId(), false));
        } catch (AccessDeniedException ex) {
            throw ReportingException.mapAccess(ex, ctx.correlationId());
        }
    }

    private ScopedPrincipal requireActiveHuman(Connection conn, ReportingContext ctx) throws SQLException {
        Optional<ScopedPrincipal> opt = accessService.organization().resolveActorById(conn, ctx.runId(), ctx.actorId(), null);
        if (opt.isEmpty() || !opt.get().isActive() || opt.get().personId() == null) {
            throw new ReportingException(ReportingErrorCode.UNAUTHORIZED, ctx.correlationId(), "actorId",
                    "Active human actor required");
        }
        return opt.get();
    }

    private static PeriodRecord requireOpenOrClosingPeriod(Connection conn, UUID runId, UUID periodId, UUID corr) {
        PeriodRecord period = PeriodService.getPeriod(conn, runId, periodId)
                .orElseThrow(() -> new ReportingException(ReportingErrorCode.NOT_FOUND, corr, "periodId",
                        "Period not found: " + periodId));
        if (period.state() != PeriodState.OPEN && period.state() != PeriodState.CLOSING) {
            throw new ReportingException(ReportingErrorCode.PERIOD_NOT_OPEN_OR_CLOSING, corr, "state",
                    "Period " + period.businessDate() + " is already " + period.state());
        }
        return period;
    }

    private Optional<CloseAdjustmentView> findAdjustmentByRef(Connection conn, UUID runId, String ref) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, run, adjustment_ref, period, adjustment_kind, rule, book, reason_digest,
                       maker_actor, checker_actor, status, journal, version
                FROM reporting.close_adjustment
                WHERE run = ? AND adjustment_ref = ?
                """)) {
            ps.setObject(1, runId);
            ps.setString(2, ref);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(new CloseAdjustmentView(
                        rs.getObject("id", UUID.class),
                        rs.getObject("run", UUID.class),
                        rs.getString("adjustment_ref"),
                        rs.getObject("period", UUID.class),
                        rs.getString("adjustment_kind"),
                        rs.getString("rule"),
                        Book.valueOf(rs.getString("book")),
                        rs.getString("reason_digest"),
                        rs.getObject("maker_actor", UUID.class),
                        rs.getObject("checker_actor", UUID.class),
                        rs.getString("status"),
                        rs.getObject("journal", UUID.class),
                        rs.getLong("version")));
            }
        }
    }

    public ReportingSnapshotView requireSnapshot(Connection conn, UUID runId, UUID snapshotId, UUID corr)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, run, period, as_of_date, cutoff, phase, version_no, tb_conv_digest, tb_isl_digest,
                       reciprocal_digest, snapshot_digest, prior_snapshot, published, published_at, sim_banner
                FROM reporting.snapshot
                WHERE run = ? AND id = ?
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, snapshotId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new ReportingException(ReportingErrorCode.NOT_FOUND, corr, "snapshotId",
                            "Reporting snapshot not found: " + snapshotId);
                }
                Timestamp pubTs = rs.getTimestamp("published_at");
                return new ReportingSnapshotView(
                        rs.getObject("id", UUID.class),
                        rs.getObject("run", UUID.class),
                        rs.getObject("period", UUID.class),
                        rs.getDate("as_of_date").toLocalDate(),
                        rs.getTimestamp("cutoff").toInstant(),
                        SnapshotPhase.valueOf(rs.getString("phase")),
                        rs.getInt("version_no"),
                        rs.getString("tb_conv_digest"),
                        rs.getString("tb_isl_digest"),
                        rs.getString("reciprocal_digest"),
                        rs.getString("snapshot_digest"),
                        rs.getObject("prior_snapshot", UUID.class),
                        rs.getBoolean("published"),
                        pubTs != null ? pubTs.toInstant() : null,
                        rs.getBoolean("sim_banner"));
            }
        }
    }

    private static String computeCutoffTrialBalanceDigest(
            Connection conn, UUID runId, Book book, LocalDate throughDate, Instant cutoff) throws SQLException {
        StringBuilder sb = new StringBuilder("tb-cutoff|")
                .append(runId).append('|').append(book.name()).append('|').append(throughDate).append('|').append(cutoff);
        BigInteger grossD = BigInteger.ZERO;
        BigInteger grossC = BigInteger.ZERO;
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT g.code,
                       COALESCE(SUM(CASE WHEN l.side = 'D' THEN l.amount::numeric ELSE 0 END), 0) AS total_d,
                       COALESCE(SUM(CASE WHEN l.side = 'C' THEN l.amount::numeric ELSE 0 END), 0) AS total_c
                FROM ledger.line l
                JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
                JOIN ledger.journal j ON j.run = l.run AND j.id = l.journal
                JOIN ledger.period p ON p.run = j.run AND p.id = j.period
                WHERE l.run = ? AND l.book = ? AND p.business_date <= ?
                  AND (j.kind IN ('CLOSE_ADJUSTMENT', 'YEAR_CLOSE') OR j.posted <= ?)
                GROUP BY g.code
                ORDER BY g.code ASC
                """)) {
            ps.setObject(1, runId);
            ps.setString(2, book.name());
            ps.setDate(3, Date.valueOf(throughDate));
            ps.setTimestamp(4, Timestamp.from(cutoff));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    BigInteger d = rs.getBigDecimal("total_d").toBigIntegerExact();
                    BigInteger c = rs.getBigDecimal("total_c").toBigIntegerExact();
                    grossD = grossD.add(d);
                    grossC = grossC.add(c);
                    sb.append('\n').append(rs.getString("code")).append('|').append(d).append('|').append(c);
                }
            }
        }
        sb.append("\nTOTAL|").append(grossD).append('|').append(grossC);
        return sha256Hex(sb.toString());
    }

    private static String canonicalLinesDigest(List<PostingLine> lines) {
        List<PostingLine> sorted = lines.stream()
                .sorted(Comparator.comparing(PostingLine::glCode)
                        .thenComparing(l -> l.book().name())
                        .thenComparing(l -> l.branchId() != null ? l.branchId().toString() : "")
                        .thenComparing(l -> l.side().name())
                        .thenComparingLong(PostingLine::amount))
                .toList();
        StringBuilder sb = new StringBuilder("adj-lines-v1");
        for (PostingLine l : sorted) {
            sb.append('\n')
                    .append(l.glCode()).append('|')
                    .append(l.book().name()).append('|')
                    .append(l.branchId() != null ? l.branchId() : "").append('|')
                    .append(l.side().name()).append('|')
                    .append(l.amount());
        }
        return sha256Hex(sb.toString());
    }

    public static String sha256Hex(String input) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
