package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.Fields;
import com.bloomberglp.blpapi.CorrelationID;
import com.bloomberglp.blpapi.Event;
import com.bloomberglp.blpapi.EventQueue;
import com.bloomberglp.blpapi.Request;
import com.bloomberglp.blpapi.Session;
import com.bloomberglp.blpapi.test.TestUtil;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The request queue of the doubles is read as blpapi's own is. Where blpapi's queue can be watched without a
 * terminal, both are put through the same test; what needs an answer queued is checked on the terminal.
 */
@Tag("unit")
@Timeout(value = 30, unit = TimeUnit.SECONDS)
public class RecordedQueueTest {

    static Stream<Arguments> queues() {
        return Stream.of(
                Arguments.of("blpapi", (Supplier<EventQueue>) EventQueue::new),
                Arguments.of("double", (Supplier<EventQueue>) RecordedQueue::new));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("queues")
    public void nothingArrivingInTimeIsATimeoutEventWithNoMessage(String name, Supplier<EventQueue> queues)
            throws Exception {
        long from = System.nanoTime();
        Event event = queues.get().nextEvent(50);

        assertEquals(Event.EventType.TIMEOUT, event.eventType());
        assertFalse(event.iterator().hasNext());
        assertTrue(System.nanoTime() - from >= TimeUnit.MILLISECONDS.toNanos(50), "it waited");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("queues")
    public void anInterruptedReaderGetsAnInterruptedException(String name, Supplier<EventQueue> queues) {
        EventQueue queue = queues.get();

        Thread.currentThread().interrupt();
        assertThrows(InterruptedException.class, () -> queue.nextEvent(1_000));
        Thread.currentThread().interrupt();
        assertThrows(InterruptedException.class, queue::nextEvent);
        assertFalse(Thread.interrupted(), "the exception clears the flag");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("queues")
    public void tryingAnEmptyQueueAnswersNull(String name, Supplier<EventQueue> queues) {
        assertNull(queues.get().tryNextEvent());
    }

    @Test
    public void anInterruptedReaderGetsAnInterruptedExceptionWithEventsQueued() {
        RecordedQueue queue = new RecordedQueue();
        queue.add(List.of(TestUtil.createEvent(Event.EventType.RESPONSE)));

        Thread.currentThread().interrupt();
        assertThrows(InterruptedException.class, () -> queue.nextEvent(1_000));
        assertTrue(queue.tryNextEvent() != null, "the event is still there");
    }

    @Test
    public void aReaderWithNoTimeoutWaitsForTheNextEvent() throws Exception {
        RecordedQueue queue = new RecordedQueue();
        Event event = TestUtil.createEvent(Event.EventType.RESPONSE);
        Thread writer = new Thread(() -> queue.add(List.of(event)));

        writer.start();
        assertSame(event, queue.nextEvent());
    }

    @Test
    public void aFullQueueHoldsBackWhoeverQueuesUntilAnEventIsRead() throws Exception {
        RecordedQueue queue = new RecordedQueue(1);
        Event first = TestUtil.createEvent(Event.EventType.PARTIAL_RESPONSE);
        Event second = TestUtil.createEvent(Event.EventType.RESPONSE);
        Thread writer = new Thread(() -> queue.add(List.of(first, second)));

        writer.start();
        writer.join(200);
        assertTrue(writer.isAlive(), "the second event waits for room");
        assertSame(first, queue.nextEvent(1_000));
        writer.join(5_000);
        assertFalse(writer.isAlive());
        assertSame(second, queue.nextEvent(1_000));
    }

    @Test
    public void aPurgeDropsWhatIsQueuedAndWhatWaitsToBe() throws Exception {
        RecordedQueue queue = new RecordedQueue(1);
        Thread writer = new Thread(() -> queue.add(List.of(TestUtil.createEvent(Event.EventType.PARTIAL_RESPONSE),
                TestUtil.createEvent(Event.EventType.RESPONSE))));

        writer.start();
        writer.join(200);
        queue.purge();
        writer.join(5_000);

        assertFalse(writer.isAlive(), "whoever was queueing is released");
        assertNull(queue.tryNextEvent());
        Event later = TestUtil.createEvent(Event.EventType.RESPONSE);
        queue.add(List.of(later));
        assertSame(later, queue.tryNextEvent(), "the queue takes the next request's answer");
    }

    /**
     * blpapi's queue throws at an interrupted reader even when Bloomberg's answer is already queued on it.
     */
    @Test
    @Tag("requires-bloomberg")
    public void blpapisQueueThrowsAtAnInterruptedReaderWithAnAnswerQueued() throws Exception {
        Session session = DesktopTerminal.SHARED.session();
        session.openService(ServiceUri.REFERENCE_DATA.uri());
        Request request = session.getService(ServiceUri.REFERENCE_DATA.uri())
                .createRequest(RequestName.REFERENCE_DATA.toString());
        Requests.reference(request, List.of("IBM US Equity"), List.of(Fields.PX_LAST), Map.of());
        EventQueue queue = new EventQueue();
        session.sendRequest(request, queue, new CorrelationID());
        Thread.sleep(5_000);

        Thread.currentThread().interrupt();
        assertThrows(InterruptedException.class, () -> queue.nextEvent(1_000));
        assertEquals(Event.EventType.RESPONSE, queue.nextEvent(1_000).eventType(), "the answer was queued");
    }
}
