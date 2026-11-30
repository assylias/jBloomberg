package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.BloombergDataException;
import com.assylias.jbloomberg.api.BloombergException;
import com.assylias.jbloomberg.api.Ccy;
import com.assylias.jbloomberg.api.DataError;
import com.assylias.jbloomberg.api.Field;
import com.assylias.jbloomberg.api.FieldError;
import com.assylias.jbloomberg.api.Missing;
import com.assylias.jbloomberg.api.MissingValueException;
import com.assylias.jbloomberg.api.Overriding;
import com.assylias.jbloomberg.api.RequestException;
import com.assylias.jbloomberg.api.SecurityError;
import com.assylias.jbloomberg.api.TickType;
import com.bloomberglp.blpapi.Name;
import org.jspecify.annotations.Nullable;

import java.io.Serial;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Constructor;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.lang.reflect.WildcardType;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.temporal.Temporal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Currency;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.StringJoiner;

/**
 * Maps a record type to the fields it asks Bloomberg for, and a set of values back to an instance of that record.
 * <p>
 * A component maps to the field whose name is its own in Bloomberg's spelling ({@code pxLast} to {@code PX_LAST}),
 * unless {@link Field.Name} says otherwise. A {@code List<E>} component is a bulk field whose rows are mapped to
 * {@code E}. What each mapping resolves to is computed once per record type and cached: building an instance is a
 * constructor call through a {@link MethodHandle}, not reflection over annotations.
 */
final class Records {

    /**
     * The category of the error a call reports for a record it could not build because Bloomberg sent no value.
     */
    public static final String MISSING_VALUE = "MISSING_VALUE";

    /**
     * What a call over securities leaves out when it cannot build a record.
     */
    public static final String SECURITY_LEFT_OUT = "the security was left out";

    /**
     * What a history by record leaves out instead, its record being one date of one security.
     */
    public static final String DATES_LEFT_OUT = "the dates without it were left out";

    /**
     * The start of the subcategory of Bloomberg's {@code BAD_FLD} for a field that does not apply to the security or to
     * the request type: {@code NOT_APPLICABLE_TO_REF_DATA}, {@code NOT_APPLICABLE_TO_HIST_DATA}.
     */
    private static final String NOT_APPLICABLE = "NOT_APPLICABLE";

    /**
     * The mapping of each record type, computed once. Held by the record's class rather than in a map of this one, so
     * that mapping a record keeps neither it nor its class loader alive.
     */
    private static final ClassValue<Mapping> MAPPINGS = new ClassValue<>() {
        @Override
        protected Mapping computeValue(Class<?> type) {
            return analyse(type);
        }
    };

    /**
     * The types of a component Bloomberg's values convert to, besides enums and lists.
     */
    private static final Set<Class<?>> SCALARS = Set.of(Double.class, Float.class, BigDecimal.class, Long.class,
            Integer.class, Short.class, Byte.class, Character.class, Boolean.class, String.class, Ccy.class,
            LocalDate.class, LocalTime.class, LocalDateTime.class, OffsetDateTime.class, OffsetTime.class, Instant.class,
            Temporal.class, Object.class);

    /**
     * The module the library is, as its manifest names it: what a package holding a record is opened to.
     */
    private static final String LIBRARY_MODULE = "com.assylias.jbloomberg";

    private Records() {
    }

    /**
     * A record whose constructor refused the values Bloomberg sent: the record of that security, or of that date, is
     * left out and reported, and costs no other its own.
     */
    static final class Rejected extends BloombergException {

        @Serial
        private static final long serialVersionUID = 1L;

        Rejected(String message, Throwable cause) {
            super(message, cause);
        }

        SecurityError error(String security, @Nullable LocalDate date) {
            return new SecurityError(security, Responses.BAD_RESPONSE, null, 0,
                    getMessage() + (date == null ? "" : " on " + date));
        }

        BloombergDataException thrown(String security, @Nullable LocalDate date) {
            BloombergDataException e = new BloombergDataException(List.of(error(security, date)));
            e.initCause(this);
            return e;
        }
    }

