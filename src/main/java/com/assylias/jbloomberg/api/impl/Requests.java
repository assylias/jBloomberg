package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.Adjustment;
import com.assylias.jbloomberg.api.Bars;
import com.assylias.jbloomberg.api.Field;
import com.assylias.jbloomberg.api.History;
import com.assylias.jbloomberg.api.TickType;
import com.assylias.jbloomberg.api.Ticks;
import com.bloomberglp.blpapi.ConstantsList;
import com.bloomberglp.blpapi.Datetime;
import com.bloomberglp.blpapi.Element;
import com.bloomberglp.blpapi.Name;
import com.bloomberglp.blpapi.Request;
import com.bloomberglp.blpapi.Schema;
import com.bloomberglp.blpapi.SchemaElementDefinition;
import com.bloomberglp.blpapi.SchemaTypeDefinition;
import org.jspecify.annotations.Nullable;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Fills Bloomberg requests from the API's option types, which checked their own values when they were built, and
 * from the arguments of a request, which are checked here.
 */
final class Requests {

    static final DateTimeFormatter REQUEST_DATE = DateTimeFormatter.BASIC_ISO_DATE; // '20111203'

    private static final Instant FIRST = Instant.parse("0001-01-01T00:00:00Z");
    private static final Instant LAST = Instant.parse("9999-12-31T23:59:59.999999999Z");

    private static final Name SECURITIES = Name.getName("securities");
    private static final Name SECURITY = Name.getName("security");
    private static final Name FIELDS = Name.getName("fields");
    private static final Name OVERRIDES = Name.getName("overrides");
    private static final Name FIELD_ID = Name.getName("fieldId");
    private static final Name VALUE = Name.getName("value");
    private static final Name PERIODICITY_ADJUSTMENT = Name.getName("periodicityAdjustment");
    private static final Name PERIODICITY_SELECTION = Name.getName("periodicitySelection");
    private static final Name CURRENCY = Name.getName("currency");
    private static final Name NON_TRADING_DAY_FILL_OPTION = Name.getName("nonTradingDayFillOption");
    private static final Name NON_TRADING_DAY_FILL_METHOD = Name.getName("nonTradingDayFillMethod");
    private static final Name MAX_DATA_POINTS = Name.getName("maxDataPoints");
    private static final Name START_DATE = Name.getName("startDate");
    private static final Name END_DATE = Name.getName("endDate");
    private static final Name START_DATE_TIME = Name.getName("startDateTime");
    private static final Name END_DATE_TIME = Name.getName("endDateTime");
    private static final Name EVENT_TYPE = Name.getName("eventType");
    private static final Name EVENT_TYPES = Name.getName("eventTypes");
    private static final Name INTERVAL = Name.getName("interval");
    private static final Name GAP_FILL_INITIAL_BAR = Name.getName("gapFillInitialBar");
    private static final Name ADJUSTMENT_NORMAL = Name.getName("adjustmentNormal");
    private static final Name ADJUSTMENT_ABNORMAL = Name.getName("adjustmentAbnormal");
    private static final Name ADJUSTMENT_SPLIT = Name.getName("adjustmentSplit");
    private static final Name ADJUSTMENT_FOLLOW_DPDF = Name.getName("adjustmentFollowDPDF");
    private static final Name INCLUDE_CONDITION_CODES = Name.getName("includeConditionCodes");
    private static final Name INCLUDE_EXCHANGE_CODES = Name.getName("includeExchangeCodes");
    private static final Name ID = Name.getName("id");
    private static final Name RETURN_FIELD_DOCUMENTATION = Name.getName("returnFieldDocumentation");
    private static final Name SEARCH_SPEC = Name.getName("searchSpec");
    private static final Name USER_INFO = Name.getName("userInfo");
    private static final Name UUID = Name.getName("uuid");

    /**
     * The request element that asks Bloomberg for the entitlement ids of the data.
     */
    static final String RETURN_EIDS = "returnEids";

    private Requests() {
    }

