package com.assylias.jbloomberg.api;

import org.jspecify.annotations.Nullable;

import java.io.Serializable;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * A typed handle for a Bloomberg field: its name, the Java type its values are read as, any overrides of its own, and
 * a factor that numeric values are multiplied by.
 * <p>
 * A field is one piece of data Bloomberg holds about a security, named by a mnemonic such as {@code PX_LAST} (the last
 * price). A scalar field has one value. A bulk field has a table of rows, such as {@code DVD_HIST} (the dividend
 * history). An override is a field set in the request that changes how Bloomberg computes the field, such as
 * {@code EQY_FUND_CRNCY} for the currency.
 * <p>
 * Create a scalar field with {@link #of(String, Class)}, and a bulk field with {@link #bulk(String, Class)} or
 * {@link #bulkRows(String)}. For example: {@code Field.of("EQY_SH_OUT", Double.class).scaled(1e6)}.
 * <p>
 * A field is immutable. Two fields are equal when their normalised names, types, row types, overrides and scales are
 * equal.
 *
 * <h2>Dates and times</h2>
 * A time in a reference or historical answer is in the terminal's time zone (its {@code TZDF} setting), as Bloomberg's
 * field definitions state. Bloomberg sends it without an offset, so it is a {@link java.time.LocalTime} or a
 * {@link java.time.LocalDateTime}. A field declared {@link java.time.Instant}, {@link java.time.OffsetDateTime} or
 * {@link java.time.OffsetTime} fails for it, with a {@code BAD_RESPONSE} saying why. A subscription's times are UTC,
 * and an {@code Instant} reads them.
 * <p>
 * Some time fields, such as {@code LAST_UPDATE} and {@code LAST_UPDATE_BID_RT}, arrive as a time of day when the value
 * is from today, and as a date otherwise. A field declared {@link java.time.temporal.Temporal} or {@code Object}
 * receives either. A field declared {@link java.time.LocalTime} or {@link java.time.LocalDate}, or on a subscription
 * {@link java.time.OffsetTime}, has no value when the other shape arrives, which is reported as a
 * {@code MISSING_VALUE} {@link FieldError}. Text fields such as {@code TIME} in a reference answer are strings.
 *
 * @param <T>       the Java type of the field's values
 * @param name      the normalised Bloomberg field name (for example, {@code "px last"} becomes {@code "PX_LAST"})
 * @param type      the Java type values are converted to ({@code List.class} for a bulk field); a primitive class is
 *                  replaced by its boxed class ({@code boolean.class} by {@code Boolean.class})
 * @param rowType   the type of a bulk field's rows (a record, or {@code Map} for {@link #bulkRows(String)}), or
 *                  {@code null} for a scalar field
 * @param overrides the overrides of this field only, keys normalised as field names are, in the order they were set
 *                  (see {@link #override(String, String)})
 * @param scale     the factor that numeric values are multiplied by on conversion
 */
public record Field<T>(String name, Class<T> type, @Nullable Class<?> rowType, Map<String, String> overrides, double scale) implements Serializable {

    private static final Map<Class<?>, Class<?>> BOXED = Map.of(boolean.class, Boolean.class, char.class,
            Character.class, byte.class, Byte.class, short.class, Short.class, int.class, Integer.class, long.class,
            Long.class, float.class, Float.class, double.class, Double.class);

    /**
     * Creates a field, normalising its name and override keys, and boxing a primitive type. Prefer the factories
     * {@link #of(String, Class)}, {@link #bulk(String, Class)} and {@link #bulkRows(String)}.
     *
     * @param name      the Bloomberg field name, in any spelling {@link #normalise(String)} accepts
     * @param type      the Java type values are converted to
     * @param rowType   the type of a bulk field's rows, or {@code null} for a scalar field
     * @param overrides the overrides of this field only
     * @param scale     the factor that numeric values are multiplied by
     * @throws IllegalArgumentException if the name or an override key has no letter or digit, two spellings of one
     *                                  override key have two values, the scale is 0 or not finite, a scale other than
     *                                  1 is given to a type that is not numeric, or a row type to a type that is not
     *                                  a {@code List}
     */
    @SuppressWarnings("unchecked")
    public Field {
        Objects.requireNonNull(name, "The name of a field must not be null");
        String normalised = normalise(name);
        if (normalised.isEmpty()) {
            throw new IllegalArgumentException("A field name must have a letter or a digit but was '" + name + "'");
        }
        name = normalised;
        Objects.requireNonNull(type, "The type of a field must not be null");
        type = (Class<T>) BOXED.getOrDefault(type, type);
        if (scale == 0 || !Double.isFinite(scale)) {
            throw new IllegalArgumentException("The scale of " + name + " must be a finite number other than 0 but was "
                    + scale);
        }
        if (scale != 1d && !Number.class.isAssignableFrom(type)) {
            throw new IllegalArgumentException(name + " is not numeric (" + type.getSimpleName() + "): it cannot be scaled");
        }
        if (rowType != null && !List.class.isAssignableFrom(type)) {
            throw new IllegalArgumentException(name + " has rows of " + rowType.getSimpleName() + " but is read as "
                    + type.getSimpleName() + ": only a List has rows");
        }
        overrides = Elements.overrides(overrides);
    }

    /**
     * Creates a scalar field whose values are read as the given type. A primitive class reads as its boxed class.
     *
     * @param <T>  the Java type of the field's values
     * @param name the Bloomberg field name, e.g. {@code "PX_LAST"}
     * @param type the Java type to read values as (see the package documentation for the types allowed)
     * @return the field
     */
    public static <T> Field<T> of(String name, Class<T> type) {
        return new Field<>(name, type, null, Map.of(), 1d);
    }

    /**
     * Creates a bulk field whose rows are read as records of the given type. Each column fills the record component of
     * the same normalised name.
     *
     * @param <E>     the record type of a row
     * @param name    the Bloomberg field name, e.g. {@code "DVD_HIST"}
     * @param rowType the record class of a row
     * @return the field, whose value is the list of rows
     */
    @SuppressWarnings("unchecked")
    public static <E extends Record> Field<List<E>> bulk(String name, Class<E> rowType) {
        return new Field<>(name, (Class<List<E>>) (Class<?>) List.class, rowType, Map.of(), 1d);
    }

    /**
     * Creates a bulk field whose rows are read as maps, as Bloomberg sends them. Use it instead of
     * {@link #bulk(String, Class)} when the columns are not known in advance.
     * <p>
     * Each row is a map from each column's name, spelt as Bloomberg spells it ({@code "Ex-Date"}), to its value, in
     * Bloomberg's column order. A bulk field with one row is a list of one map.
     *
     * @param name the Bloomberg field name, e.g. {@code "DVD_HIST"}
     * @return the field, whose value is the list of rows
     */
    @SuppressWarnings("unchecked")
    public static Field<List<Map<String, @Nullable Object>>> bulkRows(String name) {
        return new Field<>(name, (Class<List<Map<String, @Nullable Object>>>) (Class<?>) List.class, Map.class, Map.of(), 1d);
    }

    /**
     * Normalises a field or column name: upper case, letters and digits only, words separated by single underscores.
     * <p>
     * For example, {@code "px last"}, {@code "PX_LAST"} and {@code "Px_Last"} all normalise to {@code "PX_LAST"}. Bulk
     * column names such as {@code "Index Member"} and {@code "Ex-Date"} normalise to {@code "INDEX_MEMBER"} and
     * {@code "EX_DATE"}.
     *
     * @param name the name, in any spelling
     * @return the normalised name; empty if the name has no letter or digit
     */
    public static String normalise(String name) {
        String trimmed = name.trim().toUpperCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder(trimmed.length());
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (Character.isLetterOrDigit(c)) {
                sb.append(c);
            } else if (!sb.isEmpty() && sb.charAt(sb.length() - 1) != '_') {
                sb.append('_');
            }
        }
        while (!sb.isEmpty() && sb.charAt(sb.length() - 1) == '_') sb.setLength(sb.length() - 1);
        return sb.toString();
    }

    /**
     * Returns the same field with one more override, e.g. {@code BEST_EPS.override("BEST_FPERIOD_OVERRIDE", "1FY")}.
     * <p>
     * The key is a field mnemonic, normalised as a field name is: {@code "best fperiod override"} is
     * {@code BEST_FPERIOD_OVERRIDE}. The value is sent as written. Setting a key again replaces its value.
     * <p>
     * Bloomberg applies overrides to a whole request, not to one field. So the library groups the fields of a call by
     * their overrides, and each set of overrides costs one more request. The request's own overrides
     * ({@link Ref#override}, {@link History#override}) apply to every group. When this field and the request set one
     * key to different values, the call throws an {@link IllegalArgumentException} naming the key and both values.
     * <p>
     * Bloomberg checks little. Only a key it does not know fails the request, with a {@link RequestException}. A key
     * that does not apply to the security, or that is not an override at all, is ignored with no error. A value
     * Bloomberg cannot read makes this field disappear from the answer with no error, so it looks like a field with no
     * data.
     *
     * @param key   the override field's mnemonic
     * @param value the override value
     * @return a new field with the override
     * @throws IllegalArgumentException if the key has no letter or digit
     */
    public Field<T> override(String key, String value) {
        Map<String, String> o = new LinkedHashMap<>(overrides);
        o.put(Elements.overrideKey(key), Objects.requireNonNull(value, "The override " + key + " must not have a null value"));
        return new Field<>(name, type, rowType, o, scale);
    }

    /**
     * Returns the same field with its numeric values multiplied by the given factor. For example,
     * {@code EQY_SH_OUT.scaled(1e6)} gives a number of shares instead of millions. The factor replaces any factor set
     * before.
     *
     * @param factor the factor, e.g. {@code 1e6} to read millions as units
     * @return a new field with the factor
     * @throws IllegalArgumentException if the field is not numeric, or the factor is 0 or not a finite number
     */
    public Field<T> scaled(double factor) {
        if (!Number.class.isAssignableFrom(type)) {
            throw new IllegalArgumentException(name + " is not numeric (" + type.getSimpleName() + "): it cannot be scaled");
        }
        return new Field<>(name, type, rowType, overrides, factor);
    }

    /**
     * Tells whether this is a bulk field, whose value is a table of rows.
     *
     * @return true if this is a bulk field
     */
    public boolean isBulk() {
        return rowType != null;
    }

    /**
     * Returns the name, the overrides in the order they were set, the scale when it is not 1, and the type values are
     * read as. For example: {@code BEST_EPS{BEST_FPERIOD_OVERRIDE=1FY} (Double)} or {@code DVD_HIST (List<Dividend>)}.
     *
     * @return the description of the field
     */
    @Override
    public String toString() {
        String read = rowType == null ? type.getSimpleName() : "List<" + rowType.getSimpleName() + ">";
        return name + (overrides.isEmpty() ? "" : overrides.toString()) + (scale == 1d ? "" : " x" + scale)
                + " (" + read + ")";
    }

    /**
     * What Bloomberg's field service ({@code //blp/apiflds}) says about a field, as
     * {@link BloombergSession#fieldInfo(String)} and {@link BloombergSession#fieldSearch(String)} return it.
     *
     * @param name        the field id, e.g. {@code PX_LAST}
     * @param mnemonic    the mnemonic, usually the same as the name
     * @param description Bloomberg's short description
     * @param type        the Java type to declare the field with to receive its values: {@code LocalDate} for a date,
     *                    {@code Temporal} for a time (see {@link Field}), {@code List} for a bulk field
     * @param categories  Bloomberg's category names
     * @param bulk        true for a field whose values are tables
     * @param overrides   the override fields Bloomberg accepts for this field
     */
    public record Info(String name, String mnemonic, String description, Class<?> type, List<String> categories,
                       boolean bulk, List<String> overrides) {}

    /**
     * Names the Bloomberg field that a record component maps to. Use it when the library cannot derive the field name
     * from the component name, or derives the wrong one.
     * <p>
     * Without this annotation, the name is derived as follows:
     * <ul>
     *   <li>A name containing {@code _} is only upper-cased: {@code px_last} is {@code PX_LAST}.</li>
     *   <li>Otherwise, a word starts before a capital that follows a lower-case letter ({@code pxLast} is
     *       {@code PX_LAST}); before a capital that follows a capital or a digit and is followed by a lower-case
     *       letter ({@code EPSGrowth} is {@code EPS_GROWTH}, {@code px1Day} is {@code PX_1_DAY}); and before a digit
     *       that follows a letter ({@code volatility30d} is {@code VOLATILITY_30D}). Then the whole name is
     *       upper-cased.</li>
     * </ul>
     * So {@code bestEPS} is {@code BEST_EPS}, {@code idISIN} is {@code ID_ISIN}, {@code pxLastEOD} is
     * {@code PX_LAST_EOD} and {@code chgPct1D} is {@code CHG_PCT_1D}. A lone capital before an acronym joins it:
     * {@code aBC} is {@code A_BC}. A name with a word boundary between a digit and a capital followed by another
     * capital cannot be derived; name such a field with this annotation.
     */
    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.RECORD_COMPONENT)
    public @interface Name {
        /**
         * Returns the Bloomberg field name.
         *
         * @return the field name, in any spelling {@link Field#normalise(String)} accepts
         */
        String value();
    }


    /**
     * Multiplies the numeric values of the Bloomberg field that a record component maps to by the given factor, e.g.
     * {@code @Field.Scale(1e6)}.
     */
    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.RECORD_COMPONENT)
    public @interface Scale {
        /**
         * Returns the factor.
         *
         * @return the factor that numeric values are multiplied by
         */
        double value();
    }
}