    /**
     * The fields a request for this record type must ask for, in declaration order.
     *
     * @throws IllegalArgumentException if the type is not a record
     */
    public static List<Field<?>> fieldsOf(Class<? extends Record> type) {
        return mapping(type).fields;
    }

    /**
     * Refuses a record type with a primitive component, naming the first one: a subscription builds a snapshot from
     * each message whatever fields it lacks, so every component has to be able to read null.
     */
    static void requireNullableComponents(Class<? extends Record> type) {
        mapping(type);
        for (RecordComponent rc : type.getRecordComponents()) {
            Class<?> primitive = rc.getType();
            if (!primitive.isPrimitive()) continue;
            throw new IllegalArgumentException("The component " + rc.getName() + " of " + type.getName() + " is a "
                    + primitive.getName() + ", which cannot be null: a subscription gives a snapshot from a security's"
                    + " first message, whose fields may not include this one, and reads null for a field it lacks."
                    + " Declare it boxed or @Nullable, e.g. @Nullable " + boxed(primitive).getSimpleName() + " "
                    + rc.getName());
        }
    }

    /**
     * Refuses a record type with an override on a component, naming both.
     */
    static void requireNoOverrides(Class<? extends Record> type) {
        for (Component component : mapping(type).components) {
            if (!component.field.overrides().isEmpty()) {
                throw new IllegalArgumentException("The component " + component.name + " of " + type.getName()
                        + " has an override, which a subscription cannot carry: Bloomberg applies overrides to a request");
            }
        }
    }

    /**
     * The required fields the field data has no value the policy can fill, each once however many components read it:
     * what stopped {@link #of} from building.
     */
    public static List<Field<?>> missingFields(Class<? extends Record> type, FieldDataImpl data, Missing missing) {
        List<Field<?>> absent = new ArrayList<>();
        for (Field<?> field : mapping(type).required) {
            if (data.get(field) != null || filling(field, data, missing) != null) continue;
            if (!absent.contains(field)) absent.add(field);
        }
        return absent;
    }

    /**
     * An instance built from field data values, keyed by field.
     *
     * @param missing what to do when a primitive component has no value
     * @return the instance, or null if a primitive component has no value the policy can fill; what the caller does
     *         about that is its own to decide, since a collection call reports it and a single-security call throws
     * @throws Rejected if the record's constructor throws
     */
    public static <T extends Record> @Nullable T of(Class<T> type, FieldDataImpl data, Missing missing) {
        Mapping mapping = mapping(type);
        @Nullable Object[] args = new Object[mapping.components.size()];
        for (int i = 0; i < args.length; i++) {
            Component component = mapping.components.get(i);
            Object value = data.get(component.field);
            if (value == null && component.primitive) {
                value = filling(component.field, data, missing);
                if (value == null) return null;
            }
            args[i] = value;
        }
        return construct(type, mapping, args);
    }

    /**
     * True when a field has no value because Bloomberg sent none, or said that the field does not apply: the cases the
     * {@link Missing} policy covers. A field Bloomberg does not know, or a value the library cannot read, is an error
     * of its own, never a missing value.
     */
    static boolean isAbsent(@Nullable DataError reason) {
        if (reason == null) return true;
        if (!(reason instanceof FieldError error)) return false;
        String subcategory = error.subcategory();
        return MISSING_VALUE.equals(error.category()) || (subcategory != null && subcategory.startsWith(NOT_APPLICABLE));
    }

    /**
     * The errors a collection call adds for a record {@link #of} could not build: one {@code MISSING_VALUE} per
     * required field Bloomberg sent no value for and reported nothing about. A field it reported an error for, or the
     * library could not read, is already reported by that error, which is not repeated.
     *
     * @param consequence what the caller left out of its answer because of it
     * @param date        the date of the record, for a history; null for a reference answer
     */
    public static List<FieldError> missingValues(Class<? extends Record> type, FieldDataImpl data, Missing missing,
                                                 String consequence, @Nullable LocalDate date) {
        List<FieldError> errors = new ArrayList<>();
        for (Field<?> field : missingFields(type, data, missing)) {
            if (data.reason(field) != null) continue;
            errors.add(new FieldError(data.security(), field, MISSING_VALUE, null, 0,
                    "Bloomberg returned no value for " + field.name() + ": " + consequence,
                    date == null ? List.of() : List.of(date)));
        }
        return errors;
    }

