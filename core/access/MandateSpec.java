package bank.access;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** Input specification for creating a verified corporate signatory mandate. */
public record MandateSpec(
        UUID runId,
        UUID mandateId,
        UUID companyId,
        UUID personId,
        UUID accountId,
        Book book,
        String action,
        String policy,
        long minAmountPiastres,
        long ceilingPiastres,
        int quorum,
        Long dailyCapPiastres,
        Instant effective,
        Instant until,
        UUID verifiedByPersonId,
        UUID correlationId) {

    public MandateSpec {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(mandateId, "mandateId");
        Objects.requireNonNull(companyId, "companyId");
        Objects.requireNonNull(personId, "personId");
        Objects.requireNonNull(accountId, "accountId");
        Objects.requireNonNull(book, "book");
        Objects.requireNonNull(action, "action");
        Objects.requireNonNull(policy, "policy");
        Objects.requireNonNull(effective, "effective");
        Objects.requireNonNull(verifiedByPersonId, "verifiedByPersonId");
        Objects.requireNonNull(correlationId, "correlationId");
        if (minAmountPiastres <= 0 || ceilingPiastres < minAmountPiastres) {
            throw new IllegalArgumentException("Invalid amount bounds for mandate");
        }
        if (quorum <= 0) {
            throw new IllegalArgumentException("quorum must be positive");
        }
        if (dailyCapPiastres != null && dailyCapPiastres <= 0) {
            throw new IllegalArgumentException("dailyCapPiastres must be positive when present");
        }
    }
}
