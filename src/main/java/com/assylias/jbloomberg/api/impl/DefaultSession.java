package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.Authorisation;
import com.assylias.jbloomberg.api.AuthorisationException;
import com.assylias.jbloomberg.api.Bar;
import com.assylias.jbloomberg.api.Bars;
import com.assylias.jbloomberg.api.BloombergDataException;
import com.assylias.jbloomberg.api.BloombergException;
import com.assylias.jbloomberg.api.BloombergSession;
import com.assylias.jbloomberg.api.Connection;
import com.assylias.jbloomberg.api.ConnectionException;
import com.assylias.jbloomberg.api.DataError;
import com.assylias.jbloomberg.api.Dated;
import com.assylias.jbloomberg.api.Field;
import com.assylias.jbloomberg.api.FieldData;
import com.assylias.jbloomberg.api.FieldError;
import com.assylias.jbloomberg.api.History;
import com.assylias.jbloomberg.api.Identity;
import com.assylias.jbloomberg.api.Missing;
import com.assylias.jbloomberg.api.Ref;
import com.assylias.jbloomberg.api.RequestTimeoutException;
import com.assylias.jbloomberg.api.ResponseStream;
import com.assylias.jbloomberg.api.Result;
import com.assylias.jbloomberg.api.SecurityError;
import com.assylias.jbloomberg.api.SessionChange;
import com.assylias.jbloomberg.api.SessionState;
import com.assylias.jbloomberg.api.Subscription;
import com.assylias.jbloomberg.api.SubscriptionEvent;
import com.assylias.jbloomberg.api.SubscriptionOptions;
import com.assylias.jbloomberg.api.Tick;
import com.assylias.jbloomberg.api.Ticks;
import com.bloomberglp.blpapi.CorrelationID;
import com.bloomberglp.blpapi.Element;
import com.bloomberglp.blpapi.EventQueue;
import com.bloomberglp.blpapi.NotFoundException;
import com.bloomberglp.blpapi.Request;
import com.bloomberglp.blpapi.Service;
import com.bloomberglp.blpapi.Session;
import com.bloomberglp.blpapi.SessionOptions;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.ref.Cleaner;
import java.lang.ref.WeakReference;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * The session: a started Bloomberg connection, the requests that go through it and the subscriptions it feeds.
 * <p>
 * Requests block the calling thread and use their own event queue, so a request is exactly as concurrent as the caller
 * makes it: a virtual thread per query costs nothing, and there is no fixed pool of ten library threads to run out
 * of. Subscriptions keep the asynchronous handler, because that is what Bloomberg pushes to.
 * <p>
 * Views ({@link #as}) are instances of this class sharing the connection with a different identity.
 */
final class DefaultSession implements BloombergSession {

    private static final Logger logger = LoggerFactory.getLogger(DefaultSession.class);
    private static final AtomicInteger SESSION_NUMBER = new AtomicInteger();
    private static final AtomicInteger SUBSCRIPTION_NUMBER = new AtomicInteger();

    /**
     * Cancels the request of a response stream its caller let go of without closing it.
     */
    private static final Cleaner ABANDONED = Cleaner.create(Thread.ofVirtual().name("jbloomberg-abandoned-responses").factory());

    private final int number;
    private final Connection connection;
    private final Session session;
    private final Supplier<EventQueue> queues;
    private final Bbcomm.Start bbcomm;
    private final Subscriptions subscriptions;
    private final AtomicReference<SessionState> state;
    private final Set<String> openServices;
    private final Map<CorrelationID, CompletableFuture<Authorising.Outcome>> authorisations;

    /**
     * What Bloomberg has said about each identity authorised on this session, by the correlation id of its
     * authorisation, which is what Bloomberg addresses it to, and by the identity, which is what a subscription knows.
     * Kept for the session's life, as blpapi keeps the identities themselves: neither can be released.
     */
    private final Map<CorrelationID, IdentityImpl.Standing> standings;
    private final Map<com.bloomberglp.blpapi.Identity, IdentityImpl.Standing> standingsByIdentity;
    private final Map<String, Field.Info> fieldInfos;

    /**
     * The services being opened, by the correlation id their outcome arrives under: an empty answer when the service
     * opened, Bloomberg's reason when it did not.
     */
    private final Map<CorrelationID, CompletableFuture<Optional<ErrorInfo>>> openings;
    private final List<AutoCloseable> owned;

    /**
     * The responses of this session or view still running, so that ending it ends them; weak, so that a stream its
     * caller let go of can still be collected, and cancelled.
     */
    private final Set<WeakReference<MessageStream>> streams = ConcurrentHashMap.newKeySet();
    private final com.bloomberglp.blpapi.@Nullable Identity identity;

    /**
     * The identity of a view, null for a root session.
     */
    private final @Nullable IdentityImpl user;

    /**
     * Whether this view is registered with its parent, which it is while it holds a subscription or a response, so
     * that ending the parent ends them. Guarded by this.
     */
    private boolean registered;
    private final Duration requestTimeout;
    private final @Nullable DefaultSession parent;
    private final @Nullable CorrelationID sessionIdentity;

    /**
     * The session's own thread, which tells the listener about every change and ends the session Bloomberg ended.
     */
    private final StateDelivery delivery;

    /**
     * Held while a change is recorded and queued for the listener, so that the listener is told the changes in the
     * order they were recorded, whichever threads recorded them.
     */
    private final Object changes;

    /**
     * The change that decided the start: STARTED, or TERMINATED.
     */
    private final CompletableFuture<SessionChange> startup;

    /**
     * The TERMINATED change, once there is one. Nothing is recorded after it.
     */
    private final CompletableFuture<SessionChange> termination;

    /**
     * Set by whoever ends this session or view first: its user closing it, a start that failed, or Bloomberg ending
     * it. Completed once its subscriptions and views are ended and, for the root, blpapi's session is stopped.
     */
    private final AtomicBoolean ending = new AtomicBoolean();
    private final CompletableFuture<Void> ended = new CompletableFuture<>();

    /**
     * Held to start blpapi's session and to stop it, so that a session being ended is never started after it was
     * stopped.
     */
    private final Object startStop = new Object();

    /**
     * Whether its user closed it, which is what decides between the two exceptions of an ended session.
     */
    private volatile boolean closed;

    /**
     * @param sessionIdentity the correlation id of the session identity's authorisation, when the connection names one
     * @param sessions        creates the Bloomberg session from the options and the event handler
     * @param queues          creates a queue per request; injected so that a test can answer without a terminal
     * @param bbcomm          starts bbcomm when the connection is local and asks for it
     */
    DefaultSession(Connection connection, SessionOptions options, @Nullable CorrelationID sessionIdentity,
                   BiFunction<SessionOptions, com.bloomberglp.blpapi.EventHandler, Session> sessions,
                   Supplier<EventQueue> queues, Bbcomm.Start bbcomm) {
        this.number = SESSION_NUMBER.incrementAndGet();
        this.connection = connection;
        this.queues = queues;
        this.bbcomm = bbcomm;
        this.state = new AtomicReference<>(SessionState.STARTING);
        this.openServices = ConcurrentHashMap.newKeySet();
        this.authorisations = new ConcurrentHashMap<>();
        this.standings = new ConcurrentHashMap<>();
        this.standingsByIdentity = java.util.Collections.synchronizedMap(new java.util.IdentityHashMap<>());
        this.fieldInfos = new ConcurrentHashMap<>();
        this.openings = new ConcurrentHashMap<>();
        this.owned = new CopyOnWriteArrayList<>();
        this.identity = null;
        this.user = null;
        this.requestTimeout = connection.requestTimeout();
        this.parent = null;
        this.sessionIdentity = sessionIdentity;
        this.delivery = new StateDelivery(number);
        this.changes = new Object();
        this.startup = new CompletableFuture<>();
        this.termination = new CompletableFuture<>();
        if (sessionIdentity != null) authorisations.put(sessionIdentity, new CompletableFuture<>());
        this.session = sessions.apply(options, new SessionHandler(this::onState, this::onSubscription, this::onAuthorisation,
                this::onServiceStatus, e -> {}));
        this.subscriptions = new Subscriptions(session);
    }

    /**
     * A view of another session: the same connection, a different identity.
     */
    private DefaultSession(DefaultSession parent, IdentityImpl user) {
        this.number = parent.number;
        this.connection = parent.connection;
        this.session = parent.session;
        this.queues = parent.queues;
        this.bbcomm = parent.bbcomm;
        this.subscriptions = parent.subscriptions;
        this.state = parent.state;
        this.openServices = parent.openServices;
        this.authorisations = parent.authorisations;
        this.standings = parent.standings;
        this.standingsByIdentity = parent.standingsByIdentity;
        this.fieldInfos = parent.fieldInfos;
        this.openings = parent.openings;
        this.owned = new CopyOnWriteArrayList<>();
        this.identity = user.identity();
        this.user = user;
        this.requestTimeout = parent.requestTimeout;
        this.parent = parent;
        this.sessionIdentity = null;
        this.delivery = parent.delivery;
        this.changes = parent.changes;
        this.startup = parent.startup;
        this.termination = parent.termination;
    }

    // ---- lifecycle ------------------------------------------------------------------------------------------------

    /**
     * Starts the session and blocks until Bloomberg says it is started, and has authorised the session identity if
     * the connection names one, all within the connection's timeout. A start that fails stops blpapi's session and
     * ends this one: the listener is told TERMINATED before this throws.
     *
     * @throws ConnectionException    if it is not started within the connection's timeout
     * @throws AuthorisationException if Bloomberg refuses the session identity
     */
    void start() {
        start(deadline(connection));
    }

    /**
     * Starts the session by a deadline that began counting before this was called.
     *
     * @param deadline a {@link System#nanoTime()} value, from {@link #deadline(Connection)}
     */
    void start(long deadline) {
        logger.info("Starting Bloomberg session #{} to {}", number, where());
        change(SessionState.STARTING, null);
        try {
            if (connection.autoStartBbcomm()) {
                if (Net.isDesktop(connection)) {
                    try {
                        bbcomm.ensure(connection.hosts().get(0), deadline);
                    } catch (ConnectionException e) {
                        throw unstarted(e);
                    } catch (RuntimeException e) {
                        throw unstarted(new ConnectionException("bbcomm could not be started for " + where() + ": "
                                + e.getMessage(), e));
                    }
                } else {
                    logger.warn("Session #{}: bbcomm is not started, as {} is not the Bloomberg terminal on this machine",
                            number, where());
                }
            }
            boolean started;
            try {
                synchronized (startStop) {
                    started = !isEnding();
                    if (started) session.startAsync();
                }
            } catch (IOException | IllegalStateException e) {
                throw abandon(new ConnectionException("Could not start the Bloomberg session", e));
            }
            if (!started) {
                throw abandon(new ConnectionException("The Bloomberg session was closed while it was starting", null));
            }
            SessionChange outcome = await(startup, deadline);
            if (outcome == null) {
                throw abandon(new ConnectionException("The Bloomberg session was not started within "
                        + connection.connectTimeout(), null));
            }
            if (outcome.state() != SessionState.STARTED) throw abandon(refusal(outcome));
            if (sessionIdentity != null) awaitSessionIdentity(sessionIdentity, deadline);
        } finally {
            if (sessionIdentity != null) authorisations.remove(sessionIdentity);
        }
    }

    /**
     * Ends a session that could not be set up, before Bloomberg's session was started: the listener is told STARTING,
     * then TERMINATED, as for any start that fails.
     *
     * @return the failure, for its caller to throw
     */
    ConnectionException failSetup(ConnectionException failure) {
        logger.info("Starting Bloomberg session #{} to {}", number, where());
        change(SessionState.STARTING, null);
        unstarted(failure);
        return failure;
    }

    /**
     * When a start that begins now must be over, as a {@link System#nanoTime()} value.
     */
    static long deadline(Connection connection) {
        return System.nanoTime() + nanos(connection.connectTimeout());
    }

    /**
     * Where the session connects, as the caller wrote it.
     */
    private String where() {
        Connection.Zfp zfp = connection.zfp();
        if (zfp != null) return "Zero-Footprint " + zfp;
        return connection.hosts().stream().map(host -> host.host() + ":" + host.port())
                .collect(java.util.stream.Collectors.joining(", "));
    }

    /**
     * A timeout in nanoseconds; {@link Connection#NO_TIMEOUT}, or one too long to count in nanoseconds, is as long as a
     * deadline can be, about 292 years.
     */
    private static long nanos(Duration timeout) {
        if (Connection.NO_TIMEOUT.equals(timeout)) return Long.MAX_VALUE;
        try {
            return timeout.toNanos();
        } catch (ArithmeticException e) {
            return Long.MAX_VALUE;
        }
    }

    /**
     * Waits for a future until the deadline, and null if it has not completed by then. An interrupt abandons the start
     * and is thrown as a {@link ConnectionException}, with the interrupt flag set again.
     */
    private <T> @Nullable T await(CompletableFuture<T> future, long deadline) {
        try {
            return future.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            return null;
        } catch (InterruptedException e) {
            RuntimeException failure = abandon(new ConnectionException("Interrupted while starting the Bloomberg session", e));
            Thread.currentThread().interrupt();
            throw failure;
        } catch (ExecutionException e) {
            throw new IllegalStateException("A start is never completed with an exception", e);
        }
    }

    /**
     * Ends a session that failed before Bloomberg's session was started, and returns what its caller is told: there is
     * nothing to stop.
     */
    private RuntimeException unstarted(RuntimeException failure) {
        ending.set(true);
        ended.complete(null);
        change(SessionState.TERMINATED, null);
        delivery.await();
        return failure;
    }

    /**
     * Ends a session whose start failed, and returns what its caller is told.
     */
    private RuntimeException abandon(RuntimeException failure) {
        end();
        delivery.await();
        return failure;
    }

    /**
     * What the caller is told about a start Bloomberg refused. blpapi authorises the session identity before the
     * session starts and ends the session if the identity is refused (blpapi's Javadoc of
     * {@code SessionOptions.setSessionIdentityOptions}), so a refused identity arrives as a refused start. Never
     * observed, since a session identity needs a B-PIPE: the refusal is taken from the identity's outcome when one
     * came, else the start failure is reported as any other.
     */
    private RuntimeException refusal(SessionChange outcome) {
        CompletableFuture<Authorising.Outcome> identityOutcome =
                sessionIdentity == null ? null : authorisations.get(sessionIdentity);
        Authorising.Outcome answer = identityOutcome == null ? null : identityOutcome.getNow(null);
        ErrorInfo refused = answer == null ? null : answer.error();
        if (refused != null) return new AuthorisationException(refused.category(), refused.message());
        return new ConnectionException(startupFailure(outcome.reason()), null);
    }

    /**
     * What the caller is told about a start Bloomberg refused: where it connected, Bloomberg's own reason, which is about
     * one host when there are several, then, for the terminal on this machine, what makes a start fail there.
     */
    private String startupFailure(SessionChange.@Nullable Reason why) {
        String message = "The Bloomberg session to " + where() + " could not be started"
                + (why == null ? ", and Bloomberg gave no reason." : ": " + why + ".");
        // Whatever Bloomberg's words: blpapi 3.16.1.2 described a terminal nobody was logged in to as
        // CONNECTION_FAILURE; blpapi 3.26.10.1 describes both that and a port nothing listens on, as when the terminal
        // is not running, as IO_ERROR "Failed to finish connect. Connection refused: getsockopt" (Desktop API,
        // November 2026; ConnectingTest.aRefusedDesktopConnectionNamesTheHostAndSaysWhatToCheck, and the manual
        // LoggedOutTerminalTest).
        if (Net.isDesktop(connection)) {
            message += " The Bloomberg terminal must be running and you must be logged in to it on this machine.";
        }
        return message;
    }

    /**
     * Waits for the session identity's outcome within what is left of the connection's timeout, and no longer than the
     * session lasts.
     */
    private void awaitSessionIdentity(CorrelationID correlationId, long deadline) {
        CompletableFuture<Authorising.Outcome> outcome =
                java.util.Objects.requireNonNull(authorisations.get(correlationId));
        Authorisation authorisation = java.util.Objects.requireNonNull(connection.sessionIdentity());
        if (await(CompletableFuture.anyOf(outcome, termination), deadline) == null) {
            throw abandon(new ConnectionException("The session identity " + authorisation + " was not authorised within "
                    + connection.connectTimeout(), null));
        }
        Authorising.Outcome answer = outcome.getNow(null);
        if (answer == null) {
            throw abandon(new ConnectionException(startupFailure(termination.join().reason()), null));
        }
        ErrorInfo refused = answer.error();
        if (refused != null) throw abandon(new AuthorisationException(refused.category(), refused.message()));
    }

    /**
     * A change Bloomberg reported, on blpapi's event thread: the library's own bookkeeping runs here, before the
     * listener is told, and the rest is handed to the session's own thread.
     */
    private void onState(SessionState newState, SessionChange.@Nullable Reason why) {
        logger.debug("Session #{}: {} {}", number, newState, why == null ? "" : why);
        if (state.get() != SessionState.TERMINATED) {
            if (newState == SessionState.CONNECTION_DOWN) subscriptions.connectionDown(Instant.now());
            if (newState == SessionState.CONNECTION_UP) subscriptions.connectionUp();
        }
        change(newState, why);
    }

    /**
     * Records a change and queues it for the listener. Nothing is recorded after TERMINATED, which comes once. When
     * Bloomberg ended the session, its subscriptions and views are ended and blpapi's session stopped before the
     * listener is told, on the session's own thread, never on blpapi's; when the session is being closed or its start
     * abandoned, the listener is told once whoever does it has ended them and stopped blpapi's session, whichever
     * recorded TERMINATED.
     */
    private void change(SessionState newState, SessionChange.@Nullable Reason why) {
        SessionChange change = new SessionChange(this, newState, why);
        synchronized (changes) {
            if (state.get() == SessionState.TERMINATED) {
                logger.debug("Session #{} has terminated: {} is dropped", number, newState);
                return;
            }
            state.set(newState);
            if (newState == SessionState.STARTED || newState == SessionState.TERMINATED) startup.complete(change);
            if (newState != SessionState.TERMINATED) {
                delivery.submit(() -> tell(change), false);
                return;
            }
            termination.complete(change);
            delivery.submit(() -> {
                end();
                tell(change);
            }, true);
        }
    }

    private void tell(SessionChange change) {
        connection.stateListener().accept(change);
    }

    /**
     * Hands a subscription message on. The end of a subscription made as an identity Bloomberg revoked names the
     * revocation, which the message itself does not.
     */
    private void onSubscription(CorrelationID correlationId, SubscriptionMessage message) {
        subscriptions.dispatch(correlationId, revoked(correlationId, message));
    }

    private SubscriptionMessage revoked(CorrelationID correlationId, SubscriptionMessage message) {
        if (!message.isError()) return message;
        com.bloomberglp.blpapi.Identity sentAs = subscriptions.identityOf(correlationId);
        IdentityImpl.Standing standing = sentAs == null ? null : standingsByIdentity.get(sentAs);
        SessionChange.Reason revocation = standing == null ? null : standing.revocation();
        if (revocation == null) return message;
        // When a Server API user logged out of the terminal, Bloomberg sent AuthorizationRevoked with the reason (NO_AUTH,
        // INVALID_DISPLAY, code 103), then within milliseconds ended the identity's subscription with
        // SubscriptionTerminated, CANCELLED, "Subscription cancelled", which names nothing; both reached the session's
        // handler, in that order. Seen with the Server API, blpapi 3.26.10.1, November 2026; ServerApiRevocationTest
        // checks it again.
        return SubscriptionMessage.error("AuthorizationRevoked", new ErrorInfo(revocation.category(),
                revocation.subcategory(), revocation.code(), revocation.description()), message.received());
    }

    /**
     * What Bloomberg said about an identity: the outcome its authorisation waits for, its revocation, or a change of
     * its entitlements.
     */
    private void onAuthorisation(CorrelationID correlationId, Authorising.Outcome outcome) {
        IdentityImpl.Standing standing = standings.get(correlationId);
        if (outcome.isUpdate()) {
            if (standing == null) {
                logger.debug("Authorisation news for an unknown request {}: {}", correlationId, outcome);
                return;
            }
            logger.warn("Bloomberg changed the entitlements of the identity authorised under {}: {}", correlationId,
                    outcome.reason());
            standing.entitlementsChanged();
            return;
        }
        if (standing != null && outcome.isRevocation()) {
            // Nothing in flight is ended here: within milliseconds of AuthorizationRevoked, Bloomberg ends each
            // subscription of the identity with SubscriptionTerminated and fails its request in flight with
            // RequestFailure, CANCELLED, "Request cancelled due to authorization failure". Seen with the Server API,
            // blpapi 3.26.10.1, November 2026; ServerApiRevocationTest checks it again.
            logger.warn("Bloomberg revoked the identity authorised under {}: {}", correlationId, outcome.reason());
            standing.revoke(outcome.reason());
        }
        CompletableFuture<Authorising.Outcome> future = authorisations.get(correlationId);
        if (future == null) {
            if (standing == null) logger.debug("Authorisation news for an unknown request {}: {}", correlationId,
                    outcome);
            return;
        }
        future.complete(outcome);
    }

    /**
     * Registers interest in the outcome of an authorisation about to be requested with the given id, and in anything
     * Bloomberg says about the identity afterwards.
     *
     * @throws RuntimeException what a call on the ended session throws, if it is ending: the end may have released
     *                          the authorisations waiting before this one was registered
     */
    // The future returned by whenComplete only repeats the outcome of the one the caller gets
    @SuppressWarnings("FutureReturnValueIgnored")
    CompletableFuture<Authorising.Outcome> expectAuthorisation(CorrelationID correlationId,
                                                               IdentityImpl.Standing standing) {
        CompletableFuture<Authorising.Outcome> future = new CompletableFuture<>();
        standings.put(correlationId, standing);
        authorisations.put(correlationId, future);
        future.whenComplete((outcome, error) -> authorisations.remove(correlationId));
        if (isEnding()) {
            forgetAuthorisation(correlationId);
            throw endOfSession();
        }
        return future;
    }

    /**
     * Records the identity an authorisation made, so that a subscription made as it can be told it was revoked.
     */
    void authorised(com.bloomberglp.blpapi.Identity identity, IdentityImpl.Standing standing) {
        standingsByIdentity.put(identity, standing);
    }

    /**
     * Forgets an authorisation that made no identity: it failed, or its caller stopped waiting.
     */
    void forgetAuthorisation(CorrelationID correlationId) {
        authorisations.remove(correlationId);
        standings.remove(correlationId);
    }

    /**
     * {@inheritDoc}
     * <p>
     * A session or view is TERMINATED from the moment it starts closing.
     */
    @Override
    public SessionState state() {
        if (isClosed()) return SessionState.TERMINATED;
        return java.util.Objects.requireNonNull(state.get());
    }

    /**
     * Registers a resource to be closed with the session.
     */
    private <T extends AutoCloseable> T own(T resource) {
        owned.add(resource);
        if (isEnding()) { // it was ended while this one was being created: do not leave it running
            disown(resource);
            RuntimeException ended = ended(null);
            throw ended != null ? ended : new IllegalStateException("This session is closed");
        }
        try {
            held();
        } catch (RuntimeException e) {
            disown(resource);
            throw e;
        }
        return resource;
    }

    /**
     * Forgets a resource that has closed itself, so a long-lived session does not accumulate the subscriptions and
     * identity views it has finished with.
     */
    private void disown(AutoCloseable resource) {
        owned.remove(resource);
        released();
    }

    /**
     * Registers a view that now holds something with its parent, so that ending the parent ends it.
     */
    private void held() {
        DefaultSession up = parent;
        if (up == null) return;
        synchronized (this) {
            if (registered) return;
            up.own(this);
            registered = true;
        }
    }

    /**
     * Lets a view that holds nothing any more go, so that a view made for one call and dropped costs its parent
     * nothing.
     */
    private void released() {
        DefaultSession up = parent;
        if (up == null) return;
        synchronized (this) {
            if (!registered || !owned.isEmpty() || !streams.isEmpty()) return;
            registered = false;
            up.disown(this);
        }
    }

    /**
     * How many authorisations are waiting for Bloomberg's answer.
     */
    int authorisationsPending() {
        return authorisations.size();
    }

    /**
     * How many resources this session is still holding open, for the test that says it forgets the closed ones.
     */
    int ownedCount() {
        return owned.size();
    }

    /**
     * Blocks until the listener has been told every change so far, or for {@link StateDelivery#TIMEOUT} if it has not
     * returned by then, and every subscription of this session, and of every view of it, has told its consumer
     * everything it has been given. A double that delivers a message and then lets its caller assert on what the
     * consumer received waits here.
     */
    void awaitDelivery() {
        delivery.await();
        for (AutoCloseable closeable : owned) {
            switch (closeable) {
                case SubscriptionImpl<?> subscription -> subscription.awaitDelivery();
                case DefaultSession view -> view.awaitDelivery();
                default -> { }
            }
        }
    }

    /**
     * Ends every subscription and view with {@code bySession}, stops blpapi's session, and returns once that is done
     * and the listener has been told TERMINATED, or {@link StateDelivery#TIMEOUT} later if it has not returned by
     * then, except when called by the listener itself, which is told after it returns. A second call waits for the
     * first to finish. The caller's interrupt flag is kept.
     */
    @Override
    public void close() {
        closed = true;
        boolean interrupted = Thread.interrupted();
        try {
            end();
            if (parent == null) delivery.await();
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    /**
     * Ends this session or view, or waits for whoever is ending it.
     */
    private void end() {
        if (ending.compareAndSet(false, true)) {
            teardown();
        } else {
            ended.join();
        }
    }

    /**
     * Ends the responses, subscriptions and views of this session without waiting for the subscriptions' consumers,
     * which are added to {@code closing}.
     */
    private void shut(List<SubscriptionImpl<?>> closing) {
        endStreams();
        for (AutoCloseable closeable : owned) {
            try {
                switch (closeable) {
                    case SubscriptionImpl<?> subscription -> {
                        subscription.shut(true);
                        closing.add(subscription);
                    }
                    case DefaultSession view -> view.shutWith(closing);
                    default -> closeable.close();
                }
            } catch (Exception e) {
                logger.debug("Could not close {}", closeable, e);
            }
        }
        owned.clear();
    }

    /**
     * Ends this view as part of its parent's end: its subscriptions' consumers are given the parent's time.
     */
    private void shutWith(List<SubscriptionImpl<?>> closing) {
        closed = true;
        if (!ending.compareAndSet(false, true)) {
            ended.join();
            return;
        }
        try {
            shut(closing);
            DefaultSession root = parent;
            if (root != null) root.disown(this);
        } finally {
            ended.complete(null);
        }
    }

    /**
     * Ends every subscription and view, then gives their consumers one second, all together, to be told.
     */
    private void teardown() {
        boolean interrupted = Thread.interrupted();
        try {
            if (parent == null) {
                for (CompletableFuture<Optional<ErrorInfo>> opening : openings.values()) {
                    opening.completeExceptionally(endOfSession());
                }
                // An authorise waiting is given the session's end rather than left to its timeout. The session
                // identity's outcome is read by the start, which reports the end itself.
                authorisations.forEach((correlationId, outcome) -> {
                    if (!correlationId.equals(sessionIdentity)) outcome.completeExceptionally(endOfSession());
                });
            }
            List<SubscriptionImpl<?>> closing = new ArrayList<>();
            shut(closing);
            long deadline = System.nanoTime() + SubscriptionImpl.CLOSE_TIMEOUT.toNanos();
            for (SubscriptionImpl<?> subscription : closing) subscription.awaitClosed(deadline);
            if (parent != null) {
                parent.disown(this);
                return; // an identity view closes what it opened, not the connection
            }
            logger.info("Stopping Bloomberg session #{}", number);
            // blpapi's stop() on an interrupted thread throws InterruptedException without stopping the session: seen
            // with real blpapi 3.26.10.1 on a session refused at start, November 2026, and on a started Desktop API
            // session it clears the caller's flag. So the flag is cleared before and set again after.
            // SessionLifecycleTest.Starting.blpapisStopOnAnInterruptedThreadThrows and
            // SessionTerminalTest.blpapisStopOnAnInterruptedThreadLosesTheFlag check it again.
            interrupted |= Thread.interrupted();
            try {
                synchronized (startStop) {
                    session.stop();
                }
            } catch (InterruptedException e) {
                interrupted = true;
            } catch (RuntimeException e) {
                logger.debug("Could not stop the Bloomberg session", e);
            }
            change(SessionState.TERMINATED, null);
        } finally {
            ended.complete(null);
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    /**
     * Ends every response of this session or view still running: its reader gets what a call on the ended session
     * gets, at once.
     */
    private void endStreams() {
        for (WeakReference<MessageStream> reference : streams) {
            MessageStream stream = reference.get();
            if (stream == null) continue;
            try {
                stream.close(endOfSession());
            } catch (RuntimeException e) {
                logger.debug("Could not end a response of session #{}", number, e);
            }
        }
        streams.clear();
    }

    private RuntimeException endOfSession() {
        RuntimeException ended = ended(null);
        return ended != null ? ended : new IllegalStateException("This session is closed");
    }

    private boolean isEnding() {
        return ending.get() || (parent != null && parent.isEnding());
    }

    /**
     * Refuses a call on a session that has ended, or not started, and on a view of an identity Bloomberg revoked,
     * before anything is sent.
     */
    void checkOpen() {
        RuntimeException ended = ended(null);
        if (ended != null) throw ended;
        SessionState current = state();
        if (current != SessionState.STARTED && current != SessionState.CONNECTION_DOWN
                && current != SessionState.CONNECTION_UP) {
            throw new IllegalStateException("The Bloomberg session is not started: " + current);
        }
        IdentityImpl identityOfView = user;
        if (identityOfView != null) identityOfView.checkNotRevoked();
    }

    /**
     * What a call on an ended session throws, or null while it is open: a {@link ConnectionException} when Bloomberg
     * ended it, an {@link IllegalStateException} when its user closed it.
     */
    private @Nullable RuntimeException ended(@Nullable Throwable cause) {
        DefaultSession root = root();
        SessionChange end = root.termination.getNow(null);
        if (end != null && !root.closed) {
            SessionChange.Reason why = end.reason();
            return new ConnectionException("Bloomberg ended the session" + (why == null ? ", and gave no reason" : ": " + why),
                    cause);
        }
        if (!isClosed()) return null;
        IllegalStateException closedByItsUser = new IllegalStateException("This session is closed");
        if (cause != null) closedByItsUser.initCause(cause);
        return closedByItsUser;
    }

    /**
     * What a failed call throws: the session's end, when it ended meanwhile, else the failure itself.
     */
    private RuntimeException failed(RuntimeException failure) {
        RuntimeException ended = ended(failure);
        return ended == null ? failure : ended;
    }

    private DefaultSession root() {
        return parent == null ? this : parent.root();
    }

    private boolean isClosed() {
        return closed || (parent != null && parent.isClosed());
    }

    @Override
    public String toString() {
        return identity == null ? "Bloomberg session #" + number : "Bloomberg session #" + number + " as " + identity;
    }

    // ---- transport ------------------------------------------------------------------------------------------------

    /**
     * Opens a service, once per session in the common case, waiting for Bloomberg's answer no longer than the request
     * timeout, since opening is the first part of the first request to a service.
     * <p>
     * No lock is held across the wait: a monitor held across it would queue every other caller behind it, which is
     * what 3.x did, and why a subscription could not start while a long request was opening its service. The cost is
     * that two threads racing on a service neither has opened yet may both open it; Bloomberg's open is idempotent, so
     * that is a wasted call rather than a wrong one.
     *
     * @throws RequestTimeoutException if Bloomberg did not answer within the request timeout
     * @throws BloombergException      if Bloomberg could not open it
     */
    private void openService(String uri) {
        if (openServices.contains(uri)) return;
        CorrelationID correlationId = new CorrelationID();
        CompletableFuture<Optional<ErrorInfo>> outcome = new CompletableFuture<>();
        openings.put(correlationId, outcome);
        if (isEnding()) { // the end may have released the openings waiting before this one was registered
            openings.remove(correlationId);
            throw endOfSession();
        }
        Optional<ErrorInfo> failure;
        try {
            session.openServiceAsync(uri, correlationId);
            failure = Connection.NO_TIMEOUT.equals(requestTimeout)
                    ? outcome.get()
                    : outcome.get(nanos(requestTimeout), TimeUnit.NANOSECONDS);
        } catch (IOException e) {
            throw failed(new BloombergException("Could not open the service " + uri, e));
        } catch (TimeoutException e) {
            throw failed(new RequestTimeoutException("The service " + uri + " did not open within " + requestTimeout));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BloombergException("Interrupted while opening the service " + uri, e);
        } catch (ExecutionException e) {
            throw e.getCause() instanceof RuntimeException ended ? ended : new BloombergException(String.valueOf(e), e);
        } catch (RuntimeException e) {
            throw failed(e);
        } finally {
            openings.remove(correlationId);
        }
        if (failure.isPresent()) {
            throw new BloombergException("The service " + uri + " could not be opened: " + failure.get());
        }
        openServices.add(uri);
    }

    private void onServiceStatus(CorrelationID correlationId, @Nullable ErrorInfo failure) {
        CompletableFuture<Optional<ErrorInfo>> outcome = openings.get(correlationId);
        if (outcome != null) outcome.complete(Optional.ofNullable(failure));
    }

    private Request newRequest(RequestName name, Consumer<Request> fill) {
        return newRequest(name.service().uri(), name.toString(), fill);
    }

    /**
     * A request of that operation, written by {@code fill}. The arguments the library can check without Bloomberg are
     * checked before this is called, so that a wrong one is refused before the service is opened.
     *
     * @throws IllegalArgumentException if the service has no such operation, or {@code fill} refuses a value
     * @throws BloombergException       if Bloomberg's definition of the request refuses an element the library writes
     */
    private Request newRequest(String serviceUri, String operation, Consumer<Request> fill) {
        checkOpen();
        checkNotInterrupted("The request");
        openService(serviceUri);
        Service service = session.getService(serviceUri);
        if (service == null) throw new BloombergException("The service " + serviceUri + " is not available");
        Request request;
        try {
            request = service.createRequest(operation);
        } catch (NotFoundException e) {
            throw new IllegalArgumentException("The service " + serviceUri + " has no operation " + operation, e);
        }
        try {
            fill.accept(request);
        } catch (IllegalArgumentException | NullPointerException | BloombergException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new BloombergException("Bloomberg's " + operation + " refused what the library wrote: "
                    + e.getMessage(), e);
        }
        return request;
    }

    /**
     * Sends a request and returns a stream of its messages, read on the calling thread from what a drain of its own
     * takes off its queue as it arrives. Nothing is sent from a thread already interrupted, since its first read would
     * cancel it; the flag is kept.
     */
    private MessageStream send(Request request) {
        checkNotInterrupted("The request");
        EventQueue queue = queues.get();
        CorrelationID correlationId = new CorrelationID();
        try {
            if (identity == null) {
                session.sendRequest(request, queue, correlationId);
            } else {
                session.sendRequest(request, identity, queue, correlationId);
            }
        } catch (IOException | RuntimeException e) {
            throw failed(new BloombergException("Could not send the request", e));
        }
        Drain drain = Drain.start(session, queue, correlationId, requestTimeout, connection.backlogLimit(),
                Drain.eventSize(request));
        Set<WeakReference<MessageStream>> registry = streams;
        Runnable[] untrack = new Runnable[1];
        MessageStream stream = new MessageStream(drain, requestTimeout, () -> untrack[0].run());
        WeakReference<MessageStream> reference = new WeakReference<>(stream);
        // The action must not reach the stream, or the stream would never become unreachable.
        Cleaner.Cleanable cleanable = ABANDONED.register(stream, () -> {
            registry.remove(reference);
            drain.stop(new IllegalStateException("The stream was abandoned"));
            released();
        });
        untrack[0] = cleanable::clean;
        registry.add(reference);
        try {
            held();
        } catch (RuntimeException e) {
            stream.close(e);
            throw e;
        }
        if (isEnding()) { // ended while it was being sent: do not leave it running
            RuntimeException ended = endOfSession();
            stream.close(ended);
            throw ended;
        }
        return stream;
    }

    /**
     * Refuses a call made on a thread already interrupted, before anything is sent, as an interrupt during the call
     * fails it; the flag is kept.
     */
    private static void checkNotInterrupted(String what) {
        if (Thread.currentThread().isInterrupted()) {
            throw new BloombergException(what + " was not sent: the thread is interrupted", new InterruptedException());
        }
    }

    /**
     * Sends a request and reads every message of the response.
     */
    private void exchange(Request request, Consumer<Element> onMessage) {
        try (MessageStream stream = send(request)) {
            Element message;
            while ((message = stream.next()) != null) onMessage.accept(message);
        }
    }

    // ---- reference data -------------------------------------------------------------------------------------------

    @Override
    public <T extends Record> T get(String security, Class<T> type) {
        return get(security, type, Ref.defaults());
    }

    @Override
    public <T extends Record> T get(String security, Class<T> type, Ref options) {
        String checked = Requests.security(security);
        Result<Map<String, FieldData>> result = get(List.of(checked), Records.fieldsOf(type), options);
        FieldData data = result.value().get(checked);
        if (data == null) throw new BloombergDataException(result.errors());
        T value;
        try {
            value = Records.of(type, (FieldDataImpl) data, options.missing());
        } catch (Records.Rejected e) {
            throw e.thrown(checked, null);
        }
        if (value == null) throw Records.failure(type, (FieldDataImpl) data, options.missing(), null);
        return value;
    }

    @Override
    public <T> T get(String security, Field<T> field) {
        String checked = Requests.security(security);
        Result<Map<String, FieldData>> result = get(List.of(checked), java.util.Collections.singletonList(field), Ref.defaults());
        FieldData data = result.value().get(checked);
        if (data == null) throw new BloombergDataException(result.errors());
        return data.require(field);
    }

    @Override
    public FieldData get(String security, Collection<? extends Field<?>> fields) {
        return get(security, fields, Ref.defaults());
    }

    @Override
    public FieldData get(String security, Collection<? extends Field<?>> fields, Ref options) {
        String checked = Requests.security(security);
        Result<Map<String, FieldData>> result = get(List.of(checked), fields, options);
        FieldData data = result.value().get(checked);
        if (data == null) throw new BloombergDataException(result.errors());
        return data;
    }

    @Override
    public <T extends Record> Result<Map<String, T>> get(Collection<String> securities, Class<T> type) {
        return get(securities, type, Ref.defaults());
    }

    @Override
    public <T extends Record> Result<Map<String, T>> get(Collection<String> securities, Class<T> type, Ref options) {
        Result<Map<String, FieldData>> result = get(securities, Records.fieldsOf(type), options);
        return records(result, type, options.missing());
    }

    @Override
    public Result<Map<String, FieldData>> get(Collection<String> securities, Collection<? extends Field<?>> fields) {
        return get(securities, fields, Ref.defaults());
    }

    /**
     * One request per group of fields sharing the same overrides, merged into one answer: Bloomberg has no per-field
     * overrides on the wire.
     */
    @Override
    public Result<Map<String, FieldData>> get(Collection<String> securities, Collection<? extends Field<?>> fields, Ref options) {
        List<String> checked = Requests.securities(securities);
        return complete(reference(checked, options, fields), checked);
    }

    /**
     * The reference answer as Bloomberg gave it, before the securities it said nothing about are reported.
     */
    private Result<Map<String, FieldData>> reference(List<String> checked, Ref options,
                                               Collection<? extends Field<?>> fields) {
        List<Field<?>> requested = Requests.fields(fields);
        Map<Map<String, String>, List<Field<?>>> groups = Requests.groupByOverrides(requested, options.overrides());
        Parsers.Reference parser = new Parsers.Reference(requested, Requests.returnsEids(options.elements()));
        checkOpen();
        if (checked.isEmpty()) return parser.result();
        groups.forEach((overrides, group) -> {
            Request request = newRequest(RequestName.REFERENCE_DATA,
                    r -> Requests.reference(r, checked, group, overrides, options.elements()));
            exchange(request, message -> parser.add(message, group));
        });
        return parser.result();
    }

    /**
     * Turns field data into records, applying the missing-value policy. A security a required value is missing for is
     * left out and reported, so that the caller can tell it from one Bloomberg never answered, and so that it costs no
     * other security its data. A record whose constructor refuses the values is left out and reported the same way.
     */
    private <T extends Record> Result<Map<String, T>> records(Result<Map<String, FieldData>> dataBySecurity, Class<T> type, Missing missing) {
        Map<String, T> values = new LinkedHashMap<>();
        List<DataError> errors = new ArrayList<>(dataBySecurity.errors());
        dataBySecurity.value().forEach((security, data) -> {
            T value;
            try {
                value = Records.of(type, (FieldDataImpl) data, missing);
            } catch (Records.Rejected e) {
                errors.add(e.error(security, null));
                return;
            }
            if (value != null) {
                values.put(security, value);
            } else {
                errors.addAll(Records.missingValues(type, (FieldDataImpl) data, missing, Records.SECURITY_LEFT_OUT, null));
            }
        });
        return new Result<>(Collections.unmodifiableMap(values), errors, dataBySecurity.eids());
    }

    /**
     * A security Bloomberg answered nothing at all for is an error, not an absent key: an ETL that loses a ticker
     * should hear about it. Every call that answers with a {@link Result} over a collection of securities ends here,
     * reference and history alike; the streaming calls cannot, since nothing knows a security is absent until the
     * response has ended.
     * <p>
     * The answer, and its entitlement ids, list the securities in the order they were asked for, whatever order
     * Bloomberg answered in, then any it was not asked for.
     */
    static <V> Result<Map<String, V>> complete(Result<Map<String, V>> result, Collection<String> requested) {
        List<DataError> errors = reportingAbsent(result.errors(), requested, result.value().keySet());
        return new Result<>(Collections.unmodifiableMap(inOrder(result.value(), requested)), errors,
                inOrder(result.eids(), requested));
    }

    private static <V> Map<String, V> inOrder(Map<String, V> bySecurity, Collection<String> requested) {
        Map<String, V> ordered = new LinkedHashMap<>();
        for (String security : requested) {
            V value = bySecurity.get(security);
            if (value != null) ordered.put(security, value);
        }
        bySecurity.forEach(ordered::putIfAbsent);
        return ordered;
    }

    /**
     * The errors of an answer, with a {@code NO_DATA} error for every requested security the answer holds neither a
     * value nor an error of its own for. The errors given are returned as they are when there is no such security.
     */
    private static List<DataError> reportingAbsent(List<DataError> errors, Collection<String> requested,
                                                   Set<String> answered) {
        List<DataError> all = new ArrayList<>(errors);
        Set<String> reported = new java.util.HashSet<>();
        for (DataError error : errors) reported.add(error.security());
        for (String security : requested) {
            if (answered.contains(security) || !reported.add(security)) continue;
            all.add(new SecurityError(security, "NO_DATA", null, 0, "Bloomberg returned no data for this security"));
        }
        return all.size() == errors.size() ? errors : all;
    }

    // ---- history --------------------------------------------------------------------------------------------------

    @Override
    public <T extends Record> NavigableMap<LocalDate, T> history(String security, Class<T> type, History options) {
        List<String> checked = List.of(Requests.security(security));
        Result<Map<String, NavigableMap<LocalDate, T>>> result = complete(historyRecords(checked, type, options, true), checked);
        NavigableMap<LocalDate, T> series = result.value().get(checked.get(0));
        boolean unreadable = result.errors().stream().anyMatch(e -> Responses.BAD_RESPONSE.equals(e.category()));
        if (series == null || unreadable || (series.isEmpty() && !result.errors().isEmpty())) {
            throw new BloombergDataException(result.errors());
        }
        return series;
    }

    /**
     * Strict: any error costs the series a date, since a field that has no value on a date leaves the date out, so the
     * call throws rather than hand back a series with holes no one can see.
     */
    @Override
    public <T> NavigableMap<LocalDate, T> history(String security, Field<T> field, History options) {
        String checked = Requests.security(security);
        Result<Map<String, NavigableMap<LocalDate, T>>> result = history(List.of(checked), field, options);
        NavigableMap<LocalDate, T> series = result.value().get(checked);
        if (series == null || !result.errors().isEmpty()) throw new BloombergDataException(result.errors());
        return series;
    }

    @Override
    public <T extends Record> Result<Map<String, NavigableMap<LocalDate, T>>> history(Collection<String> securities, Class<T> type, History options) {
        List<String> checked = Requests.securities(securities);
        return complete(historyRecords(checked, type, options, false), checked);
    }

    /**
     * One record per date, for every security.
     * <p>
     * A date a required value is missing from is left out of its security's series and reported once for the field:
     * the dates that did map are worth more to a caller than the one that did not, and a hole in a series says where
     * it is, while a series thrown away says nothing.
     *
     * @param strict true for a single-security call, which throws rather than leaving a date out
     */
    private <T extends Record> Result<Map<String, NavigableMap<LocalDate, T>>> historyRecords(List<String> checked, Class<T> type,
                                                                               History options, boolean strict) {
        Parsers.Historical parser = historical(checked, Records.fieldsOf(type), options);
        Map<String, NavigableMap<LocalDate, T>> out = new LinkedHashMap<>();
        List<DataError> left = new ArrayList<>();
        parser.byDate().forEach((String security, NavigableMap<LocalDate, Map<Field<?>, @Nullable Object>> byDate) -> {
            NavigableMap<LocalDate, T> series = new TreeMap<>();
            mapDates(security, byDate, type, options.missing(), parser.errors(), strict, left, series::put);
            out.put(security, Collections.unmodifiableNavigableMap(series));
        });
        List<DataError> errors = new ArrayList<>(parser.errors());
        errors.addAll(left);
        return new Result<>(Collections.unmodifiableMap(out), errors, parser.eids());
    }

    /**
     * Maps the rows of one security to records, one per date, handing each to {@code out}. A date it cannot map is
     * left out and reported in {@code left}: one {@code MISSING_VALUE} per field, carrying every date it was missing
     * on, and one error per security for a record whose constructor refused the values. A field Bloomberg reported an
     * error for, or the library could not read, is reported by that error alone on the dates the error concerns.
     *
     * @param reported the errors the parser reported, which say why a field has no value
     * @param strict   true for a single-security call, which throws for the earliest date it cannot map instead
     */
    private static <T extends Record> void mapDates(String security,
                                                    NavigableMap<LocalDate, Map<Field<?>, @Nullable Object>> byDate,
                                                    Class<T> type, Missing missing, List<DataError> reported,
                                                    boolean strict, List<DataError> left, BiConsumer<LocalDate, T> out) {
        Responses.ForSecurity errors = Responses.ForSecurity.of(security, reported);
        Responses.DatedErrors missingValues = new Responses.DatedErrors();
        byDate.forEach((LocalDate date, Map<Field<?>, @Nullable Object> values) -> {
            FieldDataImpl data = errors.data(security, values, date);
            T value;
            try {
                value = Records.of(type, data, missing);
            } catch (Records.Rejected e) {
                if (strict) throw e.thrown(security, date);
                boolean known = left.stream().anyMatch(error -> error instanceof SecurityError s
                        && s.security().equals(security) && Responses.BAD_RESPONSE.equals(s.category()));
                if (!known) left.add(e.error(security, date));
                return;
            }
            if (value != null) {
                out.accept(date, value);
            } else if (strict) {
                throw Records.failure(type, data, missing, date);
            } else {
                for (FieldError error : Records.missingValues(type, data, missing, Records.DATES_LEFT_OUT, date)) {
                    missingValues.accept(error);
                }
            }
        });
        missingValues.flush(left);
    }

    @Override
    public <T> Result<Map<String, NavigableMap<LocalDate, T>>> history(Collection<String> securities, Field<T> field, History options) {
        List<String> checked = Requests.securities(securities);
        return complete(historical(checked, List.of(field), options).result(field), checked);
    }

    @Override
    public <T extends Record> ResponseStream<Dated<T>> historyStream(Collection<String> securities, Class<T> type, History options) {
        List<Field<?>> fields = Requests.fields(Records.fieldsOf(type));
        List<String> checked = Requests.securities(securities);
        Objects.requireNonNull(options, "The history options must not be null");
        Map<Map<String, String>, List<Field<?>>> groups = Requests.groupByOverrides(fields, options.overrides());
        if (groups.size() > 1) {
            throw new IllegalArgumentException(type.getSimpleName() + " needs " + groups.size() + " requests, one per "
                    + "set of overrides " + groups.keySet() + ", and historyStream sends one: use history, or one "
                    + "stream per set of overrides");
        }
        if (checked.isEmpty()) {
            checkOpen();
            return new ResponseStreamImpl<>(() -> null, List::of, () -> { });
        }
        Map.Entry<Map<String, String>, List<Field<?>>> group = groups.entrySet().iterator().next();
        Request request = newRequest(RequestName.HISTORICAL_DATA,
                r -> Requests.history(r, checked, group.getValue(), options, group.getKey()));
        MessageStream stream = send(request);
        Parsers.Historical parser = new Parsers.Historical(fields);
        List<DataError> left = new ArrayList<>();
        return new ResponseStreamImpl<>(() -> {
            Element message = stream.next();
            if (message == null) return null;
            parser.add(message, group.getValue());
            List<Dated<T>> points = new ArrayList<>();
            // drain, not byDate: Bloomberg sends one security per message, so anything left in the parser would be
            // handed over again on the next one.
            parser.drain().forEach((String security, NavigableMap<LocalDate, Map<Field<?>, @Nullable Object>> byDate) ->
                    mapDates(security, byDate, type, options.missing(), parser.errors(), false, left,
                            (date, value) -> points.add(new Dated<>(security, date, value))));
            return points;
        }, () -> {
            List<DataError> errors = new ArrayList<>(parser.errors());
            errors.addAll(left);
            return errors;
        }, stream);
    }

    /**
     * Runs one historical request per override group and merges the answers into one parser.
     */
    Parsers.Historical historical(Collection<String> securities, Collection<? extends Field<?>> fields, History options) {
        List<String> checked = Requests.securities(securities);
        List<Field<?>> requested = Requests.fields(fields);
        Map<Map<String, String>, List<Field<?>>> groups = Requests.groupByOverrides(requested, options.overrides());
        Parsers.Historical parser = new Parsers.Historical(requested, Requests.returnsEids(options.elements()));
        checkOpen();
        if (checked.isEmpty()) return parser;
        groups.forEach((overrides, group) -> {
            Request request = newRequest(RequestName.HISTORICAL_DATA,
                    r -> Requests.history(r, checked, group, options, overrides));
            exchange(request, message -> parser.add(message, group));
        });
        return parser;
    }

    // ---- intraday -------------------------------------------------------------------------------------------------

    @Override
    public List<Bar> bars(String security, Bars options) {
        String checked = Requests.security(security);
        Objects.requireNonNull(options, "The bar options must not be null");
        Request request = newRequest(RequestName.INTRADAY_BAR, r -> Requests.bars(r, checked, options));
        Parsers.Bars parser = new Parsers.Bars(checked);
        exchange(request, parser::add);
        if (!parser.errors().isEmpty()) throw new BloombergDataException(parser.errors());
        return parser.result().value();
    }

    @Override
    public <T extends Record> ResponseStream<T> bars(String security, Class<T> type, Bars options) {
        Records.ByElement<T> mapping = Records.ByElement.of(type);
        String checked = Requests.security(security);
        Objects.requireNonNull(options, "The bar options must not be null");
        Request request = newRequest(RequestName.INTRADAY_BAR, r -> Requests.bars(r, checked, options));
        Parsers.Bars parser = new Parsers.Bars(checked);
        MessageStream stream = send(request);
        return ResponseStreamImpl.streaming(() -> {
            Element message = stream.next();
            return message == null ? null : parser.stream(message, mapping, options.missing());
        }, parser::errors, stream);
    }

    @Override
    public ResponseStream<Tick> ticks(String security, Ticks options) {
        String checked = Requests.security(security);
        Objects.requireNonNull(options, "The tick options must not be null");
        Request request = newRequest(RequestName.INTRADAY_TICK, r -> Requests.ticks(r, checked, options));
        Parsers.Ticks parser = new Parsers.Ticks(checked);
        MessageStream stream = send(request);
        return ResponseStreamImpl.streaming(() -> {
            Element message = stream.next();
            return message == null ? null : parser.stream(message);
        }, parser::errors, stream);
    }

    @Override
    public <T extends Record> ResponseStream<T> ticks(String security, Class<T> type, Ticks options) {
        Records.ByElement<T> mapping = Records.ByElement.of(type);
        String checked = Requests.security(security);
        Objects.requireNonNull(options, "The tick options must not be null");
        Request request = newRequest(RequestName.INTRADAY_TICK, r -> Requests.ticks(r, checked, options));
        Parsers.Ticks parser = new Parsers.Ticks(checked);
        MessageStream stream = send(request);
        return ResponseStreamImpl.streaming(() -> {
            Element message = stream.next();
            return message == null ? null : parser.stream(message, mapping, options.missing());
        }, parser::errors, stream);
    }

    // ---- real time ------------------------------------------------------------------------------------------------

    @Override
    public <T extends Record> Subscription<T> subscribe(Collection<String> securities, Class<T> type,
                                                        SubscriptionOptions options,
                                                        Consumer<SubscriptionEvent<T>> consumer) {
        Objects.requireNonNull(consumer, "The consumer must not be null");
        checkOpen();
        SubscriptionImpl<T> subscription = new SubscriptionImpl<>(Snapshots.forRecord(type), options, consumer,
                subscriptions, identity, SUBSCRIPTION_NUMBER.incrementAndGet(), this::disown);
        own(subscription);
        try {
            subscription.start(securities);
        } catch (RuntimeException e) {
            throw failed(e);
        }
        return subscription;
    }

    @Override
    public Subscription<FieldData> subscribe(Collection<String> securities, Collection<? extends Field<?>> fields,
                                             SubscriptionOptions options, Consumer<SubscriptionEvent<FieldData>> consumer) {
        Objects.requireNonNull(consumer, "The consumer must not be null");
        checkOpen();
        SubscriptionImpl<FieldData> subscription = new SubscriptionImpl<>(Snapshots.forFieldData(fields), options, consumer,
                subscriptions, identity, SUBSCRIPTION_NUMBER.incrementAndGet(), this::disown);
        own(subscription);
        try {
            subscription.start(securities);
        } catch (RuntimeException e) {
            throw failed(e);
        }
        return subscription;
    }

    // ---- field catalogue ------------------------------------------------------------------------------------------

    /**
     * One field asked for on its own, so an answer under another name still answers it: Bloomberg resolves a spelling
     * of its own to the field it names, and only one field can have been meant.
     */
    @Override
    public Optional<Field.Info> fieldInfo(String nameOrMnemonic) {
        String id = Field.normalise(nameOrMnemonic);
        if (id.isEmpty()) throw new IllegalArgumentException("A field name must have a letter or a digit: '" + nameOrMnemonic + "'");
        checkOpen();
        Field.Info cached = fieldInfos.get(id);
        if (cached != null) return Optional.of(cached);
        List<Field.Info> infos = askFieldService(List.of(id));
        Optional<Field.Info> info = matching(infos, id).or(() -> infos.stream().findFirst());
        info.ifPresent(found -> fieldInfos.putIfAbsent(id, found));
        return info;
    }

    private List<Field.Info> askFieldService(List<String> ids) {
        Request request = newRequest(RequestName.FIELD_INFO, r -> Requests.fieldInfo(r, ids));
        Parsers.FieldInfos parser = new Parsers.FieldInfos();
        exchange(request, parser::add);
        return parser.result();
    }

    /**
     * The answer that names a field, by its own name or by the mnemonic it was asked for under.
     */
    private static Optional<Field.Info> matching(List<Field.Info> infos, String id) {
        return infos.stream()
                .filter(info -> info.name().equals(id) || Field.normalise(info.mnemonic()).equals(id))
                .findFirst();
    }

    @Override
    public List<Field.Info> fieldSearch(String text) {
        String checked = Requests.searchText(text);
        Request request = newRequest(RequestName.FIELD_SEARCH, r -> Requests.fieldSearch(r, checked));
        Parsers.FieldInfos parser = new Parsers.FieldInfos();
        exchange(request, parser::add);
        return parser.result();
    }

    // ---- any request ----------------------------------------------------------------------------------------------

    @Override
    public ResponseStream<Map<String, @Nullable Object>> request(String service, String operation,
                                                             Map<String, ?> body) {
        Objects.requireNonNull(service, "The service must not be null");
        Objects.requireNonNull(operation, "The operation must not be null");
        Objects.requireNonNull(body, "The body must not be null");
        if (service.isBlank()) throw new IllegalArgumentException("The service must not be blank");
        if (operation.isBlank()) throw new IllegalArgumentException("The operation must not be blank");
        Request request = newRequest(service, operation, r -> Requests.fill(r.asElement(), body));
        String security = Responses.security(request.asElement());
        MessageStream stream = send(request);
        List<DataError> errors = Responses.newErrors();
        return new ResponseStreamImpl<>(() -> {
            Element message = stream.next();
            if (message == null) return null;
            if (!Responses.responseError(message, security, errors)) Responses.securityErrors(message, errors);
            Object value = Values.REFERENCE.of(message);
            return List.of(value instanceof Map<?, ?> map ? castMap(map) : Map.of(message.name().toString(), value));
        }, () -> List.copyOf(errors), stream);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, @Nullable Object> castMap(Map<?, ?> map) {
        return (Map<String, @Nullable Object>) map;
    }

    // ---- identity -------------------------------------------------------------------------------------------------

    @Override
    public Identity authorise(Authorisation authorisation) {
        checkOpen();
        checkNotInterrupted("The authorisation");
        try {
            return new Authorising(root()).authorise(authorisation);
        } catch (RuntimeException e) {
            throw failed(e);
        }
    }

    @Override
    public BloombergSession as(Identity identity) {
        if (!(identity instanceof IdentityImpl impl)) {
            throw new IllegalArgumentException("Not an identity of this library: " + identity);
        }
        if (!impl.belongsTo(root())) {
            throw new IllegalArgumentException("The identity was authorised on another session: " + identity);
        }
        checkOpen();
        return new DefaultSession(this, impl);
    }

    // ---- accessors for the collaborators in this package -----------------------------------------------------------

    Session bloombergSession() {
        return session;
    }

    Supplier<EventQueue> queues() {
        return queues;
    }

    Duration requestTimeout() {
        return requestTimeout;
    }

    Request newRequestFor(RequestName name) {
        return newRequest(name, r -> { });
    }

    Request newAuthorisationRequest() {
        checkOpen();
        openService(ServiceUri.AUTHORIZATION.uri());
        Service service = session.getService(ServiceUri.AUTHORIZATION.uri());
        if (service == null) throw new BloombergException("The authorisation service is not available");
        return service.createAuthorizationRequest();
    }

    /**
     * That service, which this session opens first if it has not yet.
     *
     * @throws BloombergException if Bloomberg could not open it
     */
    Service service(String uri) {
        checkOpen();
        openService(uri);
        Service service = session.getService(uri);
        if (service == null) throw new BloombergException("The service " + uri + " is not available");
        return service;
    }

    void run(Request request, Consumer<Element> onMessage) {
        exchange(request, onMessage);
    }
}
