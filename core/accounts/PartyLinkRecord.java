package bank.accounts;

import java.time.Instant;
import java.util.UUID;

/** Persisted accounts.party_link record binding one person or company to an account in a specific capacity. */
public record PartyLinkRecord(
        UUID runId,
        UUID id,
        UUID accountId,
        UUID personId,
        UUID companyId,
        PartyCapacity capacity,
        Instant effective,
        Instant until,
        long version,
        Instant createdAt,
        Instant updatedAt,
        UUID actorId,
        UUID correlationId) {

    public boolean isActiveAt(Instant at) {
        return !at.isBefore(effective) && (until == null || at.isBefore(until));
    }
}
