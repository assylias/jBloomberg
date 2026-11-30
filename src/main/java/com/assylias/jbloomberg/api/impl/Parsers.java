package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.Bar;
import com.assylias.jbloomberg.api.BloombergDataException;
import com.assylias.jbloomberg.api.BloombergException;
import com.assylias.jbloomberg.api.DataError;
import com.assylias.jbloomberg.api.Field;
import com.assylias.jbloomberg.api.FieldData;
import com.assylias.jbloomberg.api.Missing;
import com.assylias.jbloomberg.api.RequestException;
import com.assylias.jbloomberg.api.Result;
import com.assylias.jbloomberg.api.Tick;
import com.assylias.jbloomberg.api.TickType;
import com.bloomberglp.blpapi.Datetime;
import com.bloomberglp.blpapi.Element;
import com.bloomberglp.blpapi.Name;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.Temporal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NavigableMap;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;

/**
 * One parser per request type. Each is fed the response messages as they arrive and holds only what the caller asked
 * for, one {@link FieldData} per security, one series per field, never the messages themselves.
 * <p>
 * A reference or historical parser accepts the responses of several requests, one per override group, and merges
 * them: {@code add(response, requested)} names the fields the response answers, so that two handles for the same
 * field with different overrides each receive their own value.
 * <p>
 * The historical and intraday parsers also come in a streaming flavour: {@link Historical#drain()} hands over what the
 * last message added and forgets it, and {@link Bars#stream(Element, Records.ByElement, Missing)} and
 * {@link Ticks#stream(Element)} iterate the elements of a message one at a time without accumulating them, so that
 * what is held is one message rather than the response so far.
 */
final class Parsers {

    private Parsers() {
    }

    /**
     * A ReferenceDataRequest response: one {@link FieldData} per security.
     */
    public static final class Reference {

        private final List<Field<?>> requested;
        private final Map<String, Map<Field<?>, @Nullable Object>> valuesBySecurity = new LinkedHashMap<>();
        private final List<DataError> errors = Responses.newErrors();
        private final @Nullable Map<String, Set<Integer>> eids;

        public Reference(List<Field<?>> requested) {
            this(requested, false);
        }

        /**
         * @param eids whether the request asked for the entitlement ids of the data, which are then read
         */
        public Reference(List<Field<?>> requested, boolean eids) {
            this.requested = requested;
            this.eids = eids ? new LinkedHashMap<>() : null;
        }

        public void add(Element response) {
            add(response, requested);
        }

        /**
         * Reads one response of reference data into the result.
         *
         * @param requested the fields this response answers: those of the request that produced it
         */
        public void add(Element response, List<Field<?>> requested) {
            if (Responses.responseError(response, null, errors)) return;
            if (!response.hasElement(Responses.SECURITY_DATA, true)) return;
            Element array = response.getElement(Responses.SECURITY_DATA);
            for (int i = 0; i < array.numValues(); i++) {
                Element block = array.getValueAsElement(i);
                if (eids != null) Responses.eids(block, eids);
                Responses.securityData(block, requested, errors,
                        (security, fieldData, refused) -> values(security, fieldData, requested, refused));
            }
        }

        private void values(String security, @Nullable Element fieldData, List<Field<?>> requested, Set<String> refused) {
            Map<Field<?>, @Nullable Object> values = valuesBySecurity.computeIfAbsent(security, s -> new LinkedHashMap<>());
            if (fieldData != null) values.putAll(Responses.values(fieldData, requested, security, refused, errors));
        }

        public Result<Map<String, FieldData>> result() {
            Map<String, FieldData> data = new LinkedHashMap<>();
            valuesBySecurity.forEach((String security, Map<Field<?>, @Nullable Object> values) -> {
                Responses.ForSecurity forSecurity = Responses.ForSecurity.of(security, errors);
                data.put(security, forSecurity.data(security, values));
            });
            return new Result<>(Collections.unmodifiableMap(data), errors, eids == null ? Map.of() : eids);
        }
    }

    /**
     * A HistoricalDataRequest response: one series per security and field. The response carries a single security, but
     * a batched request sends several, so the parser keys by security anyway.
     */
    public static final class Historical {

        private final List<Field<?>> requested;
        private final Map<String, NavigableMap<LocalDate, Map<Field<?>, @Nullable Object>>> series = new LinkedHashMap<>();
        private final List<DataError> errors = Responses.newErrors();
        private final @Nullable Map<String, Set<Integer>> eids;

