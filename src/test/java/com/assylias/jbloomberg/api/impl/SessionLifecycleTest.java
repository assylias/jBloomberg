package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.Authorisation;
import com.assylias.jbloomberg.api.BloombergSession;
import com.assylias.jbloomberg.api.Connection;
import com.assylias.jbloomberg.api.ConnectionException;
import com.assylias.jbloomberg.api.Fields;
import com.assylias.jbloomberg.api.History;
import com.assylias.jbloomberg.api.Identity;
import com.assylias.jbloomberg.api.SessionChange;
import com.assylias.jbloomberg.api.SessionState;
import com.assylias.jbloomberg.api.Status;
import com.assylias.jbloomberg.api.Subscription;
import com.assylias.jbloomberg.api.SubscriptionEvent;
import com.assylias.jbloomberg.api.SubscriptionOptions;
import com.bloomberglp.blpapi.CorrelationID;
import com.bloomberglp.blpapi.EventHandler;
import com.bloomberglp.blpapi.EventQueue;
import com.bloomberglp.blpapi.Session;
import com.bloomberglp.blpapi.SessionOptions;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * How a session starts, delivers its state changes, ends when Bloomberg ends it, and closes: every change reaches the
 * listener once, in order, on a thread of the session's own, and every way a session ends releases what it owns.
 */
@Tag("unit")
@Timeout(value = 30, unit = TimeUnit.SECONDS)
public class SessionLifecycleTest {

    private static final String SECURITY = "ESA Index";
    private static final String EQUITY = "IBM US Equity";

    /**
     * The outage recorded with blpapi's restart off: the connection goes down and the session terminates.
     */
    private static final String OUTAGE = OutageRecording.nameOf(OutageRecording.SESSION_NAME, false);

    /**
     * The outage recorded with blpapi's restart on, whose connection comes back.
     */
    private static final String OUTAGE_WITH_RESTART = OutageRecording.nameOf(OutageRecording.SESSION_NAME, true);

    record Quote(@Nullable Double lastPrice, @Nullable Double ask, @Nullable Integer askSize) {}

    private static Connection desktop() {
        return Connection.desktop().connectTimeout(Duration.ofSeconds(5));
    }

