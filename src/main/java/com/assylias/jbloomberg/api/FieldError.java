package com.assylias.jbloomberg.api;

import org.jspecify.annotations.Nullable;

import java.time.LocalDate;
import java.util.List;

/**
 * An error for one field of a security; the other fields of the security keep their values. For example,
 * {@code BAD_FLD} with the subcategory {@code INVALID_FIELD} is a field Bloomberg does not know, and {@code BAD_FLD}
 * with a subcategory starting {@code NOT_APPLICABLE} is a field that does not apply to the security.
 * <p>
 * A history does not keep that difference. Bloomberg refuses a field it does not know, such as a misspelt name, as it
 * refuses a field that has no history: both get {@code NOT_APPLICABLE_TO_HIST_DATA}, and only the message differs,
 * "Invalid field" for the first and "Not valid historical field" for the second. So in a history a misspelt field is
 * read as missing. A reference request for the same field gets {@code INVALID_FIELD}.
 * <p>
 * Overrides are not reported here. Only an override field Bloomberg does not know fails the whole request, with a
 * {@link RequestException}. An override field that does not apply to the security, or that is not an override at all,
 * is ignored with no error. An override value Bloomberg cannot read makes the overridden field disappear from the
 * answer with no error, so it looks like a field with no data.
 * <p>
 * Besides Bloomberg's own categories, the library uses two of its own:
 * <ul>
 *   <li>{@code MISSING_VALUE}: a primitive record component had no value, and Bloomberg reported no error for its
 *       field. The security, or those dates of a historical series, is left out of the result. A field declared
 *       {@link java.time.LocalTime}, {@link java.time.LocalDate} or {@link java.time.OffsetTime} that Bloomberg sent
 *       in the other shape (a time field sent as a date, see {@link Field}) is reported in this category too; its
 *       value is {@code null}.</li>
 *   <li>{@code BAD_RESPONSE}: Bloomberg sent a value that cannot be converted to the Java type declared for the field
 *       (a string where a number was asked for, for example), or a bulk row that could not be built. The field's value
 *       is {@code null}, and the other fields of the security keep theirs.</li>
 * </ul>
 * A field is reported once per security and cause. A record left out because of a field Bloomberg refused is reported
 * by Bloomberg's error alone.
 *
 * @param security    the security, as it was requested
 * @param field       the field the error concerns, as it was requested
 * @param category    the error category, such as {@code BAD_FLD}
 * @param subcategory the error subcategory, or null when there is none
 * @param code        Bloomberg's error code, or 0 when there is none
 * @param message     the error message
 * @param dates       the dates of a historical answer that the error concerns, in chronological order: those whose
 *                    value was missing or could not be read. Empty for a reference answer, and for an error that
 *                    concerns every date, such as a field Bloomberg refused
 */
public record FieldError(String security, Field<?> field, String category, @Nullable String subcategory, int code,
                         String message, List<LocalDate> dates) implements DataError {

    /**
     * Creates an error, copying the dates.
     *
     * @param security    the security, as it was requested
     * @param field       the field the error concerns, as it was requested
     * @param category    the error category
     * @param subcategory the error subcategory, or null
     * @param code        the error code, or 0
     * @param message     the error message
     * @param dates       the dates of a historical answer that the error concerns, or empty
     */
    public FieldError {
        dates = List.copyOf(dates);
    }

    /**
     * Creates an error that concerns no date in particular.
     *
     * @param security    the security, as it was requested
     * @param field       the field the error concerns, as it was requested
     * @param category    the error category
     * @param subcategory the error subcategory, or null
     * @param code        the error code, or 0
     * @param message     the error message
     */
    public FieldError(String security, Field<?> field, String category, @Nullable String subcategory, int code,
                      String message) {
        this(security, field, category, subcategory, code, message, List.of());
    }
}