        public Historical(List<Field<?>> requested) {
            this(requested, false);
        }

        /**
         * @param eids whether the request asked for the entitlement ids of the data, which are then read
         */
        public Historical(List<Field<?>> requested, boolean eids) {
            this.requested = requested;
            this.eids = eids ? new LinkedHashMap<>() : null;
        }

        public void add(Element response) {
            add(response, requested);
        }

        /**
         * Reads one response of historical data into the result.
         *
         * @param requested the fields this response answers: those of the request that produced it
         */
        public void add(Element response, List<Field<?>> requested) {
            if (Responses.responseError(response, null, errors)) return;
            if (!response.hasElement(Responses.SECURITY_DATA, true)) return;
            Element securityData = response.getElement(Responses.SECURITY_DATA);
            if (securityData.isArray()) {
                for (int i = 0; i < securityData.numValues(); i++) {
                    Element block = securityData.getValueAsElement(i);
                    if (eids != null) Responses.eids(block, eids);
                    Responses.securityData(block, requested, errors,
                            (security, fieldData, refused) -> rows(security, fieldData, requested, refused));
                }
            } else {
                if (eids != null) Responses.eids(securityData, eids);
                Responses.securityData(securityData, requested, errors,
                        (security, fieldData, refused) -> rows(security, fieldData, requested, refused));
            }
        }

        private void rows(String security, @Nullable Element fieldDataArray, List<Field<?>> requested, Set<String> refused) {
            NavigableMap<LocalDate, Map<Field<?>, @Nullable Object>> byDate =
                    series.computeIfAbsent(security, s -> new TreeMap<>());
            if (fieldDataArray == null) return;
            Responses.DatedErrors dated = new Responses.DatedErrors();
            for (int i = 0; i < fieldDataArray.numValues(); i++) {
                Element fieldData = fieldDataArray.getValueAsElement(i);
                LocalDate date = date(fieldData);
                if (date == null) {
                    BloombergException noDate = new BloombergException("a row has no readable date: " + fieldData);
                    for (Field<?> field : requested) {
                        if (!refused.contains(field.name())) Responses.badResponse(security, field, null, noDate, dated);
                    }
                    continue;
                }
                for (int j = 0; j < fieldData.numElements(); j++) {
                    Element element = fieldData.getElement(j);
                    if (Responses.DATE.equals(element.name()) || element.isNull()) continue;
                    if (refused.contains(element.name().toString())) continue;
                    Responses.convert(element, requested, security, date, dated,
                            (field, value) -> byDate.computeIfAbsent(date, d -> new LinkedHashMap<>()).put(field, value));
                }
            }
            dated.flush(errors);
        }

        /**
         * The date of a row, read as a date whatever its spelling: Bloomberg has added an offset to it before (issue
         * 56), and any time part is ignored.
         *
         * @return null when the row has no date or one that is not a valid date
         */
        private static @Nullable LocalDate date(Element fieldData) {
            if (!fieldData.hasElement(Responses.DATE, true)) return null;
            Datetime date = fieldData.getElement(Responses.DATE).getValueAsDatetime();
            if (!date.hasParts(Datetime.DATE)) return null;
            try {
                return BbDates.toLocalDate(date);
            } catch (DateTimeException e) {
                return null;
            }
        }

        /**
         * The series of one field, by security. A security Bloomberg answered for but with no value for this field
         * gets an empty map rather than no entry, so a caller can tell "no data" from "not asked".
         */
        @SuppressWarnings("unchecked")
        public <T> Result<Map<String, NavigableMap<LocalDate, T>>> result(Field<T> field) {
            Map<String, NavigableMap<LocalDate, T>> out = new LinkedHashMap<>();
            series.forEach((security, byDate) -> {
                NavigableMap<LocalDate, T> dates = new TreeMap<>();
                byDate.forEach((date, byField) -> {
                    T value = (T) byField.get(field);
                    if (value != null) dates.put(date, value);
                });
                out.put(security, Collections.unmodifiableNavigableMap(dates));
            });
            return new Result<>(Collections.unmodifiableMap(out), errors, eids());
        }

