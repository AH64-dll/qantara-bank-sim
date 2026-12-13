package bank.accounting;

import java.time.Instant;
import java.util.UUID;

public record HoldRecord(
    UUID id,
    UUID run,
    UUID accountId,
    UUID instructionId,
    long original,
    long captured,
    long released,
    Instant expires,
    HoldState state,
    long version,
    Instant updatedAt
) {
    public long remaining() {
        return MoneyMath.subtractExact(original, MoneyMath.addExact(captured, released, "consumed"), "remaining");
    }

    public record CaptureResult(
        HoldRecord hold,
        PostingResult posting
    ) {}
}
