package bank.payments.day;

import bank.accounting.Book;
import bank.contracts.Money;
import bank.contracts.PayrollItem;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Public D1 payment domain enums, request DTOs (using account references) and views/results
 * (using internal UUIDs for instruction identifiers) designed for D1 verification and D2 wiring.
 */
public final class PaymentModels {

    private PaymentModels() {}

    public enum InstructionKind {
        OPENING_CASH,
        CASH_DEPOSIT,
        CASH_WITHDRAWAL,
        PAYROLL,
        TRANSFER,
        REVERSAL,
        HOLD
    }

    public enum InstructionState {
        DRAFT,
        PENDING_APPROVAL,
        APPROVED,
        POSTED,
        PARTIAL,
        REJECTED,
        CANCELLED,
        RECONCILIATION_PENDING,
        SETTLED,
        FAILED
    }

    public enum CashUnitKind {
        VAULT("1010"),
        TILL("1020"),
        ATM("1030");

        private final String glCode;

        CashUnitKind(String glCode) {
            this.glCode = glCode;
        }

        public String glCode() {
            return glCode;
        }
    }

    public enum CashUnitState {
        OPEN,
        CLOSED,
        SUSPENDED
    }

    public record OpenCashUnitRequest(
            UUID branchId,
            CashUnitKind kind,
            String code,
            Book book,
            UUID custodianActorId) {
        public OpenCashUnitRequest {
            Objects.requireNonNull(branchId, "branchId");
            Objects.requireNonNull(kind, "kind");
            if (code == null || code.isBlank()) {
                throw new IllegalArgumentException("code is required");
            }
            Objects.requireNonNull(book, "book");
        }
    }

    public record CashUnitView(
            UUID id,
            UUID branchId,
            CashUnitKind kind,
            String code,
            Book book,
            UUID custodianActorId,
            CashUnitState state,
            long balancePiastres,
            long version) {}

    public record OpeningCashRequest(
            String clientInstructionId,
            UUID cashUnitId,
            Money amount,
            String allocationKey) {
        public OpeningCashRequest {
            if (clientInstructionId == null || clientInstructionId.isBlank()) {
                throw new IllegalArgumentException("clientInstructionId is required");
            }
            Objects.requireNonNull(cashUnitId, "cashUnitId");
            Objects.requireNonNull(amount, "amount");
            if (allocationKey == null || allocationKey.isBlank()) {
                throw new IllegalArgumentException("allocationKey is required");
            }
        }
    }

    public record CashDepositRequest(
            String clientInstructionId,
            UUID cashUnitId,
            String accountReference,
            Money amount) {
        public CashDepositRequest {
            if (clientInstructionId == null || clientInstructionId.isBlank()) {
                throw new IllegalArgumentException("clientInstructionId is required");
            }
            Objects.requireNonNull(cashUnitId, "cashUnitId");
            if (accountReference == null || accountReference.isBlank()) {
                throw new IllegalArgumentException("accountReference is required");
            }
            Objects.requireNonNull(amount, "amount");
        }
    }

    public record CashWithdrawalRequest(
            String clientInstructionId,
            UUID cashUnitId,
            String accountReference,
            Money amount) {
        public CashWithdrawalRequest {
            if (clientInstructionId == null || clientInstructionId.isBlank()) {
                throw new IllegalArgumentException("clientInstructionId is required");
            }
            Objects.requireNonNull(cashUnitId, "cashUnitId");
            if (accountReference == null || accountReference.isBlank()) {
                throw new IllegalArgumentException("accountReference is required");
            }
            Objects.requireNonNull(amount, "amount");
        }
    }

    public record CashOperationResult(
            UUID instructionId,
            int revision,
            InstructionState state,
            UUID journalId,
            UUID cashUnitId,
            long cashUnitBalancePiastres,
            String accountReference,
            Long accountBookedPiastres,
            boolean posted) {}

    public record CashCountRequest(
            UUID cashUnitId,
            LocalDate businessDate,
            int attempt,
            long countedPiastres) {
        public CashCountRequest {
            Objects.requireNonNull(cashUnitId, "cashUnitId");
            Objects.requireNonNull(businessDate, "businessDate");
            if (attempt <= 0) {
                throw new IllegalArgumentException("attempt must be positive");
            }
            if (countedPiastres < 0L) {
                throw new IllegalArgumentException("countedPiastres must be non-negative");
            }
        }
    }

    public record CashCountReviewRequest(
            UUID cashCountId,
            String note) {
        public CashCountReviewRequest {
            Objects.requireNonNull(cashCountId, "cashCountId");
        }
    }

    public record CashCountView(
            UUID id,
            UUID cashUnitId,
            LocalDate businessDate,
            int attempt,
            long expectedPiastres,
            long countedPiastres,
            long variancePiastres,
            UUID counterPersonId,
            UUID reviewerPersonId,
            UUID discrepancyCaseId,
            String status,
            long version) {}

