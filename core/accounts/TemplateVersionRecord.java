package bank.accounts;

import bank.accounting.Book;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/** Persisted products.template_version record. */
public record TemplateVersionRecord(
        UUID runId,
        UUID id,
        String code,
        int revision,
        Book book,
        TemplateTerms terms,
        String rawTermsJson,
        String rule,
        LocalDate validFrom,
        LocalDate validTo,
        TemplateStatus status,
        long version,
        Instant createdAt,
        Instant updatedAt,
        UUID actorId,
        UUID correlationId) {

    public boolean isValidOn(LocalDate date) {
        if (date.isBefore(validFrom)) {
            return false;
        }
        return validTo == null || !date.isAfter(validTo);
    }
}