    /**
     * Whether the elements set on a request's options ask for the entitlement ids of the data.
     */
    static boolean returnsEids(Map<String, Object> elements) {
        // Bloomberg sends an empty eidData for every security of a request that does not set returnEids, so the ids
        // are read only when it is set; with it, an equity's block holds one id and an index future's none: seen with
        // the Desktop API, blpapi 3.26.10.1, November 2026.
        // EntitlementIdsFactsTest.referenceAnswersCarryIdsForEquitiesAndNoneForAnIndexFuture checks it again.
        Object value = elements.get(RETURN_EIDS);
        return Boolean.TRUE.equals(value) || (value instanceof String s && s.equalsIgnoreCase("true"));
    }

    // ---- validation -----------------------------------------------------------------------------------------------

    /**
     * The securities of a call over a collection, which may be empty: a caller filtering its list may be left with
     * none, and the answer is then empty. A security given twice is asked for once.
     *
     * @throws NullPointerException     if the collection or any of its elements is null
     * @throws IllegalArgumentException if a security is an empty string
     */
    public static List<String> securities(Collection<String> securities) {
        if (securities == null) throw new NullPointerException("The collection of securities must not be null");
        for (String security : securities) {
            if (security == null) throw new NullPointerException("The list of securities must not contain null strings");
            security(security);
        }
        return List.copyOf(new LinkedHashSet<>(securities));
    }

    /**
     * Checks a collection of fields and returns an immutable copy of it.
     *
     * @throws NullPointerException     if the collection or any of its elements is null
     * @throws IllegalArgumentException if the collection is empty
     */
    public static List<Field<?>> fields(Collection<? extends Field<?>> fields) {
        if (fields == null) throw new NullPointerException("The collection of fields must not be null");
        if (fields.isEmpty()) throw new IllegalArgumentException("The list of fields must not be empty");
        for (Field<?> field : fields) {
            if (field == null) throw new NullPointerException("The list of fields must not contain null fields");
        }
        return List.copyOf(fields);
    }

    private static List<String> checkStrings(Collection<String> values, String what) {
        if (values == null) throw new NullPointerException("The collection of " + what + " must not be null");
        if (values.isEmpty()) throw new IllegalArgumentException("The list of " + what + " must not be empty");
        for (String value : values) {
            if (value == null) throw new NullPointerException("The list of " + what + " must not contain null strings");
            if (value.isEmpty()) throw new IllegalArgumentException("The list of " + what + " must not contain empty strings");
        }
        return List.copyOf(values);
    }

    public static String security(String security) {
        if (security == null) throw new NullPointerException("The security must not be null");
        if (security.isEmpty()) throw new IllegalArgumentException("The security must not be an empty string");
        return security;
    }

    /**
     * The text of a field search.
     *
     * @throws NullPointerException     if it is null
     * @throws IllegalArgumentException if it is blank
     */
    public static String searchText(String text) {
        if (text == null) throw new NullPointerException("The search text must not be null");
        if (text.isBlank()) throw new IllegalArgumentException("The search text must not be blank");
        return text;
    }

    // ---- grouping -------------------------------------------------------------------------------------------------

    /**
     * The fields grouped by the overrides they travel with: a field's own overrides, in the order they were set,
     * followed by the request's. Bloomberg has no per-field overrides on the wire, so each group is one request; a
     * field without overrides of its own shares the group of the request's overrides. Groups keep the order in which
     * their first field appeared. The keys are already normalised by {@link Field} and the option types.
     *
     * @throws IllegalArgumentException if a field and the request set one key to two values
     */
    public static Map<Map<String, String>, List<Field<?>>> groupByOverrides(Collection<? extends Field<?>> fields,
                                                                            Map<String, String> requestOverrides) {
        Map<Map<String, String>, List<Field<?>>> groups = new LinkedHashMap<>();
        for (Field<?> field : fields) {
            Map<String, String> merged = new LinkedHashMap<>(field.overrides());
            requestOverrides.forEach((key, value) -> {
                String own = merged.putIfAbsent(key, value);
                if (own != null && !own.equals(value)) {
                    throw new IllegalArgumentException("The override " + key + " is " + own + " on " + field.name()
                            + " and " + value + " on the request: Bloomberg applies one value to a whole request");
                }
            });
            groups.computeIfAbsent(Collections.unmodifiableMap(merged), k -> new ArrayList<>()).add(field);
        }
        return groups;
    }

