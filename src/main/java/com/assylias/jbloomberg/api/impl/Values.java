package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.BloombergException;
import com.assylias.jbloomberg.api.Ccy;
import com.bloomberglp.blpapi.Datetime;
import com.bloomberglp.blpapi.Element;
import com.bloomberglp.blpapi.Schema;
import org.jspecify.annotations.Nullable;

import java.io.Serial;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Currency;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.StringJoiner;
import java.util.function.Consumer;

/**
 * Turns a Bloomberg {@code Element} into a Java value, and a Java value into the type a {@link
 * com.assylias.jbloomberg.api.Field} declares.
 * <p>
 * Two steps rather than one: Bloomberg's schema says what a value <i>is</i> (a float, a date, a sequence), the field
 * says what the caller <i>wants</i> ({@code Double}, {@code LocalDate}, a record). The first step is faithful to the
 * wire; the second is where a request's declared types are honoured, including the field's scale. A value the declared
 * type cannot hold exactly is an error, never another value: an integer type takes a whole number within its range, a
 * boolean one of Bloomberg's spellings of yes and no.
 * <p>
 * The two readings differ only in their times. {@link #REFERENCE} reads the answers of reference data, historical
 * data and raw requests, whose times carry no offset and are in the terminal's time zone (its TZDF setting):
 * {@code LocalTime} and {@code LocalDateTime}, which no component holding an instant accepts. {@link #GMT} reads
 * subscriptions, intraday ticks and intraday bars, which are asked for in GMT: a time without an offset is UTC.
 */
final class Values {

    /**
     * Reference data, historical data and raw requests: a time without an offset is local to the terminal.
     */
    static final Values REFERENCE = new Values(false);

    /**
     * Subscriptions, intraday ticks and intraday bars: a time without an offset is UTC.
     */
    static final Values GMT = new Values(true);

    /**
     * '2011-12-03', or '2011-12-03+00:00' since Bloomberg started adding an offset to some dates (issue 56).
     */
    private static final DateTimeFormatter BB_DATE = DateTimeFormatter.ISO_DATE;

    private static final int HOUR_AND_MINUTE = Datetime.HOUR | Datetime.MINUTE;

    private static final BigInteger LONG_MIN = BigInteger.valueOf(Long.MIN_VALUE);
    private static final BigInteger LONG_MAX = BigInteger.valueOf(Long.MAX_VALUE);

    private final boolean gmt;

    private Values(boolean gmt) {
        this.gmt = gmt;
    }

    /**
     * A value of a field that is a time on some days and a date on others, given to a component of the other shape:
     * the field has no value of the shape the component holds, which is a missing value rather than an unreadable one.
     */
    static final class OtherShape extends BloombergException {

        @Serial
        private static final long serialVersionUID = 1L;

        private OtherShape(String message) {
            super(message);
        }
    }

    /**
     * The value of an element as the most specific Java type its Bloomberg datatype allows: {@code Double},
     * {@code Float}, {@code Long}, {@code Integer}, {@code String}, {@code LocalDate}, a time as {@link #dateTimeOf}
     * says, {@code List<Object>} for arrays, {@code Map<String, Object>} for sequences.
     *
     * @return null when the element holds nothing: one sent without a value, or a date time with no part at all
     * @throws BloombergException if the element is of a datatype the library does not read, or holds a date time
     *                            that is not one (month 0, a year alone)
     */
    public @Nullable Object of(Element element) {
        if (element.isArray()) {
            List<@Nullable Object> list = new ArrayList<>(element.numValues());
            for (int i = 0; i < element.numValues(); i++) list.add(valueAt(element, i));
            return list;
        }
        if (element.isNull()) return null;
        Schema.Datatype type = element.datatype();
        if (type == Schema.Datatype.FLOAT64) return element.getValueAsFloat64();
        if (type == Schema.Datatype.FLOAT32) return element.getValueAsFloat32();
        if (type == Schema.Datatype.BOOL) return element.getValueAsBool();
        if (type == Schema.Datatype.CHAR) return element.getValueAsChar();
        if (type == Schema.Datatype.INT32) return element.getValueAsInt32();
        if (type == Schema.Datatype.INT64) return element.getValueAsInt64();
        if (type == Schema.Datatype.STRING) return element.getValueAsString();
        if (type == Schema.Datatype.ENUMERATION) return element.getValueAsString();
        if (type == Schema.Datatype.DATE || type == Schema.Datatype.TIME || type == Schema.Datatype.DATETIME) {
            // The datatype is not to be trusted: PROXY_TIME_OF_LAST_UPDATE_RT sends dates typed as times (issue 18).
            return dateTimeOf(element.getValueAsDatetime());
        }
        if (type == Schema.Datatype.SEQUENCE || type == Schema.Datatype.CHOICE) {
            Map<String, @Nullable Object> map = new LinkedHashMap<>();
            for (int i = 0; i < element.numElements(); i++) {
                Element child = element.getElement(i);
                map.put(child.name().toString(), of(child));
            }
            return map;
        }
        throw new BloombergException("Cannot read " + element.name() + ": its datatype, " + type
                + ", is not one the library reads");
    }

