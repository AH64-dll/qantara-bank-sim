package bank.accounting;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

public record PostingResult(
    UUID journalId,
    String effect,
    UUID periodId,
    LocalDate businessDate,
    Instant postedAt,
    String payloadDigest,
    boolean idempotentReplay,
    List<PostedLine> lines
) {
    public record PostedLine(
        int seq,
        UUID glId,
        String glCode,
        Book book,
        UUID branchId,
        UUID accountId,
        UUID cashUnitId,
        Side side,
        long amount,
        Integer accountSeq
    ) {}
}