        /**
         * The rows read since the last drain, which the caller then forgets: the streaming half of the parser.
         * <p>
         * Bloomberg sends a historical response one security at a time, and a large one in several parts, so a
         * streaming caller must be handed what the last message added and nothing else: {@link #byDate()} would
         * hand it everything accumulated so far, again, on every message.
         */
        public Map<String, NavigableMap<LocalDate, Map<Field<?>, @Nullable Object>>> drain() {
            Map<String, NavigableMap<LocalDate, Map<Field<?>, @Nullable Object>>> drained = byDate();
            series.clear();
            return drained;
        }

        /**
         * The rows of every security, as maps from field to value, in date order: the shape a record maps from.
         */
        public Map<String, NavigableMap<LocalDate, Map<Field<?>, @Nullable Object>>> byDate() {
            Map<String, NavigableMap<LocalDate, Map<Field<?>, @Nullable Object>>> out = new LinkedHashMap<>();
            series.forEach((security, byDate) -> {
                NavigableMap<LocalDate, Map<Field<?>, @Nullable Object>> dates = new TreeMap<>();
                byDate.forEach((date, byField) -> dates.put(date, new LinkedHashMap<>(byField)));
                out.put(security, dates);
            });
            return out;
        }

        public List<DataError> errors() {
            return errors;
        }

        /**
         * The entitlement ids of each security, when the request asked for them; empty otherwise.
         */
        public Map<String, Set<Integer>> eids() {
            return eids == null ? Map.of() : eids;
        }
    }

    /**
     * An IntradayBarRequest response.
     */
    public static final class Bars {

        private static final Name BAR_DATA = Name.getName("barData");
        private static final Name BAR_TICK_DATA = Name.getName("barTickData");

        private final String security;
        private final List<Bar> bars = new ArrayList<>();
        private final List<DataError> errors = Responses.newErrors();

        public Bars(String security) {
            this.security = security;
        }

        public void add(Element response) {
            if (Responses.responseError(response, security, errors)) return;
            if (!response.hasElement(BAR_DATA, true)) return;
            Element barData = response.getElement(BAR_DATA);
            if (!barData.hasElement(BAR_TICK_DATA, true)) return;
            Element array = barData.getElement(BAR_TICK_DATA);
            for (int i = 0; i < array.numValues(); i++) {
                bars.add(bar(array.getValueAsElement(i)));
            }
        }

        private static Bar bar(Element e) {
            return new Bar(instant(e, "time"),
                    d(e, "open"), d(e, "high"), d(e, "low"), d(e, "close"),
                    l(e, "volume"), i(e, "numEvents"), d(e, "value"));
        }

        /**
         * The bars of one message read into records, one at a time, without accumulating them.
         *
         * @throws BloombergDataException if Bloomberg refused the request
         */
        public <T extends Record> Iterator<T> stream(Element response, Records.ByElement<T> mapping, Missing missing) {
            if (Responses.responseError(response, security, errors)) throw new BloombergDataException(errors);
            if (!response.hasElement(BAR_DATA, true)) return Collections.emptyIterator();
            Element barData = response.getElement(BAR_DATA);
            if (!barData.hasElement(BAR_TICK_DATA, true)) return Collections.emptyIterator();
            return rows(barData.getElement(BAR_TICK_DATA), row -> mapping.read(row, security, missing));
        }

        public Result<List<Bar>> result() {
            return new Result<>(List.copyOf(bars), errors);
        }

        public List<DataError> errors() {
            return errors;
        }
    }

    /**
     * An IntradayTickRequest response.
     */
    public static final class Ticks {

        private static final Name TICK_DATA = Name.getName("tickData");

        private final String security;
        private final List<DataError> errors = Responses.newErrors();

        public Ticks(String security) {
            this.security = security;
        }

        public Iterator<Tick> stream(Element response) {
            return stream(response, Ticks::tick);
        }

        /**
         * The ticks of one message read into records, one at a time, without accumulating them.
         *
         * @throws BloombergDataException if Bloomberg refused the request
         */
        public <T extends Record> Iterator<T> stream(Element response, Records.ByElement<T> mapping, Missing missing) {
            return stream(response, row -> mapping.read(row, security, missing));
        }

        private <T> Iterator<T> stream(Element response, Function<Element, T> read) {
            if (Responses.responseError(response, security, errors)) throw new BloombergDataException(errors);
            if (!response.hasElement(TICK_DATA, true)) return Collections.emptyIterator();
            Element tickData = response.getElement(TICK_DATA);
            if (!tickData.hasElement(TICK_DATA, true)) return Collections.emptyIterator();
            return rows(tickData.getElement(TICK_DATA), read);
        }

