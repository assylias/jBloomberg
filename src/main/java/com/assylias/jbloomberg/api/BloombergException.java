package com.assylias.jbloomberg.api;

import org.jspecify.annotations.Nullable;

import java.io.Serial;

/**
 * The base class of the unchecked exceptions for failures that come from Bloomberg or from what it sent.
 * <ul>
 *   <li>{@link ConnectionException}: the session could not be started, or Bloomberg ended it.</li>
 *   <li>{@link AuthorisationException}: Bloomberg refused a Server API or B-PIPE {@link Authorisation} identity, or
 *       revoked the identity a request or subscription was made with.</li>
 *   <li>{@link RequestException}: the request failed as a whole, as opposed to the errors of one security or one field
 *       that a {@link Result} reports. Examples: an override field Bloomberg does not know, a service that is not
 *       available, an answer the library could not read.</li>
 *   <li>{@link RequestTimeoutException}: Bloomberg was silent for longer than {@link Connection#requestTimeout()}.</li>
 *   <li>{@link BloombergDataException}: a call that returns one value met one or more {@link DataError}s.
 *     <ul>
 *       <li>{@link MissingValueException}: a required field or primitive record component had no value.</li>
 *     </ul>
 *   </li>
 * </ul>
 * The other failures are Java's own. An argument the library refuses before sending anything throws
 * {@link IllegalArgumentException}. A session, view, stream or subscription used after it was closed throws
 * {@link IllegalStateException}.
 */
public class BloombergException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * Creates an exception with a message and no cause.
     *
     * @param message the detail message, which {@link #getMessage()} returns
     */
    public BloombergException(String message) {
        super(message);
    }

    /**
     * Creates an exception with a message and a cause.
     *
     * @param message the detail message, which {@link #getMessage()} returns
     * @param cause   the cause, or null
     */
    public BloombergException(String message, @Nullable Throwable cause) {
        super(message, cause);
    }
}