    /**
     * The calls of the session to the double, with one of them replaced.
     */
    private static UnaryOperator<RecordedSession.Terminal> replacing(String method, Call replacement) {
        return terminal -> (RecordedSession.Terminal) Proxy.newProxyInstance(
                RecordedSession.Terminal.class.getClassLoader(), new Class<?>[] {RecordedSession.Terminal.class},
                (proxy, called, args) -> {
                    if (called.getName().equals(method)) return replacement.call(terminal, args);
                    try {
                        return called.invoke(terminal, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    @FunctionalInterface
    interface Call {
        @Nullable Object call(RecordedSession.Terminal terminal, Object[] args) throws Throwable;
    }

    private static Thread thread(String name, Runnable task) {
        Thread thread = new Thread(task, name);
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static void delivered(BloombergSession session) {
        ((DefaultSession) session).awaitDelivery();
    }

    private static List<SessionState> statesOf(List<SessionChange> changes) {
        return changes.stream().map(SessionChange::state).toList();
    }

    private static long terminations(List<SessionChange> changes) {
        return changes.stream().filter(c -> c.state() == SessionState.TERMINATED).count();
    }

    // ---- the listener ---------------------------------------------------------------------------------------------

    @Nested
    class TheListener {

        @Test
        public void runsOnAThreadOfTheSessionOneChangeAtATimeInOrder() throws Exception {
            FakeTerminal terminal = new FakeTerminal().handlesOnItsOwnThread();
            List<Thread> threads = new CopyOnWriteArrayList<>();
            List<SessionChange> changes = new CopyOnWriteArrayList<>();
            BloombergSession session = terminal.connect(desktop().onStateChange(change -> {
                threads.add(Thread.currentThread());
                changes.add(change);
            }));
            terminal.pushState(OUTAGE, "SessionConnectionDown");
            terminal.awaitHandler();
            session.close();

            assertEquals(SessionState.STARTING, changes.get(0).state());
            assertEquals(SessionState.TERMINATED, changes.get(changes.size() - 1).state());
            assertTrue(statesOf(changes).contains(SessionState.CONNECTION_DOWN), changes.toString());
            assertEquals(1, Set.copyOf(threads).size(), "one thread: " + threads);
            Thread thread = threads.get(0);
            assertNotEquals(Thread.currentThread(), thread);
            assertNotEquals("FakeTerminal events", thread.getName(), "the listener ran on the handler's thread");
        }

        /**
         * blpapi's stop() waits for its event thread, so a listener on that thread that closes the session waits for
         * itself.
         */
        @Test
        public void mayCloseTheSessionWhenTheConnectionGoesDown() throws Exception {
            FakeTerminal terminal = new FakeTerminal().handlesOnItsOwnThread();
            AtomicReference<BloombergSession> holder = new AtomicReference<>();
            CountDownLatch closed = new CountDownLatch(1);
            holder.set(terminal.connect(desktop().onStateChange(change -> {
                if (change.state() == SessionState.CONNECTION_DOWN) {
                    holder.get().close();
                    closed.countDown();
                }
            })));
            terminal.pushState(OUTAGE, "SessionConnectionDown");

            assertTrue(closed.await(5, TimeUnit.SECONDS), "close() called by the listener has not returned");
            assertEquals(SessionState.TERMINATED, holder.get().state());
            assertEquals(1, terminal.stops());
        }

        /**
         * A real blpapi session to a port nothing listens on: Bloomberg refuses the start, and the listener closes
         * the session when it is told.
         */
        @Test
        public void mayCloseTheSessionBlpapiRefusedToStart() throws Exception {
            AtomicReference<DefaultSession> holder = new AtomicReference<>();
            CountDownLatch returned = new CountDownLatch(1);
            Connection connection = refused().connectTimeout(Duration.ofSeconds(10)).onStateChange(change -> {
                if (change.state() == SessionState.TERMINATED) {
                    holder.get().close();
                    returned.countDown();
                }
            });
            DefaultSession session = realSession(connection, Session::new);
            holder.set(session);
            AtomicReference<String> start = new AtomicReference<>();
            Thread starter = thread("starter", () -> {
                try {
                    session.start();
                    start.set("started");
                } catch (RuntimeException e) {
                    start.set(e.getMessage());
                }
            });

            assertTrue(returned.await(10, TimeUnit.SECONDS), "close() called by the listener has not returned");
            starter.join(10_000);
            assertFalse(String.valueOf(start.get()).contains("within"), "a timeout instead of Bloomberg's reason: "
                    + start.get());
        }

        @Test
        public void doesNotHoldUpTheStart() {
            FakeTerminal terminal = new FakeTerminal().handlesOnItsOwnThread();
            Connection connection = Connection.desktop().connectTimeout(Duration.ofSeconds(1)).onStateChange(change -> {
                if (change.state() == SessionState.STARTED) sleep(1500);
            });

            try (BloombergSession session = terminal.connect(connection)) {
                assertEquals(SessionState.STARTED, session.state());
            }
        }

        /**
         * The listener's thread also ends the session, so it goes on; the error is not swallowed but given to that
         * thread's uncaught-exception handler.
         */
        @Test
        public void thatThrowsAnErrorLosesNothing() {
            FakeTerminal terminal = new FakeTerminal();
            List<SessionState> told = new CopyOnWriteArrayList<>();
            List<Throwable> uncaught = new CopyOnWriteArrayList<>();
            Connection connection = desktop().onStateChange(change -> {
                told.add(change.state());
                throw new AssertionError("the listener fails on " + change.state());
            });
            Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
            Thread.setDefaultUncaughtExceptionHandler((thread, e) -> uncaught.add(e));

            try (BloombergSession session = terminal.connect(connection)) {
                Subscription<Quote> subscription = session.subscribe(List.of(SECURITY), Quote.class,
                        SubscriptionOptions.defaults(), e -> { });
                terminal.pushState(OUTAGE, "SessionConnectionDown");
                delivered(session);

                assertInstanceOf(Status.Disconnected.class, subscription.status(SECURITY));
                assertEquals(List.of(SessionState.STARTING, SessionState.STARTED, SessionState.CONNECTION_DOWN),
                        told.stream().filter(s -> s != SessionState.CONNECTION_UP).toList());
                assertEquals(told.size(), uncaught.size(), uncaught.toString());
                assertEquals("the listener fails on STARTING", uncaught.get(0).getMessage());
            } finally {
                Thread.setDefaultUncaughtExceptionHandler(previous);
            }
        }

        @Test
        @Unrecorded("A desktop terminal authorises no identity")
        public void mayAuthoriseAnIdentity() throws Exception {
            FakeTerminal terminal = new FakeTerminal().handlesOnItsOwnThread()
                    .authorisesWith(Invented.seq("AuthorizationSuccess").build());
            AtomicReference<Object> outcome = new AtomicReference<>();
            CountDownLatch done = new CountDownLatch(1);
            AtomicReference<BloombergSession> holder = new AtomicReference<>();
            holder.set(terminal.connect(desktop().requestTimeout(Duration.ofSeconds(2)).onStateChange(change -> {
                if (change.state() != SessionState.CONNECTION_DOWN) return;
                try {
                    outcome.set(holder.get().authorise(Authorisation.application("app")));
                } catch (RuntimeException e) {
                    outcome.set(e);
                }
                done.countDown();
            })));
            try {
                terminal.pushState(OUTAGE_WITH_RESTART, "SessionConnectionDown");

                assertTrue(done.await(10, TimeUnit.SECONDS));
                assertInstanceOf(Identity.class, outcome.get(), String.valueOf(outcome.get()));
            } finally {
                holder.get().close();
            }
        }
    }

    // ---- starting -------------------------------------------------------------------------------------------------

    @Nested
    class Starting {

        private static void bbcommRefuses(Connection.Host host, long deadline) {
            throw new ConnectionException("bbcomm could not be started", null);
        }

        @Test
        public void aRefusedStartStopsBloombergsSession() {
            FakeTerminal terminal = new FakeTerminal().startupFails();
            List<SessionChange> changes = new CopyOnWriteArrayList<>();

            assertThrows(ConnectionException.class, () -> terminal.connect(desktop().onStateChange(changes::add)));
            assertEquals(1, terminal.stops(), "blpapi's session was left running");
            assertEquals(SessionState.TERMINATED, changes.get(changes.size() - 1).state());
            assertEquals(1, terminations(changes), changes.toString());
        }

        @Test
        public void aStartupTimeoutStopsBloombergsSessionAndEndsIt() {
            FakeTerminal terminal = new FakeTerminal();
            List<SessionChange> changes = new CopyOnWriteArrayList<>();
            Connection connection = Connection.desktop().connectTimeout(Duration.ofMillis(200))
                    .onStateChange(changes::add);

            assertThrows(ConnectionException.class,
                    () -> terminal.connect(connection, replacing("startAsync", (t, args) -> null)));
            assertEquals(1, terminal.stops(), "blpapi's session was left running");
            assertEquals(List.of(SessionState.STARTING, SessionState.TERMINATED), statesOf(changes));
        }

        @Test
        public void anInterruptedStartStopsBloombergsSessionAndKeepsTheInterrupt() {
            FakeTerminal terminal = new FakeTerminal();
            List<SessionChange> changes = new CopyOnWriteArrayList<>();
            AtomicBoolean interruptedWhileStopping = new AtomicBoolean();
            UnaryOperator<RecordedSession.Terminal> calls = replacing("startAsync", (t, args) -> null)
                    .andThen(replacing("stop", (t, args) -> {
                        interruptedWhileStopping.set(Thread.currentThread().isInterrupted());
                        t.stop();
                        return null;
                    }))::apply;
            Thread.currentThread().interrupt();
            try {
                assertThrows(ConnectionException.class,
                        () -> terminal.connect(desktop().onStateChange(changes::add), calls));
                assertTrue(Thread.currentThread().isInterrupted(), "the interrupt was lost");
            } finally {
                Thread.interrupted();
            }
            assertEquals(1, terminal.stops(), "blpapi's session was left running");
            assertFalse(interruptedWhileStopping.get(), "blpapi's session was stopped on an interrupted thread");
            assertEquals(List.of(SessionState.STARTING, SessionState.TERMINATED), statesOf(changes));
        }

        @Test
        public void aStartBlpapiRefusesToMakeStopsBloombergsSessionAndEndsIt() {
            FakeTerminal terminal = new FakeTerminal().startThrows(new IOException("no route"));
            List<SessionChange> changes = new CopyOnWriteArrayList<>();

            assertThrows(ConnectionException.class, () -> terminal.connect(desktop().onStateChange(changes::add)));
            assertEquals(1, terminal.stops(), "blpapi's session was left alone");
            assertEquals(List.of(SessionState.STARTING, SessionState.TERMINATED), statesOf(changes));
        }

        @Test
        public void bbcommThatCannotStartEndsASessionThatWasStarting() {
            List<SessionChange> changes = new CopyOnWriteArrayList<>();
            Connection connection = desktop().autoStartBbcomm(true).onStateChange(changes::add);
            FakeTerminal terminal = new FakeTerminal();

            assertThrows(ConnectionException.class, () -> Sessions.connect(connection,
                    (options, handler) -> terminal.session(), EventQueue::new, Starting::bbcommRefuses));
            delivered(changes);
            assertEquals(List.of(SessionState.STARTING, SessionState.TERMINATED), statesOf(changes));
        }

        /**
         * A bbcomm folder no path can name fails the start as bbcomm that cannot start does.
         */
        @Test
        public void aBbcommFolderThatIsNotAPathEndsASessionThatWasStarting() {
            List<SessionChange> changes = new CopyOnWriteArrayList<>();
            Connection connection = desktop().autoStartBbcomm(true).onStateChange(changes::add);
            Bbcomm bbcomm = new Bbcomm(variable -> "C:/blp/API\0", file -> true, process -> false,
                    (folder, executable) -> {
                        throw new AssertionError("bbcomm was started from " + folder);
                    }, host -> false);
            FakeTerminal terminal = new FakeTerminal();

            assertThrows(ConnectionException.class, () -> Sessions.connect(connection,
                    (options, handler) -> terminal.session(), EventQueue::new, bbcomm::ensure));
            delivered(changes);
            assertEquals(List.of(SessionState.STARTING, SessionState.TERMINATED), statesOf(changes));
        }

        /**
         * A listener that closes the session when told STARTING closes it before blpapi's session starts, which
         * then never starts: a start after the stop would leave blpapi's session running.
         */
        @Test
        public void aSessionTheListenerClosesWhileItStartsIsNeverStarted() {
            FakeTerminal terminal = new FakeTerminal();
            CountDownLatch closed = new CountDownLatch(1);
            List<String> calls = new CopyOnWriteArrayList<>();
            Connection connection = desktop().autoStartBbcomm(true).onStateChange(change -> {
                if (change.state() == SessionState.STARTING) {
                    change.session().close();
                    closed.countDown();
                }
            });
            UnaryOperator<RecordedSession.Terminal> calling = replacing("startAsync", (t, args) -> {
                calls.add("start");
                t.startAsync();
                return null;
            }).andThen(replacing("stop", (t, args) -> {
                calls.add("stop");
                t.stop();
                return null;
            }))::apply;

            assertThrows(ConnectionException.class, () -> terminal.connecting(connection, calling,
                    (host, deadline) -> await(closed), (port, tls) -> new SessionOptions()).get());
            assertEquals(List.of("stop"), calls);
        }

        /**
         * The connecting thread decides on the change that released it, not on whatever the state is when it wakes.
         */
        @Test
        public void aStartIsDecidedOnBloombergsAnswer() {
            FakeTerminal terminal = new FakeTerminal();
            AtomicBoolean down = new AtomicBoolean();
            Connection connection = desktop().onStateChange(change -> {
                if (change.state() == SessionState.STARTED && down.compareAndSet(false, true)) {
                    terminal.pushState(OUTAGE_WITH_RESTART, "SessionConnectionDown");
                }
            });

            try (BloombergSession session = terminal.connect(connection)) {
                assertNotNull(session);
                assertEquals(0, terminal.stops());
            }
        }

        @Test
        public void aSessionIdentityWaitEndsWhenBloombergEndsTheSession() throws Exception {
            FakeTerminal terminal = new FakeTerminal();
            Connection connection = Connection.server("bpipe", 8194).sessionIdentity(Authorisation.application("app"))
                    .connectTimeout(Duration.ofSeconds(10));
            Thread ender = thread("ender", () -> {
                sleep(300);
                terminal.terminate();
            });

            long start = System.nanoTime();
            ConnectionException e = assertThrows(ConnectionException.class, () -> terminal.connect(connection));
            long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            ender.join();
            assertTrue(millis < 5000, "connect waited " + millis + " ms for an identity of a session that had ended");
            assertFalse(e.getMessage().contains("within"), e.getMessage());
        }

        @Test
        public void theConnectTimeoutBoundsTheStartAndTheSessionIdentityTogether() {
            FakeTerminal terminal = new FakeTerminal();
            Connection connection = Connection.server("localhost", 8194).sessionIdentity(Authorisation.application("app"))
                    .connectTimeout(Duration.ofSeconds(1));
            UnaryOperator<RecordedSession.Terminal> lateStart = replacing("startAsync", (t, args) -> {
                thread("late start", () -> {
                    sleep(700);
                    try {
                        t.startAsync();
                    } catch (IOException e) {
                        throw new AssertionError(e);
                    }
                });
                return null;
            });

            long start = System.nanoTime();
            assertThrows(ConnectionException.class, () -> terminal.connect(connection, lateStart));
            long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue(millis < 1500, "connect returned after " + millis + " ms with a connectTimeout of 1000 ms");
        }

        /**
         * A real blpapi session to a port nothing listens on, started on an interrupted thread: the start fails at once
         * and blpapi's session is stopped all the same.
         */
        @Test
        public void anInterruptedStartStopsARealBloombergSession() {
            AtomicInteger stops = new AtomicInteger();
            AtomicBoolean interruptedWhileStopping = new AtomicBoolean();
            AtomicBoolean stopped = new AtomicBoolean();
            DefaultSession session = realSession(refused().connectTimeout(Duration.ofSeconds(10)),
                    (options, handler) -> new Session(options, handler) {
                        @Override
                        public void stop() throws InterruptedException {
                            stops.incrementAndGet();
                            interruptedWhileStopping.set(Thread.currentThread().isInterrupted());
                            super.stop();
                            stopped.set(true);
                        }
                    });
            Thread.currentThread().interrupt();
            try {
                assertThrows(ConnectionException.class, session::start);
                assertTrue(Thread.currentThread().isInterrupted(), "the interrupt was lost");
            } finally {
                Thread.interrupted();
            }
            assertEquals(1, stops.get());
            assertFalse(interruptedWhileStopping.get(), "blpapi's session was stopped on an interrupted thread");
            assertTrue(stopped.get(), "blpapi's stop() did not return normally");
        }

        /**
         * Why the library stops blpapi's session with the interrupt flag cleared.
         */
        @Test
        public void blpapisStopOnAnInterruptedThreadThrows() throws Exception {
            SessionOptions options = Sessions.options(refused()).options();
            CountDownLatch refused = new CountDownLatch(1);
            Session blp = new Session(options, (event, source) -> refused.countDown());
            blp.startAsync();
            assertTrue(refused.await(10, TimeUnit.SECONDS), "blpapi said nothing");
            Thread.currentThread().interrupt();
            try {
                assertThrows(InterruptedException.class, blp::stop);
            } finally {
                Thread.interrupted();
                blp.stop();
            }
        }
    }

    // ---- closing --------------------------------------------------------------------------------------------------

    @Nested
    class Closing {

        @Test
        public void theListenerIsToldTerminatedOnce() {
            FakeTerminal terminal = new FakeTerminal();
            List<SessionChange> changes = new CopyOnWriteArrayList<>();
            BloombergSession session = terminal.connect(desktop().onStateChange(changes::add));

            session.close();

            assertEquals(1, terminations(changes), changes.toString());
            assertEquals(SessionState.TERMINATED, changes.get(changes.size() - 1).state());
        }

        @Test
        public void afterBloombergEndedTheSessionTheListenerIsToldTerminatedOnce() {
            FakeTerminal terminal = new FakeTerminal();
            List<SessionChange> changes = new CopyOnWriteArrayList<>();
            BloombergSession session = terminal.connect(desktop().onStateChange(changes::add));

            terminal.terminate();
            session.close();

            assertEquals(1, terminations(changes), changes.toString());
        }

        @Test
        public void nothingFollowsTerminated() {
            FakeTerminal terminal = new FakeTerminal();
            List<SessionChange> changes = new CopyOnWriteArrayList<>();
            BloombergSession session = terminal.connect(desktop().onStateChange(changes::add));
            session.close();

            terminal.pushState(OutageRecording.nameOf(OutageRecording.SESSION_NAME, false), "SessionConnectionUp");
            delivered(session);

            assertEquals(SessionState.TERMINATED, session.state());
            assertEquals(SessionState.TERMINATED, changes.get(changes.size() - 1).state());
        }

        @Test
        public void aSecondCloseReturnsOnceTheFirstHasEnded() throws Exception {
            FakeTerminal terminal = new FakeTerminal();
            CountDownLatch stopping = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            BloombergSession session = terminal.connect(desktop(), replacing("stop", (t, args) -> {
                stopping.countDown();
                release.await();
                t.stop();
                return null;
            }));
            Thread first = thread("first close", session::close);
            assertTrue(stopping.await(5, TimeUnit.SECONDS));
            AtomicBoolean secondReturned = new AtomicBoolean();
            Thread second = thread("second close", () -> {
                session.close();
                secondReturned.set(true);
            });

            second.join(300);
            assertFalse(secondReturned.get(), "the second close() returned while the first was stopping the session");
            assertEquals(SessionState.TERMINATED, session.state(), "a closing session still says it is started");
            release.countDown();
            first.join(5000);
            second.join(5000);
            assertTrue(secondReturned.get());
        }

        @Test
        public void aSecondCloseOfASubscriptionReturnsOnceItsConsumerHasBeenTold() throws Exception {
            FakeTerminal terminal = new FakeTerminal();
            CountDownLatch release = new CountDownLatch(1);
            CountDownLatch told = new CountDownLatch(1);
            try (BloombergSession session = terminal.connect()) {
                Subscription<Quote> subscription = session.subscribe(List.of(SECURITY), Quote.class,
                        SubscriptionOptions.defaults(), e -> {
                            if (e instanceof SubscriptionEvent.Terminated<Quote>) {
                                await(release);
                                told.countDown();
                            }
                        });
                thread("first close", subscription::close);
                AtomicBoolean secondReturned = new AtomicBoolean();
                Thread second = thread("second close", () -> {
                    sleep(100);
                    subscription.close();
                    secondReturned.set(told.getCount() == 0);
                });
                sleep(300);
                release.countDown();
                second.join(5000);
                assertTrue(secondReturned.get(), "the second close() returned before the consumer was told");
            }
        }

        /**
         * blpapi's stop() on a started session clears the caller's interrupt flag.
         */
        @Test
        public void keepsTheCallersInterrupt() {
            FakeTerminal terminal = new FakeTerminal();
            BloombergSession session = terminal.connect(desktop(), replacing("stop", (t, args) -> {
                Thread.interrupted();
                t.stop();
                return null;
            }));
            Thread.currentThread().interrupt();
            try {
                session.close();
                assertTrue(Thread.currentThread().isInterrupted(), "close() cleared the interrupt");
            } finally {
                Thread.interrupted();
            }
        }

        /**
         * An interrupt while the subscriptions' consumers are told cuts that wait short, and nothing else: blpapi's
         * session is still stopped with the flag cleared, and close() still returns once the listener has been told
         * TERMINATED, with the flag set. blpapi's stop() on an interrupted thread may throw without stopping.
         */
        @Test
        public void anInterruptWhileTheConsumersAreToldStillStopsTheSession() throws Exception {
            FakeTerminal terminal = new FakeTerminal();
            AtomicBoolean stopped = new AtomicBoolean();
            AtomicBoolean toldTerminated = new AtomicBoolean();
            BloombergSession session = terminal.connect(desktop().onStateChange(change -> {
                if (change.state() == SessionState.TERMINATED) {
                    sleep(200);
                    toldTerminated.set(true);
                }
            }), replacing("stop", (t, args) -> {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException("stopped nothing");
                t.stop();
                stopped.set(true);
                return null;
            }));
            AtomicBoolean toldOnReturn = new AtomicBoolean();
            AtomicBoolean flagOnReturn = new AtomicBoolean();

            closeWhileTheConsumerIsTold(session, () -> {
                toldOnReturn.set(toldTerminated.get());
                flagOnReturn.set(Thread.currentThread().isInterrupted());
            });

            assertTrue(stopped.get(), "blpapi's session was not stopped");
            assertTrue(toldOnReturn.get(), "close() returned before the listener was told TERMINATED");
            assertTrue(flagOnReturn.get(), "close() lost the interrupt");
        }

        /**
         * The same with blpapi's stop() of a started session, which clears the caller's flag.
         */
        @Test
        public void anInterruptWhileTheConsumersAreToldIsKept() throws Exception {
            FakeTerminal terminal = new FakeTerminal();
            BloombergSession session = terminal.connect(desktop(), replacing("stop", (t, args) -> {
                Thread.interrupted();
                t.stop();
                return null;
            }));
            AtomicBoolean flagOnReturn = new AtomicBoolean();

            closeWhileTheConsumerIsTold(session, () -> flagOnReturn.set(Thread.currentThread().isInterrupted()));

            assertTrue(flagOnReturn.get(), "close() lost the interrupt");
        }

        /**
         * Closes the session on a thread of its own, interrupted while the consumer of a subscription is being told,
         * and runs {@code after} on that thread once close() has returned.
         */
        private void closeWhileTheConsumerIsTold(BloombergSession session, Runnable after) throws Exception {
            CountDownLatch telling = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults(), e -> {
                if (e instanceof SubscriptionEvent.Terminated<Quote>) {
                    telling.countDown();
                    await(release);
                }
            });
            Thread closer = thread("closer", () -> {
                session.close();
                after.run();
            });
            await(telling);
            closer.interrupt();
            closer.join(5000);
            release.countDown();
            assertFalse(closer.isAlive(), "close() has not returned");
        }

        /**
         * A listener that never returns holds close() up for a bounded time, and an interrupt during that wait is kept.
         */
        @Test
        public void aListenerThatNeverReturnsDoesNotHoldUpTheCloseForGood() throws Exception {
            FakeTerminal terminal = new FakeTerminal();
            CountDownLatch told = new CountDownLatch(1);
            CountDownLatch never = new CountDownLatch(1);
            BloombergSession session = terminal.connect(desktop().onStateChange(change -> {
                if (change.state() != SessionState.TERMINATED) return;
                told.countDown();
                try {
                    never.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));
            AtomicBoolean flagOnReturn = new AtomicBoolean();
            Thread closer = thread("closer", () -> {
                session.close();
                flagOnReturn.set(Thread.currentThread().isInterrupted());
            });
            try {
                await(told);
                closer.interrupt();
                closer.join(5000);

                assertFalse(closer.isAlive(), "close() has not returned");
                assertTrue(flagOnReturn.get(), "close() lost the interrupt");
            } finally {
                never.countDown();
            }
        }

        /**
         * Bloomberg ending the session while close() ends the subscriptions changes nothing: the listener is told
         * TERMINATED after their consumers have been told.
         */
        @Test
        public void bloombergsEndDuringACloseIsToldAfterTheSubscriptionsEnded() throws Exception {
            FakeTerminal terminal = new FakeTerminal();
            CountDownLatch telling = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            AtomicBoolean consumerTold = new AtomicBoolean();
            CompletableFuture<Boolean> toldAfterTheConsumer = new CompletableFuture<>();
            BloombergSession session = terminal.connect(desktop().autoRestart(false).onStateChange(change -> {
                if (change.state() == SessionState.TERMINATED) toldAfterTheConsumer.complete(consumerTold.get());
            }));
            session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults(), e -> {
                if (e instanceof SubscriptionEvent.Terminated<Quote>) {
                    telling.countDown();
                    await(release);
                    consumerTold.set(true);
                }
            });
            Thread closer = thread("closer", session::close);
            await(telling);

            terminal.terminate();
            try {
                toldAfterTheConsumer.get(300, TimeUnit.MILLISECONDS);
            } catch (TimeoutException stillWaiting) {
                // told after the consumer, as it should be
            }
            release.countDown();
            closer.join(5000);

            assertTrue(toldAfterTheConsumer.get(5, TimeUnit.SECONDS), "TERMINATED was told before the consumer");
        }

        /**
         * A response that cannot be ended, as one is while it is being registered, costs the close nothing else:
         * blpapi's session is still stopped, the subscriptions ended and the listener told TERMINATED.
         */
        @Test
        public void aResponseThatCannotBeEndedDoesNotStopTheClose() {
            FakeTerminal terminal = new FakeTerminal();
            List<SessionChange> changes = new CopyOnWriteArrayList<>();
            List<SubscriptionEvent<Quote>> events = new CopyOnWriteArrayList<>();
            BloombergSession session = terminal.connect(desktop().onStateChange(changes::add));
            session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults(), events::add);
            Runnable[] untrack = new Runnable[1];
            MessageStream registering = new MessageStream(Drain.start(terminal.session(), new EventQueue(),
                    new CorrelationID(), Duration.ofMinutes(1), Long.MAX_VALUE, 1), Duration.ofMinutes(1),
                    () -> untrack[0].run());
            streamsOf(session).add(new WeakReference<>(registering));

            session.close();

            assertEquals(1, terminal.stops(), "blpapi's session was not stopped");
            assertEquals(SessionState.TERMINATED, changes.get(changes.size() - 1).state());
            assertInstanceOf(SubscriptionEvent.Terminated.class, events.get(events.size() - 1));
        }

        @SuppressWarnings("unchecked")
        private static Set<WeakReference<MessageStream>> streamsOf(BloombergSession session) {
            try {
                java.lang.reflect.Field streams = DefaultSession.class.getDeclaredField("streams");
                streams.setAccessible(true);
                return (Set<WeakReference<MessageStream>>) streams.get(session);
            } catch (ReflectiveOperationException e) {
                throw new LinkageError(e.getMessage(), e);
            }
        }

        @Test
        public void aClosedViewEndsAndLeavesItsSession() {
            FakeTerminal terminal = new FakeTerminal();
            try (BloombergSession session = terminal.connect()) {
                DefaultSession root = (DefaultSession) session;
                BloombergSession view = session.as(new IdentityImpl(Authorisation.user(), terminal.session().createIdentity(), (DefaultSession) session));
                List<SubscriptionEvent<Quote>> events = new CopyOnWriteArrayList<>();
                view.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults(), events::add);
                assertEquals(1, root.ownedCount());

                view.close();

                assertEquals(0, root.ownedCount(), "the closed view is still held by its session");
                assertEquals(SessionState.TERMINATED, view.state());
                assertEquals(SessionState.STARTED, session.state());
                assertInstanceOf(SubscriptionEvent.Terminated.class, events.get(events.size() - 1));
                assertThrows(IllegalStateException.class, () -> view.get(EQUITY, Fields.PX_LAST));
            }
        }

        @Test
        public void closingTheSessionEndsItsViewsSubscriptions() {
            FakeTerminal terminal = new FakeTerminal();
            BloombergSession session = terminal.connect();
            BloombergSession view = session.as(new IdentityImpl(Authorisation.user(), terminal.session().createIdentity(), (DefaultSession) session));
            List<SubscriptionEvent<Quote>> events = new CopyOnWriteArrayList<>();
            view.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults(), events::add);

            session.close();

            SubscriptionEvent.Terminated<?> last = assertInstanceOf(SubscriptionEvent.Terminated.class,
                    events.get(events.size() - 1));
            assertTrue(last.bySession());
            assertEquals(SessionState.TERMINATED, view.state());
            assertEquals(0, ((DefaultSession) session).ownedCount());
        }

        @Test
        public void aClosedSessionRefusesEverything() {
            FakeTerminal terminal = new FakeTerminal();
            BloombergSession session = terminal.connect();
            session.fieldInfo("PX_LAST");
            Identity identity = new IdentityImpl(Authorisation.user(), terminal.session().createIdentity(), (DefaultSession) session);
            session.close();

            assertThrows(IllegalStateException.class, () -> session.fieldInfo("PX_LAST"));
            assertThrows(IllegalStateException.class, () -> session.historyStream(List.of(EQUITY), Quote.class,
                    History.between(RecordedWindows.HISTORY.from(), RecordedWindows.HISTORY.to())));
            assertThrows(IllegalStateException.class, () -> session.subscribe(List.of(SECURITY), Quote.class,
                    SubscriptionOptions.defaults(), e -> { }));
            assertThrows(IllegalStateException.class, () -> session.authorise(Authorisation.user()));
            assertThrows(IllegalStateException.class, () -> session.as(identity));
        }
    }

    // ---- Bloomberg ends the session -------------------------------------------------------------------------------

    @Nested
    class BloombergEndsTheSession {

        @Test
        public void itsSubscriptionsEndAndBlpapisThreadIsReleasedAtOnce() throws Exception {
            FakeTerminal terminal = new FakeTerminal();
            List<SubscriptionEvent<Quote>> events = new CopyOnWriteArrayList<>();
            CountDownLatch terminated = new CountDownLatch(3);
            BloombergSession session = terminal.connect(desktop().autoRestart(false));
            for (int i = 0; i < 3; i++) {
                session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults(), e -> {
                    events.add(e);
                    if (e instanceof SubscriptionEvent.Terminated<Quote>) {
                        sleep(1000);
                        terminated.countDown();
                    }
                });
            }

            long start = System.nanoTime();
            terminal.terminate();
            long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

            assertEquals(SessionState.TERMINATED, session.state());
            assertTrue(millis < 500, "blpapi's thread was held " + millis + " ms");
            assertTrue(terminated.await(10, TimeUnit.SECONDS), "a subscription was not ended: " + events);
            for (SubscriptionEvent<Quote> event : events) {
                if (event instanceof SubscriptionEvent.Terminated<Quote> t) assertTrue(t.bySession(), event.toString());
            }
            delivered(session);
            assertEquals(1, terminal.stops(), "blpapi's session was not stopped");
            assertEquals(0, ((DefaultSession) session).ownedCount());
        }

        @Test
        public void itsViewsEndToo() {
            FakeTerminal terminal = new FakeTerminal();
            BloombergSession session = terminal.connect(desktop().autoRestart(false));
            BloombergSession view = session.as(new IdentityImpl(Authorisation.user(), terminal.session().createIdentity(), (DefaultSession) session));
            List<SubscriptionEvent<Quote>> events = new CopyOnWriteArrayList<>();
            view.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults(), events::add);

            terminal.terminate();
            delivered(session);

            SubscriptionEvent.Terminated<?> last = assertInstanceOf(SubscriptionEvent.Terminated.class,
                    events.get(events.size() - 1));
            assertTrue(last.bySession());
            assertThrows(ConnectionException.class, () -> view.get(EQUITY, Fields.PX_LAST));
            assertEquals(SessionState.TERMINATED, view.state());
        }

        @Test
        public void everyCallThrowsAConnectionExceptionSayingSo() {
            FakeTerminal terminal = new FakeTerminal();
            BloombergSession session = terminal.connect(desktop().autoRestart(false));
            session.fieldInfo("PX_LAST");
            Identity identity = new IdentityImpl(Authorisation.user(), terminal.session().createIdentity(), (DefaultSession) session);

            terminal.terminate();

            ConnectionException e = assertThrows(ConnectionException.class, () -> session.get(EQUITY, Fields.PX_LAST));
            assertTrue(e.getMessage().contains("Bloomberg ended the session"), e.getMessage());
            assertTrue(e.getMessage().contains("gave no reason"), e.getMessage());
            assertThrows(ConnectionException.class, () -> session.fieldInfo("PX_LAST"));
            assertThrows(ConnectionException.class, () -> session.subscribe(List.of(SECURITY), Quote.class,
                    SubscriptionOptions.defaults(), ev -> { }));
            assertThrows(ConnectionException.class, () -> session.authorise(Authorisation.user()));
            assertThrows(ConnectionException.class, () -> session.as(identity));
            session.close();
            assertThrows(IllegalStateException.class, () -> session.get(EQUITY, Fields.PX_LAST));
        }

        @Test
        @Unrecorded("Every termination recorded carries an empty reason")
        public void theExceptionGivesBloombergsReason() {
            FakeTerminal terminal = new FakeTerminal();
            BloombergSession session = terminal.connect(desktop().autoRestart(false));

            terminal.terminate(Invented.seq("reason")
                    .with(Invented.string("source", "test"))
                    .with(Invented.integer("errorCode", 2))
                    .with(Invented.string("category", "UNCLASSIFIED"))
                    .with(Invented.string("description", "Session ended by the server"))
                    .build());

            ConnectionException e = assertThrows(ConnectionException.class, () -> session.get(EQUITY, Fields.PX_LAST));
            assertTrue(e.getMessage().contains("Session ended by the server"), e.getMessage());
        }

        /**
         * blpapi refuses a call on a session that has ended with its own unchecked exception; one that ends between
         * the library's check and the call is reported as any ended session is.
         */
        @Test
        public void anEndBetweenTheCheckAndTheCallIsReportedAsAnEnd() {
            FakeTerminal terminal = new FakeTerminal();
            BloombergSession session = terminal.connect(desktop().autoRestart(false),
                    replacing("openServiceAsync", (t, args) -> {
                        terminal.terminate();
                        throw new IllegalStateException("Session Not Started");
                    }));

            ConnectionException e = assertThrows(ConnectionException.class, () -> session.get(EQUITY, Fields.PX_LAST));
            assertInstanceOf(IllegalStateException.class, e.getCause());
        }

        @Test
        public void aSubscriptionRefusedAsTheSessionEndsIsReportedAsAnEnd() {
            FakeTerminal terminal = new FakeTerminal();
            BloombergSession session = terminal.connect(desktop().autoRestart(false),
                    replacing("subscribe", (t, args) -> {
                        terminal.terminate();
                        throw new IOException("Session Not Started");
                    }));

            assertThrows(ConnectionException.class, () -> session.subscribe(List.of(SECURITY), Quote.class,
                    SubscriptionOptions.defaults(), ev -> { }));
        }

        @Test
        public void whileTheConnectionIsDownEveryCallIsAccepted() {
            FakeTerminal terminal = new FakeTerminal();
            try (BloombergSession session = terminal.connect()) {
                terminal.pushState(OUTAGE_WITH_RESTART, "SessionConnectionDown");

                assertEquals(SessionState.CONNECTION_DOWN, session.state());
                assertNotNull(session.get(EQUITY, Fields.PX_LAST));
                session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults(), e -> { }).close();
                assertNotNull(session.as(new IdentityImpl(Authorisation.user(), terminal.session().createIdentity(), (DefaultSession) session)));
            }
        }
    }

