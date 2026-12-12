package com.assylias.jbloomberg.api;

import org.jspecify.annotations.Nullable;

import java.util.Currency;
import java.util.Locale;
import java.util.OptionalInt;

/**
 * A currency code as Bloomberg writes it, minor units included. Currency fields read as this type, and
 * {@link History#currency(Ccy)} takes it.
 * <p>
 * Bloomberg quotes some markets in a minor unit, and marks it with a lower-case last letter: {@code GBp} for pence
 * (London), {@code ZAr} for South African cents, {@code ILs} for agorot, {@code KWd} for fils, {@code BWp} for thebe.
 * A price of 245 in {@code GBp} is £2.45. Bloomberg also uses codes outside ISO 4217, such as {@code CNH} for the
 * offshore yuan. {@link java.util.Currency} can hold neither, which is why the library uses this type.
 * <p>
 * An instance is immutable. Two instances are equal when their codes are, so {@code GBp} and {@code GBP} differ.
 */
public final class Ccy {

    private final String code;

    private Ccy(String code) {
        this.code = code;
    }

    /**
     * Returns the currency of the given code.
     *
     * @param code three ASCII letters, the first two upper case, as Bloomberg writes it: {@code USD}, {@code GBp},
     *             {@code CNH}
     * @return the currency
     * @throws IllegalArgumentException if the code is not three letters with the first two upper case
     */
    public static Ccy of(String code) {
        if (code.length() != 3 || !upper(code.charAt(0)) || !upper(code.charAt(1))
                || !(upper(code.charAt(2)) || lower(code.charAt(2)))) {
            throw new IllegalArgumentException("Not a currency code: '" + code
                    + "' (three letters, the first two upper case, e.g. USD or GBp)");
        }
        return new Ccy(code);
    }

    private static boolean upper(char c) {
        return c >= 'A' && c <= 'Z';
    }

    private static boolean lower(char c) {
        return c >= 'a' && c <= 'z';
    }

    /**
     * Returns the code as Bloomberg writes it.
     *
     * @return the code, e.g. {@code GBp} or {@code USD}
     */
    public String code() {
        return code;
    }

    /**
     * Returns whether the code is that of a minor unit, which Bloomberg marks with a lower-case last letter.
     *
     * @return true for {@code GBp}, false for {@code GBP}
     */
    public boolean isMinorUnit() {
        // Desktop API, blpapi 3.26.10.1, November 2026: every minor-unit code in CRNCY (GBp, ZAr, ILs, KWd, BWp) has a
        // lower-case last letter and every major-unit code is upper case. Re-checked by ReferenceDataFactsTest.
        return lower(code.charAt(2));
    }

    /**
     * Returns the code of the major unit.
     *
     * @return the code in upper case: {@code GBP} for {@code GBp} and for {@code GBP}
     */
    public String majorCode() {
        return code.toUpperCase(Locale.ROOT);
    }

    /**
     * Returns how many minor units make one unit of {@link #majorCode()}. Use it to convert a price in a minor unit to
     * the major unit: divide the price by this factor. A price whose currency is a major unit, such as {@code GBP},
     * needs no conversion, although its factor is 100 too ({@link #isMinorUnit()} tells the two apart).
     * <p>
     * The factor comes from the ISO 4217 fraction digits that the running JDK knows: 100 for {@code GBp} and for
     * {@code GBP}, 1000 for {@code KWd}, 1 for {@code JPY}.
     *
     * @return the factor; empty when the JDK does not know the major code (for example {@code CNH}, which is not an
     *         ISO 4217 code) or ISO 4217 gives it no minor unit (gold, {@code XAU})
     */
    public OptionalInt minorFactor() {
        // Desktop API, blpapi 3.26.10.1, November 2026: upper-casing each minor-unit code gives an ISO 4217 code the JDK
        // knows, with the fraction digits of its minor unit (KWD 3, the others 2); re-checked by ReferenceDataFactsTest. A
        // history asked for in GBp is 100 times the same history in GBP; re-checked by HistoricalDataFactsTest.
        int digits;
        try {
            digits = Currency.getInstance(majorCode()).getDefaultFractionDigits();
        } catch (IllegalArgumentException e) {
            return OptionalInt.empty();
        }
        if (digits < 0) return OptionalInt.empty();
        int factor = 1;
        for (int i = 0; i < digits; i++) factor *= 10;
        return OptionalInt.of(factor);
    }

    @Override
    public boolean equals(@Nullable Object o) {
        return o instanceof Ccy other && code.equals(other.code);
    }

    @Override
    public int hashCode() {
        return code.hashCode();
    }

    /**
     * Returns the code, as {@link #code()} does.
     *
     * @return the code
     */
    @Override
    public String toString() {
        return code;
    }
}
