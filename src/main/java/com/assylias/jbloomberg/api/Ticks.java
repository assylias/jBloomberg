package com.assylias.jbloomberg.api;

import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The options of an intraday tick request: the time range, the event types, and the extra elements each tick
 * carries. Start from {@link #between(Instant, Instant, TickType...)} and pass the result to
 * {@link BloombergSession#ticks(String, Ticks)}.
 * <p>
 * An instance is immutable: every method returns a new instance. A method that refuses a value throws when it is
 * called, not when the request is sent.
 * <p>
 * The Desktop API, the API of a Bloomberg terminal, serves only about the last 140 days of ticks.
 * {@link BloombergSession#ticks(String, Ticks)} sends a single {@code IntradayTickRequest} and returns a
 * {@link ResponseStream}{@code <Tick>}. The stream decodes one message and one tick at a time, on the thread that
 * reads it. Bloomberg splits the answer into partial responses ({@code PARTIAL_RESPONSE} messages) of at most 5,000
 * ticks each, so a window of several days needs no splitting by the caller. Memory stays small for a reader that keeps
 * up. What a slower reader has not reached yet is held, up to {@link Connection#backlogLimit()}.
 */
public final class Ticks {

    private static final Set<String> WRITTEN = Elements.written("security", "eventTypes", "startDateTime",
            "endDateTime", "includeConditionCodes", "includeExchangeCodes");

    private record Values(Instant from, Instant to, List<TickType> types, boolean conditionCodes,
                          boolean exchangeCodes, Missing missing, Map<String, Object> elements) {
        Values {
            Elements.time(from, "start time");
            Elements.time(to, "end time");
            if (from.isAfter(to)) {
                throw new IllegalArgumentException("The start time (" + from + ") must not be after the end time (" + to + ")");
            }
            types = List.copyOf(Objects.requireNonNull(types, "The tick types must not be null"));
            if (types.isEmpty()) types = List.of(TickType.TRADE);
            if (types.contains(TickType.OTHER)) {
                throw new IllegalArgumentException("TickType.OTHER stands for the event types of a response the enum does"
                        + " not name and cannot be asked for: Bloomberg sends such events when the request sets the option"
                        + " that adds them (with)");
            }
            Objects.requireNonNull(missing, "The missing value policy must not be null");
        }
    }

    private final Values values;

    private Ticks(Values values) {
        this.values = values;
    }

    /**
     * Returns options for the ticks of the given event types over a time range, without condition or exchange codes.
     *
     * @param from  the start, inclusive
     * @param to    the end, inclusive
     * @param types the event types to include; none for trades
     * @return the options
     * @throws IllegalArgumentException if {@code from} is after {@code to}, or either falls outside the years 1 to 9999,
     *                                  or a type is {@link TickType#OTHER}
     */
    public static Ticks between(Instant from, Instant to, TickType... types) {
        return between(from, to, List.of(types));
    }

    /**
     * Returns options for the ticks of the given event types over a time range, without condition or exchange codes.
     *
     * @param from  the start, inclusive
     * @param to    the end, inclusive
     * @param types the event types to include; an empty list for trades
     * @return the options
     * @throws IllegalArgumentException if {@code from} is after {@code to}, or either falls outside the years 1 to 9999,
     *                                  or a type is {@link TickType#OTHER}
     */
    public static Ticks between(Instant from, Instant to, List<TickType> types) {
        return new Ticks(new Values(from, to, types, false, false, Missing.FAIL, Map.of()));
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
     * Returns the event types to include.
     *
     * @return the event types; {@link TickType#TRADE} when none was given
     */
    public List<TickType> types() { return values.types; }

    /**
     * Returns whether each tick carries its exchange condition codes (Bloomberg's {@code includeConditionCodes}).
     * Condition codes are the exchange's flags on a trade or quote, such as an auction or a late report.
     *
     * @return whether condition codes are asked for; false unless set
     */
    public boolean conditionCodes() { return values.conditionCodes; }

    /**
     * Returns whether each tick carries the code of its exchange (Bloomberg's {@code includeExchangeCodes}).
     *
     * @return whether exchange codes are asked for; false unless set
     */
    public boolean exchangeCodes() { return values.exchangeCodes; }

    /**
     * Returns the policy for a primitive record component whose element a tick lacks.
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
     * Returns these options with the given event types.
     *
     * @param t the event types to include; none for trades
     * @return the new options
     * @throws IllegalArgumentException if a type is {@link TickType#OTHER}
     */
    public Ticks types(TickType... t) {
        Values v = values;
        return new Ticks(new Values(v.from, v.to, List.of(t), v.conditionCodes, v.exchangeCodes, v.missing, v.elements));
    }

    /**
     * Returns these options with the given policy for a primitive record component whose element a tick lacks.
     * <p>
     * The policy applies to the records of {@link BloombergSession#ticks(String, Class, Ticks)}, not to {@link Tick}.
     * {@link Missing#FAIL} ends the stream with a {@link MissingValueException} at the first such tick.
     * {@link Missing#NAN} puts NaN in a {@code double} or {@code float} component, and fails the other components as
     * {@link Missing#FAIL} does.
     *
     * @param m the policy
     * @return the new options
     */
    public Ticks missing(Missing m) {
        Values v = values;
        return new Ticks(new Values(v.from, v.to, v.types, v.conditionCodes, v.exchangeCodes, m, v.elements));
    }

    /**
     * Returns these options with or without the exchange condition codes of each tick (Bloomberg's
     * {@code includeConditionCodes}). They fill {@link Tick#conditionCodes()}.
     *
     * @param b whether each tick carries its condition codes
     * @return the new options
     */
    public Ticks conditionCodes(boolean b) {
        Values v = values;
        return new Ticks(new Values(v.from, v.to, v.types, b, v.exchangeCodes, v.missing, v.elements));
    }

    /**
     * Returns these options with or without the exchange code of each tick (Bloomberg's
     * {@code includeExchangeCodes}). It fills {@link Tick#exchangeCode()}.
     *
     * @param b whether each tick carries its exchange code
     * @return the new options
     */
    public Ticks exchangeCodes(boolean b) {
        Values v = values;
        return new Ticks(new Values(v.from, v.to, v.types, v.conditionCodes, b, v.missing, v.elements));
    }

    /**
     * Returns these options with an element of Bloomberg's {@code IntradayTickRequest} that this class has no method
     * for. Use it for a request option that Bloomberg supports and this class does not name, such as one that adds
     * elements to each tick for {@link BloombergSession#ticks(String, Class, Ticks)} to read.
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
    public Ticks with(String element, Object value) {
        Values v = values;
        return new Ticks(new Values(v.from, v.to, v.types, v.conditionCodes, v.exchangeCodes, v.missing,
                Elements.withRequestElement(v.elements, "an intraday tick request", WRITTEN, element, value)));
    }

    @Override
    public boolean equals(@Nullable Object o) {
        return o instanceof Ticks other && values.equals(other.values);
    }

    @Override
    public int hashCode() {
        return values.hashCode();
    }

    @Override
    public String toString() {
        return "Ticks" + values.toString().substring("Values".length());
    }
}
