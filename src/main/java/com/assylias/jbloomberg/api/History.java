package com.assylias.jbloomberg.api;

import org.jspecify.annotations.Nullable;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalInt;
import java.util.Set;

/**
 * The options of a historical data request: the date range, the periodicity, and how Bloomberg fills and adjusts the
 * values. Start from {@link #between(LocalDate, LocalDate)} and pass the result to
 * {@link BloombergSession#history(String, Field, History)} or one of its overloads.
 * <p>
 * An instance is immutable: every method returns a new instance. A method that refuses a value throws when it is
 * called, not when the request is sent.
 * <p>
 * The dates of the result are the dates Bloomberg reports. A date on which Bloomberg sends no value for any field
 * asked for is not in the result. Bloomberg does that, for example, for a weekend or a holiday under
 * {@link Days#ALL_CALENDAR_DAYS} with {@link Fill#NIL_VALUE}.
 * <p>
 * With {@link Periodicity#MONTHLY} and longer periods, Bloomberg places the periods on the day of the month of
 * {@code to}. A monthly series ending on a 30th has a value on the 30th of every month; one ending on a 31st has a
 * value at the end of every month.
 */
public final class History {

    private static final Set<String> WRITTEN = Elements.written("securities", "fields", "overrides",
            "periodicityAdjustment", "periodicitySelection", "currency", "nonTradingDayFillOption",
            "nonTradingDayFillMethod", "maxDataPoints", "adjustmentNormal", "adjustmentAbnormal", "adjustmentSplit",
            "adjustmentFollowDPDF", "startDate", "endDate");

    private record Values(LocalDate from, LocalDate to, Periodicity periodicity, PeriodAdjustment periodAdjustment,
                          Fill fill, Days days, Adjustment adjustment, int maxPoints, @Nullable Ccy currency,
                          Map<String, String> overrides, Missing missing, Map<String, Object> elements) {
        Values {
            Elements.date(from, "start date");
            Elements.date(to, "end date");
            if (from.isAfter(to)) {
                throw new IllegalArgumentException("The start date (" + from + ") must not be after the end date (" + to + ")");
            }
            Objects.requireNonNull(periodicity, "The periodicity must not be null");
            Objects.requireNonNull(periodAdjustment, "The period adjustment must not be null");
            Objects.requireNonNull(fill, "The fill must not be null");
            Objects.requireNonNull(days, "The days must not be null");
            Objects.requireNonNull(adjustment, "The adjustment must not be null");
            if (maxPoints < 0) throw new IllegalArgumentException("The maximum number of points must be at least 1 but was " + maxPoints);
            overrides = Elements.overrides(overrides);
            Objects.requireNonNull(missing, "The missing value policy must not be null");
        }

        Values with(LocalDate f, LocalDate t) {
            return new Values(f, t, periodicity, periodAdjustment, fill, days, adjustment, maxPoints, currency, overrides,
                    missing, elements);
        }
    }

    private final Values values;

    private History(Values values) {
        this.values = values;
    }

    /**
     * How often the series has a value (Bloomberg's {@code periodicitySelection}).
     */
    public enum Periodicity {
        /** One value per day that {@link Days} selects; the periodicity {@link #between(LocalDate, LocalDate)} sets. */
        DAILY,
        /** One value per week, its period placed as {@link PeriodAdjustment} says. */
        WEEKLY,
        /** One value per month; under {@link PeriodAdjustment#ACTUAL}, on the day of the month of the end date. */
        MONTHLY,
        /**
         * One value per quarter; {@link PeriodAdjustment#CALENDAR} and {@link PeriodAdjustment#FISCAL} align the
         * quarters.
         */
        QUARTERLY,
        /** One value per half year, its period placed as {@link PeriodAdjustment} says. */
        SEMI_ANNUALLY,
        /**
         * One value per year; {@link PeriodAdjustment#CALENDAR} and {@link PeriodAdjustment#FISCAL} align the years.
         */
        YEARLY
    }

    /**
     * Which calendar the periods follow (Bloomberg's {@code periodicityAdjustment}).
     */
    public enum PeriodAdjustment {
        /**
         * Periods counted back from the end date of the range, whatever the calendar (the default). A monthly series
         * ending on a 30th has a value on the 30th of every month.
         */
        ACTUAL,
        /** Periods that end where the calendar's months, quarters and years end. */
        CALENDAR,
        /** Periods that end where the security's fiscal quarters and years end, as the company reports them. */
        FISCAL
    }

