package bank.accounting;

import java.math.BigInteger;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

public record TrialBalance(
    UUID run,
    Book book,
    LocalDate throughDate,
    List<Line> lines,
    BigInteger grossDebits,
    BigInteger grossCredits,
    String digest
) {
    public record Line(
        String glCode,
        String glName,
        Side normalSide,
        GlClass glClass,
        BigInteger totalDebits,
        BigInteger totalCredits,
        BigInteger netNormalBalance
    ) {}

    public boolean isBalanced() {
        return grossDebits.equals(grossCredits);
    }

    public Line byCode(String glCode) {
        return lines.stream()
            .filter(l -> l.glCode().equals(glCode))
            .findFirst()
            .orElse(null);
    }
}
