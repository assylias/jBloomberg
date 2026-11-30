package com.assylias.jbloomberg.api;

import org.jspecify.annotations.Nullable;

import java.io.Serial;

/**
 * Thrown when a session cannot be started within {@link Connection#connectTimeout()}, or fails to connect. For
 * example, {@code bbcomm} (the terminal's process that a Desktop API session connects to) is not running, the
 * terminal is not logged in, or the host and port cannot be reached.
 */
public class ConnectionException extends BloombergException {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * Creates an exception with a message and a cause.
     *
     * @param message the detail message, which {@link #getMessage()} returns
     * @param cause   the cause, or null
     */
    public ConnectionException(String message, @Nullable Throwable cause) {
        super(message, cause);
    }
}