    /**
     * Writes the names of the fields asked for, each once and in the order first asked for: several handles of one
     * field, differing only in scale or in the type they are read as, are one field on the wire.
     */
    private static void appendFields(Request request, Collection<? extends Field<?>> fields) {
        Set<String> names = new LinkedHashSet<>();
        for (Field<?> field : fields(fields)) names.add(field.name());
        for (String name : names) request.getElement(FIELDS).appendValue(name);
    }

    // ---- requests -------------------------------------------------------------------------------------------------

    /**
     * A ReferenceDataRequest with the overrides of one group (see {@link #groupByOverrides}) and the elements of the
     * caller's own.
     */
    public static void reference(Request request, Collection<String> securities, Collection<? extends Field<?>> fields,
                                 Map<String, String> overrides, Map<String, Object> elements) {
        reference(request, securities, fields, overrides);
        fill(request.asElement(), elements);
    }

    /**
     * A ReferenceDataRequest with no element of the caller's own.
     */
    public static void reference(Request request, Collection<String> securities, Collection<? extends Field<?>> fields,
                                 Map<String, String> overrides) {
        append(request, SECURITIES, securities(securities));
        appendFields(request, fields);
        overrides(request, overrides);
    }

    /**
     * A HistoricalDataRequest. The four adjustment elements come from the options' {@link Adjustment}, which says
     * whether the terminal's DPDF settings decide or the request does. The overrides are the merged ones of the
     * fields' group (see {@link #groupByOverrides}).
     */
    public static void history(Request request, Collection<String> securities, Collection<? extends Field<?>> fields,
                               History options, Map<String, String> overrides) {
        append(request, SECURITIES, securities(securities));
        appendFields(request, fields);
        overrides(request, overrides);

        request.set(PERIODICITY_ADJUSTMENT, options.periodAdjustment().name());
        request.set(PERIODICITY_SELECTION, options.periodicity().name());
        if (options.currency() != null) request.set(CURRENCY, options.currency().code());
        request.set(NON_TRADING_DAY_FILL_OPTION, options.days().name());
        request.set(NON_TRADING_DAY_FILL_METHOD, options.fill().name());
        options.maxPoints().ifPresent(n -> request.set(MAX_DATA_POINTS, n));
        adjustment(request, options.adjustment());
        request.set(START_DATE, options.from().format(REQUEST_DATE));
        request.set(END_DATE, options.to().format(REQUEST_DATE));
        fill(request.asElement(), options.elements());
    }

    /**
     * An IntradayBarRequest.
     */
    public static void bars(Request request, String security, Bars options) {
        request.set(SECURITY, security(security));
        request.set(START_DATE_TIME, BbDates.toDatetime(OffsetDateTime.ofInstant(options.from(), ZoneOffset.UTC)));
        request.set(END_DATE_TIME, BbDates.toDatetime(OffsetDateTime.ofInstant(options.to(), ZoneOffset.UTC)));
        // Bloomberg accepts BID_BEST and ASK_BEST as the event type of bars and returns bars (Desktop API, blpapi
        // 3.26.10.1, November 2026); IntradayBarFactsTest re-checks it.
        request.set(EVENT_TYPE, options.eventType().name());
        request.set(INTERVAL, (int) options.interval().toMinutes());
        request.set(GAP_FILL_INITIAL_BAR, options.fillInitialBar());
        adjustment(request, options.adjustment());
        fill(request.asElement(), options.elements());
    }