    /**
     * The exception a single-security call throws for a record {@link #of} could not build. When every field missing
     * is absent ({@link #isAbsent}), a {@link MissingValueException} naming each of them and carrying the reason
     * Bloomberg gave for the first; otherwise the errors that are not missing values, as themselves.
     *
     * @param date the date of the record, for a history; null for a reference answer
     */
    public static BloombergDataException failure(Class<? extends Record> type, FieldDataImpl data, Missing missing,
                                                 @Nullable LocalDate date) {
        List<Field<?>> fields = missingFields(type, data, missing);
        Set<DataError> errors = new LinkedHashSet<>();
        for (Field<?> field : fields) {
            DataError reason = data.reason(field);
            if (reason != null && !isAbsent(reason)) errors.add(reason);
        }
        if (!errors.isEmpty()) return new BloombergDataException(List.copyOf(errors));
        Field<?> first = fields.get(0);
        StringJoiner names = new StringJoiner(", ");
        for (Field<?> field : fields) names.add(field.name());
        return new MissingValueException("No value for " + names + " on " + data.security()
                + (date == null ? "" : " on " + date), data.security(), first, date, data.reason(first));
    }

    /**
     * What the policy puts in a primitive component whose field has no value, or null when it has nothing to put there
     * and the record fails: only an absent value is filled, never a field in error.
     */
    private static @Nullable Object filling(Field<?> field, FieldDataImpl data, Missing missing) {
        return missing == Missing.NAN && isAbsent(data.reason(field)) ? nan(field.type()) : null;
    }

    /**
     * A bulk row missing a value a primitive component requires: the row is left out, since a {@code 0} or a
     * {@code false} made up for it could not be told from a real one.
     */
    static final class MissingCell extends BloombergException {

        @Serial
        private static final long serialVersionUID = 1L;

        MissingCell(String message) {
            super(message);
        }
    }

    /**
     * An instance built from one row of a bulk field, whose keys are Bloomberg's element names ({@code "Index Member"},
     * {@code "Adjustment Date"}). A missing reference-typed component is null.
     * {@code reading} is that of the response the row came in.
     *
     * @throws MissingCell        if a primitive component has no value
     * @throws BloombergException if a value cannot be read as its component's type, naming the column, or the record's
     *                            constructor refuses the values ({@link Rejected})
     */
    public static <T extends Record> T build(Class<T> type, Map<String, @Nullable Object> values, Values reading) {
        Mapping mapping = mapping(type);
        Map<String, @Nullable Object> byName = new HashMap<>();
        Map<String, String> columns = new HashMap<>();
        values.forEach((k, v) -> {
            byName.put(Field.normalise(k), v);
            columns.put(Field.normalise(k), k);
        });
        @Nullable Object[] args = new Object[mapping.components.size()];
        for (int i = 0; i < args.length; i++) {
            Component component = mapping.components.get(i);
            Field<?> field = component.field;
            String column = columns.getOrDefault(field.name(), field.name());
            Object value;
            try {
                value = reading.convert(byName.get(field.name()), field.type(), field.scale(), field.rowType());
            } catch (RuntimeException e) {
                throw new BloombergException("cannot read column " + column + ": " + e.getMessage(), e);
            }
            if (value == null && component.primitive) throw new MissingCell("no value in column " + column);
            args[i] = value;
        }
        return construct(type, mapping, args);
    }

