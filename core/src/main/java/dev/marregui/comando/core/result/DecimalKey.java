package dev.marregui.comando.core.result;

import java.math.BigDecimal;

/**
 * What a decimal cell is ordered and counted by: its exact value, so {@code 1.0} equals {@code 1.00}. The values no
 * {@link BigDecimal} holds are ordered as PostgreSQL orders them: {@code -Infinity} first, then every number,
 * {@code Infinity}, {@code NaN}.
 *
 * @param special 0 for a number; else the double that stands for the value, an infinity or NaN
 * @param number  the number without trailing zeros; zero when {@code special} stands for the value
 */
public record DecimalKey(double special, BigDecimal number) implements Comparable<DecimalKey> {

    public static DecimalKey of(final String text) {
        final BigDecimal number;
        try {
            number = new BigDecimal(text);
        } catch (final NumberFormatException _) {
            // NaN, an infinity, or an exponent past an int, which a double rounds to an infinity or zero; + 0.0 makes a
            // negative zero the zero every number has
            return new DecimalKey(Double.parseDouble(text) + 0.0, BigDecimal.ZERO);
        }
        return new DecimalKey(0.0, number.stripTrailingZeros());
    }

    @Override
    public int compareTo(final DecimalKey other) {
        final int c = Double.compare(special, other.special);
        return c != 0 ? c : number.compareTo(other.number);
    }
}
