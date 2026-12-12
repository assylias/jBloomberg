package com.assylias.jbloomberg.api;

import com.assylias.jbloomberg.api.impl.Sessions;

import java.util.concurrent.CompletableFuture;

/**
 * The entry point of the library: opens a {@link BloombergSession}.
 * <pre>{@code
 * try (BloombergSession session = Bloomberg.connect()) {
 *     double price = session.get("IBM US Equity", Field.of("PX_LAST", Double.class));
 * }
 * }</pre>
 */
public final class Bloomberg {

    private Bloomberg() {
    }

    /**
     * Connects to the Bloomberg terminal on this machine, with the settings of {@link Connection#desktop()}, and
     * blocks until the session is started.
     *
     * @return the started session, to close when done
     * @throws ConnectionException if the session could not be started within the connection's timeout
     */
    public static BloombergSession connect() {
        return connect(Connection.desktop());
    }

    /**
     * Connects with the given settings and blocks until the session is started. Use it instead of
     * {@link #connect()} to change timeouts, or to connect to a Server API or B-PIPE host.
     *
     * @param connection where and how to connect
     * @return the started session, to close when done
     * @throws ConnectionException    if the session could not be started within the connection's timeout
     * @throws AuthorisationException if the connection names a session identity and Bloomberg refuses it
     */
    public static BloombergSession connect(Connection connection) {
        return Sessions.connect(connection);
    }

    /**
     * Starts a session with the given settings without blocking. Use it instead of {@link #connect(Connection)} when
     * the calling thread must not wait.
     * <p>
     * The future completes with the session once it is started, or exceptionally with the exception that
     * {@link #connect(Connection)} would throw. Cancelling the future does not stop the start: a session that starts
     * after the future was cancelled, or completed in any other way, is closed.
     *
     * @param connection where and how to connect
     * @return a future of the started session
     */
    public static CompletableFuture<BloombergSession> connectAsync(Connection connection) {
        return Sessions.connectAsync(connection);
    }
}
