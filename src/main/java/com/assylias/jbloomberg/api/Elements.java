package com.assylias.jbloomberg.api;

import org.jspecify.annotations.Nullable;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The elements a caller adds to a request or a subscription with {@code with(element, value)}: checked when they are
 * added, kept in the order they were added, a name set again replacing its value.
 */
final class Elements {

    private static final Instant FIRST = Instant.parse("0001-01-01T00:00:00Z");
    private static final Instant LAST = Instant.parse("9999-12-31T23:59:59.999999999Z");

    private Elements() {
    }

    /**
     * The names, lower-cased, of the elements the library writes itself on that request, which the caller may not set.
     */
    static Set<String> written(String... names) {
        return Set.of(names).stream().map(n -> n.toLowerCase(Locale.ROOT)).collect(Collectors.toUnmodifiableSet());
    }

    /**
     * A value a request element can be written from: a boolean, a character, an integral or floating-point number, a
     * string, an enum constant (written as its name), a date ({@link LocalDate}), a date and time ({@link Instant} or
     * {@link OffsetDateTime}), a list of such values for an array, or a map from names to values for a sequence.
     *
     * @throws IllegalArgumentException if the name is blank or the library writes that element itself, or the value
     *                                  is null, of a kind no request element can be written from, or a date outside
     *                                  the years 1 to 9999
     */
    static Map<String, Object> withRequestElement(Map<String, Object> elements, String request, Set<String> written,
                                                  String element, @Nullable Object value) {
        checkName(element, request, written);
        return with(elements, element, requestValue(element, value, true));
    }

    /**
     * {@code true} for an option that is a flag, a string or a number for an option with a value.
     */
    static Map<String, Object> withSubscriptionOption(Map<String, Object> elements, Set<String> written,
                                                      String option, @Nullable Object value) {
        checkName(option, "a subscription", written);
        if (option.contains("=") || option.contains("&") || option.contains("?") || option.contains(",")) {
            throw new IllegalArgumentException("A subscription option name cannot contain '=', '&', '?' or ',': '"
                    + option + "'");
        }
        if (Boolean.TRUE.equals(value)) return with(elements, option, true);
        if (value instanceof String s) {
            if (s.contains("&")) throw new IllegalArgumentException("The value of the subscription option '" + option
                    + "' cannot contain '&': " + s);
            return with(elements, option, s);
        }
        if (value instanceof Number n && isNumber(n)) return with(elements, option, n);
        throw new IllegalArgumentException("A subscription option is true, a string or a finite number; '" + option
                + "' was given " + describe(value));
    }

    private static void checkName(@Nullable String name, String what, Set<String> written) {
        if (name == null) throw new NullPointerException("The element name must not be null");
        if (name.isBlank()) throw new IllegalArgumentException("The element name must not be blank: '" + name + "'");
        if (written.contains(name.toLowerCase(Locale.ROOT))) {
            throw new IllegalArgumentException("The library writes '" + name + "' on " + what
                    + " itself; set it with its own option or argument");
        }
    }

    private static Object requestValue(String element, @Nullable Object value, boolean nested) {
        return switch (value) {
            case null -> throw new IllegalArgumentException("The value of '" + element + "' must not be null");
            case Boolean b -> b;
            case Character c -> c;
            case String s -> s;
            case Enum<?> e -> e;
            case LocalDate d -> date(d, "value of '" + element + "'");
            case Instant i -> time(i, "value of '" + element + "'");
            case OffsetDateTime o -> dateTime(o, "value of '" + element + "'");
            case BigDecimal d -> throw new IllegalArgumentException("No request element can be written from a BigDecimal"
                    + " (for '" + element + "'): pass a double or a string");
            case BigInteger i -> throw new IllegalArgumentException("No request element can be written from a BigInteger"
                    + " (for '" + element + "'): pass a long or a string");
            case Number n when isNumber(n) -> n;
            case Collection<?> values when nested ->
                Collections.unmodifiableList(values.stream()
                        .map(v -> v instanceof Map<?, ?> ? requestValue(element, v, true) : requestValue(element, v, false))
                        .collect(Collectors.toList()));
            case Map<?, ?> map -> {
                Map<String, Object> copy = new LinkedHashMap<>();
                map.forEach((k, v) -> {
                    if (!(k instanceof String name) || name.isBlank()) {
                        throw new IllegalArgumentException("The elements of '" + element
                                + "' must be named by non-blank strings: " + k);
                    }
                    copy.put(name, requestValue(element + "." + name, v, true));
                });
                yield Collections.unmodifiableMap(copy);
            }
            default -> throw new IllegalArgumentException("No request element can be written from "
                    + describe(value) + " (for '" + element + "')");
        };
    }