    // ---- which session --------------------------------------------------------------------------------------------

    @Test
    public void everyChangeNamesItsSession() {
        FakeTerminal terminal = new FakeTerminal();
        List<SessionChange> changes = new CopyOnWriteArrayList<>();
        BloombergSession session = terminal.connect(desktop().onStateChange(changes::add));
        session.close();

        assertFalse(changes.isEmpty());
        for (SessionChange change : changes) assertSame(session, change.session(), change.toString());
    }

    /**
     * Every session opened from one connection shares its listener: the changes of an abandoned start are told apart
     * from those of the session that replaced it.
     */
    @Test
    public void theChangesOfAnAbandonedStartNameTheirOwnSession() {
        List<SessionChange> changes = new CopyOnWriteArrayList<>();
        Connection connection = Connection.desktop().connectTimeout(Duration.ofMillis(200)).onStateChange(changes::add);
        assertThrows(ConnectionException.class,
                () -> new FakeTerminal().connect(connection, replacing("startAsync", (t, args) -> null)));
        BloombergSession retried = new FakeTerminal().connect(connection);
        retried.close();

        BloombergSession abandoned = changes.get(0).session();
        assertNotSame(retried, abandoned);
        assertEquals(List.of(SessionState.STARTING, SessionState.TERMINATED),
                changes.stream().filter(c -> c.session() == abandoned).map(SessionChange::state).toList());
        assertEquals(SessionState.TERMINATED, abandoned.state());
    }

