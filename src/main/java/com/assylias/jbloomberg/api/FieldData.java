package com.assylias.jbloomberg.api;

import org.jspecify.annotations.Nullable;

import java.util.Map;
import java.util.Set;

/**
 * The field values returned for one security, read with typed {@link Field} handles. Use it instead of a record when
 * the fields are known only at run time.
 * <p>
 * Methods may be added to this interface in any 4.x release.
 */
public interface FieldData {

    /**
     * Returns the value of a field, or {@code null} if Bloomberg did not return one.
     *
     * @param <T>   the Java type of the field's value
     * @param field the field's handle, as it was requested
     * @return the field's value, or {@code null} if Bloomberg did not return one. To see why, look in
     *         {@link Result#errors()}, or use {@link #require(Field)}
     */
    <T> @Nullable T get(Field<T> field);

    /**
     * Returns the value of a field, and throws if Bloomberg did not return one.
     *
     * @param <T>   the Java type of the field's value
     * @param field the field's handle, as it was requested
     * @return the field's value, never {@code null}
     * @throws MissingValueException  if Bloomberg returned no value for the field, or said that it does not apply to the
     *                                security; Bloomberg's error, if any, is attached as the reason
     * @throws BloombergDataException if the field has no value because of another error, which it carries: a field
     *                                Bloomberg does not know, or a value the library cannot read
     */
    <T> T require(Field<T> field);

    /**
     * Returns the fields present in this {@code FieldData}.
     *
     * @return the unmodifiable set of fields present, in the order Bloomberg sent them
     */
    Set<Field<?>> fields();

    /**
     * Returns the values present, by field name.
     * <p>
     * Two handles of one field, with different overrides, types or scales, share a name. The map holds the value of
     * the first; {@link #get(Field)} tells them apart.
     *
     * @return an unmodifiable map of the present values, keyed by normalised field name, in the order of
     *         {@link #fields()}
     */
    Map<String, @Nullable Object> asMap();
}
