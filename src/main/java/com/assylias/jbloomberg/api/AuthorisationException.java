package com.assylias.jbloomberg.api;

import java.io.Serial;

/**
 * Thrown when Bloomberg refuses a Server API or B-PIPE {@link Authorisation} identity. Also thrown when a request or
 * subscription is made through a view of an identity that Bloomberg has revoked (see {@link Identity#revocation()}).
 * It carries Bloomberg's error category and message.
 */
public class AuthorisationException extends BloombergException {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * Bloomberg's error category.
     */
    private final String category;

    /**
     * Creates an exception whose message joins the category and Bloomberg's message.
     *
     * @param category Bloomberg's error category
     * @param message  Bloomberg's error message
     */
    public AuthorisationException(String category, String message) {
        super(category + " - " + message);
        this.category = category;
    }

    /**
     * Returns Bloomberg's error category.
     *
     * @return the category, such as {@code NO_AUTH}
     */
    public String category() {
        return category;
    }
}
