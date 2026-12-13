package bank.accounting;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

public record PeriodRecord(
    UUID id,
    UUID run,
    LocalDate businessDate,
    PeriodState state,
    Instant cutoff,
    Instant sealed,
    long version
) {
    public record RollResult(
        PeriodRecord closingPeriod,
        PeriodRecord nextOpenPeriod
    ) {}

    public record CloseStepRecord(
        UUID id,
        UUID run,
        UUID periodId,
        Book book,
        String step,
        String state,
        String checkpoint,
        String digest,
        long version
    ) {}

    public record CloseReport(
        PeriodRecord sealedPeriod,
        List<CloseStepRecord> steps,
        List<TrialBalance> trialBalances,
        String consolidatedDigest
    ) {}
}
