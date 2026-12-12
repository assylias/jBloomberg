package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.Bloomberg;
import com.assylias.jbloomberg.api.BloombergSession;
import com.assylias.jbloomberg.api.Connection;
import com.assylias.jbloomberg.api.ConnectionException;
import com.assylias.jbloomberg.api.SessionChange;
import com.assylias.jbloomberg.api.SessionState;
import com.assylias.jbloomberg.api.SubscriptionEvent;
import com.assylias.jbloomberg.api.SubscriptionOptions;
import com.assylias.jbloomberg.api.Fields;
import com.bloomberglp.blpapi.EventQueue;
import com.bloomberglp.blpapi.Session;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A session's lifecycle on the terminal of this machine (Desktop API): a listener that closes the session, a close on
 * an interrupted thread, and, with a person logging the terminal out, a session Bloomberg ends.
 */
@Timeout(value = 3, unit = TimeUnit.MINUTES)
class SessionTerminalTest {

    private static final String SECURITY = "ESA Index";

    record Quote(@Nullable Double lastPrice, @Nullable Double ask, @Nullable Integer askSize) {}

    /**
     * blpapi's stop() waits for its event thread, so a listener called on that thread could not close the session.
     */
    @Test
    @Tag("requires-bloomberg")
    void aListenerClosesTheStartedSession() throws Exception {
        CountDownLatch returned = new CountDownLatch(1);
        List<SessionState> states = new CopyOnWriteArrayList<>();
        Connection connection = Connection.desktop().connectTimeout(Duration.ofSeconds(10)).onStateChange(change -> {
            states.add(change.state());
            if (change.state() == SessionState.STARTED) {
                change.session().close();
                returned.countDown();
            }
        });

        BloombergSession session = Bloomberg.connect(connection);

        assertTrue(returned.await(20, TimeUnit.SECONDS), "close() called by the listener has not returned");
        session.close();
        assertEquals(SessionState.TERMINATED, session.state());
        assertEquals(SessionState.TERMINATED, states.get(states.size() - 1));
        assertEquals(1, states.stream().filter(s -> s == SessionState.TERMINATED).count(), states.toString());
    }

    /**
     * blpapi's stop() on a started session clears the caller's interrupt flag, and on an interrupted thread may stop
     * nothing: the library stops it with the flag cleared and sets it again after.
     */
    @Test
    @Tag("requires-bloomberg")
    void closingOnAnInterruptedThreadStopsTheSessionAndKeepsTheFlag() throws Exception {
        AtomicBoolean interruptedWhileStopping = new AtomicBoolean(true);
        AtomicBoolean stopped = new AtomicBoolean();
        Connection connection = Connection.desktop().connectTimeout(Duration.ofSeconds(10));
        Sessions.Prepared prepared = Sessions.options(connection);
        DefaultSession session = new DefaultSession(connection, prepared.options(), null,
                (options, handler) -> new Session(options, handler) {
                    @Override
                    public void stop() throws InterruptedException {
                        interruptedWhileStopping.set(Thread.currentThread().isInterrupted());
                        super.stop();
                        stopped.set(true);
                    }
                }, EventQueue::new, Bbcomm.DEFAULT::ensure);
        session.start();

        Thread.currentThread().interrupt();
        try {
            session.close();
            assertTrue(Thread.currentThread().isInterrupted(), "close() cleared the interrupt");
        } finally {
            Thread.interrupted();
        }
        assertFalse(interruptedWhileStopping.get(), "blpapi's session was stopped on an interrupted thread");
        assertTrue(stopped.get(), "blpapi's stop() did not return normally");
    }

    /**
     * blpapi's stop() of a started session called on an interrupted thread, with no library code: what the library
     * guards against. Prints what happened, and checks that the caller's flag does not survive.
     */
    @Test
    @Tag("requires-bloomberg")
    void blpapisStopOnAnInterruptedThreadLosesTheFlag() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        Session blp = new Session(Sessions.options(Connection.desktop()).options(), (event, source) -> {
            for (com.bloomberglp.blpapi.Message message : event) {
                if ("SessionStarted".equals(message.messageType().toString())) started.countDown();
            }
        });
        blp.startAsync();
        assertTrue(started.await(20, TimeUnit.SECONDS), "the session did not start");
        Thread.currentThread().interrupt();
        String outcome;
        try {
            blp.stop();
            outcome = "returned";
        } catch (InterruptedException e) {
            outcome = "threw InterruptedException";
        }
        boolean flag = Thread.interrupted();
        System.out.println("blpapi's stop() on an interrupted thread " + outcome + "; flag after: " + flag);
        assertFalse(flag, "the flag survived blpapi's stop()");
    }

    /**
     * With blpapi's restart off, a logout ends the session and Bloomberg sends no subscription message: the library
     * ends every subscription itself. A person must log the terminal out when told, and back in afterwards. Run with
     * {@code ./gradlew test -Pgroups=manual --tests "*SessionTerminalTest.aLogoutEndsTheSubscriptions" -i}.
     */
    @Test
    @Tag("manual")
    @Timeout(value = 15, unit = TimeUnit.MINUTES)
    void aLogoutEndsTheSubscriptions() throws Exception {
        List<SessionChange> changes = new CopyOnWriteArrayList<>();
        CountDownLatch terminated = new CountDownLatch(1);
        List<SubscriptionEvent<Quote>> events = new CopyOnWriteArrayList<>();
        Connection connection = Connection.desktop().autoRestart(false).onStateChange(changes::add);
        try (BloombergSession session = Bloomberg.connect(connection)) {
            session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults(), event -> {
                events.add(event);
                if (event instanceof SubscriptionEvent.Terminated<Quote>) terminated.countDown();
            });
            System.out.println("LOG THE TERMINAL OUT NOW (waiting up to 10 minutes), then back in");
            long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(10);
            while (session.state() != SessionState.TERMINATED && System.nanoTime() < deadline) {
                try {
                    session.get("IBM US Equity", Fields.PX_LAST);
                } catch (RuntimeException ignored) {
                    // the outage shows to a session that asks something
                }
                Thread.sleep(10_000);
            }

            assertTrue(terminated.await(30, TimeUnit.SECONDS), "no Terminated: " + events + "; states " + changes);
            SubscriptionEvent.Terminated<?> last = assertInstanceOf(SubscriptionEvent.Terminated.class,
                    events.get(events.size() - 1));
            assertTrue(last.bySession());
            ConnectionException e = assertThrows(ConnectionException.class,
                    () -> session.get("IBM US Equity", Fields.PX_LAST));
            System.out.println("after the logout: " + e.getMessage() + "; states " + changes);
        }
    }
}