    /**
     * The index-th value of an array. An array reports the datatype of its values, a sequence for the rows of a
     * bulk field or an integer for an entitlement list, so it is read value by value as that datatype says.
     */
    private @Nullable Object valueAt(Element array, int index) {
        Schema.Datatype type = array.datatype();
        if (type == Schema.Datatype.FLOAT64) return array.getValueAsFloat64(index);
        if (type == Schema.Datatype.FLOAT32) return array.getValueAsFloat32(index);
        if (type == Schema.Datatype.BOOL) return array.getValueAsBool(index);
        if (type == Schema.Datatype.CHAR) return array.getValueAsChar(index);
        if (type == Schema.Datatype.INT32) return array.getValueAsInt32(index);
        if (type == Schema.Datatype.INT64) return array.getValueAsInt64(index);
        if (type == Schema.Datatype.STRING || type == Schema.Datatype.ENUMERATION) return array.getValueAsString(index);
        if (type == Schema.Datatype.DATE || type == Schema.Datatype.TIME || type == Schema.Datatype.DATETIME) {
            return dateTimeOf(array.getValueAsDatetime(index));
        }
        return of(array.getValueAsElement(index));
    }

    /**
     * A {@code LocalDate} when the value has a whole date, a time when it has an hour and a minute (seconds and
     * fractions are optional), both when it has both. A time with an offset keeps it ({@code OffsetTime},
     * {@code OffsetDateTime}); one without is UTC in the {@link #GMT} reading and a {@code LocalTime} or
     * {@code LocalDateTime} in the {@link #REFERENCE} one.
     */
    private @Nullable Object dateTimeOf(Datetime dt) {
        // A reference time without an offset is in the terminal's time zone (its TZDF setting), as Bloomberg's field
        // definitions say of LAST_UPDATE, and the request option useUTCTime changes nothing: with the setting on New
        // York a pair's LAST_UPDATE came back five hours before UTC with and without the option, and equal to UTC with
        // London. Seen with the Desktop API, blpapi 3.26.10.1, November 2026;
        // ReferenceDataFactsTest.referenceTimesFollowTheTerminalSettingAndUseUtcTimeChangesNothing checks it again.
        boolean date = dt.hasParts(Datetime.DATE);
        boolean time = dt.hasParts(HOUR_AND_MINUTE);
        boolean local = !gmt && !dt.hasParts(Datetime.TIME_ZONE_OFFSET);
        try {
            if (date && !time) return BbDates.toLocalDate(dt);
            if (date) return local ? BbDates.toLocalDateTime(dt) : BbDates.toOffsetDateTime(dt);
            if (time) return local ? BbDates.toLocalTime(dt) : BbDates.toOffsetTime(dt);
        } catch (DateTimeException e) {
            throw new BloombergException("Not a valid date time: " + dt + " (" + e.getMessage() + ")", e);
        }
        if ((dt.parts() & ~Datetime.TIME_ZONE_OFFSET) == 0) return null;
        throw new BloombergException("Neither a whole date nor a time: " + dt);
    }

    /**
     * A bulk row left out of a field, because it lacks a value its record requires ({@code MISSING_VALUE}) or holds
     * one that cannot be read or that its record refuses ({@code BAD_RESPONSE}); the message names each row.
     */
    record Dropped(String category, String message) {}

    /**
     * The value converted to the type the field declares, with its scale applied to numbers. A bulk row that cannot be
     * built fails the whole value.
     *
     * @param rowType the record type of a bulk field's rows, null for a scalar field
     * @throws BloombergException if the type cannot hold the value exactly
     */
    public <T> @Nullable T convert(@Nullable Object value, Class<T> target, double scale, @Nullable Class<?> rowType) {
        return convert(value, target, scale, rowType, dropped -> {
            throw new BloombergException(dropped.message());
        });
    }

