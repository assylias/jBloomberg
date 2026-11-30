package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.BloombergException;
import com.assylias.jbloomberg.api.DataError;
import com.assylias.jbloomberg.api.Field;
import com.assylias.jbloomberg.api.FieldData;
import com.assylias.jbloomberg.api.FieldError;
import com.assylias.jbloomberg.api.Missing;
import com.assylias.jbloomberg.api.SecurityError;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/**
 * Merges real-time messages into a snapshot per security and builds the record or {@link FieldData} the consumer sees.
 * <p>
 * The library never decides that a field is required: every component of a subscription record accepts null, and a
 * security has a snapshot from its first message on, a field no message has carried reading null.
 *
 * @param <T> the record or {@link FieldData} type
 */
final class Snapshots<T> {

    private final String label;
    private final List<Field<?>> fields;
    private final Map<String, List<Field<?>>> byName;
    private final Function<FieldData, T> builder;

    private Snapshots(String label, List<Field<?>> fields, Function<FieldData, T> builder) {
        for (Field<?> field : fields) {
            if (!field.overrides().isEmpty()) {
                throw new IllegalArgumentException("A subscription cannot carry overrides: " + field);
            }
        }
        this.label = label;
        this.fields = List.copyOf(fields);
        this.builder = builder;
        Map<String, List<Field<?>>> names = new LinkedHashMap<>();
        for (Field<?> field : this.fields) {
            names.computeIfAbsent(field.name(), k -> new ArrayList<>()).add(field);
        }
        Map<String, List<Field<?>>> immutable = new LinkedHashMap<>();
        names.forEach((k, v) -> immutable.put(k, List.copyOf(v)));
        this.byName = Collections.unmodifiableMap(immutable);
    }

    /**
     * @throws IllegalArgumentException if a subscription cannot fill the record: a component carries an override, or
     *                                  cannot read null
     */
    static <T extends Record> Snapshots<T> forRecord(Class<T> type) {
        Records.requireNoOverrides(type);
        Records.requireNullableComponents(type);
        return new Snapshots<>(type.getSimpleName(), Records.fieldsOf(type),
                data -> Objects.requireNonNull(Records.of(type, (FieldDataImpl) data, Missing.FAIL),
                        "a record without a primitive component is always built"));
    }

    static Snapshots<FieldData> forFieldData(Collection<? extends Field<?>> fields) {
        List<Field<?>> checked = Requests.fields(fields);
        return new Snapshots<>(FieldData.class.getSimpleName(), checked, data -> data);
    }

    String label() {
        return label;
    }

    /**
     * The field names Bloomberg is asked to send, which are the ones the record or {@link FieldData} declares.
     */
    List<String> fieldNames() {
        return List.copyOf(byName.keySet());
    }

    /**
     * The fields the record or {@link FieldData} declares under that name, in any spelling of it; empty when it
     * declares none.
     */
    List<Field<?>> fieldsNamed(String field) {
        return byName.getOrDefault(Field.normalise(field), List.of());
    }

    State newState(String security) {
        return new State(security);
    }

    private static @Nullable Object converted(@Nullable Object value, Field<?> field) {
        if (value instanceof SubscriptionMessage.Unreadable unreadable) throw new BloombergException(unreadable.reason());
        return Values.GMT.convert(value, field.type(), field.scale(), field.rowType());
    }

    /**
     * One security's running snapshot. Not thread safe: a security's messages are applied on one thread.
     */
    final class State {

        private final String security;
        private final Map<Field<?>, @Nullable Object> values = new LinkedHashMap<>();
        private boolean built;

        private State(String security) {
            this.security = security;
        }

