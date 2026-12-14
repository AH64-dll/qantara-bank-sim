package bank.reporting;

import bank.accounting.Book;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

public final class ReportingModels {

    private ReportingModels() {}

    public record ReportingContext(
            UUID runId,
            UUID actorId,
            UUID correlationId,
            String policy,
            Instant asOf) {
        public ReportingContext {
            if (runId == null || actorId == null || correlationId == null || asOf == null) {
                throw new IllegalArgumentException("runId, actorId, correlationId and asOf are required");
            }
            if (policy == null || policy.isBlank()) {
                policy = "ORG-1";
            }
        }
    }

    public enum SnapshotPhase {
        PRE_QUARTER_CLOSE, POST_QUARTER_CLOSE,
        PRE_YEAR_CLOSE,
        POST_YEAR_CLOSE,
        INTERIM_PUBLISHED,
        AUDITED_FINAL
    }

    public enum StatementKind {
        BALANCE_SHEET,
        INCOME_STATEMENT,
        CASH_FLOW_SUMMARY,
        TRIAL_BALANCE,
        PRUDENTIAL_RETURN
    }

    public record PeerReconciliationView(
            UUID id,
            UUID runId,
            UUID periodId,
            LocalDate asOfDate,
            String peerRef,
            String statementDigest,
            long internalClearingBalancePiastres,
            long peerClearingBalancePiastres,
            long variancePiastres,
            String status) {}

    public record CloseAdjustmentView(
            UUID id,
            UUID runId,
            String adjustmentRef,
            UUID periodId,
            String adjustmentKind,
            String rule,
            Book book,
            String reasonDigest,
            UUID makerActorId,
            UUID checkerActorId,
            String status,
            UUID journalId,
            long version) {}

    public record ReportingSnapshotView(
            UUID id,
            UUID runId,
            UUID periodId,
            LocalDate asOfDate,
            Instant cutoff,
            SnapshotPhase phase,
            int versionNo,
            String tbConvDigest,
            String tbIslDigest,
            String reciprocalDigest,
            String snapshotDigest,
            UUID priorSnapshotId,
            boolean published,
            Instant publishedAt,
            boolean simulationBanner) {}

    public record StatementVersionView(
            UUID id,
            UUID runId,
            UUID snapshotId,
            StatementKind statementKind,
            String bookLabel,
            long totalAssetsPiastres,
            long totalLiabilitiesPiastres,
            long totalEquityPiastres,
            long totalIncomePiastres,
            long totalExpensePiastres,
            long netIncomePiastres,
            long eliminatedReciprocalPiastres,
            String statementDigest,
            String contentJson) {}

    public record ReportSourceRow(
            UUID id,
            UUID statementId,
            UUID snapshotId,
            String bookLabel,
            String glCode,
            String sourceKind,
            UUID journalId,
            Integer lineSeq,
            long debitAmountPiastres,
            long creditAmountPiastres,
            long netBalancePiastres,
            boolean eliminated) {}

    public record CloseCycleJobView(
            UUID id,
            UUID runId,
            UUID periodId,
            UUID retainedBranch,
            String cycleKind,
            String state,
            Instant cutoff,
            UUID preCloseSnapshotId,
            UUID convCloseJournalId,
            UUID islCloseJournalId,
            UUID postCloseSnapshotId,
            long version) {}

    public record SupervisoryInspectionView(
            UUID id,
            UUID runId,
            UUID snapshotId,
            UUID inspectorActorId,
            String inspectorRole,
            String outcome,
            String recomputedDigest,
            String findingsJson,
            Instant inspectedAt) {}

    public record SnapshotBundle(
            ReportingSnapshotView snapshot,
            List<StatementVersionView> statements) {}
}