    /**
     * The four elements Bloomberg reads the adjustments from, in the order both requests write them.
     */
    private static void adjustment(Request request, Adjustment adjustment) {
        request.set(ADJUSTMENT_NORMAL, adjustment.types().contains(Adjustment.Type.NORMAL_DIVIDENDS));
        request.set(ADJUSTMENT_ABNORMAL, adjustment.types().contains(Adjustment.Type.ABNORMAL_DIVIDENDS));
        request.set(ADJUSTMENT_SPLIT, adjustment.types().contains(Adjustment.Type.SPLITS));
        request.set(ADJUSTMENT_FOLLOW_DPDF, adjustment.followsTerminalDefaults());
    }

    /**
     * An IntradayTickRequest.
     */
    public static void ticks(Request request, String security, Ticks options) {
        request.set(SECURITY, security(security));
        for (TickType type : options.types()) request.append(EVENT_TYPES, type.name());
        request.set(START_DATE_TIME, BbDates.toDatetime(OffsetDateTime.ofInstant(options.from(), ZoneOffset.UTC)));
        request.set(END_DATE_TIME, BbDates.toDatetime(OffsetDateTime.ofInstant(options.to(), ZoneOffset.UTC)));
        request.set(INCLUDE_CONDITION_CODES, options.conditionCodes());
        request.set(INCLUDE_EXCHANGE_CODES, options.exchangeCodes());
        fill(request.asElement(), options.elements());
    }

    /**
     * A FieldInfoRequest for the given field ids or mnemonics.
     */
    public static void fieldInfo(Request request, Collection<String> ids) {
        for (String id : checkStrings(ids, "field ids")) request.append(ID, id);
        request.set(RETURN_FIELD_DOCUMENTATION, false);
    }

    /**
     * A FieldSearchRequest.
     */
    public static void fieldSearch(Request request, String text) {
        request.set(SEARCH_SPEC, searchText(text));
    }

    /**
     * A UserEntitlementsRequest, which answers with the entitlement ids of a Server API user.
     */
    public static void userEntitlements(Request request, int uuid) {
        request.getElement(USER_INFO).setElement(UUID, uuid);
    }

    /**
     * Fills any request from a tree of values, each written as Bloomberg's definition of its element requires: a map
     * for a sequence or a choice, a list for an array, a scalar for anything else.
     * <ul>
     *     <li>A string goes to any scalar element as it is, for blpapi to convert.</li>
     *     <li>A boolean element takes a boolean, a character element a character.</li>
     *     <li>An integer element takes an integral number that fits its width; a floating-point element any finite
     *     number that fits its width.</li>
     *     <li>A string element takes a character, a boolean or a finite number as its text (a number in plain decimal
     *     digits), an enum constant as its name, a {@link LocalDate} as {@code yyyyMMdd}.</li>
     *     <li>A date element takes a {@link LocalDate}; a date-and-time element a {@link LocalDate}, an
     *     {@link Instant} or an {@link OffsetDateTime}; a date falls in the years 1 to 9999.</li>
     *     <li>A choice takes a map of one of its alternatives.</li>
     *     <li>An enumeration takes one of its values, as a string or an enum constant's name.</li>
     * </ul>
     *
     * @throws IllegalArgumentException naming the element, if the request has no such element, if a value or a list
     *                                  item is null or not of a kind its element takes, or if blpapi refuses it
     */
    public static void fill(Element target, Map<String, ?> body) {
        fill(target, body, "");
    }

