package com.assylias.jbloomberg.api;

/**
 * The state of a session, as {@link BloombergSession#state()} returns it and as the listener set with
 * {@link Connection#onStateChange(java.util.function.Consumer)} receives it.
 * <p>
 * Every session starts in {@code STARTING} and ends in {@code TERMINATED}, which comes once and is the last state. A
 * session that fails to start goes from {@code STARTING} to {@code TERMINATED}.
 */
public enum SessionState {
    /**
     * The session is being started: the first state of every session.
     */
    STARTING,
    /**
     * Bloomberg has started the session, which can now send requests and open subscriptions.
     */
    STARTED,
    /**
     * The connection to Bloomberg is lost. A request sent meanwhile gets no answer until the connection comes back, so
     * {@link Connection#requestTimeout()} bounds how long it waits.
     */
    CONNECTION_DOWN,
    /**
     * The connection to Bloomberg is up. Bloomberg reports it when the session first connects, and each time the
     * connection comes back after {@link #CONNECTION_DOWN}.
     */
    CONNECTION_UP,
    /**
     * The session has ended, because it was closed or because Bloomberg ended it. No other state follows.
     */
    TERMINATED
}
