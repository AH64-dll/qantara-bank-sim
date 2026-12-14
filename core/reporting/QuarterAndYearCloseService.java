package bank.reporting;

import bank.access.AccessDeniedException;
import bank.access.AccessRequest;
import bank.access.AccessService;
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
import bank.accounting.Side;
import bank.reporting.ReportingModels.CloseCycleJobView;
import bank.reporting.ReportingModels.ReportingContext;
import bank.reporting.ReportingModels.SnapshotBundle;
import bank.reporting.ReportingModels.SnapshotPhase;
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
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Resumable Quarter-End and Year-End Close Orchestrator (J13 + EG06).
 * Persists durable stage transitions in reporting.close_cycle_job so interrupted close jobs
 * resume idempotently across PostgreSQL restarts without duplicating J13 journals, altering
 * closing total equity, or overwriting pre-close snapshot versions.
 */
public final class QuarterAndYearCloseService {

    public static final String ACTION_RUN_CLOSE_CYCLE = "POST_PERIOD_CLOSE_CYCLE";

    private final AccessService accessService;
    private final FinancialReportingService reportingService;

    public QuarterAndYearCloseService(AccessService accessService, FinancialReportingService reportingService) {
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.reportingService = Objects.requireNonNull(reportingService, "reportingService");
    }

