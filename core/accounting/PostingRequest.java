package bank.accounting;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

public record PostingRequest(
    UUID run,
    String effect,
    JournalKind kind,
    String rule,
    UUID periodId,
    UUID revisionId,
    UUID originalJournalId,
    LocalDate valueDate,
    Instant postedAt,
    String sourceRef,
    String currency,
    UUID actor,
    UUID correlation,
    List<PostingLine> lines
) {
    public PostingRequest {
        Objects.requireNonNull(run, "run");
        if (effect == null || effect.isBlank()) {
            throw new AccountingException(AccountingException.ErrorCode.INVALID_REQUEST, "effect is required");
        }
        Objects.requireNonNull(kind, "kind");
        if (rule == null || rule.isBlank()) {
            throw new AccountingException(AccountingException.ErrorCode.INVALID_REQUEST, "rule is required");
        }
        Objects.requireNonNull(periodId, "periodId");
        Objects.requireNonNull(valueDate, "valueDate");
        Objects.requireNonNull(postedAt, "postedAt");
        if (sourceRef == null || sourceRef.isBlank()) {
            throw new AccountingException(AccountingException.ErrorCode.INVALID_REQUEST, "sourceRef is required");
        }
        MoneyMath.requireEgp(currency);
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(correlation, "correlation");
        lines = lines == null ? List.of() : List.copyOf(lines);
        if (kind == JournalKind.REVERSAL && originalJournalId == null) {
            throw new AccountingException(AccountingException.ErrorCode.INVALID_REQUEST, "REVERSAL requires originalJournalId");
        }
    }

    public static PostingRequest ordinary(
        UUID run,
        String effect,
        String rule,
        UUID periodId,
        LocalDate valueDate,
        Instant postedAt,
        String sourceRef,
        UUID actor,
        UUID correlation,
        List<PostingLine> lines
    ) {
        return new PostingRequest(
            run, effect, JournalKind.ORDINARY, rule, periodId,
            null, null, valueDate, postedAt, sourceRef,
            MoneyMath.CURRENCY_EGP, actor, correlation, lines
        );
    }

    /**
     * Canonical economic payload digest used for deterministic idempotent effect verification.
     * Excludes volatile transport metadata (postedAt, correlation).
     */
    public String canonicalDigest() {
        StringBuilder sb = new StringBuilder(512);
        sb.append("v1|")
            .append(run).append('|')
            .append(effect).append('|')
            .append(kind.name()).append('|')
            .append(rule).append('|')
            .append(periodId).append('|')
            .append(revisionId == null ? "" : revisionId).append('|')
            .append(originalJournalId == null ? "" : originalJournalId).append('|')
            .append(valueDate).append('|')
            .append(sourceRef).append('|')
            .append(currency);
        for (int i = 0; i < lines.size(); i++) {
            PostingLine line = lines.get(i);
            sb.append("\nL").append(i + 1).append('|')
                .append(line.glCode()).append('|')
                .append(line.book().name()).append('|')
                .append(line.branchId()).append('|')
                .append(line.servicingBranchId() == null ? "" : line.servicingBranchId()).append('|')
                .append(line.accountId() == null ? "" : line.accountId()).append('|')
                .append(line.cashUnitId() == null ? "" : line.cashUnitId()).append('|')
                .append(line.side().name()).append('|')
                .append(line.amount());
            List<LineDetailRef> sortedDetails = line.details().stream()
                .sorted(Comparator.comparing(LineDetailRef::role)
                    .thenComparing(d -> d.targetKind().name())
                    .thenComparing(d -> d.targetId().toString()))
                .toList();
            for (LineDetailRef d : sortedDetails) {
                sb.append(";D:").append(d.role())
                    .append('=').append(d.targetKind().name())
                    .append(':').append(d.targetId());
            }
        }
        return MoneyMath.sha256Hex(sb.toString());
    }
}
