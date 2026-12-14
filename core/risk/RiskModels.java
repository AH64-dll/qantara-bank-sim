package bank.risk;

import bank.accounting.Book;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;

public final class RiskModels {

    private RiskModels() {}

    public record RiskContext(
            UUID runId,
            UUID actorId,
            UUID correlationId,
            String policy,
            Instant asOf) {
        public RiskContext {
            if (runId == null || actorId == null || correlationId == null || asOf == null) {
                throw new IllegalArgumentException("runId, actorId, correlationId and asOf are required");
            }
            if (policy == null || policy.isBlank()) {
                policy = "ORG-1";
            }
        }
    }

    public enum CommitteeType {
        AUDIT,
        RISK,
        NOMINATION_REMUNERATION,
        COMPLIANCE_ETHICS
    }

    public enum LimitKind {
        MIN_LCR_BPS,
        MIN_NSFR_BPS,
        MAX_MATURITY_GAP_PIASTRES,
        MIN_CAPITAL_RATIO_BPS,
        CONCENTRATION_CAP_BPS,
        LIQUIDITY_BUFFER_FLOOR,
        INSOLVENCY_EQUITY_FLOOR
    }

    public record BoardLimitView(
            UUID id,
            UUID runId,
            String policyVersion,
            String limitCode,
            String bookLabel,
            LimitKind limitKind,
            long thresholdValue,
            String unit,
            LocalDate effectiveDate,
            LocalDate supersededDate,
            UUID boardMeetingId,
            UUID approvedByPersonId,
            String status,
            long version) {}

    public record CommitteeCharterView(
            UUID id,
            UUID runId,
            UUID committeeId,
            CommitteeType committeeType,
            int maxTermYears,
            int minNonExecutive,
            UUID approvedMeetingId) {}

    public record ExternalAuditorView(
            UUID id,
            UUID runId,
            UUID personId,
            UUID bankCompanyId,
            UUID committeeId,
            String firmRef,
            LocalDate appointedDate,
            LocalDate termUntil,
            String status) {}

    public record RiskSnapshotView(
            UUID id,
            UUID runId,
            LocalDate asOfDate,
            String bookLabel,
            UUID periodId,
            long liquidAssetsPiastres,
            long netCashOutflows30dPiastres,
            long lcrBps,
            long availableStableFundingPiastres,
            long requiredStableFundingPiastres,
            long nsfrBps,
            long maturityGap30dPiastres,
            long totalAssetsPiastres,
            long totalLiabilitiesPiastres,
            long totalEquityPiastres,
            long capitalRatioBps,
            String liquidityStatus,
            String solvencyStatus,
            String overallStatus,
            String policyVersion,
            String reportDigest) {}

    public record RecoveryEscalationView(
            UUID id,
            UUID runId,
            String escalationRef,
            UUID caseId,
            UUID snapshotId,
            String triggerKind,
            String severity,
            Instant boardNotifiedAt,
            Instant supervisorNotifiedAt,
            UUID supervisorActorId,
            boolean executiveSuppressionBlocked,
            String resolutionStatus,
            String recoveryPlanDigest,
            UUID retestSnapshotId,
            UUID retestAuditorActorId,
            Boolean retestPassed,
            Instant closedAt,
            long version) {}

    public record RecoveryActionView(
            UUID id,
            UUID runId,
            UUID escalationId,
            int seq,
            String actionKind,
            long amountPiastres,
            UUID journalId,
            String notesEn,
            String notesAr,
            Instant executedAt) {}

    public record GovernanceComplianceReport(
            UUID runId,
            LocalDate asOfDate,
            int boardCommitteeCount,
            int auditNonExecutiveDirectorCount,
            Set<UUID> externalAuditorPersonIds,
            boolean allTermsWithinThreeYears,
            boolean compliant) {}
}