    // ---- connecting without blocking ------------------------------------------------------------------------------

    @Test
    public void aCancelledAsynchronousConnectClosesTheSessionItStarted() throws Exception {
        FakeTerminal terminal = new FakeTerminal();
        CountDownLatch release = new CountDownLatch(1);
        Supplier<BloombergSession> connecting = terminal.connecting(desktop(), UnaryOperator.identity());
        CompletableFuture<BloombergSession> future = Sessions.connectAsync(() -> {
            await(release);
            return connecting.get();
        });

        future.cancel(true);
        release.countDown();

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (terminal.stops() == 0 && System.nanoTime() < deadline) Thread.sleep(10);
        assertEquals(1, terminal.starts());
        assertEquals(1, terminal.stops(), "the session started for a cancelled connect was left running");
    }

    // ---- helpers --------------------------------------------------------------------------------------------------

    private static Connection refused() {
        return Connection.server("127.0.0.1", 1).autoRestart(false);
    }

    private static DefaultSession realSession(Connection connection,
                                              java.util.function.BiFunction<SessionOptions, EventHandler, Session> sessions) {
        Sessions.Prepared prepared = Sessions.options(connection);
        return new DefaultSession(connection, prepared.options(), null, sessions, EventQueue::new, (host, deadline) -> { });
    }

    private static void delivered(List<SessionChange> changes) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline
                && (changes.isEmpty() || changes.get(changes.size() - 1).state() != SessionState.TERMINATED)) {
            sleep(10);
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