    /**
     * Fails a bulk field whose rows have no column for a component of their record, a misspelt {@link Field.Name} or a
     * column Bloomberg renamed, rather than give that component no value in every row.
     *
     * @throws BloombergException naming the component and the columns the rows have
     */
    static void checkColumns(Class<? extends Record> type, List<Map<String, @Nullable Object>> rows) {
        if (rows.isEmpty()) return;
        Set<String> columns = new LinkedHashSet<>();
        for (Map<String, @Nullable Object> row : rows) {
            for (String column : row.keySet()) columns.add(Field.normalise(column));
        }
        for (Component component : mapping(type).components) {
            if (!columns.contains(component.field.name())) {
                throw new BloombergException("No column of the rows matches the component " + component.name + " of "
                        + type.getName() + ", which reads " + component.field.name() + "; the rows have " + columns);
            }
        }
    }

    private static <T extends Record> T construct(Class<T> type, Mapping mapping, @Nullable Object[] args) {
        try {
            return type.cast(mapping.constructor.invokeWithArguments(args));
        } catch (Error e) {
            throw e;
        } catch (Throwable e) {
            throw new Rejected("The constructor of " + type.getSimpleName() + " refused " + Arrays.asList(args) + ": " + e, e);
        }
    }

    private static @Nullable Object nan(Class<?> type) {
        if (type == Double.class) return Double.NaN;
        if (type == Float.class) return Float.NaN;
        return null;
    }

    private static Mapping mapping(Class<? extends Record> type) {
        return MAPPINGS.get(type);
    }

    private static Mapping analyse(Class<?> type) {
        if (!type.isRecord()) {
            throw new IllegalArgumentException(type.getName() + " is not a record: only records map to Bloomberg fields");
        }
        RecordComponent[] components = type.getRecordComponents();
        if (components.length == 0) {
            throw new IllegalArgumentException(type.getName() + " has no component: a record maps each of its"
                    + " components to a Bloomberg field");
        }
        List<Component> mapped = new ArrayList<>(components.length);
        List<Field<?>> fields = new ArrayList<>(components.length);
        List<Field<?>> required = new ArrayList<>();
        Class<?>[] parameters = new Class<?>[components.length];
        for (int i = 0; i < components.length; i++) {
            RecordComponent rc = components[i];
            parameters[i] = rc.getType();
            Component component = component(rc);
            mapped.add(component);
            fields.add(component.field);
            if (component.primitive) required.add(component.field);
        }
        try {
            Constructor<?> canonical = type.getDeclaredConstructor(parameters);
            // A public record in an exported package needs nothing; anything else needs its package opened to this
            // one, and saying so is more use than an InaccessibleObjectException from three frames down.
            try {
                canonical.setAccessible(true);
            } catch (RuntimeException e) {
                throw new BloombergException(notAccessible(type), e);
            }
            return new Mapping(List.copyOf(mapped), List.copyOf(fields), List.copyOf(required),
                    MethodHandles.lookup().unreflectConstructor(canonical));
        } catch (NoSuchMethodException | IllegalAccessException e) {
            throw new BloombergException("Could not access the canonical constructor of " + type.getName(), e);
        }
    }

    static String notAccessible(Class<?> type) {
        return type.getName() + " is not accessible: make the record public, or open its package to the module "
                + LIBRARY_MODULE + " (to ALL-UNNAMED when the library is on the class path)";
    }