    public record EditPayrollRequest(
            UUID instructionId,
            int expectedRevision,
            List<PayrollItem> items,
            String reason) {
        public EditPayrollRequest {
            Objects.requireNonNull(instructionId, "instructionId");
            if (expectedRevision <= 0) {
                throw new IllegalArgumentException("expectedRevision must be positive");
            }
            items = items == null ? List.of() : List.copyOf(items);
        }
    }

    public record TransferResult(
            UUID instructionId,
            int revision,
            InstructionState state,
            boolean posted,
            UUID journalId,
            UUID reciprocalPairId,
            boolean crossBook) {}

    public record ReversalResult(
            UUID instructionId,
            UUID originalInstructionId,
            UUID originalJournalId,
            int revision,
            InstructionState state,
            boolean posted) {}

    public record CancelInstructionRequest(
            UUID instructionId,
            int expectedRevision,
            String reason) {
        public CancelInstructionRequest {
            Objects.requireNonNull(instructionId, "instructionId");
            if (expectedRevision <= 0) {
                throw new IllegalArgumentException("expectedRevision must be positive");
            }
            if (reason == null || reason.isBlank()) {
                throw new IllegalArgumentException("reason is required");
            }
        }
    }

    public record PlaceHoldRequest(
            String clientInstructionId,
            String accountReference,
            Money amount,
            Instant expiresAt) {
        public PlaceHoldRequest {
            if (clientInstructionId == null || clientInstructionId.isBlank()) {
                throw new IllegalArgumentException("clientInstructionId is required");
            }
            if (accountReference == null || accountReference.isBlank()) {
                throw new IllegalArgumentException("accountReference is required");
            }
            Objects.requireNonNull(amount, "amount");
            Objects.requireNonNull(expiresAt, "expiresAt");
        }
    }

    public record CaptureHoldRequest(
            UUID instructionId,
            UUID holdId,
            String creditAccountReference,
            Money captureAmount,
            boolean releaseRemainder,
            String captureId) {
        public CaptureHoldRequest(
                UUID instructionId,
                UUID holdId,
                String creditAccountReference,
                Money captureAmount,
                boolean releaseRemainder) {
            this(instructionId, holdId, creditAccountReference, captureAmount, releaseRemainder, null);
        }

        public CaptureHoldRequest {
            Objects.requireNonNull(instructionId, "instructionId");
            Objects.requireNonNull(holdId, "holdId");
            if (creditAccountReference == null || creditAccountReference.isBlank()) {
                throw new IllegalArgumentException("creditAccountReference is required");
            }
            Objects.requireNonNull(captureAmount, "captureAmount");
            if (captureId != null && captureId.isBlank()) {
                throw new IllegalArgumentException("captureId must not be blank when provided");
            }
        }
    }

    public record ReleaseHoldRequest(
            UUID instructionId,
            UUID holdId,
            Money releaseAmount) {
        public ReleaseHoldRequest {
            Objects.requireNonNull(instructionId, "instructionId");
            Objects.requireNonNull(holdId, "holdId");
            Objects.requireNonNull(releaseAmount, "releaseAmount");
        }
    }

    public record HoldOperationResult(
            UUID instructionId,
            UUID holdId,
            String accountReference,
            long originalPiastres,
            long capturedPiastres,
            long releasedPiastres,
            long remainingPiastres,
            String holdState,
            Instant expiresAt) {}

    public record HoldCaptureResult(
            UUID instructionId,
            UUID holdId,
            UUID journalId,
            UUID reciprocalPairId,
            long capturedPiastres,
            long remainingPiastres,
            String holdState,
            InstructionState instructionState,
            String captureId) {
        public HoldCaptureResult(
                UUID instructionId,
                UUID holdId,
                UUID journalId,
                UUID reciprocalPairId,
                long capturedPiastres,
                long remainingPiastres,
                String holdState,
                InstructionState instructionState) {
            this(instructionId, holdId, journalId, reciprocalPairId,
                    capturedPiastres, remainingPiastres, holdState, instructionState, null);
        }
    }

    public record PayrollItemView(
            UUID id,
            String itemKey,
            String destinationAccountReference,
            long amountPiastres,
            String state,
            String effect,
            UUID journalId,
            String failureCode) {}

    public record TransitionView(
            int seq,
            int revision,
            InstructionState previous,
            InstructionState next,
            String reason,
            Instant at,
            UUID actorId) {}

    public record InstructionDetail(
            UUID instructionId,
            InstructionKind kind,
            String clientInstructionId,
            InstructionState state,
            int currentRevision,
            long version,
            UUID parentInstructionId,
            UUID makerActorId,
            String sourceAccountReference,
            String targetAccountReference,
            UUID cashUnitId,
            long totalPiastres,
            String currency,
            String policy,
            UUID postedJournalId,
            List<String> allowedActions,
            List<String> references,
            List<PayrollItemView> payrollItems,
            List<TransitionView> transitions) {}

    public record OutboxEventView(
            UUID eventId,
            UUID aggregateId,
            String kind,
            long aggregateVersion,
            String payloadJson,
            Instant occurredAt,
            Instant publishedAt) {}
}
