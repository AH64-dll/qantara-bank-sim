package bank.accounting;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

public record PostingLine(
    String glCode,
    Book book,
    UUID branchId,
    UUID servicingBranchId,
    UUID accountId,
    UUID cashUnitId,
    Side side,
    long amount,
    List<LineDetailRef> details
) {
    public PostingLine {
        if (glCode == null || glCode.isBlank()) {
            throw new AccountingException(AccountingException.ErrorCode.INVALID_REQUEST, "glCode is required");
        }
        Objects.requireNonNull(book, "book");
        Objects.requireNonNull(branchId, "branchId");
        Objects.requireNonNull(side, "side");
        MoneyMath.requirePositive(amount, "line.amount");
        details = details == null ? List.of() : List.copyOf(details);
    }

    public static PostingLine forAccount(
        String glCode,
        Book book,
        UUID branchId,
        UUID accountId,
        Side side,
        long amount,
        LineDetailRef... details
    ) {
        Objects.requireNonNull(accountId, "accountId");
        return new PostingLine(glCode, book, branchId, null, accountId, null, side, amount, List.of(details));
    }

    public static PostingLine forCashUnit(
        String glCode,
        Book book,
        UUID branchId,
        UUID cashUnitId,
        Side side,
        long amount,
        LineDetailRef... details
    ) {
        Objects.requireNonNull(cashUnitId, "cashUnitId");
        return new PostingLine(glCode, book, branchId, null, null, cashUnitId, side, amount, List.of(details));
    }

    public static PostingLine forGl(
        String glCode,
        Book book,
        UUID branchId,
        Side side,
        long amount,
        LineDetailRef... details
    ) {
        return new PostingLine(glCode, book, branchId, null, null, null, side, amount, List.of(details));
    }
}