    private static Component component(RecordComponent rc) {
        String where = "the component " + rc.getName() + " of " + rc.getDeclaringRecord().getName();
        refuseTypeVariable(rc, where);
        Field.Name annotation = rc.getAnnotation(Field.Name.class);
        String name = annotation == null ? bloombergName(rc.getName()) : annotation.value();
        if (Field.normalise(name).isEmpty()) {
            throw new IllegalArgumentException("The name \"" + name + "\" of " + where + " has no letter or digit");
        }
        Class<?> type = rc.getType();
        boolean primitive = type.isPrimitive();
        Field<?> field;
        if (type == List.class) {
            @SuppressWarnings("unchecked")
            Class<List<?>> list = (Class<List<?>>) (Class<?>) List.class;
            field = new Field<>(name, list, elementType(rc, where), Map.of(), 1d);
        } else {
            Class<?> valueType = primitive ? boxed(type) : type;
            if (!SCALARS.contains(valueType) && !valueType.isEnum()) {
                throw new IllegalArgumentException(where + " is a " + rc.getGenericType().getTypeName() + ", which no"
                        + " Bloomberg value converts to" + (valueType == Currency.class ? ": declare it "
                        + Ccy.class.getName() : "") + "; a bulk field is a List of a record");
            }
            field = Field.of(name, valueType);
        }
        Set<String> keys = new HashSet<>();
        for (Overriding o : rc.getAnnotationsByType(Overriding.class)) {
            int equals = o.value().indexOf('=');
            String key = equals < 0 ? "" : Field.normalise(o.value().substring(0, equals));
            if (key.isEmpty()) {
                throw new IllegalArgumentException("The override \"" + o.value() + "\" on " + where
                        + " must be written KEY=VALUE");
            }
            if (!keys.add(key)) {
                throw new IllegalArgumentException(where + " overrides " + key + " twice");
            }
            field = field.override(o.value().substring(0, equals), o.value().substring(equals + 1));
        }
        Field.Scale scale = rc.getAnnotation(Field.Scale.class);
        if (scale != null) {
            try {
                field = field.scaled(scale.value());
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(where + " cannot be scaled: " + e.getMessage(), e);
            }
        }
        return new Component(rc.getName(), field, primitive);
    }

    /**
     * The type of the rows of a {@code List} component: a record, whose components are mapped too and may carry no
     * override (Bloomberg has no override per column), {@code Map} for rows read as Bloomberg sends them, or a type
     * a single value converts to.
     */
    private static Class<?> elementType(RecordComponent rc, String where) {
        Type generic = rc.getGenericType();
        Type argument = generic instanceof ParameterizedType p ? p.getActualTypeArguments()[0] : null;
        if (argument instanceof ParameterizedType p && p.getRawType() == Map.class) {
            if (holdsAnything(p)) return Map.class;
            throw new IllegalArgumentException(where + " is a " + generic.getTypeName() + ": rows read as maps hold"
                    + " Bloomberg's values as they are, numbers, strings and dates together; declare List<Map<String,"
                    + " Object>>, or a List of a record to read each column as a type");
        }
        if (argument instanceof Class<?> element) {
            if (element.isRecord()) {
                for (Component column : mapping(element.asSubclass(Record.class)).components) {
                    if (!column.field.overrides().isEmpty()) {
                        throw new IllegalArgumentException("The component " + column.name + " of " + element.getName()
                                + ", the rows of " + where + ", has an override: Bloomberg applies overrides to a"
                                + " whole request, not to a column");
                    }
                }
                return element;
            }
            if (element == Map.class || SCALARS.contains(element) || element.isEnum()) return element;
        }
        throw new IllegalArgumentException(where + " is a " + generic.getTypeName() + ": a bulk component is a List"
                + " of a record, e.g. List<Dividend>, of Map<String, Object>, or of a type a value converts to");
    }

    /**
     * Whether a map type holds any value Bloomberg sends under a column's name: {@code Map<String, Object>} or
     * {@code Map<String, ?>}.
     */
    private static boolean holdsAnything(ParameterizedType map) {
        Type[] arguments = map.getActualTypeArguments();
        Type value = arguments[1];
        boolean anything = value == Object.class || (value instanceof WildcardType w
                && w.getLowerBounds().length == 0 && Arrays.equals(w.getUpperBounds(), new Type[] {Object.class}));
        return arguments[0] == String.class && anything;
    }

    /**
     * Refuses a component whose type is a type variable of its record, which erases to its bound and so says nothing of
     * the value the component holds.
     */
    private static void refuseTypeVariable(RecordComponent rc, String where) {
        if (rc.getGenericType() instanceof TypeVariable<?> variable) {
            throw new IllegalArgumentException(where + " is of the type variable " + variable.getName() + ", which"
                    + " names no type a value converts to: declare the component's type");
        }
    }