    /**
     * What Bloomberg puts on a day without data (Bloomberg's {@code nonTradingDayFillMethod}). It matters on the days
     * that {@link Days#NON_TRADING_WEEKDAYS} and {@link Days#ALL_CALENDAR_DAYS} add.
     */
    public enum Fill {
        /**
         * Leaves the field without a value on that day (the default). A day on which no field has a value is not in the
         * series.
         */
        NIL_VALUE,
        /** Repeats on that day the field's last value before it. */
        PREVIOUS_VALUE
    }

    /**
     * Which days the series covers (Bloomberg's {@code nonTradingDayFillOption}).
     */
    public enum Days {
        /** Only the days on which the security traded (the default); {@link Fill} has no day to fill. */
        ACTIVE_DAYS_ONLY,
        /** Every weekday: holidays and other weekdays without trading are added, and filled as {@link Fill} says. */
        NON_TRADING_WEEKDAYS,
        /** Every calendar day: weekends are added too, and filled as {@link Fill} says. */
        ALL_CALENDAR_DAYS
    }

    /**
     * Returns daily options over a date range, both ends included.
     * <p>
     * The other options start as follows: {@link PeriodAdjustment#ACTUAL} periods, {@link Fill#NIL_VALUE},
     * {@link Days#ACTIVE_DAYS_ONLY}, the terminal's price adjustments, no limit on the number of points, no currency
     * conversion, no override, and {@link Missing#FAIL}.
     *
     * @param from the first date, inclusive
     * @param to   the last date, inclusive
     * @return the options
     * @throws IllegalArgumentException if {@code from} is after {@code to}, or either falls outside the years 1 to 9999
     */
    public static History between(LocalDate from, LocalDate to) {
        return new History(new Values(from, to, Periodicity.DAILY, PeriodAdjustment.ACTUAL, Fill.NIL_VALUE,
                Days.ACTIVE_DAYS_ONLY, Adjustment.terminalDefaults(), 0, null, Map.of(), Missing.FAIL, Map.of()));
    }

    /**
     * Returns the first date of the range.
     *
     * @return the first date, inclusive
     */
    public LocalDate from() { return values.from; }

    /**
     * Returns the last date of the range.
     *
     * @return the last date, inclusive
     */
    public LocalDate to() { return values.to; }

    /**
     * Returns how often the series has a value.
     *
     * @return the periodicity; {@link Periodicity#DAILY} unless set
     */
    public Periodicity periodicity() { return values.periodicity; }

    /**
     * Returns which calendar the periods follow.
     *
     * @return the period adjustment; {@link PeriodAdjustment#ACTUAL} unless set
     */
    public PeriodAdjustment periodAdjustment() { return values.periodAdjustment; }

    /**
     * Returns what Bloomberg puts on days without data.
     *
     * @return the fill; {@link Fill#NIL_VALUE} unless set
     */
    public Fill fill() { return values.fill; }

    /**
     * Returns which days appear in the result.
     *
     * @return the days; {@link Days#ACTIVE_DAYS_ONLY} unless set
     */
    public Days days() { return values.days; }

    /**
     * Returns which price adjustments Bloomberg applies.
     *
     * @return the adjustment; {@link Adjustment#terminalDefaults()} unless set
     */
    public Adjustment adjustment() { return values.adjustment; }

    /**
     * Returns the largest number of points in each series (Bloomberg's {@code maxDataPoints}).
     *
     * @return the limit, or empty for no limit
     */
    public OptionalInt maxPoints() { return values.maxPoints == 0 ? OptionalInt.empty() : OptionalInt.of(values.maxPoints); }

    /**
     * Returns the currency that prices are converted to.
     *
     * @return the currency, or null for no conversion
     */
    public @Nullable Ccy currency() { return values.currency; }

    /**
     * Returns the overrides applied to every field of the request.
     *
     * @return the overrides, by field mnemonic, in the order they were set
     */
    public Map<String, String> overrides() { return values.overrides; }

    /**
     * Returns the policy for a primitive record component that has no value.
     *
     * @return the policy; {@link Missing#FAIL} unless set
     */
    public Missing missing() { return values.missing; }

    /**
     * Returns the request elements set with {@link #with(String, Object)}.
     *
     * @return the elements, by name, in the order they were first set
     */
    public Map<String, Object> elements() { return values.elements; }

    /**
     * Returns these options with one value per day.
     *
     * @return the new options
     */
    public History daily() { return periodicity(Periodicity.DAILY); }

    /**
     * Returns these options with one value per week.
     *
     * @return the new options
     */
    public History weekly() { return periodicity(Periodicity.WEEKLY); }

