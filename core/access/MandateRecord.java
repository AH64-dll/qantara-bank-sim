package bank.access;

import java.time.Instant;
import java.util.UUID;

/** Persisted organization.mandate row. */
public record MandateRecord(
        UUID runId,
        UUID id,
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
        Instant revoked,
        UUID verifiedByPersonId,
        long version) {}
