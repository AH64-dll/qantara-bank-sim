package bank.products.common;

import bank.accounting.Book;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/**
 * Immutable domain models for P2 product contracts, Murabaha assets, schedules,
 * EG04 credit reports/exposure, and SV02 collections/write-offs.
 */
public final class ProductModels {

    private ProductModels() {}

    public record ProductContext(
            UUID runId,
            UUID actorId,
            UUID correlationId,
            String policy,
            Instant asOf) {
        public ProductContext {
            if (runId == null || actorId == null || correlationId == null || asOf == null) {
                throw new IllegalArgumentException("runId, actorId, correlationId and asOf are required");
            }
            if (policy == null || policy.isBlank()) {
                policy = "ORG-1";
            }
        }
    }

    public record ContractView(
            UUID id,
            UUID runId,
            String contractRef,
            UUID templateId,
            UUID accountId,
            Book book,
            UUID branchId,
            String productCode,
            UUID obligorPersonId,
            UUID obligorCompanyId,
            long principalPiastres,
            long limitPiastres,
            BigDecimal rate,
            String basis,
            LocalDate starts,
            LocalDate ends,
            String state,
            String termsDigest,
            long accruedIncomePiastres,
            long deferredProfitPiastres,
            long allowanceBalancePiastres,
            long writtenOffPrincipalPiastres,
            int daysPastDue,
            boolean isInsiderException,
            long reservedLimitPiastres,
            UUID createdByActorId,
            long version) {}

    public record AssetView(
            UUID id,
            UUID runId,
            String tag,
            Book book,
            UUID branchId,
            long costPiastres,
            long eligibleValuePiastres,
            String status,
            String supplierRef,
            UUID acquisitionJournalId,
            long version) {}

    public record InstallmentView(
            UUID id,
            UUID contractId,
            int seq,
            LocalDate dueDate,
            long principalPiastres,
            long incomePiastres,
            long paidPrincipalPiastres,
            long paidIncomePiastres,
            String status) {
        public long remainingPrincipal() {
            return principalPiastres - paidPrincipalPiastres;
        }

        public long remainingIncome() {
            return incomePiastres - paidIncomePiastres;
        }

        public long totalRemaining() {
            return remainingPrincipal() + remainingIncome();
        }
    }

    public record AccrualResult(
            UUID contractId,
            LocalDate accrualDate,
            String kind,
            long amountPiastres,
            UUID journalId,
            boolean idempotentReplay) {}

    public record CollectionResult(
            UUID contractId,
            long totalCollectedPiastres,
            long appliedToIncomePiastres,
            long appliedToPrincipalPiastres,
            long remainingPrincipalPiastres,
            long remainingAccruedIncomePiastres,
            UUID journalId,
            boolean idempotentReplay) {}

    public record RevolvingStatementView(
            UUID id,
            UUID contractId,
            LocalDate statementDate,
            LocalDate dueDate,
            long openingPrincipalPiastres,
            long capturesTotalPiastres,
            long paymentsTotalPiastres,
            long closingPrincipalPiastres,
            long minimumDuePiastres,
            String status) {}

    public record WriteOffView(
            UUID id,
            UUID contractId,
            long principalWrittenOffPiastres,
            long deferredProfitReversedPiastres,
            long allowanceUsedPiastres,
            UUID journalId,
            UUID caseId,
            UUID approverPersonId,
            long recoveredTotalPiastres) {}

    public record RevolvingHoldView(
            UUID id,
            UUID contractId,
            String holdRef,
            long amountPiastres,
            long capturedPiastres,
            String status,
            Instant expiresAt) {}

    public record TermBreakQuoteView(
            UUID id,
            UUID contractId,
            String quoteRef,
            long principalPiastres,
            long accruedSnapshotPiastres,
            long quotedInterestPayoutPiastres,
            long forfeitedInterestPiastres,
            Instant expiresAt,
            String status,
            UUID approverPersonId) {}
}