    /**
     * Returns these options with one value per month.
     *
     * @return the new options
     */
    public History monthly() { return periodicity(Periodicity.MONTHLY); }

    /**
     * Returns these options with one value per quarter.
     *
     * @return the new options
     */
    public History quarterly() { return periodicity(Periodicity.QUARTERLY); }

    /**
     * Returns these options with one value per half year.
     *
     * @return the new options
     */
    public History semiAnnually() { return periodicity(Periodicity.SEMI_ANNUALLY); }

    /**
     * Returns these options with one value per year.
     *
     * @return the new options
     */
    public History yearly() { return periodicity(Periodicity.YEARLY); }

    /**
     * Returns these options with the given periodicity (Bloomberg's {@code periodicitySelection}).
     *
     * @param p how often the series has a value
     * @return the new options
     */
    public History periodicity(Periodicity p) {
        Values v = values;
        return new History(new Values(v.from, v.to, p, v.periodAdjustment, v.fill, v.days, v.adjustment, v.maxPoints,
                v.currency, v.overrides, v.missing, v.elements));
    }

    /**
     * Returns these options with periods that follow the given calendar (Bloomberg's {@code periodicityAdjustment}).
     *
     * @param a which calendar the periods follow
     * @return the new options
     */
    public History periodAdjustment(PeriodAdjustment a) {
        Values v = values;
        return new History(new Values(v.from, v.to, v.periodicity, a, v.fill, v.days, v.adjustment, v.maxPoints,
                v.currency, v.overrides, v.missing, v.elements));
    }

    /**
     * Returns these options with the given fill for days without data (Bloomberg's
     * {@code nonTradingDayFillMethod}).
     *
     * @param f what Bloomberg puts on days without data
     * @return the new options
     */
    public History fill(Fill f) {
        Values v = values;
        return new History(new Values(v.from, v.to, v.periodicity, v.periodAdjustment, f, v.days, v.adjustment,
                v.maxPoints, v.currency, v.overrides, v.missing, v.elements));
    }

    /**
     * Returns these options covering the given days (Bloomberg's {@code nonTradingDayFillOption}).
     *
     * @param d which days appear in the result
     * @return the new options
     */
    public History days(Days d) {
        Values v = values;
        return new History(new Values(v.from, v.to, v.periodicity, v.periodAdjustment, v.fill, d, v.adjustment,
                v.maxPoints, v.currency, v.overrides, v.missing, v.elements));
    }

    /**
     * Returns these options with all three price adjustments: splits, normal dividends and abnormal dividends. It is
     * the same as {@code adjustment(Adjustment.all())}.
     *
     * @return the new options
     */
    public History adjusted() {
        return adjustment(Adjustment.all());
    }

    /**
     * Returns these options with the given price adjustments.
     *
     * @param a which price adjustments Bloomberg applies
     * @return the new options
     */
    public History adjustment(Adjustment a) {
        Values v = values;
        return new History(new Values(v.from, v.to, v.periodicity, v.periodAdjustment, v.fill, v.days, a, v.maxPoints,
                v.currency, v.overrides, v.missing, v.elements));
    }

    /**
     * Returns these options with at most {@code n} points in each series (Bloomberg's {@code maxDataPoints}).
     * Bloomberg keeps the most recent points.
     * <p>
     * Fields with overrides of their own are sent in requests of their own, and each such request has its own limit
     * of {@code n}.
     *
     * @param n the largest number of points in each series
     * @return the new options
     * @throws IllegalArgumentException if {@code n} is under 1
     */
    public History maxPoints(int n) {
        if (n < 1) throw new IllegalArgumentException("The maximum number of points must be at least 1 but was " + n);
        Values v = values;
        return new History(new Values(v.from, v.to, v.periodicity, v.periodAdjustment, v.fill, v.days, v.adjustment, n,
                v.currency, v.overrides, v.missing, v.elements));
    }

    /**
     * Returns these options with prices converted to a currency (Bloomberg's {@code currency}).
     * <p>
     * The code is sent as written, so a minor unit gives prices in that unit: {@code GBp} gives pence, 100 times the
     * prices that {@code GBP} gives. Bloomberg also takes codes outside ISO 4217, such as {@code CNH}. A code it does
     * not know fails the request.
     *
     * @param c the currency prices are converted to, or null for no conversion
     * @return the new options
     */
    public History currency(@Nullable Ccy c) {
        // Desktop API, blpapi 3.26.10.1, November 2026: Bloomberg takes GBp, ZAr, KWd and CNH as written, GBp giving
        // 100 times GBP, and refuses an unknown code with BAD_ARGS / INVALID_CURRENCY. Re-checked by
        // HistoricalDataFactsTest.
        Values v = values;
        return new History(new Values(v.from, v.to, v.periodicity, v.periodAdjustment, v.fill, v.days, v.adjustment,
                v.maxPoints, c, v.overrides, v.missing, v.elements));
    }

