package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.BloombergException;
import com.assylias.jbloomberg.api.BloombergSession;
import com.assylias.jbloomberg.api.Fields;
import com.assylias.jbloomberg.api.History;
import com.assylias.jbloomberg.api.RequestException;
import com.assylias.jbloomberg.api.RequestTimeoutException;
import com.bloomberglp.blpapi.CorrelationID;
import com.bloomberglp.blpapi.Element;
import com.bloomberglp.blpapi.Event;
import com.bloomberglp.blpapi.EventQueue;
import com.bloomberglp.blpapi.Message;
import com.bloomberglp.blpapi.Session;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * New: the transport 3.x did not have. There every response went through the session's asynchronous event handler
 * into a parser registered by correlation id, so a request could only be read once its last message had arrived and
 * {@code AbstractResultParserTest} spent its time on latches and timeouts. Here the caller pulls, which is what holds
 * one message rather than the response so far, and makes cancelling a matter of stopping. What one message costs is
 * {@link TickResponseMemoryTest}.
 * <p>
 * What a stream is fed are the messages Bloomberg really sent for a historical request over three securities, which
 * it answers with one message per security. The tests decide only delivery: which event carries which message, and
 * whether the events arrive at all.
 */
@Tag("unit")
@SuppressWarnings("deprecation")
public class MessageStreamTest {

    private static final List<String> SECURITIES = List.of("IBM US Equity", "SIE GY Equity", "VOD LN Equity");

    /**
     * The messages of that response, in the order Bloomberg sent them.
     */
    private static final List<Message> RECORDED = recorded();

    private final Session session = mock(Session.class);
    private final EventQueue queue = mock(EventQueue.class);
    private final CorrelationID correlationId = new CorrelationID(1);
    private final Queue<Event> events = new ArrayDeque<>();