    /**
     * Executes or resumes a close cycle (`QUARTER_CLOSE` or `YEAR_CLOSE`) for `periodId`.
     * When `stopAfterStateOrNull` is non-null, halts deterministically after persisting that state
     * so tests can commit and simulate an unexpected mid-close crash/restart.
     */
    public CloseCycleJobView runOrResumeCloseCycle(
            Connection conn,
            ReportingContext ctx,
            UUID periodId,
            UUID branchForRetainedEarnings,
            String cycleKind,
            Instant cutoff,
            String stopAfterStateOrNull) throws SQLException {
        Objects.requireNonNull(periodId, "periodId");
        Objects.requireNonNull(branchForRetainedEarnings, "branchForRetainedEarnings");
        Objects.requireNonNull(cutoff, "cutoff");
        if (!"QUARTER_CLOSE".equals(cycleKind) && !"YEAR_CLOSE".equals(cycleKind)) {
            throw new ReportingException(ReportingErrorCode.INVALID_INPUT, ctx.correlationId(), "cycleKind",
                    "cycleKind must be QUARTER_CLOSE or YEAR_CLOSE");
        }
        try {
            accessService.requireCommandAuthority(conn, AccessRequest.of(
                    ctx.runId(), ctx.actorId(), ACTION_RUN_CLOSE_CYCLE, FinancialReportingService.PURPOSE_REPORTING,
                    ctx.policy(), "PERIOD", periodId, null, null, null, ctx.asOf(), ctx.correlationId(), false));
        } catch (AccessDeniedException ex) {
            throw ReportingException.mapAccess(ex, ctx.correlationId());
        }

        CloseCycleJobView job = ensureOrLoadJob(conn, ctx, periodId, cycleKind, cutoff, branchForRetainedEarnings);
        if (!cutoff.equals(job.cutoff())) {
            throw new ReportingException(ReportingErrorCode.CUTOFF_MISMATCH, ctx.correlationId(),
                    "cutoff", "Close retry must retain the original cutoff");
        }
        if (!branchForRetainedEarnings.equals(job.retainedBranch())) {
            throw new ReportingException(ReportingErrorCode.INVALID_INPUT, ctx.correlationId(),
                    "branch", "Close retry must retain the original branch");
        }
        if ("COMPLETED".equals(job.state())) {
            return job;
        }

        // Stage 1: Roll period OPEN -> CLOSING (opening period.businessDate + 1).
        if ("PENDING".equals(job.state())) {
            PeriodRecord period = PeriodService.getPeriod(conn, ctx.runId(), periodId)
                    .orElseThrow(() -> new ReportingException(ReportingErrorCode.NOT_FOUND, ctx.correlationId(),
                            "periodId", "Period not found: " + periodId));
            if (period.state() == PeriodState.OPEN) {
                PeriodService.rollDate(conn, ctx.runId(), periodId, period.businessDate().plusDays(1),
                        cutoff, ctx.actorId(), ctx.correlationId());
            }
            job = updateState(conn, job.id(), ctx.runId(), "ROLLED_TO_CLOSING", null, null, null, null, ctx.correlationId());
            if ("ROLLED_TO_CLOSING".equals(stopAfterStateOrNull)) {
                return job;
            }
        }

        // Stage 2: Capture immutable PRE_YEAR_CLOSE snapshot prior to J13 clearing.
        if ("ROLLED_TO_CLOSING".equals(job.state())) {
            SnapshotBundle pre = reportingService.generateSnapshotAndStatements(
                    conn, ctx, periodId, cutoff,
                    "YEAR_CLOSE".equals(cycleKind) ? SnapshotPhase.PRE_YEAR_CLOSE : SnapshotPhase.PRE_QUARTER_CLOSE, null,
                    "Pre-" + cycleKind.toLowerCase() + " snapshot prior to J13");
            job = updateState(conn, job.id(), ctx.runId(), "PRE_CLOSE_SNAPSHOTTED", pre.snapshot().id(),
                    null, null, null, ctx.correlationId());
            if ("PRE_CLOSE_SNAPSHOTTED".equals(stopAfterStateOrNull)) {
                return job;
            }
        }

        // Stage 3: For YEAR_CLOSE, post J13 YEAR_CLOSE into retained earnings 3020 for CONV book.
        if ("PRE_CLOSE_SNAPSHOTTED".equals(job.state())) {
            UUID convCloseJournal = null;
            if ("YEAR_CLOSE".equals(cycleKind)) {
                convCloseJournal = postYearCloseForBook(conn, ctx, periodId, Book.CONV, branchForRetainedEarnings);
            }
            job = updateState(conn, job.id(), ctx.runId(), "INCOME_CLOSED_CONV", null,
                    convCloseJournal, null, null, ctx.correlationId());
            if ("INCOME_CLOSED_CONV".equals(stopAfterStateOrNull)) {
                return job;
            }
        }

        // Stage 4: For YEAR_CLOSE, post J13 YEAR_CLOSE into retained earnings 3020 for ISL book.
        if ("INCOME_CLOSED_CONV".equals(job.state())) {
            UUID islCloseJournal = null;
            if ("YEAR_CLOSE".equals(cycleKind)) {
                islCloseJournal = postYearCloseForBook(conn, ctx, periodId, Book.ISL, branchForRetainedEarnings);
            }
            job = updateState(conn, job.id(), ctx.runId(), "INCOME_CLOSED_ISL", null,
                    null, islCloseJournal, null, ctx.correlationId());
            if ("INCOME_CLOSED_ISL".equals(stopAfterStateOrNull)) {
                return job;
            }
        }

        // Stage 5: Seal ledger.period after verifying trial balance, positions, and reciprocals for CONV & ISL.
        if ("INCOME_CLOSED_ISL".equals(job.state())) {
            PeriodRecord period = PeriodService.getPeriod(conn, ctx.runId(), periodId).orElseThrow();
            if (period.state() != PeriodState.SEALED) {
                Instant sealedAt = ctx.asOf().isBefore(cutoff) ? cutoff : ctx.asOf();
                PeriodService.closeAndSealPeriod(conn, ctx.runId(), periodId, List.of(Book.CONV, Book.ISL),
                        sealedAt, ctx.actorId(), ctx.correlationId());
            }
            job = updateState(conn, job.id(), ctx.runId(), "SEALED", null, null, null, null, ctx.correlationId());
            if ("SEALED".equals(stopAfterStateOrNull)) {
                return job;
            }
        }

        // Stage 6: Capture POST_YEAR_CLOSE snapshot linking prior_snapshot -> preCloseSnapshot.
        if ("SEALED".equals(job.state())) {
            SnapshotBundle post = reportingService.generateSnapshotAndStatements(
                    conn, ctx, periodId, cutoff,
                    "YEAR_CLOSE".equals(cycleKind) ? SnapshotPhase.POST_YEAR_CLOSE : SnapshotPhase.POST_QUARTER_CLOSE, job.preCloseSnapshotId(),
                    "Post-" + cycleKind.toLowerCase() + " snapshot after J13 and period seal");
            job = updateState(conn, job.id(), ctx.runId(), "POST_CLOSE_SNAPSHOTTED", null, null, null,
                    post.snapshot().id(), ctx.correlationId());
            if ("POST_CLOSE_SNAPSHOTTED".equals(stopAfterStateOrNull)) {
                return job;
            }
        }

        if ("POST_CLOSE_SNAPSHOTTED".equals(job.state())) {
            job = updateState(conn, job.id(), ctx.runId(), "COMPLETED", null, null, null, null, ctx.correlationId());
        }
        return job;
    }

