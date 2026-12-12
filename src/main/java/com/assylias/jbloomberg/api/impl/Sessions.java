package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.BloombergSession;
import com.assylias.jbloomberg.api.Connection;
import com.assylias.jbloomberg.api.ConnectionException;
import com.bloomberglp.blpapi.CorrelationID;
import com.bloomberglp.blpapi.EventHandler;
import com.bloomberglp.blpapi.EventQueue;
import com.bloomberglp.blpapi.Session;
import com.bloomberglp.blpapi.SessionOptions;
import com.bloomberglp.blpapi.TlsOptions;
import com.bloomberglp.blpapi.ZfpUtil;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiFunction;
import java.util.function.Supplier;

/**
 * Builds a session from a {@link Connection}. The seams, how the Bloomberg session, its event queues and bbcomm are
 * obtained, are parameters of the package-private factory, so the session can be exercised end to end against a
 * mocked terminal.
 */
public final class Sessions {

    private Sessions() {
    }

    /**
     * Connects and blocks until the session is started.
     */
    public static BloombergSession connect(Connection connection) {
        return connect(connection, Session::new, EventQueue::new, Bbcomm.DEFAULT::ensure);
    }

    /**
     * Connects on a thread of its own; the future completes when the session is started, or exceptionally. A session
     * that starts after the future was cancelled or completed otherwise is closed.
     */
    public static CompletableFuture<BloombergSession> connectAsync(Connection connection) {
        return connectAsync(() -> connect(connection));
    }

    static CompletableFuture<BloombergSession> connectAsync(Supplier<BloombergSession> connect) {
        CompletableFuture<BloombergSession> future = new CompletableFuture<>();
        Thread.ofVirtual().name("jbloomberg-connect").start(() -> {
            try {
                BloombergSession session = connect.get();
                if (!future.complete(session)) session.close();
            } catch (RuntimeException | Error e) {
                future.completeExceptionally(e);
            }
        });
        return future;
    }

    static DefaultSession connect(Connection connection,
                                  BiFunction<SessionOptions, EventHandler, Session> sessions,
                                  Supplier<EventQueue> queues,
                                  Bbcomm.Start bbcomm) {
        return connect(connection, sessions, queues, bbcomm, Sessions::fetchZfpOptions);
    }

    static DefaultSession connect(Connection connection,
                                  BiFunction<SessionOptions, EventHandler, Session> sessions,
                                  Supplier<EventQueue> queues,
                                  Bbcomm.Start bbcomm,
                                  ZfpLookup zfp) {
        long deadline = DefaultSession.deadline(connection);
        Prepared prepared;
        try {
            prepared = options(connection, zfp, deadline);
        } catch (ConnectionException e) {
            throw new DefaultSession(connection, new SessionOptions(), null, sessions, queues, bbcomm).failSetup(e);
        }
        DefaultSession session = new DefaultSession(connection, prepared.options(), prepared.sessionIdentity(),
                sessions, queues, bbcomm);
        session.start(deadline);
        return session;
    }

    /**
     * The correlation id of the session identity's authorisation. Each session has its own, so one value serves them
     * all; it carries nothing of the authorisation, which blpapi would print with it.
     */
    static final CorrelationID SESSION_IDENTITY = new CorrelationID(new Object() {
        @Override
        public String toString() {
            return "session identity";
        }
    });

    /**
     * Bloomberg's options for a connection, and the correlation id of the session identity's authorisation when the
     * connection names one.
     */
    record Prepared(SessionOptions options, @Nullable CorrelationID sessionIdentity) {}

    /**
     * Fetches the session options of a Zero-Footprint connection from Bloomberg.
     */
    @FunctionalInterface
    interface ZfpLookup {
        SessionOptions fetch(Connection.Zfp port, Connection.Tls tls) throws InterruptedException;
    }

    /**
     * The {@link Connection} as Bloomberg's own options.
     */
    static Prepared options(Connection connection) {
        return options(connection, Sessions::fetchZfpOptions, DefaultSession.deadline(connection));
    }

    /**
     * @param deadline when the Zero-Footprint lookup must be over, as a {@link System#nanoTime()} value
     * @throws ConnectionException if the TLS credentials cannot be loaded, or the Zero-Footprint lookup fails or is not
     *                             over by the deadline
     */
    static Prepared options(Connection connection, ZfpLookup lookup, long deadline) {
        Connection.Zfp port = connection.zfp();
        SessionOptions options = port == null ? new SessionOptions() : zfp(connection, port, lookup, deadline);
        if (port == null) {
            SessionOptions.ServerAddress[] addresses = connection.hosts().stream()
                    .map(host -> new SessionOptions.ServerAddress(host.host(), host.port()))
                    .toArray(SessionOptions.ServerAddress[]::new);
            if (addresses.length > 0) options.setServerAddresses(addresses);
            Connection.Tls tls = connection.tls();
            if (tls != null) options.setTlsOptions(tls(tls));
        }
        options.setAutoRestartOnDisconnection(connection.autoRestart());
        tune(options, connection);
        CorrelationID identity = null;
        if (connection.sessionIdentity() != null) {
            identity = SESSION_IDENTITY;
            options.setSessionIdentityOptions(Authorising.toBlp(connection.sessionIdentity()), identity);
        }
        return new Prepared(options, identity);
    }