    /**
     * Returns these options with an override applied to every field of the request, e.g.
     * {@code override("EQY_FUND_CRNCY", "JPY")}. An override is a field mnemonic and a value that change how Bloomberg
     * calculates the requested fields: here, the currency they are expressed in.
     * <p>
     * The key is normalised as a field name is: {@code "eqy fund crncy"} is {@code EQY_FUND_CRNCY}. The value is sent
     * as written. Setting a key again replaces its value. If a field of the request overrides the same key with
     * another value (see {@link Field#override(String, String)}), the request method throws an
     * {@link IllegalArgumentException} naming the key and both values.
     * <p>
     * Bloomberg checks little. Only a key it does not know fails the request, with a {@link RequestException} whose
     * message, "Invalid override field id specified", does not name the key. A key that does not apply to the
     * security, or that is not an override at all, is ignored with no error. A value Bloomberg cannot read leaves the
     * fields it overrides with no row and no error, so they look like fields with no data.
     *
     * @param key   the field mnemonic to override
     * @param value the value, sent as written
     * @return the new options
     * @throws IllegalArgumentException if the key has no letter or digit
     */
    public History override(String key, String value) {
        Map<String, String> o = new LinkedHashMap<>(values.overrides);
        o.put(Elements.overrideKey(key), value);
        Values v = values;
        return new History(new Values(v.from, v.to, v.periodicity, v.periodAdjustment, v.fill, v.days, v.adjustment,
                v.maxPoints, v.currency, o, v.missing, v.elements));
    }

    /**
     * Returns these options with the given policy for a primitive record component that has no value on a date.
     * <p>
     * The policy applies to the record forms of {@link BloombergSession#history}, on a date on which other fields of
     * the record have a value; see {@link Missing}. A date on which Bloomberg sends no value for any field asked for (a
     * weekend, a holiday) is not in the series at all, whatever the policy. The policy does not apply to the
     * {@link Field} forms: their series simply lack the dates without a value.
     *
     * @param m the policy
     * @return the new options
     */
    public History missing(Missing m) {
        Values v = values;
        return new History(new Values(v.from, v.to, v.periodicity, v.periodAdjustment, v.fill, v.days, v.adjustment,
                v.maxPoints, v.currency, v.overrides, m, v.elements));
    }

    /**
     * Returns these options with an element of Bloomberg's {@code HistoricalDataRequest} that this class has no method
     * for. Use it for a request option that Bloomberg supports and this class does not name.
     * <p>
     * The value is written as the element's type requires. It may be a boolean, a character, a number, a string, an
     * enum constant (its name is sent), a {@link LocalDate}, an {@link java.time.Instant} or an
     * {@link java.time.OffsetDateTime}. A list of these fills an array; a map of names to values fills a sequence.
     * Setting an element again replaces its value. An element Bloomberg does not know, or a value it cannot take, is
     * refused when the request is built, with an {@link IllegalArgumentException} naming it.
     *
     * @param element the element's name, as Bloomberg spells it
     * @param value   the element's value
     * @return the new options
     * @throws IllegalArgumentException if the value is null, of no kind above or a date outside the years 1 to
     *                                  9999, or the element is one the library writes itself: {@code securities},
     *                                  {@code fields}, {@code overrides}, {@code startDate}, {@code endDate} and every
     *                                  element a method of this class sets
     */
    public History with(String element, Object value) {
        Values v = values;
        return new History(new Values(v.from, v.to, v.periodicity, v.periodAdjustment, v.fill, v.days, v.adjustment,
                v.maxPoints, v.currency, v.overrides, v.missing,
                Elements.withRequestElement(v.elements, "a historical request", WRITTEN, element, value)));
    }

    /**
     * Returns these options over another date range.
     *
     * @param f the first date, inclusive
     * @param t the last date, inclusive
     * @return the new options
     * @throws IllegalArgumentException if {@code f} is after {@code t}, or either falls outside the years 1 to 9999
     */
    public History range(LocalDate f, LocalDate t) {
        return new History(values.with(f, t));
    }

    @Override
    public boolean equals(@Nullable Object o) {
        return o instanceof History other && values.equals(other.values);
    }

    @Override
    public int hashCode() {
        return values.hashCode();
    }

    @Override
    public String toString() {
        return "History" + values.toString().substring("Values".length());
    }
}