    /**
     * The Bloomberg name of a component without {@link Field.Name}, by the rule {@link Field.Name} states: a name
     * with an underscore is only upper-cased; otherwise a word starts before a capital that follows a lower-case
     * letter ({@code pxLast}), before a capital followed by a lower-case letter that follows a capital or a digit
     * ({@code EPSGrowth}, {@code px1Day}), and before a digit that follows a letter ({@code volatility30d}).
     */
    static String bloombergName(String componentName) {
        if (componentName.indexOf('_') >= 0) return componentName.toUpperCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder(componentName.length() + 4);
        for (int i = 0; i < componentName.length(); i++) {
            char c = componentName.charAt(i);
            if (i > 0) {
                char previous = componentName.charAt(i - 1);
                boolean nextLower = i + 1 < componentName.length() && Character.isLowerCase(componentName.charAt(i + 1));
                boolean boundary = Character.isUpperCase(c)
                        ? Character.isLowerCase(previous)
                                || ((Character.isUpperCase(previous) || Character.isDigit(previous)) && nextLower)
                        : Character.isDigit(c) && Character.isLetter(previous);
                if (boundary) sb.append('_');
            }
            sb.append(Character.toUpperCase(c));
        }
        return sb.toString();
    }

    private static Class<?> boxed(Class<?> primitive) {
        if (primitive == double.class) return Double.class;
        if (primitive == float.class) return Float.class;
        if (primitive == long.class) return Long.class;
        if (primitive == int.class) return Integer.class;
        if (primitive == short.class) return Short.class;
        if (primitive == byte.class) return Byte.class;
        if (primitive == char.class) return Character.class;
        if (primitive == boolean.class) return Boolean.class;
        throw new IllegalArgumentException("Not a primitive: " + primitive);
    }

    /**
     * A record read from the elements of an intraday tick or bar: each component reads the element of its own name, or
     * the one {@link com.assylias.jbloomberg.api.Element} names, converted as {@link Values#GMT} converts. Computed
     * once per record type; reading one row allocates the argument array, the boxed values and the record.
     */
    static final class ByElement<T extends Record> {

        private static final ClassValue<ByElement<?>> MAPPINGS = new ClassValue<>() {
            @Override
            protected ByElement<?> computeValue(Class<?> type) {
                return new ByElement<>(type.asSubclass(Record.class));
            }
        };

        private final Class<T> type;
        private final Slot[] slots;
        private final MethodHandle constructor;

        private record Slot(String component, String element, Name name, Class<?> type, boolean primitive) {}

        /**
         * @throws IllegalArgumentException if the type is not a record or has a component no element converts to
         */
        @SuppressWarnings("unchecked")
        static <T extends Record> ByElement<T> of(Class<T> type) {
            Objects.requireNonNull(type, "The record type must not be null");
            if (!type.isRecord()) {
                throw new IllegalArgumentException(type.getName() + " is not a record: only records map to the elements"
                        + " of a tick or a bar");
            }
            return (ByElement<T>) MAPPINGS.get(type);
        }

        private ByElement(Class<T> type) {
            this.type = type;
            RecordComponent[] components = type.getRecordComponents();
            if (components.length == 0) {
                throw new IllegalArgumentException(type.getName() + " has no component: a record maps each of its"
                        + " components to an element of a tick or a bar");
            }
            slots = new Slot[components.length];
            Class<?>[] parameters = new Class<?>[components.length];
            for (int i = 0; i < components.length; i++) {
                parameters[i] = components[i].getType();
                slots[i] = slot(components[i]);
            }
            try {
                Constructor<?> canonical = type.getDeclaredConstructor(parameters);
                try {
                    canonical.setAccessible(true);
                } catch (RuntimeException e) {
                    throw new BloombergException(notAccessible(type), e);
                }
                constructor = MethodHandles.lookup().unreflectConstructor(canonical)
                        .asType(MethodType.genericMethodType(components.length))
                        .asSpreader(Object[].class, components.length);
            } catch (NoSuchMethodException | IllegalAccessException e) {
                throw new BloombergException("Could not access the canonical constructor of " + type.getName(), e);
            }
        }

