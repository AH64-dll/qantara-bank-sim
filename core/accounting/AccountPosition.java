package bank.accounting;

import bank.contracts.Position;
import java.time.Instant;
import java.util.UUID;

public record AccountPosition(
    UUID run,
    UUID accountId,
    Book book,
    String currency,
    long booked,
    long reserved,
    long overdraftLimit,
    long overdraftUtilized,
    UUID facilityId,
    int lastSeq,
    long version,
    Instant updatedAt
) {
    public long unusedOverdraft() {
        return MoneyMath.subtractExact(overdraftLimit, overdraftUtilized, "unusedOverdraft");
    }

    /**
     * Available funds = booked deposits - active outgoing holds + unused overdraft capacity (LEDGER.md).
     */
    public long available() {
        long netDeposit = MoneyMath.subtractExact(booked, reserved, "booked - reserved");
        return MoneyMath.addExact(netDeposit, unusedOverdraft(), "available");
    }

    public Position toContractPosition(Instant asOf) {
        return new Position(
            Long.toString(booked),
            Long.toString(available()),
            Long.toString(reserved),
            currency,
            version,
            asOf.toString()
        );
    }
}