    /**
     * Sets the blpapi session options the connection sets, and leaves the others as blpapi has them.
     */
    private static void tune(SessionOptions options, Connection connection) {
        connection.keepAlive().ifPresent(options::setKeepAliveEnabled);
        connection.keepAliveIdleTime().ifPresent(d -> options.setDefaultKeepAliveInactivityTime(millis(d)));
        connection.keepAliveResponseTimeout().ifPresent(d -> options.setDefaultKeepAliveResponseTimeout(millis(d)));
        connection.maxQueuedEvents().ifPresent(options::setMaxEventQueueSize);
        connection.maxPendingRequests().ifPresent(options::setMaxPendingRequests);
        connection.maxSendCacheSize().ifPresent(options::setMaxSendCacheSize);
        connection.startAttempts().ifPresent(options::setNumStartAttempts);
        connection.schemaCheckTimeout().ifPresent(d -> options.setServiceCheckTimeout(millis(d)));
        connection.schemaDownloadTimeout().ifPresent(d -> options.setServiceDownloadTimeout(millis(d)));
        connection.slowConsumerWarningHigh().ifPresent(high -> options.setSlowConsumerWarningHiWaterMark((float) high));
        connection.slowConsumerWarningLow().ifPresent(low -> options.setSlowConsumerWarningLoWaterMark((float) low));
        connection.bandwidthSaving().ifPresent(saving -> options.setBandwidthSaveModeDisabled(!saving));
        connection.sessionName().ifPresent(options::setSessionName);
        connection.api().ifPresent(api -> options.setClientMode(switch (api) {
            case AUTO -> SessionOptions.ClientMode.AUTO;
            case DESKTOP -> SessionOptions.ClientMode.DAPI;
            case SERVER -> SessionOptions.ClientMode.SAPI;
        }));
    }

    /**
     * A duration {@link Connection} has checked to fit an {@code int} of milliseconds.
     */
    private static int millis(Duration d) {
        return Math.toIntExact(d.toMillis());
    }

    /**
     * Runs the lookup on a thread of its own, which is interrupted if the lookup is not over by the deadline.
     */
    private static SessionOptions zfp(Connection connection, Connection.Zfp port, ZfpLookup lookup, long deadline) {
        Connection.Tls tls = connection.tls();
        if (tls == null) throw new ConnectionException("A Zero-Footprint connection needs TLS credentials", null);
        FutureTask<SessionOptions> fetch = new FutureTask<>(() -> lookup.fetch(port, tls));
        Thread.ofVirtual().name("jbloomberg-zfp-lookup").start(fetch);
        try {
            return fetch.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            fetch.cancel(true);
            throw new ConnectionException("The Zero-Footprint session options were not fetched within "
                    + connection.connectTimeout(), null);
        } catch (InterruptedException e) {
            fetch.cancel(true);
            Thread.currentThread().interrupt();
            throw new ConnectionException("Interrupted while fetching the Zero-Footprint session options", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof ConnectionException failure) throw failure;
            throw new ConnectionException("Could not fetch the Zero-Footprint session options: " + reason(cause), cause);
        }
    }

    private static String reason(@Nullable Throwable failure) {
        if (failure == null) return "no reason given";
        String message = failure.getMessage();
        return message == null ? failure.getClass().getSimpleName() : message;
    }

    private static SessionOptions fetchZfpOptions(Connection.Zfp port, Connection.Tls tls) throws InterruptedException {
        ZfpUtil.Remote remote = switch (port) {
            case PORT_8194 -> ZfpUtil.Remote.REMOTE_8194;
            case PORT_8196 -> ZfpUtil.Remote.REMOTE_8196;
        };
        return ZfpUtil.getZfpOptionsForLeasedLines(remote, tls(tls));
    }

    private static TlsOptions tls(Connection.Tls tls) {
        try {
            return TlsOptions.createFromFiles(tls.clientCredentials().toString(),
                    tls.clientCredentialsPassword().toCharArray(), tls.trustMaterial().toString());
        } catch (TlsOptions.TlsInitializationException e) {
            throw new ConnectionException("Could not load the TLS credentials: " + reason(e), e);
        }
    }
}