    /**
     * The value converted as {@link #convert(Object, Class, double, Class)} does, except that a bulk row that cannot be
     * built is left out and handed to {@code dropped}, and the rows that can be are kept.
     *
     * @throws BloombergException if the type cannot hold the value, or a component of the row record matches no column
     *                            of any row
     */
    @SuppressWarnings("unchecked")
    public <T> @Nullable T convert(@Nullable Object value, Class<T> target, double scale, @Nullable Class<?> rowType,
                                   Consumer<Dropped> dropped) {
        if (value == null) return null;
        if (target == Object.class) return (T) value;
        if (List.class.isAssignableFrom(target)) return (T) toList(value, rowType, dropped);
        Object converted = scalar(value, target, scale);
        if (converted == null) {
            throw new BloombergException("Cannot convert " + describe(value) + " to " + target.getName());
        }
        return (T) converted;
    }

    private static String describe(Object value) {
        return value.getClass().getSimpleName() + " '" + value + "'";
    }

    private List<?> toList(Object value, @Nullable Class<?> rowType, Consumer<Dropped> dropped) {
        List<?> list;
        if (value instanceof List<?> l) {
            list = l;
        } else if (value instanceof Map<?, ?>) {
            // Bloomberg sends a bulk field with a single row as that row, not as a one-element array
            list = List.of(value);
        } else {
            throw new BloombergException("Cannot convert " + describe(value) + " to a List: it is a single value,"
                    + " neither an array nor the rows of a bulk field");
        }
        // An unmodifiable copy rather than List.copyOf: an array can hold a value that read back as null (a date time
        // with no part), and List.copyOf would reject the whole field for it.
        if (rowType == null || rowType == Object.class) {
            return Collections.unmodifiableList(new ArrayList<>(list));
        }
        if (rowType.isRecord()) return records(rowType.asSubclass(Record.class), list, dropped);
        List<@Nullable Object> rows = new ArrayList<>(list.size());
        for (Object row : list) rows.add(convert(row, rowType, 1d, null));
        return Collections.unmodifiableList(rows);
    }

