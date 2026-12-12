package com.assylias.jbloomberg.api;

import org.jspecify.annotations.Nullable;

import java.io.Serializable;

/**
 * An error that Bloomberg, or the library, reported for one security ({@link SecurityError}) or for one field of a
 * security ({@link FieldError}) in an answer.
 */
public sealed interface DataError extends Serializable permits SecurityError, FieldError {

    /**
     * Returns the security the error concerns.
     *
     * @return the security, as it was requested
     */
    String security();

    /**
     * Returns the error category, such as {@code BAD_SEC}, {@code BAD_FLD}, {@code NO_DATA}, or {@code MISSING_VALUE}.
     *
     * @return the category: Bloomberg's, or one of the library's own, {@code NO_DATA}, {@code MISSING_VALUE} and
     *         {@code BAD_RESPONSE}
     */
    String category();

    /**
     * Returns the error subcategory, such as {@code INVALID_FIELD}.
     *
     * @return the subcategory, or null when there is none
     */
    @Nullable String subcategory();

    /**
     * Returns Bloomberg's error code.
     *
     * @return the code, or 0 when there is none
     */
    int code();

    /**
     * Returns the error message, written for a person to read.
     *
     * @return the message: Bloomberg's text, or the library's for its own categories
     */
    String message();
}
