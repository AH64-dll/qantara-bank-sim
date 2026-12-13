package bank.accounting;

import bank.contracts.Entry;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

public record AccountEntry(
    UUID journalId,
    int seq,
    int accountSeq,
    String glCode,
    Book book,
    Side side,
    long amount,
    LocalDate businessDate,
    LocalDate valueDate,
    Instant postedAt,
    String effect,
    String sourceRef
) {
    public Entry toContractEntry() {
        return new Entry(
            journalId + ":" + seq,
            journalId.toString(),
            MoneyMath.toContractMoney(amount),
            side.name(),
            businessDate.toString()
        );
    }
}
