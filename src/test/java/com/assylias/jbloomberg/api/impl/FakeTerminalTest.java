package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.Authorisation;
import com.assylias.jbloomberg.api.BloombergException;
import com.assylias.jbloomberg.api.BloombergSession;
import com.assylias.jbloomberg.api.Connection;
import com.assylias.jbloomberg.api.Fields;
import com.assylias.jbloomberg.api.History;
import com.assylias.jbloomberg.api.Identity;
import com.assylias.jbloomberg.api.ResponseStream;
import com.assylias.jbloomberg.api.SessionChange;
import com.assylias.jbloomberg.api.SessionState;
import com.assylias.jbloomberg.api.Subscription;
import com.assylias.jbloomberg.api.SubscriptionOptions;
import com.bloomberglp.blpapi.CorrelationID;
import com.bloomberglp.blpapi.Element;
import com.bloomberglp.blpapi.Event;
import com.bloomberglp.blpapi.EventQueue;
import com.bloomberglp.blpapi.Request;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the double does where blpapi fails or ends: a call it refuses, a session it stops or Bloomberg ends, an
 * identity per authorisation, and a queue nobody reads. Each is what a test of the library's own failure paths
 * starts from.
 */
@Tag("unit")
@Timeout(value = 30, unit = TimeUnit.SECONDS)
public class FakeTerminalTest {

    private static final String SECURITY = "ESA Index";
    private static final List<String> SECURITIES = List.of("IBM US Equity", "SIE GY Equity", "VOD LN Equity");

    // ---- calls blpapi refuses -------------------------------------------------------------------------------------

    @Test
    public void aRefusedSubscribeFailsTheSubscriptionAndStartsNothing() {
        IOException refused = new IOException("refused");
        FakeTerminal terminal = new FakeTerminal().throwsOnce(FakeTerminal.Call.SUBSCRIBE, refused);

        try (BloombergSession session = terminal.connect()) {
            BloombergException e = assertThrows(BloombergException.class, () -> session.subscribe(List.of(SECURITY),
                    SubscriptionTest.Quote.class, SubscriptionOptions.defaults(), event -> {}));

            assertSame(refused, e.getCause());
            assertTrue(terminal.subscribed().isEmpty(), "a refused call reaches nothing");
            session.subscribe(List.of(SECURITY), SubscriptionTest.Quote.class, SubscriptionOptions.defaults(),
                    event -> {});
            assertEquals(1, terminal.subscribed().size(), "only the next call is refused");
        }
    }

    @Test
    public void aRefusedResubscribeFailsTheConsumerThatEnlargedTheSubscription() {
        IllegalStateException refused = new IllegalStateException("refused");
        FakeTerminal terminal = new FakeTerminal().throwsOnce(FakeTerminal.Call.RESUBSCRIBE, refused);

        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of(SECURITY), SubscriptionTest.Quote.class, SubscriptionOptions.defaults(),
                    event -> {});
            BloombergException e = assertThrows(BloombergException.class, () -> session.subscribe(List.of(SECURITY),
                    SubscriptionTest.QuoteWithBid.class, SubscriptionOptions.defaults(), event -> {}));