        private static Tick tick(Element e) {
            Instant time = instant(e, "time");
            return new Tick(time, type(s(e, "type")), d(e, "value"), l(e, "size"),
                    s(e, "conditionCodes"), s(e, "exchangeCode"));
        }

        private static TickType type(@Nullable String name) {
            if (name == null) throw new RequestException("BAD_RESPONSE", "No type in tick");
            return Records.ByElement.tickType(name);
        }

        public List<DataError> errors() {
            return errors;
        }
    }

    /**
     * A UserEntitlementsRequest response. A {@code ResponseError} is the lookup refused, and throws
     * {@link com.assylias.jbloomberg.api.RequestException}: an empty set would read as a user with no entitlements.
     */
    public static final class Entitlements {

        private static final Name RESPONSE = Name.getName("UserEntitlementsResponse");
        private static final Name EIDS = Name.getName("eids");
        private static final Name RESPONSE_ERROR = Name.getName("ResponseError");

        private final Set<Integer> eids = new TreeSet<>();

        public void add(Element response) {
            if (RESPONSE_ERROR.equals(response.name())) throw Errors.of(response).refusal();
            if (!RESPONSE.equals(response.name())) return;
            if (!response.hasElement(EIDS, true)) return;
            Element array = response.getElement(EIDS);
            for (int i = 0; i < array.numValues(); i++) eids.add(array.getValueAsInt32(i));
        }

        public Set<Integer> result() {
            return Set.copyOf(eids);
        }
    }

    /**
     * A FieldInfoRequest or FieldSearchRequest response from the field service: one {@link Field.Info} per field
     * Bloomberg knows; a field it does not know carries a {@code fieldError} of category {@code BAD_FLD} and is left
     * out.
     * <p>
     * A bulk field is the one whose {@code ftype} is {@code BulkFormat}: its {@code datatype} is {@code String}, and
     * its values are tables all the same.
     */
    public static final class FieldInfos {

        private static final Name FIELD_DATA = Name.getName("fieldData");
        private static final Name ID = Name.getName("id");
        private static final Name FIELD_INFO = Name.getName("fieldInfo");
        private static final Name MNEMONIC = Name.getName("mnemonic");
        private static final Name DESCRIPTION = Name.getName("description");
        private static final Name DATATYPE = Name.getName("datatype");
        private static final Name CATEGORY_NAME = Name.getName("categoryName");
        private static final Name OVERRIDES = Name.getName("overrides");
        private static final Name FTYPE = Name.getName("ftype");
        private static final Name FIELD_ERROR = Name.getName("fieldError");
        private static final String UNKNOWN_FIELD = "BAD_FLD";
        private static final Logger logger = LoggerFactory.getLogger(FieldInfos.class);

        private final List<Field.Info> infos = new ArrayList<>();

        public void add(Element response) {
            if (Responses.responseError(response, null, Responses.newErrors())) return;
            if (!response.hasElement(FIELD_DATA, true)) return;
            Element array = response.getElement(FIELD_DATA);
            for (int i = 0; i < array.numValues(); i++) {
                Element fieldData = array.getValueAsElement(i);
                String id = fieldData.hasElement(ID, true) ? fieldData.getElementAsString(ID) : "";
                if (fieldData.hasElement(FIELD_ERROR, true)) fieldError(id, fieldData.getElement(FIELD_ERROR));
                if (!fieldData.hasElement(FIELD_INFO, true)) continue;
                infos.add(info(id, fieldData.getElement(FIELD_INFO)));
            }
        }

        /**
         * An unknown field is answered with a {@code fieldError} of category {@code BAD_FLD}, and has no information;
         * any other error fails the call, since it says nothing about whether the field exists.
         */
        private static void fieldError(String id, Element fieldError) {
            ErrorInfo error = Errors.of(fieldError);
            if (UNKNOWN_FIELD.equals(error.category())) {
                logger.debug("The field service does not know {}: {}", id, error);
                return;
            }
            throw new RequestException(error.category(), error.subcategory(), error.code(), id + ": " + error.message());
        }

