package bank.access;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Transaction-participating signatory approval request intended for D1 payment/payroll flows and F3 verification.
 */
public record ApprovalCommand(
        UUID runId,
        UUID actorId,
        UUID instructionId,
        UUID revisionId,
        int revisionNo,
        int expectedCurrentRevisionNo,
        UUID makerPersonId,
        UUID companyId,
        UUID accountId,
        Book book,
        String action,
        String purpose,
        String policy,
        long amountPiastres,
        ApprovalDecision decision,
        Instant decidedAt,
        Instant dailyWindowStart,
        UUID correlationId) {

    public ApprovalCommand {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(instructionId, "instructionId");
        Objects.requireNonNull(revisionId, "revisionId");
        Objects.requireNonNull(makerPersonId, "makerPersonId");
        Objects.requireNonNull(companyId, "companyId");
        Objects.requireNonNull(accountId, "accountId");
        Objects.requireNonNull(book, "book");
        Objects.requireNonNull(action, "action");
        Objects.requireNonNull(purpose, "purpose");
        Objects.requireNonNull(policy, "policy");
        Objects.requireNonNull(decision, "decision");
        Objects.requireNonNull(decidedAt, "decidedAt");
        Objects.requireNonNull(dailyWindowStart, "dailyWindowStart");
        Objects.requireNonNull(correlationId, "correlationId");
        if (revisionNo <= 0 || expectedCurrentRevisionNo <= 0) {
            throw new IllegalArgumentException("revision numbers must be positive");
        }
        if (amountPiastres <= 0) {
            throw new IllegalArgumentException("amountPiastres must be positive");
        }
    }
}
