package com.assylias.jbloomberg.api;

import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The options of a real-time market data subscription. Start from {@link #defaults()} and pass the result to
 * {@link BloombergSession#subscribe(java.util.Collection, Class, SubscriptionOptions, java.util.function.Consumer)}.
 * <p>
 * An instance is immutable: every method returns a new instance. A method that refuses a value throws when it is
 * called, not when the subscription is opened.
 * <p>
 * Some options go to Bloomberg: {@link #throttle()} and the options set with {@link #with(String, Object)}. The others,
 * {@link #conflation()} and {@link #bufferSize()}, control how the library delivers events on the subscription's
 * thread.
 * <p>
 * A subscription asks Bloomberg for the fields of its record or field list and for no other. The library adds one
 * option of its own to every subscription, {@code useGMT}: without it Bloomberg would stamp updates in the terminal's
 * local time, which is ambiguous for an hour twice a year.
 * <p>
 * Bloomberg's market data service ignores field overrides on subscriptions without saying so, so the library supports
 * overrides on requests only ({@link BloombergSession#get} and {@link BloombergSession#history}).
 */
public final class SubscriptionOptions {

    private static final Set<String> WRITTEN = Elements.written("useGMT", "interval");
    private static final Duration MIN_THROTTLE = Duration.ofMillis(100);
    private static final Duration MAX_THROTTLE = Duration.ofDays(1);
    private static final SubscriptionOptions DEFAULTS =
            new SubscriptionOptions(new Values(Duration.ZERO, Conflation.NONE, 1024, Map.of()));

    private record Values(Duration throttle, Conflation conflation, int bufferSize, Map<String, Object> elements) {
        // toMillis is called for the ArithmeticException it throws on a duration too long to count in milliseconds
        @SuppressWarnings("ReturnValueIgnored")
        Values {
            Objects.requireNonNull(throttle, "The throttle must not be null");
            // Bloomberg's BLPAPI Core User Guide gives the interval as a value between 0.1 s and 86,400 s.
            if (!throttle.isZero() && (throttle.compareTo(MIN_THROTTLE) < 0 || throttle.compareTo(MAX_THROTTLE) > 0)) {
                throw new IllegalArgumentException("A throttle is zero or between 0.1 s and 86,400 s but was " + throttle);
            }
            Objects.requireNonNull(conflation, "The conflation must not be null");
            if (bufferSize < 1) {
                throw new IllegalArgumentException("The buffer must hold at least one message but was " + bufferSize);
            }
        }
    }

    private final Values values;

    private SubscriptionOptions(Values values) {
        this.values = values;
    }

    /**
     * Returns the default options: no throttle, {@link Conflation#NONE}, a buffer of 1,024 messages per security, and
     * no option of the caller's own.
     *
     * @return the default options
     */
    public static SubscriptionOptions defaults() {
        return DEFAULTS;
    }

    /**
     * Returns the shortest time between two updates of a security, sent as Bloomberg's {@code interval} option.
     *
     * @return the interval, from 0.1 s to 86,400 s; {@link Duration#ZERO} for every update as it happens (tick by tick)
     */
    public Duration throttle() {
        return values.throttle;
    }

    /**
     * Returns what the library does with the updates of a security while the consumer is behind.
     *
     * @return the conflation policy; {@link Conflation#NONE} unless set
     */
    public Conflation conflation() {
        return values.conflation;
    }

    /**
     * Returns the largest number of updates of a security that wait for the consumer.
     * <p>
     * It applies under {@link Conflation#NONE} and {@link Conflation#CHANGED_ONLY}. Once it is reached, each new update
     * drops the security's oldest waiting update, and a {@link SubscriptionEvent.Overflow} is delivered. Events other
     * than updates never count against it. {@link Conflation#LATEST} does not use it.
     *
     * @return the number of updates; 1,024 unless set
     */
    public int bufferSize() {
        return values.bufferSize;
    }

    /**
     * Returns the Bloomberg options set with {@link #with(String, Object)}.
     *
     * @return the options, by name, in the order they were first set
     */
    public Map<String, Object> elements() {
        return values.elements;
    }

    /**
     * Returns these options with at most one update per security per interval, sent as Bloomberg's {@code interval}
     * option.
     *
     * @param interval the shortest time between two updates of a security: from 0.1 s to 86,400 s, or
     *                 {@link Duration#ZERO} for no throttle
     * @return the new options
     * @throws IllegalArgumentException if the interval is neither zero nor between 0.1 s and 86,400 s
     */
    public SubscriptionOptions throttle(Duration interval) {
        return new SubscriptionOptions(new Values(interval, values.conflation, values.bufferSize, values.elements));
    }

    /**
     * Returns these options with the given conflation policy.
     *
     * @param c what the library does with the updates of a security while the consumer is behind
     * @return the new options
     */
    public SubscriptionOptions conflation(Conflation c) {
        return new SubscriptionOptions(new Values(values.throttle, c, values.bufferSize, values.elements));
    }

    /**
     * Returns these options with the given buffer size (see {@link #bufferSize()}).
     *
     * @param messages the largest number of updates of a security that wait for the consumer
     * @return the new options
     * @throws IllegalArgumentException if {@code messages} is under 1
     */
    public SubscriptionOptions bufferSize(int messages) {
        return new SubscriptionOptions(new Values(values.throttle, values.conflation, messages, values.elements));
    }

    /**
     * Returns these options with a Bloomberg subscription option that this class has no method for. The option is
     * added to the subscription string: {@code option} for {@code true}, {@code option=value} for a string or a number.
     * Setting an option again replaces its value.
     * <p>
     * Bloomberg does not check subscription options. It accepts an option it does not know, or a value it cannot read,
     * without a word, and the option has no effect: a misspelt option fails silently.
     * <p>
     * The options also decide which subscriptions share one Bloomberg subscription: two subscriptions to the same
     * security share it only if they set the same options here.
     *
     * @param option the option's name, as Bloomberg spells it
     * @param value  {@code true}, a string or a finite number
     * @return the new options
     * @throws IllegalArgumentException if the value is not {@code true}, a string or a finite number, if the name is
     *                                  blank or holds {@code = & ? ,}, if a string value holds {@code &}, or if
     *                                  the name is {@code useGMT} or {@code interval}, which the library writes itself
     *                                  ({@link #throttle(Duration)} sets the interval)
     */
    public SubscriptionOptions with(String option, Object value) {
        return new SubscriptionOptions(new Values(values.throttle, values.conflation, values.bufferSize,
                Elements.withSubscriptionOption(values.elements, WRITTEN, option, value)));
    }

    @Override
    public boolean equals(@Nullable Object o) {
        return o instanceof SubscriptionOptions other && values.equals(other.values);
    }

    @Override
    public int hashCode() {
        return values.hashCode();
    }

    @Override
    public String toString() {
        return "SubscriptionOptions[throttle=" + values.throttle + ", conflation=" + values.conflation
                + ", bufferSize=" + values.bufferSize + (values.elements.isEmpty() ? "" : ", with=" + values.elements)
                + "]";
    }
}