        /**
         * Merges a message into the snapshot, all of it or nothing: a message the record's constructor refuses leaves
         * the snapshot as it was, so that a later message carrying the same values still reports them as changed.
         * <p>
         * The security's first message gives its first snapshot even when it carries none of the fields declared, all
         * of them then reading null; after that, a message that carries none of them is {@link Merged#untouched()}.
         * Values replayed ahead of a summary Bloomberg is about to paint are not a first message: when they carry none
         * of the fields declared, they are untouched too, and the summary gives the first snapshot.
         * A declared field whose value cannot be converted to its component's type reads null and is reported in
         * {@link Merged#unconvertible()}. A time field sent as a date to a {@code LocalTime} or an {@code OffsetTime},
         * or as a time of day to a {@code LocalDate}, has no value of that shape and is reported as a missing value
         * rather than as unreadable.
         */
        Merged<T> apply(Map<String, Object> message, boolean beforeSummary) {
            Map<Field<?>, @Nullable Object> next = new LinkedHashMap<>(values);
            Set<Field<?>> changed = new LinkedHashSet<>();
            List<FieldError> unconvertible = new ArrayList<>();
            boolean touched = false;
            for (Map.Entry<String, Object> entry : message.entrySet()) {
                List<Field<?>> matching = byName.get(Field.normalise(entry.getKey()));
                if (matching == null) continue; // a field the record does not declare, or one of the time stamps
                touched = true;
                for (Field<?> field : matching) {
                    Object value;
                    try {
                        value = converted(entry.getValue(), field);
                    } catch (RuntimeException e) {
                        unconvertible.add(e instanceof Values.OtherShape
                                ? new FieldError(security, field, Records.MISSING_VALUE, null, 0,
                                        "No " + field.name() + " of " + security + ": " + e.getMessage())
                                : new FieldError(security, field, Responses.BAD_RESPONSE, null, 0,
                                        "Cannot read " + field.name() + " as " + field.type().getSimpleName() + ": "
                                                + e.getMessage()));
                        value = null;
                    }
                    if (!next.containsKey(field) || !Objects.equals(next.get(field), value)) {
                        next.put(field, value);
                        changed.add(field);
                    }
                }
            }
            // Before the open, Bloomberg's initial summary of an equity can lack fields it publishes later: the bid,
            // the ask and their sizes of Gulf equities, while the last price, volume, open, high and low still held
            // the previous session's values. Seen with the Desktop API, blpapi 3.26.10.1, November 2026;
            // InitialSummaryTest.summaryOfTheSecuritiesYouChoose (SUMMARY_SECURITIES) checks it again. So no field is
            // waited for: the first message makes the snapshot, whatever it lacks.
            if (!touched && (built || beforeSummary)) return Merged.untouched();
            T snapshot;
            try {
                snapshot = builder.apply(new FieldDataImpl(security, new LinkedHashMap<>(next), Map.of(), null));
            } catch (RuntimeException | AssertionError e) {
                return Merged.failed(new SecurityError(security, Responses.BAD_RESPONSE, null, 0,
                        "Cannot build a " + label + " from Bloomberg's values: " + e));
            }
            values.clear();
            values.putAll(next);
            built = true;
            return new Merged<>(snapshot, Set.copyOf(changed), List.copyOf(unconvertible), null);
        }
    }

    /**
     * What merging one message did.
     *
     * @param snapshot      the merged snapshot, or null when the message said nothing to this record (it carried no
     *                      field the record declares, and was not the security's first or came ahead of a summary) or
     *                      the merge failed
     * @param changed       the fields the message changed; empty when it repeated values the security already had
     * @param unconvertible the fields that could not be converted and read null
     * @param failure       why the security cannot be built from the message, or null
     */
    record Merged<T>(@Nullable T snapshot, Set<Field<?>> changed, List<FieldError> unconvertible,
                     @Nullable DataError failure) {

        static <T> Merged<T> untouched() {
            return new Merged<>(null, Set.of(), List.of(), null);
        }

        static <T> Merged<T> failed(DataError failure) {
            return new Merged<>(null, Set.of(), List.of(), failure);
        }
    }
}