    private static boolean isNumber(Number n) {
        return switch (n) {
            case Byte b -> true;
            case Short s -> true;
            case Integer i -> true;
            case Long l -> true;
            case BigInteger i -> true;
            case BigDecimal d -> true;
            case Double d -> Double.isFinite(d);
            case Float f -> Float.isFinite(f);
            default -> false;
        };
    }

    private static String describe(@Nullable Object value) {
        return value == null ? "null" : "a " + value.getClass().getName() + " (" + value + ")";
    }

    private static Map<String, Object> with(Map<String, Object> elements, String name, Object value) {
        Map<String, Object> copy = new LinkedHashMap<>(elements);
        copy.put(name, value);
        return Collections.unmodifiableMap(copy);
    }

    /**
     * A date Bloomberg can be asked for: years 1 to 9999.
     */
    static LocalDate date(LocalDate date, String what) {
        Objects.requireNonNull(date, "The " + what + " must not be null");
        if (date.getYear() < 1 || date.getYear() > 9999) {
            throw new IllegalArgumentException("The " + what + " must fall in the years 1 to 9999 but was " + date);
        }
        return date;
    }

    /**
     * An instant Bloomberg can be asked for: years 1 to 9999, in UTC.
     */
    static Instant time(Instant time, String what) {
        Objects.requireNonNull(time, "The " + what + " must not be null");
        if (time.isBefore(FIRST) || time.isAfter(LAST)) {
            throw new IllegalArgumentException("The " + what + " must fall in the years 1 to 9999 (UTC) but was " + time);
        }
        return time;
    }

    /**
     * A date and time Bloomberg can be asked for: years 1 to 9999, in its own offset, which is the date Bloomberg
     * receives.
     */
    static OffsetDateTime dateTime(OffsetDateTime time, String what) {
        Objects.requireNonNull(time, "The " + what + " must not be null");
        if (time.getYear() < 1 || time.getYear() > 9999) {
            throw new IllegalArgumentException("The " + what + " must fall in the years 1 to 9999 but was " + time);
        }
        return time;
    }

    /**
     * An override key as Bloomberg receives it: a field mnemonic, normalised as a field name is (see
     * {@link Field#normalise(String)}).
     */
    static String overrideKey(String key) {
        String normalised = Field.normalise(Objects.requireNonNull(key, "An override key must not be null"));
        if (normalised.isEmpty()) throw new IllegalArgumentException("An override key must name a field but was '" + key + "'");
        return normalised;
    }

    /**
     * A copy of overrides with their keys normalised (see {@link #overrideKey(String)}), in their order, with no null
     * value.
     *
     * @throws IllegalArgumentException if two spellings of one key have two values
     */
    static Map<String, String> overrides(Map<String, String> overrides) {
        Objects.requireNonNull(overrides, "The overrides must not be null");
        Map<String, String> copy = new LinkedHashMap<>();
        overrides.forEach((k, v) -> {
            String key = overrideKey(k);
            Objects.requireNonNull(v, "The override " + k + " must not have a null value");
            String other = copy.putIfAbsent(key, v);
            if (other != null && !other.equals(v)) {
                throw new IllegalArgumentException("The override " + key + " is given twice, as " + other + " and " + v);
            }
        });
        return Collections.unmodifiableMap(copy);
    }
}
