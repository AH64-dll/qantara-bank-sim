package bank.accounting;

import java.util.UUID;

public record ReciprocalPairRecord(
    UUID id,
    UUID run,
    UUID instructionId,
    Book sourceBook,
    Book destinationBook,
    long amount,
    ReciprocalPairState state,
    UUID originalPairId,
    long version
) {}
