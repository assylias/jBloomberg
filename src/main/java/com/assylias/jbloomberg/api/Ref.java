package com.assylias.jbloomberg.api;

import org.jspecify.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The options of a reference data request: overrides, the {@link Missing} policy, and other request elements. Start
 * from {@link #defaults()} and pass the result to {@link BloombergSession#get(String, Class, Ref)} or one of its
 * overloads.
 * <p>
 * An instance is immutable: every method returns a new instance. A method that refuses a value throws when it is
 * called, not when the request is sent.
 */
public final class Ref {

    private static final Set<String> WRITTEN = Elements.written("securities", "fields", "overrides");
    private static final Ref DEFAULTS = new Ref(new Values(Map.of(), Missing.FAIL, Map.of()));

    private record Values(Map<String, String> overrides, Missing missing, Map<String, Object> elements) {
        Values {
            overrides = Elements.overrides(overrides);
            Objects.requireNonNull(missing, "The missing value policy must not be null");
        }
    }

    private final Values values;

    private Ref(Values values) {
        this.values = values;
    }

    /**
     * Returns the default options: no override, {@link Missing#FAIL}, and no element of the caller's own.
     *
     * @return the default options
     */
    public static Ref defaults() {
        return DEFAULTS;
    }

    /**
     * Returns the overrides applied to every field of the request. Overrides set on a {@link Field} apply to that
     * field only.
     *
     * @return the overrides, by field mnemonic, in the order they were set
     */
    public Map<String, String> overrides() {
        return values.overrides;
    }

    /**
     * Returns the policy for a primitive record component that has no value.
     *
     * @return the policy; {@link Missing#FAIL} unless set
     */
    public Missing missing() {
        return values.missing;
    }

    /**
     * Returns the request elements set with {@link #with(String, Object)}.
     *
     * @return the elements, by name, in the order they were first set
     */
    public Map<String, Object> elements() {
        return values.elements;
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
     * message names the key. A key that does not apply to the security, or that is not an override at all, is ignored
     * with no error. A value Bloomberg cannot read makes the fields it overrides disappear from the answer with no
     * error, so they look like fields with no data.
     *
     * @param key   the field mnemonic to override
     * @param value the value, sent as written
     * @return the new options
     * @throws IllegalArgumentException if the key has no letter or digit
     */
    public Ref override(String key, String value) {
        Map<String, String> o = new LinkedHashMap<>(values.overrides);
        o.put(Elements.overrideKey(key), value);
        return new Ref(new Values(o, values.missing, values.elements));
    }

    /**
     * Returns these options with the given policy for a primitive record component that has no value (see
     * {@link Missing}).
     *
     * @param m the policy
     * @return the new options
     */
    public Ref missing(Missing m) {
        return new Ref(new Values(values.overrides, m, values.elements));
    }

    /**
     * Returns these options with an element of Bloomberg's {@code ReferenceDataRequest} that this class has no method
     * for. Use it for a request option that Bloomberg supports and this class does not name.
     * <p>
     * The value is written as the element's type requires. It may be a boolean, a character, a number, a string, an
     * enum constant (its name is sent), a {@link java.time.LocalDate}, an {@link java.time.Instant} or an
     * {@link java.time.OffsetDateTime}. A list of these fills an array; a map of names to values fills a sequence.
     * Setting an element again replaces its value. An element Bloomberg does not know, or a value it cannot take, is
     * refused when the request is built, with an {@link IllegalArgumentException} naming it.
     *
     * @param element the element's name, as Bloomberg spells it
     * @param value   the element's value
     * @return the new options
     * @throws IllegalArgumentException if the value is null, of no kind above or a date outside the years 1 to
     *                                  9999, or the element is one the library writes itself: {@code securities},
     *                                  {@code fields} or {@code overrides}
     */
    public Ref with(String element, Object value) {
        return new Ref(new Values(values.overrides, values.missing,
                Elements.withRequestElement(values.elements, "a reference request", WRITTEN, element, value)));
    }

    @Override
    public boolean equals(@Nullable Object o) {
        return o instanceof Ref other && values.equals(other.values);
    }

    @Override
    public int hashCode() {
        return values.hashCode();
    }

    @Override
    public String toString() {
        return "Ref" + values.toString().substring("Values".length());
    }
}