    {
        try {
            // doAnswer rather than when(...): when() would call nextEvent for real and eat a scripted event.
            doAnswer(invocation -> events.poll()).when(queue).nextEvent(anyLong());
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    private static List<Message> recorded() {
        FakeTerminal terminal = new FakeTerminal();
        try (BloombergSession session = terminal.connect()) {
            session.history(SECURITIES, Fields.PX_LAST,
                    History.between(RecordedWindows.HISTORY.from(), RecordedWindows.HISTORY.to()));
        }
        List<Message> messages = new ArrayList<>();
        for (Event event : terminal.answered()) {
            for (Message message : event) messages.add(message);
        }
        return List.copyOf(messages);
    }

    private MessageStream stream() {
        return new MessageStream(Drain.start(session, queue, correlationId, Duration.ofSeconds(1), Long.MAX_VALUE, 1),
                Duration.ofSeconds(1), () -> { });
    }

    /**
     * Delivers recorded messages on an event of the test's choosing, which is the one thing a test decides here.
     */
    private void delivers(Event.EventType type, int... recorded) {
        List<Message> messages = new ArrayList<>();
        for (int index : recorded) messages.add(RECORDED.get(index));
        events.add(Recordings.event(type, messages));
    }

    private static List<String> securities(MessageStream stream) {
        List<String> securities = new ArrayList<>();
        Element element;
        while ((element = stream.next()) != null) {
            securities.add(element.getElement("securityData").getElementAsString("security"));
        }
        return securities;
    }

    private static List<String> names(MessageStream stream) {
        List<String> names = new ArrayList<>();
        Element element;
        while ((element = stream.next()) != null) names.add(element.name().toString());
        return names;
    }

    /**
     * Several messages on one event, then the response that ends the request.
     */
    @Test
    public void partialResponsesThenTheResponse() {
        delivers(Event.EventType.PARTIAL_RESPONSE, 0, 1);
        delivers(Event.EventType.RESPONSE, 2);

        try (MessageStream stream = stream()) {
            assertEquals(SECURITIES, securities(stream));
        }
    }

    @Test
    public void nothingIsPulledAfterTheResponse() {
        delivers(Event.EventType.RESPONSE, 0);

        try (MessageStream stream = stream()) {
            assertEquals(SECURITIES.get(0),
                    stream.next().getElement("securityData").getElementAsString("security"));
            assertNull(stream.next());
            assertNull(stream.next());
        }
    }

    /**
     * A finished request is not cancelled: there is nothing left to cancel, and telling Bloomberg to cancel an
     * unknown correlation id is noise in its logs.
     */
    @Test
    public void aCompletedRequestIsNotCancelled() {
        delivers(Event.EventType.RESPONSE, 0);

        MessageStream stream = stream();
        securities(stream);
        stream.close();

        verify(session, never()).cancel(correlationId);
        verify(queue).purge();
    }

    /**
     * Closing early is how a caller stops a large response: Bloomberg is told to stop, and what it already sent is
     * dropped.
     */
    @Test
    public void closingEarlyCancelsAndPurges() {
        delivers(Event.EventType.PARTIAL_RESPONSE, 0);

        MessageStream stream = stream();
        assertEquals(SECURITIES.get(0), stream.next().getElement("securityData").getElementAsString("security"));
        stream.close();

        verify(session).cancel(correlationId);
        verify(queue).purge();
        assertThrows(IllegalStateException.class, stream::next, "nothing more is read after closing");
    }

    @Test
    public void closingTwiceCancelsOnce() {
        delivers(Event.EventType.PARTIAL_RESPONSE, 0);

        MessageStream stream = stream();
        stream.next();
        stream.close();
        stream.close();

        verify(session, times(1)).cancel(correlationId);
    }

    /**
     * A request Bloomberg refuses outright, as opposed to a security it cannot answer for.
     * <p>
     * Nothing has provoked one from a desktop terminal: a reference request naming no security and a historical
     * request that ends before it starts are both answered with a response error on a RESPONSE event, and an
     * instrument list asked for with a filter that does not exist is refused by blpapi where the request is written,
     * so it never reaches Bloomberg.
     */
    @Test
    @Unrecorded("No RequestFailure could be provoked from a desktop terminal: Bloomberg answers a malformed request "
            + "with a response error instead")
    public void aRequestFailureFailsTheRequest() {
        Element response = Invented.seq("RequestFailure")
                .with(Invented.seq("reason")
                        .with(Invented.string("source", "test"))
                        .with(Invented.integer("errorCode", 3))
                        .with(Invented.string("category", "BAD_ARGS"))
                        .with(Invented.string("description", "Schema violation"))
                        .with(Invented.string("subcategory", "INVALID_REQUEST")))
                .build();
        events.add(Invented.event(Event.EventType.REQUEST_STATUS, Invented.message(response)));

        try (MessageStream stream = stream()) {
            RequestException e = assertThrows(RequestException.class, stream::next);
            assertEquals("BAD_ARGS", e.category());
            assertEquals("INVALID_REQUEST", e.subcategory());
            assertEquals(3, e.code());
            assertTrue(e.getMessage().contains("Schema violation"));
        }
    }

    @Test
    @Unrecorded("No request of a desktop terminal was answered with a request status: every recording goes straight "
            + "to its partial responses and its response")
    public void aRequestStatusThatIsNotAFailureIsIgnored() {
        events.add(Invented.event(Event.EventType.REQUEST_STATUS, Invented.message(Invented.seq("RequestTemplateAvailable").build())));
        delivers(Event.EventType.RESPONSE, 0);

        try (MessageStream stream = stream()) {
            assertEquals(SECURITIES.subList(0, 1), securities(stream));
        }
    }

    @Test
    public void aTimeoutIsAnError() {
        events.add(Recordings.event(Event.EventType.TIMEOUT, List.of()));

        try (MessageStream stream = stream()) {
            assertThrows(RequestTimeoutException.class, stream::next);
        }
    }

    @Test
    public void noEventAtAllIsATimeoutToo() {
        try (MessageStream stream = stream()) {
            assertThrows(RequestTimeoutException.class, stream::next);
        }
    }

    /**
     * Authorisation and token round trips end on their own event types rather than on RESPONSE.
     */
    @Test
    @Unrecorded("A desktop terminal authorises no identity and issues no token, so neither exchange can be recorded "
            + "from one")
    public void authorisationAndTokenEventsEndTheResponse() {
        events.add(Invented.event(Event.EventType.AUTHORIZATION_STATUS,
                Invented.message(Invented.seq("AuthorizationSuccess").build())));
        try (MessageStream stream = stream()) {
            assertEquals(List.of("AuthorizationSuccess"), names(stream));
        }

        events.clear();
        events.add(Invented.event(Event.EventType.TOKEN_STATUS,
                Invented.message(Invented.seq("TokenGenerationSuccess").build())));
        try (MessageStream stream = stream()) {
            assertEquals(List.of("TokenGenerationSuccess"), names(stream));
        }
    }

    /**
     * An error on the thread that takes the events off blpapi's queue, the JVM running out of memory, releases the
     * reader with it rather than leaving it to wait for an event that never comes.
     */
    @Test
    public void anErrorTakingTheEventsReleasesTheReader() throws InterruptedException {
        OutOfMemoryError error = new OutOfMemoryError("Java heap space");
        doAnswer(invocation -> {
            throw error;
        }).when(queue).nextEvent(anyLong());

        try (MessageStream stream = stream()) {
            BloombergException e = assertTimeoutPreemptively(Duration.ofSeconds(5),
                    () -> assertThrows(BloombergException.class, stream::next));
            assertSame(error, e.getCause().getCause());
        }
    }

    /**
     * Past the backlog limit the reader gets the failure, never the event that passed it. Whoever holds the drain's
     * lock while an event is held, as the reader does whenever it takes one, finds the response already failed.
     */
    @Test
    public void noReaderTakesAnEventHeldPastTheBacklogLimit() throws Exception {
        BlockingQueue<Event> arriving = new LinkedBlockingQueue<>();
        doAnswer(invocation -> arriving.take()).when(queue).nextEvent(anyLong());
        Event event = Recordings.event(Event.EventType.PARTIAL_RESPONSE, List.of(RECORDED.get(0)));
        int taken = 0;
        for (int attempt = 0; attempt < 2000; attempt++) {
            Drain drain = Drain.start(session, queue, correlationId, Duration.ofSeconds(10), 0, 1);
            ReentrantLock lock = field(drain, "lock");
            Queue<?> held = field(drain, "held");
            arriving.add(event);
            while (!drain.drained()) {
                if (!lock.tryLock()) continue;
                try {
                    if (!held.isEmpty() && field(drain, "failure") == null && drain.take() != null) taken++;
                } finally {
                    lock.unlock();
                }
            }
        }

        assertEquals(0, taken, "events taken past the backlog limit");
    }

    @SuppressWarnings({"unchecked", "TypeParameterUnusedInFormals"})
    private static <T> T field(Object target, String name) {
        try {
            java.lang.reflect.Field field = target.getClass().getDeclaredField(name);
            field.setAccessible(true);
            return (T) field.get(target);
        } catch (ReflectiveOperationException e) {
            throw new LinkageError(e.getMessage(), e);
        }
    }

    /**
     * How a response ended is logged once it has: which request, how many events and messages, how long it took and
     * the last event, since an early RESPONSE from Bloomberg looks like a complete one to the reader.
     */
    @Test
    public void theEndOfAResponseIsLogged() {
        delivers(Event.EventType.PARTIAL_RESPONSE, 0, 1);
        delivers(Event.EventType.RESPONSE, 2);

        MessageStream stream = stream();
        assertNull(stream.ending());
        securities(stream);

        String ending = stream.ending();
        assertTrue(ending != null && ending.startsWith("Request " + correlationId + " ended after 2 events and 3 messages in ")
                && ending.endsWith(" ms, the last a RESPONSE event: RESPONSE"), ending);
    }

    @Test
    public void aResponseClosedEarlySaysSo() {
        delivers(Event.EventType.PARTIAL_RESPONSE, 0);

        MessageStream stream = stream();
        stream.next();
        stream.close();

        String ending = stream.ending();
        assertTrue(ending != null && ending.endsWith("the last a PARTIAL_RESPONSE event: closed early: The stream was closed"), ending);
    }
}
