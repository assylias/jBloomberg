package com.assylias.jbloomberg.api;

import org.jspecify.annotations.Nullable;

/**
 * A change of a session's state, as the listener set with
 * {@link Connection#onStateChange(java.util.function.Consumer)} receives it, with the reason Bloomberg gave when it
 * gave one.
 * <p>
 * Bloomberg attaches a {@link Reason} when a session fails to start, and may attach one when it ends a session; it gave
 * none when a terminal was logged out. The other changes carry a {@code null} reason: starting, losing and recovering
 * the connection, and a session closed with {@link BloombergSession#close()}.
 * <p>
 * The listener sees a failure to start even when {@link Bloomberg#connect(Connection)} throws a
 * {@link ConnectionException}; the exception's message gives the same reason.
 *
 * @param session the session whose state changed. Every session opened from one {@link Connection} shares its
 *                listener, so this tells a retried or replaced session from the live one. {@code STARTING} and the
 *                changes before {@code STARTED} arrive before {@link Bloomberg#connect(Connection)} has returned that
 *                session to its caller
 * @param state   the new state
 * @param reason  why Bloomberg refused or ended the session, or {@code null} when it did not say
 */
public record SessionChange(BloombergSession session, SessionState state, @Nullable Reason reason) {

    /**
     * The error details reported by Bloomberg when a session fails to start or terminates.
     *
     * @param source      the Bloomberg component that reported the error, e.g. {@code "Session"}
     * @param code        Bloomberg's numeric error code, e.g. {@code 1001}
     * @param category    Bloomberg's error category, e.g. {@code "UNCLASSIFIED"}
     * @param subcategory Bloomberg's error subcategory, or {@code null} if none was provided
     * @param description Bloomberg's error description, e.g. {@code "CONNECTION_FAILURE"}
     */
    public record Reason(String source, int code, String category, @Nullable String subcategory, String description) {

        /**
         * Formats the reason as {@code "description (category[, subcategory], code N)"}.
         */
        @Override
        public String toString() {
            return description + " (" + category + (subcategory == null ? "" : ", " + subcategory)
                    + ", code " + code + ")";
        }
    }
}
