package bank.accounting;

import java.util.List;
import java.util.UUID;

public record RebuildReport(
    UUID run,
    int accountsChecked,
    int driftedAccounts,
    List<Drift> drifts,
    boolean repaired
) {
    public record Drift(
        UUID accountId,
        long expectedBooked,
        long actualBooked,
        long expectedReserved,
        long actualReserved,
        long expectedOverdraftUtilized,
        long actualOverdraftUtilized,
        int expectedLastSeq,
        int actualLastSeq
    ) {}

    public boolean isClean() {
        return driftedAccounts == 0;
    }
}