    /**
     * The rows of a bulk field as records. A row that cannot be built is left out, and every row left out is reported,
     * one report per category naming each row (counted from 1) and why.
     */
    private List<?> records(Class<? extends Record> rowType, List<?> list, Consumer<Dropped> dropped) {
        List<Map<String, @Nullable Object>> rows = new ArrayList<>(list.size());
        for (Object row : list) rows.add(asMap(row));
        Records.checkColumns(rowType, rows);
        List<Object> kept = new ArrayList<>(rows.size());
        Map<String, StringJoiner> left = new LinkedHashMap<>();
        for (int i = 0; i < rows.size(); i++) {
            try {
                kept.add(Records.build(rowType, rows.get(i), this));
            } catch (BloombergException e) {
                String category = e instanceof Records.MissingCell ? Records.MISSING_VALUE : Responses.BAD_RESPONSE;
                left.computeIfAbsent(category, c -> new StringJoiner("; ", "rows left out: ", ""))
                        .add("row " + (i + 1) + " of " + rows.size() + ", " + e.getMessage());
            }
        }
        left.forEach((category, text) -> dropped.accept(new Dropped(category, text.toString())));
        return Collections.unmodifiableList(kept);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, @Nullable Object> asMap(@Nullable Object row) {
        if (row instanceof Map<?, ?> m) return (Map<String, @Nullable Object>) m;
        throw new BloombergException("A bulk field row must be a sequence but was " + row);
    }

    private @Nullable Object scalar(Object value, Class<?> target, double scale) {
        if (target == Currency.class) {
            throw new BloombergException("Cannot convert " + describe(value) + " to java.util.Currency, which would"
                    + " read Bloomberg's minor-unit codes as the major unit (GBp, pence, as GBP): declare "
                    + Ccy.class.getName() + " instead");
        }
        if (value instanceof Number n) return number(n, target, scale);
        if (target == String.class) return value instanceof Map<?, ?> || value instanceof List<?> ? null : String.valueOf(value);
        if (target.isInstance(value)) return value;
        if (target == Boolean.class || target == boolean.class) return booleanOf(value);
        if (target == Character.class || target == char.class) {
            if (value instanceof Character c) return c;
            return value instanceof String s && s.length() == 1 ? s.charAt(0) : null;
        }
        if (target == Ccy.class) return value instanceof String s ? ccy(s) : null;
        if (target.isEnum()) return value instanceof String s ? enumOf(target, s) : null;
        return temporal(value, target);
    }

    private static @Nullable Object number(Number n, Class<?> target, double scale) {
        if (target == Double.class || target == double.class) return asDouble(n) * scale;
        if (target == Float.class || target == float.class) {
            double scaled = asDouble(n) * scale;
            float narrowed = (float) scaled;
            if (Float.isInfinite(narrowed) && !Double.isInfinite(scaled)) {
                throw new BloombergException(scaled + " does not fit in a float: declare the component double");
            }
            return narrowed;
        }
        if (target == Number.class) return scale == 1d ? n : asDouble(n) * scale;
        if (target == String.class) return String.valueOf(n);
        if (target == BigDecimal.class) return plain(decimal(n, scale, "BigDecimal"));
        if (target == Long.class || target == long.class) return whole(n, scale, "long", LONG_MIN, LONG_MAX).longValue();
        if (target == Integer.class || target == int.class) {
            return whole(n, scale, "int", BigInteger.valueOf(Integer.MIN_VALUE), BigInteger.valueOf(Integer.MAX_VALUE)).intValue();
        }
        if (target == Short.class || target == short.class) {
            return whole(n, scale, "short", BigInteger.valueOf(Short.MIN_VALUE), BigInteger.valueOf(Short.MAX_VALUE)).shortValue();
        }
        if (target == Byte.class || target == byte.class) {
            return whole(n, scale, "byte", BigInteger.valueOf(Byte.MIN_VALUE), BigInteger.valueOf(Byte.MAX_VALUE)).byteValue();
        }
        return null;
    }

    /**
     * A 32-bit float as the decimal it prints as, so that {@code 1.23f} is {@code 1.23} and not
     * {@code 1.2300000190734863}, its binary value.
     */
    private static double asDouble(Number n) {
        return n instanceof Float f ? Double.parseDouble(Float.toString(f)) : n.doubleValue();
    }

    /**
     * A number as a decimal: an integer exactly, a double as the shortest decimal that reads back as it ({@code 0.52},
     * not its binary value {@code 0.520000000000000017763568394002504646778106689453125}). Scaled in decimal, so that
     * a scaled value carries no binary noise.
     */
    private static BigDecimal decimal(Number n, double scale, String type) {
        BigDecimal value;
        if (n instanceof BigDecimal d) {
            value = d;
        } else if (n instanceof BigInteger i) {
            value = new BigDecimal(i);
        } else if (n instanceof Long || n instanceof Integer || n instanceof Short || n instanceof Byte) {
            value = BigDecimal.valueOf(n.longValue());
        } else {
            double d = asDouble(n);
            if (!Double.isFinite(d)) {
                throw new BloombergException(d + " is not a number a " + type
                        + " can hold: declare the component double");
            }
            value = BigDecimal.valueOf(d);
        }
        return scale == 1d ? value : value.multiply(BigDecimal.valueOf(scale));
    }

    /**
     * The decimal with no zero after the point, so that a whole double equals the integer of the same value:
     * {@code 100.0} is {@code 100}, and {@code 1.0E+7}, which a double's decimal form gives, is {@code 10000000}.
     */
    private static BigDecimal plain(BigDecimal value) {
        BigDecimal stripped = value.stripTrailingZeros();
        return stripped.scale() < 0 ? stripped.setScale(0) : stripped;
    }

    private static BigInteger whole(Number n, double scale, String type, BigInteger min, BigInteger max) {
        BigDecimal value = decimal(n, scale, type);
        String shown = value.stripTrailingZeros().toPlainString() + (scale == 1d ? "" : " (" + n + " scaled by " + scale + ")");
        BigInteger whole;
        try {
            whole = value.toBigIntegerExact();
        } catch (ArithmeticException e) {
            throw new BloombergException(shown + " is not a whole number, which a " + type
                    + " cannot hold: declare the component double");
        }
        if (whole.compareTo(min) < 0 || whole.compareTo(max) > 0) {
            throw new BloombergException(shown + " does not fit in a " + type + ": declare the component "
                    + (type.equals("long") ? "double or BigDecimal" : "long"));
        }
        return whole;
    }

    /**
     * Bloomberg's yes and no: a real-time boolean arrives as a {@code BOOL}, a reference one as a {@code CHAR}
     * {@code 'Y'} or {@code 'N'}; {@code T}, {@code F}, {@code YES}, {@code NO}, {@code TRUE} and {@code FALSE} are
     * read too, in any case and trimmed. Anything else is not a boolean.
     */
    private static @Nullable Boolean booleanOf(Object value) {
        if (value instanceof Boolean b) return b;
        String s;
        if (value instanceof Character c) {
            s = String.valueOf(c);
        } else if (value instanceof String string) {
            s = string;
        } else {
            return null;
        }
        return switch (s.trim().toUpperCase(Locale.ROOT)) {
            case "Y", "YES", "T", "TRUE" -> Boolean.TRUE;
            case "N", "NO", "F", "FALSE" -> Boolean.FALSE;
            default -> null;
        };
    }

    private static @Nullable Ccy ccy(String code) {
        try {
            return Ccy.of(code.trim());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static @Nullable Object enumOf(Class<?> target, String name) {
        for (Object constant : target.getEnumConstants()) {
            if (((Enum<?>) constant).name().equalsIgnoreCase(name)) return constant;
        }
        return null;
    }

    /**
     * A date or a time as the declared type. In the {@link #REFERENCE} reading a date or a time without an offset is
     * the terminal's, so a type holding an instant refuses it rather than guess the offset. A field Bloomberg sends as
     * a time of day on some days and as a date on others, given to a {@code LocalDate}, a {@code LocalTime} or, in the
     * {@link #GMT} reading, an {@code OffsetTime} of the other shape, has no value of that shape: {@link OtherShape}.
     * A date written as text reads as a date for every type a date converts to.
     */
    private @Nullable Object temporal(Object value, Class<?> target) {
        Object dated = value instanceof String s
                && (target == LocalDate.class || target == OffsetDateTime.class || target == Instant.class)
                ? parseDate(s) : value;
        if (dated == null) return null;
        if (!gmt && (target == Instant.class || target == OffsetDateTime.class || target == OffsetTime.class)
                && (dated instanceof LocalDate || dated instanceof LocalDateTime || dated instanceof LocalTime)) {
            throw new BloombergException(describe(value) + " is in the terminal's time zone (its TZDF setting), as"
                    + " Bloomberg's field definitions state, and Bloomberg sends no offset with it: declare the component "
                    + dated.getClass().getSimpleName() + " or Temporal, not " + target.getSimpleName());
        }
        if (target == LocalDate.class) {
            if (dated instanceof LocalDate d) return d;
            if (dated instanceof OffsetDateTime odt) return odt.toLocalDate();
            if (dated instanceof LocalDateTime ldt) return ldt.toLocalDate();
            if (dated instanceof LocalTime || dated instanceof OffsetTime) throw otherShape(value, "a time of day", target);
            return null;
        }
        if (target == LocalTime.class) {
            if (dated instanceof OffsetTime ot) return ot.toLocalTime();
            if (dated instanceof OffsetDateTime odt) return odt.toLocalTime();
            if (dated instanceof LocalDateTime ldt) return ldt.toLocalTime();
            if (dated instanceof LocalDate) throw otherShape(value, "a date", target);
            return null;
        }
        if (target == OffsetDateTime.class) {
            if (dated instanceof LocalDate d) return d.atStartOfDay().atOffset(ZoneOffset.UTC);
            if (dated instanceof Instant i) return i.atOffset(ZoneOffset.UTC);
            return null;
        }
        if (target == Instant.class) {
            if (dated instanceof OffsetDateTime odt) return odt.toInstant();
            if (dated instanceof LocalDate d) return d.atStartOfDay().toInstant(ZoneOffset.UTC);
            return null;
        }
        if (target == LocalDateTime.class) {
            return dated instanceof OffsetDateTime odt ? odt.toLocalDateTime() : null;
        }
        if (target == OffsetTime.class) {
            if (dated instanceof OffsetDateTime odt) return odt.toOffsetTime();
            if (dated instanceof LocalDate) throw otherShape(value, "a date", target);
            return null;
        }
        return null;
    }

    private static OtherShape otherShape(Object value, String shape, Class<?> target) {
        return new OtherShape("Bloomberg sent " + describe(value) + ", " + shape + ", which a " + target.getSimpleName()
                + " does not hold: some time fields are a time of day when the value is from today and a date"
                + " otherwise; declare the component Temporal to receive either");
    }

    /**
     * Bloomberg's response dates: '2021-01-01' and, since 2022, '2021-01-01+00:00'.
     */
    public static @Nullable LocalDate parseDate(String date) {
        try {
            return BB_DATE.parse(date, LocalDate::from);
        } catch (DateTimeParseException e) {
            return null;
        }
    }
}