        private static Field.Info info(String id, Element info) {
            String mnemonic = string(info, MNEMONIC, id);
            String datatype = string(info, DATATYPE, "");
            String ftype = string(info, FTYPE, "");
            boolean bulk = "Sequence".equalsIgnoreCase(datatype) || "BulkFormat".equalsIgnoreCase(ftype);
            return new Field.Info(Field.normalise(mnemonic.isEmpty() ? id : mnemonic), mnemonic,
                    string(info, DESCRIPTION, ""), bulk ? List.class : type(datatype, ftype),
                    strings(info, CATEGORY_NAME), bulk, strings(info, OVERRIDES));
        }

        /**
         * The Java type a field of this Bloomberg datatype and {@code ftype} is declared with to receive its values.
         * The datatype alone is not enough for dates and times: a date field is a {@code Datetime} whose
         * {@code ftype} is {@code Date}, and a time field arrives as a time of day when its value is from today and
         * as a date otherwise, so it is a {@code Temporal}.
         */
        static Class<?> type(String datatype, String ftype) {
            String type = datatype.toLowerCase(Locale.ROOT);
            if (type.equals("date") || type.equals("datetime") || type.equals("time")) {
                return type.equals("date") || ftype.equalsIgnoreCase("Date") ? LocalDate.class : Temporal.class;
            }
            return switch (type) {
                case "double", "float", "float64", "float32" -> Double.class;
                case "int32", "int" -> Integer.class;
                case "int64", "long" -> Long.class;
                case "string" -> String.class;
                case "bool", "boolean" -> Boolean.class;
                case "char" -> Character.class;
                case "sequence" -> List.class;
                default -> Object.class;
            };
        }

        private static String string(Element e, Name name, String fallback) {
            return e.hasElement(name, true) ? e.getElementAsString(name) : fallback;
        }

        private static List<String> strings(Element e, Name name) {
            if (!e.hasElement(name, true)) return List.of();
            Element array = e.getElement(name);
            List<String> values = new ArrayList<>(array.numValues());
            for (int i = 0; i < array.numValues(); i++) values.add(array.getValueAsString(i));
            return List.copyOf(values);
        }

        public List<Field.Info> result() {
            return List.copyOf(infos);
        }
    }

    /**
     * The rows of an array, each read when the caller reaches it.
     */
    private static <T> Iterator<T> rows(Element array, Function<Element, T> read) {
        int count = array.numValues();
        return new Iterator<>() {
            private int i;
            @Override public boolean hasNext() { return i < count; }
            @Override public T next() {
                if (i >= count) throw new NoSuchElementException();
                return read.apply(array.getValueAsElement(i++));
            }
        };
    }

    // ---- element accessors ----------------------------------------------------------------------------------------

    private static Instant instant(Element e, String name) {
        Name n = Name.getName(name);
        if (!e.hasElement(n, true)) throw new RequestException("BAD_RESPONSE", "No " + name + " in " + e.name());
        Datetime time = e.getElement(n).getValueAsDatetime();
        try {
            return BbDates.toOffsetDateTime(time).toInstant();
        } catch (DateTimeException ex) {
            throw new RequestException("BAD_RESPONSE", "Not a valid " + name + " in " + e.name() + ": " + time, ex);
        }
    }

    /**
     * A number of a bar or a tick: NaN when Bloomberg leaves it out, a bad response when it is not a number.
     */
    private static double d(Element e, String name) {
        Double value = read(e, name, Double.class);
        return value == null ? Double.NaN : value;
    }

    /**
     * A count of a bar or a tick: 0 when Bloomberg leaves it out, a bad response when it is not a whole number in
     * range.
     */
    private static long l(Element e, String name) {
        Long value = read(e, name, Long.class);
        return value == null ? 0L : value;
    }

    private static int i(Element e, String name) {
        Integer value = read(e, name, Integer.class);
        return value == null ? 0 : value;
    }

    private static @Nullable String s(Element e, String name) {
        return read(e, name, String.class);
    }

    /**
     * @return null when the element is absent or null
     * @throws RequestException BAD_RESPONSE if its value cannot be read as the type
     */
    private static <T> @Nullable T read(Element e, String name, Class<T> type) {
        Name n = Name.getName(name);
        if (!e.hasElement(n, true)) return null;
        try {
            T value = Values.GMT.convert(Values.GMT.of(e.getElement(n)), type, 1d, null);
            if (value == null) throw new BloombergException("it holds no value");
            return value;
        } catch (BloombergException ex) {
            throw new RequestException("BAD_RESPONSE", "Cannot read " + name + " in " + e.name() + ": "
                    + ex.getMessage(), ex);
        }
    }
}
