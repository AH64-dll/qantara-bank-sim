package bank.accounts;

import java.time.Instant;
import java.util.UUID;

/** Append-only products.review record capturing independent RISK/FINANCE/SHARIA/APPROVAL decisions. */
public record TemplateReviewRecord(
        UUID runId,
        UUID id,
        UUID templateId,
        ReviewFunction functionCode,
        UUID reviewerPersonId,
        ReviewDecision decision,
        Instant expires,
        Instant createdAt,
        UUID actorId,
        UUID correlationId) {

    public boolean isExpiredAt(Instant asOf) {
        return expires != null && !asOf.isBefore(expires);
    }
}