    private static void fill(Element target, Map<?, ?> body, String parent) {
        if (body.isEmpty()) return;
        SchemaTypeDefinition type = target.typeDefinition();
        if (type.datatype() == Schema.Datatype.CHOICE && body.size() > 1) {
            String choice = parent.isEmpty() ? type.name().toString() : parent.substring(0, parent.length() - 1);
            throw new IllegalArgumentException("'" + choice + "' is a choice of one element, given " + body.size()
                    + ": " + body.keySet());
        }
        body.forEach((key, value) -> {
            if (!(key instanceof String name) || name.isBlank()) {
                throw new IllegalArgumentException("Request element names must be non-blank strings: '" + key + "'");
            }
            String path = parent + name;
            Name elementName = Name.getName(name);
            if (!type.hasElementDefinition(elementName)) {
                throw new IllegalArgumentException("Bloomberg's " + type.name() + " has no element '" + path + "'");
            }
            if (value == null) throw new IllegalArgumentException("The value of '" + path + "' must not be null");
            SchemaElementDefinition definition = type.getElementDefinition(elementName);
            SchemaTypeDefinition elementType = definition.typeDefinition();
            if (definition.maxValues() != 1) {
                if (!(value instanceof Collection<?> items)) {
                    throw new IllegalArgumentException("'" + path + "' is an array: give it a list, not " + describe(value));
                }
                Element array = blpapi(path, () -> child(target, elementName));
                int index = 0;
                for (Object item : items) {
                    String itemPath = path + "[" + index++ + "]";
                    if (isComplex(elementType)) {
                        fill(blpapi(itemPath, array::appendElement), map(itemPath, item), itemPath + ".");
                    } else {
                        Object scalar = scalar(itemPath, elementType, item);
                        blpapi(itemPath, () -> appendScalar(array, scalar));
                    }
                }
            } else if (isComplex(elementType)) {
                fill(blpapi(path, () -> child(target, elementName)), map(path, value), path + ".");
            } else {
                Object scalar = scalar(path, elementType, value);
                blpapi(path, () -> setScalar(target, elementName, scalar));
            }
        });
    }

    private static boolean isComplex(SchemaTypeDefinition type) {
        return type.datatype() == Schema.Datatype.SEQUENCE || type.datatype() == Schema.Datatype.CHOICE;
    }

    private static Element child(Element parent, Name name) {
        return parent.datatype() == Schema.Datatype.CHOICE ? parent.setChoice(name) : parent.getElement(name);
    }

    private static Map<?, ?> map(String path, @Nullable Object value) {
        if (value instanceof Map<?, ?> map) return map;
        if (value == null) throw new IllegalArgumentException("The value of '" + path + "' must not be null");
        throw new IllegalArgumentException("'" + path + "' holds elements: give it a map of their names to their values,"
                + " not " + describe(value));
    }

    /**
     * The value as blpapi takes it for an element of that type: a boolean, a character, an int, a long, a float, a
     * double, a string or a Datetime.
     */
    private static Object scalar(String path, SchemaTypeDefinition type, @Nullable Object value) {
        if (value == null) throw new IllegalArgumentException("The value of '" + path + "' must not be null");
        Object v = switch (value) {
            case Byte b -> (long) b;
            case Short s -> (long) s;
            case Integer i -> (long) i;
            case Long l -> l;
            case Float f when Float.isFinite(f) -> (double) f;
            case Double d when Double.isFinite(d) -> d;
            case Enum<?> e -> e.name();
            case Boolean b -> b;
            case Character c -> c;
            case String s -> s;
            case LocalDate d -> inBloombergYears(path, d, isBloombergYear(d.getYear()));
            case Instant i -> OffsetDateTime.ofInstant(inBloombergYears(path, i, !i.isBefore(FIRST) && !i.isAfter(LAST)),
                    ZoneOffset.UTC);
            case OffsetDateTime o -> inBloombergYears(path, o, isBloombergYear(o.getYear()));
            default -> throw new IllegalArgumentException("No request element can be written from "
                    + describe(value) + " (for '" + path + "')");
        };
        Schema.Datatype datatype = type.datatype();
        if (v instanceof String s && datatype != Schema.Datatype.ENUMERATION) return s;
        if (datatype == Schema.Datatype.BOOL && v instanceof Boolean) return v;
        if (datatype == Schema.Datatype.CHAR && v instanceof Character) return v;
        if (datatype == Schema.Datatype.INT32 && v instanceof Long l) {
            if (l != (int) (long) l) {
                throw new IllegalArgumentException("'" + path + "' is a 32-bit integer, which " + value + " does not fit");
            }
            return (int) (long) l;
        }
        if (datatype == Schema.Datatype.INT64 && v instanceof Long) return v;
        if (datatype == Schema.Datatype.FLOAT32 && v instanceof Number n) {
            float f = n.floatValue();
            if (Float.isInfinite(f)) {
                throw new IllegalArgumentException("'" + path + "' is a 32-bit floating-point number, which " + value
                        + " does not fit");
            }
            return f;
        }
        if (datatype == Schema.Datatype.FLOAT64 && v instanceof Number n) return n.doubleValue();
        if (datatype == Schema.Datatype.STRING) {
            switch (v) {
                case Boolean b -> { return b.toString(); }
                case Character c -> { return c.toString(); }
                case Long l -> { return l.toString(); }
                case Double d -> { return new BigDecimal(value.toString()).stripTrailingZeros().toPlainString(); }
                case LocalDate d -> { return d.format(REQUEST_DATE); }
                default -> { }
            }
        }
        if ((datatype == Schema.Datatype.DATE || datatype == Schema.Datatype.DATETIME) && v instanceof LocalDate d) {
            return new Datetime(d.getYear(), d.getMonthValue(), d.getDayOfMonth());
        }
        if (datatype == Schema.Datatype.DATETIME && v instanceof OffsetDateTime o) return BbDates.toDatetime(o);
        if (datatype == Schema.Datatype.ENUMERATION && v instanceof String s) {
            ConstantsList values = type.enumeration();
            List<String> names = new ArrayList<>();
            for (int i = 0; i < values.numConstants(); i++) names.add(values.constantAt(i).name().toString());
            if (names.contains(s)) return s;
            throw new IllegalArgumentException("'" + path + "' takes one of " + String.join(", ", names) + ", not " + s);
        }
        throw new IllegalArgumentException("'" + path + "' is a " + type.name() + " element, which cannot be written from "
                + describe(value));
    }

