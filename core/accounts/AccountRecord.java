package bank.accounts;

import bank.accounting.Book;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/** Persisted accounts.account master record matching the D1 Payments contract. */
public record AccountRecord(
        UUID runId,
        UUID id,
        String reference,
        UUID branchId,
        Book book,
        String currency,
        UUID templateId,
        AccountStatus status,
        LocalDate opened,
        LocalDate closed,
        long version,
        Instant createdAt,
        Instant updatedAt,
        UUID actorId,
        UUID correlationId) {

    public boolean isUsable() {
        return status == AccountStatus.ACTIVE;
    }
}
