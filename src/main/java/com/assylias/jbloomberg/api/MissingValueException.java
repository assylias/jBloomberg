package com.assylias.jbloomberg.api;

import org.jspecify.annotations.Nullable;

import java.io.Serial;
import java.time.LocalDate;
import java.util.List;

/**
 * Thrown when a required value is absent from Bloomberg's answer, or when Bloomberg reported that the field does not
 * apply to the security. A value is required by {@link BloombergSession#get(String, Field)}, by
 * {@link FieldData#require(Field)}, and for a primitive record component under {@link Missing#FAIL}.
 * <p>
 * {@link #reason()} gives the {@link DataError} that Bloomberg reported, when it reported one. {@link #errors()} holds
 * that error, or, when Bloomberg reported none, a {@code MISSING_VALUE} {@link FieldError} naming the security, the
 * field and the date.
 * <p>
 * Other errors are not missing values: a field Bloomberg does not know ({@code BAD_FLD} with subcategory
 * {@code INVALID_FIELD}), a value the library cannot read ({@code BAD_RESPONSE}), and a security Bloomberg refused or
 * answered nothing for. They throw a {@link BloombergDataException} carrying the error instead (see {@link Missing}).
 * In a history, though, Bloomberg refuses a misspelt field as it refuses a field with no history, with the subcategory
 * {@code NOT_APPLICABLE_TO_HIST_DATA}. There a misspelt field is a missing value, and the {@link #reason()} of this
 * exception has Bloomberg's message "Invalid field".
 */
public class MissingValueException extends BloombergDataException {

    @Serial
    private static final long serialVersionUID = 1L;

    private static final String MISSING_VALUE = "MISSING_VALUE";

    /**
     * The security whose value is missing.
     */
    private final String security;
    /**
     * The field whose value is missing.
     */
    private final Field<?> field;
    /**
     * The date of a historical series the value is missing on, or null.
     */
    private final @Nullable LocalDate date;
    /**
     * The error Bloomberg reported, or null.
     */
    private final @Nullable DataError reason;

    /**
     * Creates an exception for a value missing from a reference answer.
     *
     * @param security the security whose value is missing
     * @param field    the field whose value is missing
     * @param reason   the error Bloomberg reported, or null when it reported none
     */
    public MissingValueException(String security, Field<?> field, @Nullable DataError reason) {
        this(security, field, null, reason);
    }

    /**
     * Creates an exception for a value missing from a reference answer, or on a date of a historical answer.
     *
     * @param security the security whose value is missing
     * @param field    the field whose value is missing
     * @param date     the date of a historical answer the value is missing on, or null
     * @param reason   the error Bloomberg reported, or null when it reported none
     */
    public MissingValueException(String security, Field<?> field, @Nullable LocalDate date, @Nullable DataError reason) {
        this("No value for " + field.name() + " on " + security + (date == null ? "" : " on " + date), security, field,
                date, reason);
    }

    /**
     * Creates an exception with a message of the caller's own, to which the reason is appended.
     *
     * @param message  the message, which names every field missing when there are several
     * @param security the security whose value is missing
     * @param field    the field whose value is missing, the first of the record's when several are
     * @param date     the date of a historical answer the value is missing on, or null
     * @param reason   the error Bloomberg reported, or null when it reported none
     */
    public MissingValueException(String message, String security, Field<?> field, @Nullable LocalDate date,
                                 @Nullable DataError reason) {
        super(message + (reason == null ? "" : ": " + reason), List.of(reason == null
                ? new FieldError(security, field, MISSING_VALUE, null, 0, "Bloomberg returned no value for " + field.name(),
                        date == null ? List.of() : List.of(date))
                : reason));
        this.security = security;
        this.field = field;
        this.date = date;
        this.reason = reason;
    }

    /**
     * Returns the security whose value is missing.
     *
     * @return the security, as it was requested
     */
    public String security() {
        return security;
    }

    /**
     * Returns the field whose value is missing.
     *
     * @return the field missing, the first of the record's when several are
     */
    public Field<?> field() {
        return field;
    }

    /**
     * Returns the date on which the value is missing, for a historical series.
     *
     * @return the date of a historical series the value is missing on (the earliest when there are several), or null
     *         for a reference answer
     */
    public @Nullable LocalDate date() {
        return date;
    }

    /**
     * Returns the error Bloomberg reported for the missing value.
     *
     * @return the error, or null when Bloomberg reported none
     */
    public @Nullable DataError reason() {
        return reason;
    }
}
