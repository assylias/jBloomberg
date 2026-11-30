package com.assylias.jbloomberg.api;

import org.jspecify.annotations.Nullable;

import java.io.Serial;

/**
 * Thrown when a request fails as a whole, not for one security or one field. Either Bloomberg refused or failed the
 * request, or the library could not read Bloomberg's answer. Bloomberg refuses a request with malformed parameters,
 * such as an override field it does not know. It fails a request when its service is down, or when the connection is
 * lost while the request runs.
 * <p>
 * When Bloomberg refused the request, the category, subcategory, code and message are Bloomberg's own. The library
 * uses two categories of its own: {@code REQUEST_FAILURE} when Bloomberg failed the request without saying why, and
 * {@code BAD_RESPONSE} when a bar or a tick could not be read.
 */
public class RequestException extends BloombergException {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * Bloomberg's error category, or one of the library's own.
     */
    private final String category;
    /**
     * Bloomberg's error subcategory, or null.
     */
    private final @Nullable String subcategory;
    /**
     * Bloomberg's error code, or 0.
     */
    private final int code;

    /**
     * Creates an exception with a category and a message, no subcategory and the code 0.
     *
     * @param category the error category
     * @param message  the error message
     */
    public RequestException(String category, String message) {
        this(category, null, 0, message);
    }

    /**
     * Creates an exception for an answer the library could not read, with no subcategory and the code 0.
     *
     * @param category the error category
     * @param message  the error message
     * @param cause    why the library could not read Bloomberg's answer, or null
     */
    public RequestException(String category, String message, @Nullable Throwable cause) {
        this(category, null, 0, message, cause);
    }

    /**
     * Creates an exception from all the parts of Bloomberg's error. The exception's message joins the category, the
     * subcategory when there is one, and the error message.
     *
     * @param category    the error category
     * @param subcategory the error subcategory, or null or empty when there is none
     * @param code        the error code, or 0 when there is none
     * @param message     the error message
     */
    public RequestException(String category, @Nullable String subcategory, int code, String message) {
        this(category, subcategory, code, message, null);
    }

    private RequestException(String category, @Nullable String subcategory, int code, String message,
                             @Nullable Throwable cause) {
        super(category + (subcategory == null || subcategory.isEmpty() ? "" : " - " + subcategory) + " - " + message,
                cause);
        this.category = category;
        this.subcategory = subcategory == null || subcategory.isEmpty() ? null : subcategory;
        this.code = code;
    }

    /**
     * Returns the error category: Bloomberg's, such as {@code BAD_ARGS} or {@code IO_ERROR}, or one of the library's
     * own.
     *
     * @return the category, such as {@code BAD_ARGS}
     */
    public String category() {
        return category;
    }

    /**
     * Returns Bloomberg's error subcategory.
     *
     * @return the subcategory, or null when Bloomberg gave none
     */
    public @Nullable String subcategory() {
        return subcategory;
    }

    /**
     * Returns Bloomberg's error code.
     *
     * @return the code, or 0 when Bloomberg gave none
     */
    public int code() {
        return code;
    }
}
