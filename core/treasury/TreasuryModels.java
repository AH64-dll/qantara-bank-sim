package bank.treasury;

import bank.accounting.Book;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

public final class TreasuryModels {

    private TreasuryModels() {}

    public static final long EGYPT_SYNTHETIC_MIN_PAID_UP_CAPITAL_PIASTRES = 500_000_000_000L; // 5B EGP synthetic target

    public record TreasuryContext(
            UUID runId,
            UUID actorId,
            UUID correlationId,
            String policy,
            Instant asOf) {
        public TreasuryContext {
            if (runId == null || actorId == null || correlationId == null || asOf == null) {
                throw new IllegalArgumentException("runId, actorId, correlationId and asOf are required");
            }
            if (policy == null || policy.isBlank()) {
                policy = "ORG-1";
            }
        }
    }

    public enum CollateralKind {
        GOVERNMENT_SECURITY,
        CORPORATE_BOND,
        INTERBANK_PLACEMENT,
        REAL_ESTATE,
        SUKUK,
        CASH_MARGIN
    }

    public enum FundingKind {
        INTERBANK_BORROWING,
        SECURED_BORROWING,
        SUBORDINATED_DEBT
    }

    public enum PlacementKind {
        INTERBANK_PLACEMENT,
        GOV_SECURITY,
        INVESTMENT_SECURITY,
        SUKUK_HOLDING
    }

    public record CapitalContributionView(
            UUID id,
            UUID runId,
            UUID companyId,
            UUID branchId,
            Book book,
            String equityGl,
            long amountPiastres,
            String contributionRef,
            LocalDate valueDate,
            UUID journalId,
            UUID evidenceId) {}

    public record CollateralAssetView(
            UUID id,
            UUID runId,
            String assetRef,
            Book book,
            UUID branchId,
            CollateralKind kind,
            long faceValuePiastres,
            long eligibleValuePiastres,
            int haircutBps,
            LocalDate maturityDate,
            String status,
            UUID evidenceId,
            long version) {}

    public record TreasuryFundingView(
            UUID id,
            UUID runId,
            String fundingRef,
            Book book,
            UUID branchId,
            FundingKind kind,
            String glCode,
            String counterpartyRef,
            long principalPiastres,
            long accruedCostPiastres,
            BigDecimal annualRate,
            LocalDate valueDate,
            LocalDate maturityDate,
            String status,
            UUID journalId,
            UUID repaymentJournalId,
            long version) {}

    public record CollateralPledgeView(
            UUID id,
            UUID runId,
            String pledgeRef,
            UUID contractId,
            UUID fundingId,
            UUID assetId,
            UUID productAssetId,
            long eligibleValuePiastres,
            Instant pledgedAt,
            Instant releasedAt,
            UUID releaseJournalId,
            String status,
            long version) {}

    public record TreasuryPlacementView(
            UUID id,
            UUID runId,
            String placementRef,
            Book book,
            UUID branchId,
            PlacementKind kind,
            String glCode,
            String counterpartyRef,
            long principalPiastres,
            long faceValuePiastres,
            long accruedYieldPiastres,
            BigDecimal annualRate,
            LocalDate valueDate,
            LocalDate maturityDate,
            String status,
            UUID journalId,
            UUID redemptionJournalId,
            long version) {}

    public record MaturityLadderBucket(
            Book bookOrNullForConsolidated,
            String bookLabel,
            String bucketCode,
            long assetInflowsPiastres,
            long liabilityOutflowsPiastres,
            long netGapPiastres,
            long cumulativeGapPiastres) {}

    public record TreasuryMaturityLadder(
            UUID runId,
            LocalDate asOfDate,
            List<MaturityLadderBucket> buckets) {}
}
