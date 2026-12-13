package bank.accounting;

import bank.contracts.Money;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.regex.Pattern;

/**
 * Checked integer piastres arithmetic and exact decimal accrual helpers.
 * Rejects fractional piastres, non-EGP currencies and signed 64-bit overflow.
 */
public final class MoneyMath {

    public static final String CURRENCY_EGP = "EGP";
    private static final Pattern SIGNED_INT = Pattern.compile("^-?[0-9]+$");
    private static final Pattern POSITIVE_INT = Pattern.compile("^[1-9][0-9]*$");

    private MoneyMath() {}

    public static void requireEgp(String currency) {
        if (!CURRENCY_EGP.equals(currency)) {
            throw new AccountingException(
                AccountingException.ErrorCode.INVALID_CURRENCY,
                "Only EGP currency is supported; got " + currency
            );
        }
    }

    public static long requirePositive(long piastres, String field) {
        if (piastres <= 0L) {
            throw new AccountingException(
                AccountingException.ErrorCode.INVALID_AMOUNT,
                field + " must be positive integer piastres"
            );
        }
        return piastres;
    }

    public static long requireNonNegative(long piastres, String field) {
        if (piastres < 0L) {
            throw new AccountingException(
                AccountingException.ErrorCode.INVALID_AMOUNT,
                field + " must be non-negative integer piastres"
            );
        }
        return piastres;
    }

    public static long parsePositivePiastres(String value, String field) {
        if (value == null || !POSITIVE_INT.matcher(value).matches()) {
            throw new AccountingException(
                AccountingException.ErrorCode.INVALID_AMOUNT,
                field + " must be a positive integer piastres string"
            );
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException ex) {
            throw new AccountingException(
                AccountingException.ErrorCode.INVALID_AMOUNT,
                field + " overflows signed 64-bit piastres",
                ex
            );
        }
    }

    public static long parseSignedPiastres(String value, String field) {
        if (value == null || !SIGNED_INT.matcher(value).matches()) {
            throw new AccountingException(
                AccountingException.ErrorCode.INVALID_AMOUNT,
                field + " must be an integer piastres string"
            );
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException ex) {
            throw new AccountingException(
                AccountingException.ErrorCode.INVALID_AMOUNT,
                field + " overflows signed 64-bit piastres",
                ex
            );
        }
    }

    public static long fromContractMoney(Money money, String field) {
        if (money == null) {
            throw new AccountingException(AccountingException.ErrorCode.INVALID_AMOUNT, field + " is required");
        }
        requireEgp(money.currency());
        return parsePositivePiastres(money.piastres(), field);
    }

    public static Money toContractMoney(long piastres) {
        return new Money(CURRENCY_EGP, Long.toString(piastres));
    }

    public static long addExact(long a, long b, String context) {
        try {
            return Math.addExact(a, b);
        } catch (ArithmeticException ex) {
            throw new AccountingException(AccountingException.ErrorCode.INVALID_AMOUNT, context + ": piastres overflow", ex);
        }
    }

    public static long subtractExact(long a, long b, String context) {
        try {
            return Math.subtractExact(a, b);
        } catch (ArithmeticException ex) {
            throw new AccountingException(AccountingException.ErrorCode.INVALID_AMOUNT, context + ": piastres overflow", ex);
        }
    }

    /**
     * Exact cumulative simple-interest accrual using HALF_EVEN rounding to integer piastres,
     * minus cumulative piastres already posted (LEDGER.md Period controls).
     */
    public static long cumulativeSimpleAccrualDelta(
        long principalPiastres,
        BigDecimal annualRatePercent,
        int elapsedDays,
        int dayCountBasis,
        long alreadyPostedPiastres
    ) {
        requireNonNegative(principalPiastres, "principalPiastres");
        requireNonNegative(alreadyPostedPiastres, "alreadyPostedPiastres");
        if (annualRatePercent == null || annualRatePercent.signum() < 0) {
            throw new AccountingException(AccountingException.ErrorCode.INVALID_AMOUNT, "annualRatePercent must be non-negative");
        }
        if (elapsedDays < 0 || dayCountBasis <= 0) {
            throw new AccountingException(AccountingException.ErrorCode.INVALID_AMOUNT, "invalid accrual day count parameters");
        }
        BigDecimal numerator = BigDecimal.valueOf(principalPiastres)
            .multiply(annualRatePercent)
            .multiply(BigDecimal.valueOf(elapsedDays));
        BigDecimal denominator = BigDecimal.valueOf(100L).multiply(BigDecimal.valueOf(dayCountBasis));
        BigDecimal entitlement = numerator.divide(denominator, 0, RoundingMode.HALF_EVEN);
        long cumulative = entitlement.longValueExact();
        return subtractExact(cumulative, alreadyPostedPiastres, "accrual delta");
    }

    public static String sha256Hex(String canonicalText) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(canonicalText.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