    /**
     * Posts J13 YEAR_CLOSE journal for a single book, closing every INCOME (40xx) and EXPENSE (50xx)
     * sub-ledger balance into Retained Earnings (3020) while preserving every required subsidiary key
     * (contract, asset, case_id, instruction, or evidence). Returns null if no income/expense entries exist.
     */
    private UUID postYearCloseForBook(
            Connection conn,
            ReportingContext ctx,
            UUID periodId,
            Book book,
            UUID retainedBranchId) throws SQLException {
        PeriodRecord period = PeriodService.getPeriod(conn, ctx.runId(), periodId).orElseThrow();
        String effect = "i1:j13:year-close:" + periodId + ":" + book.name();

        // Idempotent resume check: if J13 for this period/book was already committed before crash, return it.
        UUID alreadyId = LedgerService.deterministicJournalId(ctx.runId(), effect);
        try (PreparedStatement chk = conn.prepareStatement("SELECT id FROM ledger.journal WHERE run = ? AND id = ?")) {
            chk.setObject(1, ctx.runId());
            chk.setObject(2, alreadyId);
            try (ResultSet rs = chk.executeQuery()) {
                if (rs.next()) {
                    return alreadyId;
                }
            }
        }

        String digest = FinancialReportingService.sha256Hex("j13|" + ctx.runId() + "|" + periodId + "|" + book.name());
        UUID closeEvId = LedgerService.createEvidence(conn, ctx.runId(), "YEAR_CLOSE_WORKPAPER",
                period.businessDate() + ":" + book.name(), 1, digest, "REPORTING", ctx.actorId(), ctx.correlationId());

        List<PostingLine> lines = new ArrayList<>();
        long netCreditToRetained = 0L; // +ve = profit (credit 3020), -ve = loss (debit 3020)

        // Aggregate open 40xx/50xx net balances grouped by (gl_code, required_detail_kind, subsidiary key) through period.businessDate.
        // Uses 1:1 LEFT JOIN LATERAL so multi-detail lines (e.g. 5030 carrying both evidence and contract) are never double-counted.
        String sql = """
                SELECT g.code,
                       r.required_detail_kind,
                       l.branch AS branch_id,
                       CASE WHEN r.required_detail_kind = 'CONTRACT' THEN d.contract ELSE NULL END AS ref_contract,
                       CASE WHEN r.required_detail_kind = 'ASSET' THEN d.asset ELSE NULL END AS ref_asset,
                       CASE WHEN r.required_detail_kind IN ('CASE', 'INSTRUCTION_OR_CASE') THEN d.case_id ELSE NULL END AS ref_case,
                       CASE WHEN r.required_detail_kind IN ('INSTRUCTION', 'INSTRUCTION_OR_CASE') THEN d.instruction ELSE NULL END AS ref_inst,
                       COALESCE(SUM(CASE WHEN l.side = 'C' THEN l.amount ELSE -l.amount END), 0) AS net_credit
                FROM ledger.line l
                JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
                JOIN ledger.chart_rule r ON r.code = g.code
                JOIN ledger.journal j ON j.run = l.run AND j.id = l.journal
                JOIN ledger.period p ON p.run = j.run AND p.id = j.period
                LEFT JOIN LATERAL (
                    SELECT
                        (ARRAY_AGG(d.contract) FILTER (WHERE d.contract IS NOT NULL))[1] AS contract,
                        (ARRAY_AGG(d.asset) FILTER (WHERE d.asset IS NOT NULL))[1] AS asset,
                        (ARRAY_AGG(d.case_id) FILTER (WHERE d.case_id IS NOT NULL))[1] AS case_id,
                        (ARRAY_AGG(d.instruction) FILTER (WHERE d.instruction IS NOT NULL))[1] AS instruction
                    FROM ledger.line_detail d
                    WHERE d.run = l.run AND d.journal = l.journal AND d.seq = l.seq
                ) d ON true
                WHERE l.run = ?
                  AND l.book = ?
                  AND g.class IN ('INCOME', 'EXPENSE')
                  AND p.business_date <= ?
                GROUP BY g.code, r.required_detail_kind, l.branch,
                         CASE WHEN r.required_detail_kind = 'CONTRACT' THEN d.contract ELSE NULL END,
                         CASE WHEN r.required_detail_kind = 'ASSET' THEN d.asset ELSE NULL END,
                         CASE WHEN r.required_detail_kind IN ('CASE', 'INSTRUCTION_OR_CASE') THEN d.case_id ELSE NULL END,
                         CASE WHEN r.required_detail_kind IN ('INSTRUCTION', 'INSTRUCTION_OR_CASE') THEN d.instruction ELSE NULL END
                HAVING COALESCE(SUM(CASE WHEN l.side = 'C' THEN l.amount ELSE -l.amount END), 0) <> 0
                ORDER BY g.code ASC
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, ctx.runId());
            ps.setString(2, book.name());
            ps.setDate(3, Date.valueOf(period.businessDate()));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String glCode = rs.getString("code");
                    String detKind = rs.getString("required_detail_kind");
                    UUID branchId = rs.getObject("branch_id", UUID.class);
                    if (branchId == null) {
                        branchId = retainedBranchId;
                    }
                    UUID refContract = rs.getObject("ref_contract", UUID.class);
                    UUID refAsset = rs.getObject("ref_asset", UUID.class);
                    UUID refCase = rs.getObject("ref_case", UUID.class);
                    UUID refInst = rs.getObject("ref_inst", UUID.class);
                    long netCredit = rs.getLong("net_credit");

                    LineDetailRef detail = switch (detKind) {
                        case "CONTRACT" -> LineDetailRef.contract(Objects.requireNonNull(refContract, "contract ref for " + glCode));
                        case "ASSET" -> LineDetailRef.asset(Objects.requireNonNull(refAsset, "asset ref for " + glCode));
                        case "CASE" -> LineDetailRef.caseRef(Objects.requireNonNull(refCase, "case ref for " + glCode));
                        case "INSTRUCTION" -> LineDetailRef.instruction(Objects.requireNonNull(refInst, "inst ref for " + glCode));
                        case "INSTRUCTION_OR_CASE" -> refCase != null
                                ? LineDetailRef.caseRef(refCase)
                                : LineDetailRef.instruction(Objects.requireNonNull(refInst, "inst/case ref for " + glCode));
                        default -> LineDetailRef.evidence(closeEvId);
                    };

                    // To zero out net_credit > 0 (income credit), we post Side.D = net_credit.
                    // To zero out net_credit < 0 (expense debit), we post Side.C = -net_credit.
                    Side closeSide = netCredit > 0L ? Side.D : Side.C;
                    lines.add(PostingLine.forGl(glCode, book, branchId, closeSide, Math.abs(netCredit), detail));
                    netCreditToRetained += netCredit;
                }
            }
        }

        if (lines.isEmpty()) {
            return null;
        }

        if (netCreditToRetained != 0L) {
            Side retSide = netCreditToRetained > 0L ? Side.C : Side.D;
            lines.add(PostingLine.forGl("3020", book, retainedBranchId, retSide,
                    Math.abs(netCreditToRetained), LineDetailRef.evidence(closeEvId)));
        }

        PostingResult posted;
        try {
            posted = LedgerService.post(conn, new PostingRequest(
                    ctx.runId(), effect, JournalKind.YEAR_CLOSE, "J13",
                    periodId, null, null, period.businessDate(), ctx.asOf(),
                    "J13:CLOSE:" + book.name() + ":" + period.businessDate(), "EGP",
                    ctx.actorId(), ctx.correlationId(), lines));
        } catch (AccountingException ex) {
            throw ReportingException.mapAccounting(ex, ctx.correlationId());
        }
        return posted.journalId();
    }

    private CloseCycleJobView ensureOrLoadJob(
            Connection conn, ReportingContext ctx, UUID periodId, String cycleKind, Instant cutoff, UUID branch) throws SQLException {
        UUID jobId = UUID.nameUUIDFromBytes(("close-job:" + ctx.runId() + ":" + periodId + ":" + cycleKind)
                .getBytes(StandardCharsets.UTF_8));
        try (PreparedStatement ins = conn.prepareStatement("""
                INSERT INTO reporting.close_cycle_job
                    (run, id, period, cycle_kind, state, cutoff, actor, correlation, retained_branch)
                VALUES (?, ?, ?, ?, 'PENDING', ?, ?, ?, ?)
                ON CONFLICT (run, period, cycle_kind) DO NOTHING
                """)) {
            ins.setObject(1, ctx.runId());
            ins.setObject(2, jobId);
            ins.setObject(3, periodId);
            ins.setString(4, cycleKind);
            ins.setTimestamp(5, Timestamp.from(cutoff));
            ins.setObject(6, ctx.actorId());
            ins.setObject(7, ctx.correlationId());
            ins.setObject(8, branch);
            ins.executeUpdate();
        }
        return loadJobForUpdate(conn, ctx.runId(), periodId, cycleKind);
    }

    private CloseCycleJobView updateState(
            Connection conn,
            UUID jobId,
            UUID runId,
            String newState,
            UUID preSnap,
            UUID convClose,
            UUID islClose,
            UUID postSnap,
            UUID corr) throws SQLException {
        try (PreparedStatement upd = conn.prepareStatement("""
                UPDATE reporting.close_cycle_job
                SET state = ?,
                    pre_close_snapshot = COALESCE(?, pre_close_snapshot),
                    conv_close_journal = COALESCE(?, conv_close_journal),
                    isl_close_journal = COALESCE(?, isl_close_journal),
                    post_close_snapshot = COALESCE(?, post_close_snapshot),
                    version = version + 1,
                    updated_at = now(),
                    correlation = ?
                WHERE run = ? AND id = ?
                """)) {
            upd.setString(1, newState);
            upd.setObject(2, preSnap);
            upd.setObject(3, convClose);
            upd.setObject(4, islClose);
            upd.setObject(5, postSnap);
            upd.setObject(6, corr);
            upd.setObject(7, runId);
            upd.setObject(8, jobId);
            upd.executeUpdate();
        }
        return loadJobById(conn, runId, jobId);
    }

    private CloseCycleJobView loadJobForUpdate(Connection conn, UUID runId, UUID periodId, String cycleKind)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, run, period, retained_branch, cycle_kind, state, cutoff, pre_close_snapshot,
                       conv_close_journal, isl_close_journal, post_close_snapshot, version
                FROM reporting.close_cycle_job
                WHERE run = ? AND period = ? AND cycle_kind = ?
                FOR UPDATE
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, periodId);
            ps.setString(3, cycleKind);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalStateException("Missing close_cycle_job");
                }
                return mapJob(rs);
            }
        }
    }

    private CloseCycleJobView loadJobById(Connection conn, UUID runId, UUID jobId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, run, period, retained_branch, cycle_kind, state, cutoff, pre_close_snapshot,
                       conv_close_journal, isl_close_journal, post_close_snapshot, version
                FROM reporting.close_cycle_job
                WHERE run = ? AND id = ?
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, jobId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalStateException("Missing close_cycle_job: " + jobId);
                }
                return mapJob(rs);
            }
        }
    }

    private static CloseCycleJobView mapJob(ResultSet rs) throws SQLException {
        return new CloseCycleJobView(
                rs.getObject("id", UUID.class),
                rs.getObject("run", UUID.class),
                rs.getObject("period", UUID.class),
                rs.getObject("retained_branch", UUID.class),
                rs.getString("cycle_kind"),
                rs.getString("state"),
                rs.getTimestamp("cutoff").toInstant(),
                rs.getObject("pre_close_snapshot", UUID.class),
                rs.getObject("conv_close_journal", UUID.class),
                rs.getObject("isl_close_journal", UUID.class),
                rs.getObject("post_close_snapshot", UUID.class),
                rs.getLong("version"));
    }
}