            assertSame(refused, e.getCause());
            assertTrue(terminal.resubscribed().isEmpty());
        }
    }

    @Test
    public void aRefusedUnsubscribeIsNotTheConsumersProblem() {
        FakeTerminal terminal = new FakeTerminal()
                .throwsOnce(FakeTerminal.Call.UNSUBSCRIBE, new IOException("refused"));

        try (BloombergSession session = terminal.connect()) {
            Subscription<SubscriptionTest.Quote> subscription = session.subscribe(List.of(SECURITY),
                    SubscriptionTest.Quote.class, SubscriptionOptions.defaults(), event -> {});
            subscription.remove(SECURITY);

            assertTrue(terminal.unsubscribed().isEmpty());
        }
    }

    @Test
    public void aRefusedCancelDoesNotFailTheCloseOfAStream() {
        FakeTerminal terminal = new FakeTerminal().throwsOnce(FakeTerminal.Call.CANCEL, new IllegalStateException());

        try (BloombergSession session = terminal.connect()) {
            try (ResponseStream<?> rows = session.historyStream(SECURITIES, SessionTest.Price.class,
                    History.between(RecordedWindows.HISTORY.from(), RecordedWindows.HISTORY.to()))) {
                rows.iterator().next();
            }

            assertTrue(terminal.cancelled().isEmpty());
        }
    }

    @Test
    public void aRefusedStopKeepsTheInterruptOfTheThreadThatClosed() {
        FakeTerminal terminal = new FakeTerminal().throwsOnce(FakeTerminal.Call.STOP, new InterruptedException());

        terminal.connect().close();

        assertTrue(Thread.interrupted(), "the interrupt is restored");
        assertEquals(1, terminal.stops());
    }

    @Test
    public void aCallThrowsOnlyWhatBlpapiDeclaresForIt() {
        FakeTerminal terminal = new FakeTerminal();

        assertThrows(AssertionError.class, () -> terminal.throwsOnce(FakeTerminal.Call.CANCEL, new IOException()));
        assertThrows(AssertionError.class,
                () -> terminal.throwsOnce(FakeTerminal.Call.SUBSCRIBE, new InterruptedException()));
    }

    @Nested
    @Unrecorded("A desktop terminal authorises no identity, so no recording carries an authorisation outcome")
    class Authorisations {

        private Element authorised() {
            return Invented.seq("AuthorizationSuccess").build();
        }

        @Test
        public void aRefusedAuthorisationFailsIt() {
            IllegalArgumentException refused = new IllegalArgumentException("refused");
            FakeTerminal terminal = new FakeTerminal().authorisesWith(authorised())
                    .throwsOnce(FakeTerminal.Call.AUTHORISE, refused);

            try (BloombergSession session = terminal.connect()) {
                BloombergException e = assertThrows(BloombergException.class,
                        () -> session.authorise(Authorisation.user()));

                assertSame(refused, e.getCause());
                assertTrue(terminal.authorisations().isEmpty());
            }
        }

        @Test
        public void aRefusedAuthorisationRequestFailsIt() {
            IOException refused = new IOException("refused");
            FakeTerminal terminal = new FakeTerminal().authorisesWith(authorised())
                    .throwsOnce(FakeTerminal.Call.AUTHORISATION_REQUEST, refused);

            try (BloombergSession session = terminal.connect()) {
                BloombergException e = assertThrows(BloombergException.class,
                        () -> session.authorise(Authorisation.serverApi(1234, "10.0.0.1")));

                assertSame(refused, e.getCause());
            }
        }

        /**
         * blpapi makes an identity per authorisation, so two users are two subscribers to Bloomberg even for the
         * same security, and each request goes as the user it was made for.
         */
        @Test
        public void everyAuthorisationIsAnIdentityOfItsOwn() throws Exception {
            FakeTerminal terminal = new FakeTerminal().authorisesWith(authorised());

            try (BloombergSession session = terminal.connect()) {
                Identity first = session.authorise(Authorisation.user());
                Identity second = session.authorise(Authorisation.application("myApp"));
                session.as(first).subscribe(List.of(SECURITY), SubscriptionTest.Quote.class,
                        SubscriptionOptions.defaults(), event -> {});
                session.as(second).subscribe(List.of(SECURITY), SubscriptionTest.Quote.class,
                        SubscriptionOptions.defaults(), event -> {});

                assertEquals(2, terminal.identities().size());
                assertNotSame(terminal.identities().get(0), terminal.identities().get(1));
                assertEquals(2, terminal.subscribed().size(), "one subscription per user");
            }
        }
    }

    // ---- a session that ends --------------------------------------------------------------------------------------

    @Test
    public void stoppingAStartedSessionTakesItsConnectionDownThenTerminatesIt() {
        List<SessionState> states = new CopyOnWriteArrayList<>();
        FakeTerminal terminal = new FakeTerminal();

        terminal.connect(Connection.desktop().onStateChange(change -> states.add(change.state()))).close();

        assertEquals(List.of(SessionState.STARTING, SessionState.CONNECTION_UP, SessionState.STARTED,
                SessionState.CONNECTION_DOWN, SessionState.TERMINATED), states.subList(0, 5));
    }

    @Test
    public void bloombergEndsASessionWithAnEmptyReason() {
        List<SessionChange> changes = new CopyOnWriteArrayList<>();
        FakeTerminal terminal = new FakeTerminal();

        try (BloombergSession session = terminal.connect(Connection.desktop().onStateChange(changes::add))) {
            terminal.terminate();
            ((DefaultSession) session).awaitDelivery();

            assertEquals(SessionState.TERMINATED, session.state());
            List<SessionState> states = changes.stream().map(SessionChange::state).toList();
            assertEquals(List.of(SessionState.CONNECTION_DOWN, SessionState.TERMINATED), states.subList(3, 5));
            assertNull(changes.get(4).reason(), "Bloomberg gave no reason");
        }
        assertEquals(1, terminal.stops());
    }

    @Test
    @Unrecorded("Every session termination recorded carries an empty reason")
    public void bloombergEndsASessionWithAReason() {
        List<SessionChange> changes = new CopyOnWriteArrayList<>();
        FakeTerminal terminal = new FakeTerminal();

        try (BloombergSession session = terminal.connect(Connection.desktop().onStateChange(changes::add))) {
            assertEquals(SessionState.STARTED, session.state());
            terminal.terminate(Invented.seq("reason")
                    .with(Invented.string("source", "test"))
                    .with(Invented.integer("errorCode", 103))
                    .with(Invented.string("category", "NO_AUTH"))
                    .with(Invented.string("description", "logged out"))
                    .with(Invented.string("subcategory", "INVALID_DISPLAY"))
                    .build());
            ((DefaultSession) session).awaitDelivery();

            SessionChange terminated = changes.get(4);
            assertEquals(SessionState.TERMINATED, terminated.state());
            assertEquals("NO_AUTH", terminated.reason().category());
            assertEquals(103, terminated.reason().code());
        }
    }

    // ---- a queue nobody reads -------------------------------------------------------------------------------------

    /**
     * Every answer of a session is queued from one thread, so a full queue nobody reads holds back the answers to
     * every other request until it is read or purged.
     */
    @Test
    public void aFullQueueNobodyReadsHoldsBackEveryOtherAnswer() throws Exception {
        FakeTerminal terminal = new FakeTerminal().queuesHold(1);

        try (BloombergSession session = terminal.connect()) {
            session.history(SECURITIES, Fields.PX_LAST,
                    History.between(RecordedWindows.HISTORY.from(), RecordedWindows.HISTORY.to()));
            Request request = terminal.sent().get(0);
            Supplier<EventQueue> queues = ((DefaultSession) session).queues();
            EventQueue unread = queues.get();
            EventQueue other = queues.get();

            terminal.session().sendRequest(request, unread, new CorrelationID());
            terminal.session().sendRequest(request, other, new CorrelationID());

            assertEquals(Event.EventType.TIMEOUT, other.nextEvent(200).eventType(), "held back");
            unread.purge();
            assertEquals(Event.EventType.PARTIAL_RESPONSE, other.nextEvent(5_000).eventType());
            assertEquals(Event.EventType.PARTIAL_RESPONSE, other.nextEvent(5_000).eventType());
            assertEquals(Event.EventType.RESPONSE, other.nextEvent(5_000).eventType());
            assertNull(unread.tryNextEvent(), "the purge dropped the rest of the unread answer");
        }
    }

    @Test
    public void stoppingWaitsForTheAnswersHeldBack() throws Exception {
        FakeTerminal terminal = new FakeTerminal().queuesHold(1);
        BloombergSession session = terminal.connect();
        session.history(SECURITIES, Fields.PX_LAST,
                History.between(RecordedWindows.HISTORY.from(), RecordedWindows.HISTORY.to()));
        EventQueue unread = ((DefaultSession) session).queues().get();
        terminal.session().sendRequest(terminal.sent().get(0), unread, new CorrelationID());

        Thread closing = new Thread(session::close);
        closing.start();
        closing.join(200);
        assertTrue(closing.isAlive(), "stop() waits on the full queue");
        assertEquals(1, terminal.stops());

        unread.purge();
        closing.join(5_000);
        assertFalse(closing.isAlive());
    }
}
