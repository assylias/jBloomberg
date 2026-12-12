package com.assylias.jbloomberg.api;

import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The options of an intraday bar request: the time range, the length of a bar, the events the bars are made of, and
 * the price adjustments. Start from {@link #between(Instant, Instant, Duration)} and pass the result to
 * {@link BloombergSession#bars(String, Bars)}.
 * <p>
 * An instance is immutable: every method returns a new instance. A method that refuses a value throws when it is
 * called, not when the request is sent.
 */
public final class Bars {

    private static final Set<String> WRITTEN = Elements.written("security", "startDateTime", "endDateTime",
            "eventType", "interval", "gapFillInitialBar", "adjustmentNormal", "adjustmentAbnormal", "adjustmentSplit",
            "adjustmentFollowDPDF");

    private record Values(Instant from, Instant to, Duration interval, EventType eventType, Adjustment adjustment,
                          boolean fillInitialBar, Missing missing, Map<String, Object> elements) {
        Values {
            Elements.time(from, "start time");
            Elements.time(to, "end time");
            if (from.isAfter(to)) {
                throw new IllegalArgumentException("The start time (" + from + ") must not be after the end time (" + to + ")");
            }
            Objects.requireNonNull(interval, "The bar interval must not be null");
            if (interval.getNano() != 0 || interval.getSeconds() % 60 != 0) {
                throw new IllegalArgumentException("A bar must last a whole number of minutes but was " + interval);
            }
            if (interval.toMinutes() < 1 || interval.toMinutes() > 1440) {
                throw new IllegalArgumentException("A bar must last between 1 minute and 1 day but was " + interval);
            }
            Objects.requireNonNull(eventType, "The event type must not be null");
            Objects.requireNonNull(adjustment, "The adjustment must not be null");
            Objects.requireNonNull(missing, "The missing value policy must not be null");
        }
    }

    private final Values values;

    private Bars(Values values) {
        this.values = values;
    }

    /**
     * The events the bars are made of (Bloomberg's {@code eventType}). Each constant is sent under its own name, and
     * has the meaning of the {@link TickType} of the same name: a bar of bids is the open, high, low and close of the
     * bid quotes in its interval.
     * <p>
     * Bloomberg accepts each of them for bars. For example, bars of {@code EUR Curncy} recorded on a terminal for
     * {@code BID}, {@code ASK}, {@code BID_BEST}, {@code ASK_BEST}, {@code BEST_BID} and {@code BEST_ASK} each came
     * back with bars. A request asks for one type. The tick types {@code MID_PRICE}, {@code AT_TRADE} and
     * {@code SETTLE} have no constant here.
     */
    public enum EventType {
        /** Bars of trades ({@link TickType#TRADE}); the default. */
        TRADE,
        /** Bars of bid quotes ({@link TickType#BID}). */
        BID,
        /** Bars of ask quotes ({@link TickType#ASK}). */
        ASK,
        /** Bars of Bloomberg's {@code BID_BEST} events ({@link TickType#BID_BEST}). */
        BID_BEST,
        /** Bars of Bloomberg's {@code ASK_BEST} events ({@link TickType#ASK_BEST}). */
        ASK_BEST,
        /** Bars of Bloomberg's {@code BEST_BID} events ({@link TickType#BEST_BID}). */
        BEST_BID,
        /** Bars of Bloomberg's {@code BEST_ASK} events ({@link TickType#BEST_ASK}). */
        BEST_ASK
    }

    /**
     * Returns options for bars of trades over a time range.
     * <p>
     * The other options start as follows: the terminal's price adjustments, no initial bar filled, and
     * {@link Missing#FAIL}.
     *
     * @param from     the start, inclusive
     * @param to       the end, inclusive
     * @param interval the length of a bar: a whole number of minutes, from 1 minute to 1 day
     * @return the options
     * @throws IllegalArgumentException if {@code from} is after {@code to}, either falls outside the years 1 to 9999,
     *                                  or the interval is not a whole number of minutes from 1 minute to 1 day
     */
    public static Bars between(Instant from, Instant to, Duration interval) {
        return new Bars(new Values(from, to, interval, EventType.TRADE, Adjustment.terminalDefaults(), false, Missing.FAIL,
                Map.of()));
    }

    /**
     * Returns the start of the range.
     *
     * @return the start, inclusive
     */
    public Instant from() { return values.from; }

    /**
     * Returns the end of the range.
     *
     * @return the end, inclusive
     */
    public Instant to() { return values.to; }

    /**
     * Returns the length of a bar.
     *
     * @return the length: a whole number of minutes, from 1 minute to 1 day
     */
    public Duration interval() { return values.interval; }

    /**
     * Returns the events the bars are made of.
     *
     * @return the event type; {@link EventType#TRADE} unless set
     */
    public EventType eventType() { return values.eventType; }

    /**
     * Returns which price adjustments Bloomberg applies.
     *
     * @return the adjustment; {@link Adjustment#terminalDefaults()} unless set
     */
    public Adjustment adjustment() { return values.adjustment; }

    /**
     * Returns whether the first bar is filled from the previous session when it has no event (Bloomberg's
     * {@code gapFillInitialBar}).
     *
     * @return whether the first bar is filled; false unless set
     */
    public boolean fillInitialBar() { return values.fillInitialBar; }

    /**
     * Returns the policy for a primitive record component whose element a bar lacks.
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
     * Returns these options with bars made of the given events.
     *
     * @param t the events the bars are made of
     * @return the new options
     */
    public Bars eventType(EventType t) {
        Values v = values;
        return new Bars(new Values(v.from, v.to, v.interval, t, v.adjustment, v.fillInitialBar, v.missing, v.elements));
    }

    /**
     * Returns these options with all three price adjustments: splits, normal dividends and abnormal dividends. It is
     * the same as {@code adjustment(Adjustment.all())}.
     *
     * @return the new options
     */
    public Bars adjusted() {
        return adjustment(Adjustment.all());
    }

    /**
     * Returns these options with the given price adjustments.
     *
     * @param a which price adjustments Bloomberg applies
     * @return the new options
     */
    public Bars adjustment(Adjustment a) {
        Values v = values;
        return new Bars(new Values(v.from, v.to, v.interval, v.eventType, a, v.fillInitialBar, v.missing, v.elements));
    }

    /**
     * Returns these options with the first bar filled, or not, from the previous session (Bloomberg's
     * {@code gapFillInitialBar}).
     *
     * @param b whether to fill the first bar
     * @return the new options
     */
    public Bars fillInitialBar(boolean b) {
        Values v = values;
        return new Bars(new Values(v.from, v.to, v.interval, v.eventType, v.adjustment, b, v.missing, v.elements));
    }

    /**
     * Returns these options with the given policy for a primitive record component whose element a bar lacks.
     * <p>
     * The policy applies to the records of {@link BloombergSession#bars(String, Class, Bars)}, not to {@link Bar}.
     * {@link Missing#FAIL} ends the stream with a {@link MissingValueException} at the first such bar.
     * {@link Missing#NAN} puts NaN in a {@code double} or {@code float} component, and fails the other components as
     * {@link Missing#FAIL} does.
     *
     * @param m the policy
     * @return the new options
     */
    public Bars missing(Missing m) {
        Values v = values;
        return new Bars(new Values(v.from, v.to, v.interval, v.eventType, v.adjustment, v.fillInitialBar, m, v.elements));
    }

    /**
     * Returns these options with an element of Bloomberg's {@code IntradayBarRequest} that this class has no method
     * for. Use it for a request option that Bloomberg supports and this class does not name.
     * <p>
     * The value is written as the element's type requires. It may be a boolean, a character, a number, a string, an
     * enum constant (its name is sent), a {@link java.time.LocalDate}, an {@link Instant} or an
     * {@link java.time.OffsetDateTime}. A list of these fills an array; a map of names to values fills a sequence.
     * Setting an element again replaces its value. An element Bloomberg does not know, or a value it cannot take, is
     * refused when the request is built, with an {@link IllegalArgumentException} naming it.
     *
     * @param element the element's name, as Bloomberg spells it
     * @param value   the element's value
     * @return the new options
     * @throws IllegalArgumentException if the value is null, of no kind above or a date outside the years 1 to
     *                                  9999, or the element is one the library writes itself: {@code security},
     *                                  {@code startDateTime}, {@code endDateTime} and every element a method of this
     *                                  class sets
     */
    public Bars with(String element, Object value) {
        Values v = values;
        return new Bars(new Values(v.from, v.to, v.interval, v.eventType, v.adjustment, v.fillInitialBar, v.missing,
                Elements.withRequestElement(v.elements, "an intraday bar request", WRITTEN, element, value)));
    }

    @Override
    public boolean equals(@Nullable Object o) {
        return o instanceof Bars other && values.equals(other.values);
    }

    @Override
    public int hashCode() {
        return values.hashCode();
    }

    @Override
    public String toString() {
        return "Bars" + values.toString().substring("Values".length());
    }
}