        private static Slot slot(RecordComponent rc) {
            String where = "the component " + rc.getName() + " of " + rc.getDeclaringRecord().getName();
            refuseTypeVariable(rc, where);
            if (rc.isAnnotationPresent(Field.Name.class) || rc.isAnnotationPresent(Field.Scale.class)
                    || rc.getAnnotationsByType(Overriding.class).length > 0) {
                throw new IllegalArgumentException(where + " is read from an element of a tick or a bar, which has no"
                        + " field name, scale or override: name the element with @"
                        + com.assylias.jbloomberg.api.Element.class.getName());
            }
            com.assylias.jbloomberg.api.Element annotation = rc.getAnnotation(com.assylias.jbloomberg.api.Element.class);
            String element = annotation == null ? rc.getName() : annotation.value().trim();
            if (element.isEmpty()) throw new IllegalArgumentException("The element named on " + where + " is blank");
            Class<?> type = rc.getType();
            Class<?> valueType = type.isPrimitive() ? boxed(type) : type;
            if (!SCALARS.contains(valueType) && !valueType.isEnum()) {
                throw new IllegalArgumentException(where + " is a " + rc.getGenericType().getTypeName() + ", which no"
                        + " element of a tick or a bar converts to");
            }
            return new Slot(rc.getName(), element, Name.getName(element), valueType, type.isPrimitive());
        }

        /**
         * The record one row of a response holds.
         *
         * @throws MissingValueException  if the row lacks the element of a primitive component and the policy has
         *                                nothing to put there
         * @throws RequestException       BAD_RESPONSE if an element cannot be read as its component's type
         * @throws BloombergDataException if the record's constructor refuses the values
         */
        T read(com.bloomberglp.blpapi.Element row, String security, Missing missing) {
            @Nullable Object[] args = new Object[slots.length];
            for (int i = 0; i < slots.length; i++) {
                Slot slot = slots[i];
                Object value = value(row, slot);
                if (value == null && slot.primitive) {
                    value = missing == Missing.NAN ? nan(slot.type) : null;
                    if (value == null) throw absent(row, slot, security);
                }
                args[i] = value;
            }
            try {
                return type.cast((Object) constructor.invokeExact(args));
            } catch (Error e) {
                throw e;
            } catch (Throwable e) {
                throw new Rejected("The constructor of " + type.getSimpleName() + " refused " + Arrays.asList(args)
                        + ": " + e, e).thrown(security, null);
            }
        }

        private static @Nullable Object value(com.bloomberglp.blpapi.Element row, Slot slot) {
            if (!row.hasElement(slot.name, true)) return null;
            try {
                Object value = Values.GMT.of(row.getElement(slot.name));
                if (value == null) return null;
                if (slot.type == TickType.class && value instanceof String name) return tickType(name);
                return Values.GMT.convert(value, slot.type, 1d, null);
            } catch (BloombergException e) {
                throw new RequestException(Responses.BAD_RESPONSE, "Cannot read " + slot.element + " in " + row.name()
                        + ": " + e.getMessage(), e);
            }
        }

        private MissingValueException absent(com.bloomberglp.blpapi.Element row, Slot slot, String security) {
            String what = row.name().toString().startsWith("bar") ? "bar" : "tick";
            return new MissingValueException("No " + slot.element + " in a " + what + " of " + security + ", which the"
                    + " component " + slot.component + " of " + type.getSimpleName() + " reads: Bloomberg sends an"
                    + " element of a tick or a bar only when the request sets the option that adds it (with), and some"
                    + " only for some event types; a component not every " + what + " carries must have a reference"
                    + " type, which reads null where the element is absent", security,
                    Field.of(slot.element, slot.type), null, null);
        }

        /**
         * A tick's event type: {@link TickType#OTHER} for one the enum does not name.
         */
        static TickType tickType(String name) {
            try {
                return TickType.valueOf(name.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                return TickType.OTHER;
            }
        }
    }

    private record Component(String name, Field<?> field, boolean primitive) {}

    private record Mapping(List<Component> components, List<Field<?>> fields, List<Field<?>> required, MethodHandle constructor) {}
}
