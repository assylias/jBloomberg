package com.assylias.jbloomberg.api;

import java.io.Serial;
import java.util.List;

/**
 * Thrown when a call that returns one value meets one or more {@link DataError}s, reported by Bloomberg or by the
 * library: a single-security method of {@link BloombergSession}, {@link Result#orThrow()} or
 * {@link FieldData#require(Field)}.
 * <p>
 * {@link #errors()} gives the errors, at least one; the message names the first few.
 */
public class BloombergDataException extends BloombergException {

    @Serial
    private static final long serialVersionUID = 1L;

    private static final int NAMED_IN_MESSAGE = 3;

    /**
     * The errors Bloomberg reported.
     */
    // List.copyOf returns a serializable list and every DataError is Serializable, which the compiler cannot see through List
    @SuppressWarnings("serial")
    private final List<DataError> errors;

    /**
     * Creates an exception whose message names the first few errors.
     *
     * @param errors the errors Bloomberg reported
     * @throws IllegalArgumentException if there is no error
     */
    public BloombergDataException(List<DataError> errors) {
        this(message(errors), errors);
    }

    /**
     * Creates an exception with a message of the subclass's own.
     *
     * @param message the detail message, which {@link #getMessage()} returns
     * @param errors  the errors Bloomberg reported
     * @throws IllegalArgumentException if there is no error
     */
    protected BloombergDataException(String message, List<DataError> errors) {
        super(message);
        if (errors.isEmpty()) throw new IllegalArgumentException("A data exception carries at least one error");
        this.errors = List.copyOf(errors);
    }

    private static String message(List<DataError> errors) {
        if (errors.size() == 1) return "1 error: " + errors.get(0);
        StringBuilder message = new StringBuilder().append(errors.size()).append(" errors: ");
        for (int i = 0; i < Math.min(errors.size(), NAMED_IN_MESSAGE); i++) {
            if (i > 0) message.append("; ");
            message.append(errors.get(i));
        }
        if (errors.size() > NAMED_IN_MESSAGE) message.append(" and ").append(errors.size() - NAMED_IN_MESSAGE).append(" more");
        return message.toString();
    }

    /**
     * Returns the errors Bloomberg reported.
     *
     * @return the errors, unmodifiable
     */
    public List<DataError> errors() {
        return errors;
    }
}
