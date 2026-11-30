package com.assylias.jbloomberg.api;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;

import org.jspecify.annotations.Nullable;

/**
 * Which price adjustments Bloomberg applies to a historical or intraday bar request. Pass one to
 * {@link History#adjustment(Adjustment)} or {@link Bars#adjustment(Adjustment)}.
 * <p>
 * Bloomberg can restate past prices for share splits, normal (regular) dividends and abnormal (special or one-off)
 * dividends. A request either follows the user's terminal settings or names the adjustments itself. The terminal
 * settings are those of the terminal function {@code DPDF}, where a user chooses the default price adjustments; the
 * request then sets {@code adjustmentFollowDPDF} to true. Otherwise it sets {@code adjustmentFollowDPDF} to false and
 * turns each of {@code adjustmentSplit}, {@code adjustmentNormal} and {@code adjustmentAbnormal} on or off.
 * <ul>
 *   <li>{@link #terminalDefaults()} follows the terminal's {@code DPDF} settings, so the results depend on how the
 *       terminal is set up.</li>
 *   <li>{@link #only(Type, Type...)} applies only the given {@link Type}s, whatever the terminal's settings.
 *       {@link #all()} applies all three. {@link History#adjusted()} and {@link Bars#adjusted()} use
 *       {@link #all()}.</li>
 *   <li>{@link #none()} applies no adjustment: prices are unadjusted, whatever the terminal's settings.</li>
 * </ul>
 */
public final class Adjustment {

    /**
     * A kind of price adjustment.
     */
    public enum Type {
        /** Adjusts prices for share splits (Bloomberg's {@code adjustmentSplit}). */
        SPLITS,
        /** Adjusts prices for normal (regular) dividends (Bloomberg's {@code adjustmentNormal}). */
        NORMAL_DIVIDENDS,
        /** Adjusts prices for abnormal (special) dividends (Bloomberg's {@code adjustmentAbnormal}). */
        ABNORMAL_DIVIDENDS
    }

    private static final Adjustment TERMINAL_DEFAULTS = new Adjustment(true, EnumSet.noneOf(Type.class));
    private static final Adjustment NONE = new Adjustment(false, EnumSet.noneOf(Type.class));
    private static final Adjustment ALL = new Adjustment(false, EnumSet.allOf(Type.class));

    private final boolean followTerminalDefaults;
    private final Set<Type> types;

    private Adjustment(boolean followTerminalDefaults, EnumSet<Type> types) {
        this.followTerminalDefaults = followTerminalDefaults;
        this.types = Collections.unmodifiableSet(types);
    }

    /**
     * Returns the adjustment that follows the terminal's {@code DPDF} settings. It is the default of
     * {@link History} and {@link Bars}.
     *
     * @return the adjustment
     */
    public static Adjustment terminalDefaults() {
        return TERMINAL_DEFAULTS;
    }

    /**
     * Returns the adjustment that applies none, whatever the terminal's {@code DPDF} settings.
     *
     * @return the adjustment
     */
    public static Adjustment none() {
        return NONE;
    }

    /**
     * Returns the adjustment that applies all three kinds, whatever the terminal's {@code DPDF} settings.
     *
     * @return the adjustment
     */
    public static Adjustment all() {
        return ALL;
    }

    /**
     * Returns the adjustment that applies only the given kinds, whatever the terminal's {@code DPDF} settings.
     *
     * @param first a kind to apply
     * @param more  other kinds to apply
     * @return the adjustment
     * @throws NullPointerException if a type is null
     */
    public static Adjustment only(Type first, Type... more) {
        EnumSet<Type> set = EnumSet.noneOf(Type.class);
        set.add(Objects.requireNonNull(first, "The adjustment type must not be null"));
        for (Type t : more) set.add(Objects.requireNonNull(t, "The adjustment type must not be null"));
        return new Adjustment(false, set);
    }

    /**
     * Returns whether the terminal's {@code DPDF} settings decide which adjustments apply.
     *
     * @return true for {@link #terminalDefaults()}, false otherwise
     */
    public boolean followsTerminalDefaults() {
        return followTerminalDefaults;
    }

    /**
     * Returns the adjustments the request asks for.
     *
     * @return the kinds, in declaration order; empty for {@link #none()} and for {@link #terminalDefaults()}, where the
     *         terminal chooses
     */
    public Set<Type> types() {
        return types;
    }

    @Override
    public boolean equals(@Nullable Object o) {
        return o instanceof Adjustment a && followTerminalDefaults == a.followTerminalDefaults && types.equals(a.types);
    }

    @Override
    public int hashCode() {
        return 31 * Boolean.hashCode(followTerminalDefaults) + types.hashCode();
    }

    @Override
    public String toString() {
        if (followTerminalDefaults) return "Adjustment[terminalDefaults]";
        if (types.isEmpty()) return "Adjustment[none]";
        return "Adjustment" + types;
    }
}