    private static boolean isBloombergYear(int year) {
        return year >= 1 && year <= 9999;
    }

    private static <V> V inBloombergYears(String path, V date, boolean inRange) {
        if (!inRange) {
            throw new IllegalArgumentException("'" + path + "' takes a date in the years 1 to 9999, not " + date);
        }
        return date;
    }

    private static String describe(Object value) {
        return "a " + value.getClass().getName() + " (" + value + ")";
    }

    private static Void setScalar(Element target, Name name, Object value) {
        Element element = child(target, name);
        switch (value) {
            case Boolean b -> element.setValue(b);
            case Character c -> element.setValue(c);
            case Integer i -> element.setValue(i);
            case Long l -> element.setValue(l);
            case Float f -> element.setValue(f);
            case Double d -> element.setValue(d);
            case String s -> element.setValue(s);
            case Datetime d -> element.setValue(d);
            default -> throw new IllegalStateException("Not a scalar: " + value);
        }
        return null;
    }

    private static Void appendScalar(Element array, Object value) {
        switch (value) {
            case Boolean b -> array.appendValue(b);
            case Character c -> array.appendValue(c);
            case Integer i -> array.appendValue(i);
            case Long l -> array.appendValue(l);
            case Float f -> array.appendValue(f);
            case Double d -> array.appendValue(d);
            case String s -> array.appendValue(s);
            case Datetime d -> array.appendValue(d);
            default -> throw new IllegalStateException("Not a scalar: " + value);
        }
        return null;
    }

    /**
     * A call of blpapi's on the element at that path, whose refusal (an element its definition of the request does
     * not have, a value it cannot convert) becomes an {@link IllegalArgumentException} naming the element.
     */
    private static <T> T blpapi(String path, java.util.function.Supplier<T> call) {
        try {
            return call.get();
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Bloomberg refused the request element '" + path + "': "
                    + e.getMessage(), e);
        }
    }

    // ---- helpers --------------------------------------------------------------------------------------------------

    private static void append(Request request, Name elementName, Collection<String> values) {
        Element element = request.getElement(elementName);
        for (String value : values) element.appendValue(value);
    }

    private static void overrides(Request request, Map<String, String> overrides) {
        if (overrides.isEmpty()) return;
        Element element = request.getElement(OVERRIDES);
        overrides.forEach((key, value) -> {
            Element override = element.appendElement();
            override.setElement(FIELD_ID, key);
            override.setElement(VALUE, value);
        });
    }
}
