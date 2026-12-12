package com.assylias.jbloomberg.api;

import java.io.Serial;

/**
 * Thrown when Bloomberg sends nothing for a request within {@link Connection#requestTimeout()}. The library cancels
 * the request before it throws.
 */
public class RequestTimeoutException extends BloombergException {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * Creates an exception with a message.
     *
     * @param message the detail message, which {@link #getMessage()} returns
     */
    public RequestTimeoutException(String message) {
        super(message);
    }
}
