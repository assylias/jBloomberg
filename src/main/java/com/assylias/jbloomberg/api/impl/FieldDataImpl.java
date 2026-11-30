package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.BloombergDataException;
import com.assylias.jbloomberg.api.DataError;
import com.assylias.jbloomberg.api.Field;
import com.assylias.jbloomberg.api.FieldData;
import com.assylias.jbloomberg.api.MissingValueException;
import org.jspecify.annotations.Nullable;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The values of one security, already converted to the types its fields declare. Built once by a parser, then only
 * read: {@link #get(Field)} is a map lookup.
 * <p>
 * A {@code FieldData} knows the errors reported for its security, so {@link #require(Field)} can say why a value is
 * missing instead of only that it is.
 */
final class FieldDataImpl implements FieldData {

    private final String security;
    private final Map<Field<?>, @Nullable Object> values;
    private final Map<Field<?>, DataError> errors;
    private final @Nullable DataError securityError;

    /**
     * @param errors the error that says why a handle has no value, for each handle that has one: an error of another
     *               handle of the same field, with other overrides, says nothing of this one
     */
    FieldDataImpl(String security, Map<Field<?>, @Nullable Object> values, Map<Field<?>, DataError> errors,
                  @Nullable DataError securityError) {
        this.security = security;
        this.values = values;
        this.errors = errors;
        this.securityError = securityError;
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> @Nullable T get(Field<T> field) {
        return (T) values.get(field);
    }

    @Override
    public <T> T require(Field<T> field) {
        T value = get(field);
        if (value != null) return value;
        DataError reason = reason(field);
        if (reason != null && !Records.isAbsent(reason)) throw new BloombergDataException(List.of(reason));
        throw new MissingValueException(security, field, reason);
    }

    String security() {
        return security;
    }

    /**
     * The error reported for the field on this security, or for the security itself; null when Bloomberg reported none.
     */
    @Nullable DataError reason(Field<?> field) {
        DataError reason = errors.get(field);
        return reason == null ? securityError : reason;
    }

    @Override
    public Set<Field<?>> fields() {
        return Collections.unmodifiableSet(values.keySet());
    }

    @Override
    public Map<String, @Nullable Object> asMap() {
        Map<String, @Nullable Object> map = new LinkedHashMap<>();
        values.forEach((field, value) -> map.putIfAbsent(field.name(), value));
        return Collections.unmodifiableMap(map);
    }

    @Override
    public String toString() {
        return security + asMap();
    }
}
