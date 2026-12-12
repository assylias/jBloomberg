package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.Bloomberg;
import com.assylias.jbloomberg.api.BloombergSession;
import com.assylias.jbloomberg.api.Connection;
import com.assylias.jbloomberg.api.Field;
import com.assylias.jbloomberg.api.ResponseStream;
import com.assylias.jbloomberg.api.Tick;
import com.assylias.jbloomberg.api.TickType;
import com.assylias.jbloomberg.api.Ticks;
import com.bloomberglp.blpapi.CorrelationID;
import com.bloomberglp.blpapi.Event;
import com.bloomberglp.blpapi.EventQueue;
import com.bloomberglp.blpapi.Message;
import com.bloomberglp.blpapi.Request;
import com.bloomberglp.blpapi.Service;
import com.bloomberglp.blpapi.Session;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.time.Duration;
import java.time.Instant;
import java.util.Iterator;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Measures what one large tick response costs in memory when it is read quickly and when it is read slowly, and checks
 * that a tick stream whose reader pauses holds back no other request of its session: the memory promises of
 * {@link com.assylias.jbloomberg.api.ResponseStream} and {@link com.assylias.jbloomberg.api.Ticks}.
 * <p>
 * The request is the one the outage recording of 2026-09-07 sent: six hours of {@code EUR Curncy} trades, as a single
 * {@code IntradayTickRequest} on an event queue of its own. Bloomberg caps each {@code PARTIAL_RESPONSE} message of an
 * {@code IntradayTickRequest} at 5,000 ticks (~5 MB decoded), so in a {@code -Xmx512m} JVM the 2026-09-03 08:00–14:00
 * UTC window (387,266 ticks) arrives in 79 events (78 {@code PARTIAL_RESPONSE}s of 5,000 ticks + 1 {@code RESPONSE})
 * with a 33 MB peak heap; and multi-day windows scale linearly in event count at constant ~30 MB peak heap (6 hours:
 * 361,117 ticks in 74 events, peak heap 29.6 MB; 1 day: 1,356,560 ticks in 278 events, peak heap 30.1 MB; 5 days:
 * 6,692,941 ticks in 1,370 events, peak heap 30.6 MB).
 * <p>
 * It is read twice, once as fast as the ticks can be parsed and once an event every
 * {@value #MILLISECONDS_BETWEEN_PULLS} milliseconds, and each run reports the events, the partial responses, the
 * ticks, the time taken and the highest the heap was seen at.
 * <p>
 * Ticks are parsed and dropped rather than kept, so what the heap holds is the response and not the measurement. Each
 * run must read the whole response, and the fast one must stay under {@value #FAST_READER_HEAP_MB} MB above the heap it
 * started from; the numbers are printed too.
 * <p>
 * Both runs stop themselves when the heap passes {@value #HEAP_LIMIT} of its maximum and a full collection does not
 * bring it back under, so the JVM survives to print the numbers instead of dying of
 * {@code OutOfMemoryError: Java heap space}. A run that stops that way says so, and fails. How much was left unread
 * cannot be said: blpapi's {@link EventQueue} gives no count of what it holds.
 * <p>
 * It is tagged {@code requires-bloomberg} and {@code intraday}, and needs a terminal that is running and logged in.
 * Run it with
 * <pre>{@code ./gradlew test -Pgroups=requires-bloomberg,intraday --tests "*TickResponseMemoryTest*" -i}</pre>
 */
@Tag("requires-bloomberg")
@Tag("intraday")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class TickResponseMemoryTest {

    private static final String SECURITY = "EUR Curncy";
    private static final Instant FROM = Instant.parse("2026-09-03T08:00:00Z");
    private static final Instant TO = Instant.parse("2026-09-03T14:00:00Z");

    /**
     * The slow reader's rate, and how often the heap is looked at while it waits.
     */
    private static final long MILLISECONDS_BETWEEN_PULLS = 100;
    private static final long MILLISECONDS_BETWEEN_HEAP_CHECKS = 10;

    /**
     * The share of the maximum heap at which a run gives up and cancels the request.
     */
    private static final double HEAP_LIMIT = 0.8;

    /**
     * How far above its starting heap a reader that keeps up may go: one message decoded at a time, about 30 MB seen.
     */
    private static final long FAST_READER_HEAP_MB = 64;

    /**
     * How long Bloomberg is given to send the next event before the run is called off.
     */
    private static final long EVENT_LIMIT_MILLIS = 120_000;

    private static final MemoryMXBean MEMORY = ManagementFactory.getMemoryMXBean();
    private static final long MAXIMUM_HEAP = maximumHeap();

    private long peakHeap;

    @Test
    @Order(1)
    void readAsFastAsTheTicksCanBeParsed() throws Exception {
        Run run = read(Duration.ZERO);
        report("read as fast as the ticks can be parsed", run);
        assertTrue(run.peakHeap() - run.heapBefore() < FAST_READER_HEAP_MB << 20, "a reader that keeps up went "
                + megabytes(run.peakHeap() - run.heapBefore()) + " above its starting heap");
    }

    @Test
    @Order(2)
    void readAnEventEveryHundredMilliseconds() throws Exception {
        report("read an event every " + MILLISECONDS_BETWEEN_PULLS + " ms",
                read(Duration.ofMillis(MILLISECONDS_BETWEEN_PULLS)));
    }

    /**
     * A tick stream whose reader pauses for half a minute holds back no other request of its session, and is read to
     * its end afterwards.
     */
    @Test
    @Order(3)
    void aSecondRequestIsAnsweredWhileATickReaderPauses() throws Exception {
        try (BloombergSession session = Bloomberg.connect(Connection.desktop().requestTimeout(Duration.ofSeconds(20)));
             ResponseStream<Tick> ticks = session.ticks(SECURITY, Ticks.between(FROM, TO, TickType.TRADE))) {
            Iterator<Tick> stream = ticks.iterator();
            stream.next();
            Thread.sleep(30_000);

            double price = assertTimeoutPreemptively(Duration.ofSeconds(10),
                    () -> session.get("IBM US Equity", Field.of("PX_LAST", Double.class)));
            long read = 1;
            while (stream.hasNext()) {
                stream.next();
                read++;
            }

            System.out.println("a second request answered " + price + " while a tick reader paused; " + read
                    + " ticks read in all");
            assertTrue(price > 0);
            assertTrue(read > 5000, "only " + read + " ticks");
        }
    }

    /**
     * Sends the request and reads its queue, waiting {@code between} after each event.
     */
    private Run read(Duration between) throws Exception {
        Session session = DesktopTerminal.SHARED.session();
        Service service = DesktopTerminal.SHARED.service(ServiceUri.REFERENCE_DATA.uri());
        Request request = service.createRequest(RequestName.INTRADAY_TICK.toString());
        Requests.ticks(request, SECURITY, Ticks.between(FROM, TO, TickType.TRADE));
        Parsers.Ticks parser = new Parsers.Ticks(SECURITY);
        EventQueue queue = new EventQueue();
        CorrelationID id = new CorrelationID();

        long before = settledHeap();
        peakHeap = before;
        long events = 0;
        long partials = 0;
        long ticks = 0;
        boolean complete = false;
        boolean stopped = false;
        Instant start = Instant.now();
        session.sendRequest(request, queue, id);
        try {
            while (true) {
                Event event = queue.nextEvent(EVENT_LIMIT_MILLIS);
                if (event == null || event.eventType() == Event.EventType.TIMEOUT) {
                    throw new AssertionError("Bloomberg sent nothing for " + EVENT_LIMIT_MILLIS + " ms");
                }
                events++;
                if (event.eventType() == Event.EventType.PARTIAL_RESPONSE) partials++;
                for (Message message : event) {
                    var stream = parser.stream(message.asElement());
                    while (stream.hasNext()) {
                        stream.next();
                        ticks++;
                    }
                }
                usedHeap();
                if (event.eventType() == Event.EventType.RESPONSE) {
                    complete = true;
                    break;
                }
                if (overTheLimit() || pause(between)) {
                    stopped = true;
                    break;
                }
            }
        } finally {
            session.cancel(id);
            queue.purge();
        }
        Duration elapsed = Duration.between(start, Instant.now());
        return new Run(events, partials, ticks, elapsed, before, peakHeap, complete, stopped);
    }

    /**
     * Waits, looking at the heap as it goes.
     *
     * @return true if the heap passed its limit and the run must stop
     */
    private boolean pause(Duration duration) throws InterruptedException {
        long deadline = System.nanoTime() + duration.toNanos();
        while (true) {
            long left = deadline - System.nanoTime();
            if (left <= 0) return false;
            Thread.sleep(Math.max(1, Math.min(MILLISECONDS_BETWEEN_HEAP_CHECKS, left / 1_000_000)));
            if (overTheLimit()) return true;
        }
    }

    /**
     * A heap over its limit is only believed once a full collection has failed to bring it back under, since most of
     * what a reader that keeps up allocates is rubbish rather than response.
     */
    private boolean overTheLimit() {
        if (usedHeap() < HEAP_LIMIT * MAXIMUM_HEAP) return false;
        System.gc();
        return usedHeap() >= HEAP_LIMIT * MAXIMUM_HEAP;
    }

    private long usedHeap() {
        long used = MEMORY.getHeapMemoryUsage().getUsed();
        peakHeap = Math.max(peakHeap, used);
        return used;
    }

    private static long settledHeap() {
        System.gc();
        return MEMORY.getHeapMemoryUsage().getUsed();
    }

    private static long maximumHeap() {
        long max = MEMORY.getHeapMemoryUsage().getMax();
        return max > 0 ? max : Runtime.getRuntime().maxMemory();
    }

    private record Run(long events, long partials, long ticks, Duration elapsed, long heapBefore, long peakHeap,
                       boolean complete, boolean stopped) {}

    private void report(String what, Run run) {
        System.out.println("one IntradayTickRequest, " + SECURITY + " TRADE, " + FROM + " to " + TO + ", " + what);
        System.out.println("  events              : " + run.events());
        System.out.println("  partial responses   : " + run.partials());
        System.out.println("  ticks               : " + run.ticks());
        System.out.println("  elapsed             : " + run.elapsed());
        System.out.println("  heap before         : " + megabytes(run.heapBefore()));
        System.out.println("  peak heap           : " + megabytes(run.peakHeap()));
        System.out.println("  maximum heap        : " + megabytes(MAXIMUM_HEAP));
        System.out.println("  ended               : " + (run.complete() ? "on Bloomberg's last event"
                : run.stopped() ? "cancelled with the heap over " + (int) (HEAP_LIMIT * 100)
                        + " per cent of its maximum, with an unknown number of events still unread"
                : "before the response was over"));
        assertTrue(run.ticks() > 0, "Bloomberg answered with no ticks: is the window still within the archive?");
        assertTrue(run.complete(), "the response was not read to its end");
    }

    private static String megabytes(long bytes) {
        return Math.round(bytes / 1024d / 1024d) + " MB";
    }
}
