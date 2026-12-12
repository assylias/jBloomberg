package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.Authorisation;
import com.assylias.jbloomberg.api.BloombergException;
import com.assylias.jbloomberg.api.BloombergSession;
import com.assylias.jbloomberg.api.Connection;
import com.assylias.jbloomberg.api.ConnectionException;
import com.assylias.jbloomberg.api.Dated;
import com.assylias.jbloomberg.api.Field;
import com.assylias.jbloomberg.api.Fields;
import com.assylias.jbloomberg.api.History;
import com.assylias.jbloomberg.api.Identity;
import com.assylias.jbloomberg.api.Overriding;
import com.assylias.jbloomberg.api.RequestTimeoutException;
import com.assylias.jbloomberg.api.ResponseStream;
import com.assylias.jbloomberg.api.Tick;
import com.assylias.jbloomberg.api.TickType;
import com.assylias.jbloomberg.api.Ticks;
import com.bloomberglp.blpapi.CorrelationID;
import com.bloomberglp.blpapi.Datetime;
import com.bloomberglp.blpapi.Element;
import com.bloomberglp.blpapi.Event;
import com.bloomberglp.blpapi.Request;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a response does while nobody reads it, and how it ends: read to its end, closed by its reader or from another
 * thread, abandoned, cut short by its session, or failed. The responses are built in code because what matters is
 * how many parts they come in and when, which no recording chooses.
 */
@Tag("unit")
@Unrecorded("The number of parts a response comes in, and the moment each arrives, are what these tests choose; no "
        + "recording holds a response in hundreds of parts or one that stops half way")
class SessionStreamsTest {

    private static final String IBM = "IBM US Equity";
    private static final LocalDate DAY = LocalDate.of(2021, 1, 4);
    private static final History WEEK = History.between(DAY, DAY.plusDays(4));
    private static final Ticks HOUR = Ticks.between(Instant.parse("2021-01-04T14:00:00Z"),
            Instant.parse("2021-01-04T15:00:00Z"), TickType.TRADE);

    /**
     * What a request's queue holds before whoever delivers to it waits, in the double that delivers every answer of
     * the session from one thread.
     */
    private static final int QUEUE = 4;

    record Px(double pxLast) {}

    record TwoGroups(double pxLast, @Overriding("EQY_FUND_CRNCY=JPY") double pxOpen) {}

    record OneGroupSpeltTwice(@Overriding("eqy fund crncy=JPY") double pxLast, @Overriding("EQY_FUND_CRNCY=JPY") double pxOpen) {}

    record Nothing() {}

    private static Connection waitingAtMost(Duration requestTimeout) {
        return Connection.desktop().connectTimeout(Duration.ofSeconds(5)).requestTimeout(requestTimeout);
    }

    // ---- the responses ----------------------------------------------------------------------------------------------

    /**
     * One message of IBM's history: a price a day from the first day on.
     */
    private static Element history(double... prices) {
        Invented.Arr rows = Invented.arr("fieldData");
        for (int i = 0; i < prices.length; i++) {
            LocalDate day = DAY.plusDays(i);
            Datetime date = new Datetime();
            date.setYear(day.getYear());
            date.setMonth(day.getMonthValue());
            date.setDayOfMonth(day.getDayOfMonth());
            rows.add(Invented.seq("row").with(Invented.date("date", date)).with(Invented.number("PX_LAST", prices[i])));
        }
        return Invented.seq("HistoricalDataResponse").with(Invented.securityData(IBM).with(rows)).build();
    }

    /**
     * What an event of the history of IBM's last price over those dates is counted as against the backlog limit.
     */
    private static long eventSize(History options) {
        Request request = Schemas.service(ServiceUri.REFERENCE_DATA.uri())
                .createRequest(RequestName.HISTORICAL_DATA.toString());
        Requests.history(request, List.of(IBM), List.of(Field.of("PX_LAST", Double.class)), options, Map.of());
        return Drain.eventSize(request);
    }

    /**
     * A history in that many parts, one price each, numbered from 1; the last is the response that ends it.
     */
    private static List<Event> historyInParts(int parts) {
        List<Event> events = new ArrayList<>();
        for (int i = 1; i <= parts; i++) {
            events.add(Invented.event(i < parts ? Event.EventType.PARTIAL_RESPONSE : Event.EventType.RESPONSE,
                    Invented.message(history(i))));
        }
        return events;
    }

    /**
     * The first parts of a history whose end never comes.
     */
    private static List<Event> historyCutAfter(int parts) {
        List<Event> events = new ArrayList<>(historyInParts(parts + 1));
        events.removeLast();
        return events;
    }

    /**
     * A trade at that second of 14:00 on the first day, or a trade with no time when the second is null.
     */
    private static Element tick(@Nullable Integer second, double value) {
        Invented.Seq tick = Invented.seq("tickData");
        if (second != null) {
            Datetime time = new Datetime();
            time.setDate(DAY.getYear(), DAY.getMonthValue(), DAY.getDayOfMonth());
            time.setTime(14, 0, second, 0);
            tick.with(Invented.datetime("time", time));
        }
        return tick.with(Invented.enumeration("type", "TRADE"))
                .with(Invented.number("value", value))
                .with(Invented.integer("size", 1))
                .build();
    }

    private static Event ticks(Event.EventType type, Element... ticks) {
        Invented.Arr array = Invented.arr("tickData");
        for (Element tick : ticks) array.add(tick);
        return Invented.event(type, Invented.message(Invented.seq("IntradayTickResponse")
                .with(Invented.seq("tickData").with(array)).build()));
    }

    // ---- an unread response ------------------------------------------------------------------------------------------

    /**
     * A response nobody reads does not hold back the session's other answers, though the double, as blpapi does,
     * delivers every answer of the session from one thread that waits on a full queue.
     */
    @Test
    void anUnreadStreamDoesNotHoldBackTheSessionsOtherAnswers() {
        FakeTerminal fake = new FakeTerminal().queuesHold(QUEUE)
                .answersInvented(RequestName.HISTORICAL_DATA, historyInParts(QUEUE * 5));
        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
            BloombergSession session = fake.connect(waitingAtMost(Duration.ofSeconds(2)));
            try {
                ResponseStream<Dated<Px>> unread = session.historyStream(List.of(IBM), Px.class, WEEK);
                assertTrue(unread.iterator().hasNext());

                assertEquals(Double.class, session.get(IBM, Fields.PX_LAST).getClass());
            } finally {
                session.close();
            }
        });
    }

    @Test
    void aSessionWithAnUnreadStreamCloses() {
        FakeTerminal fake = new FakeTerminal().queuesHold(QUEUE)
                .answersInvented(RequestName.HISTORICAL_DATA, historyInParts(QUEUE * 5));
        BloombergSession session = fake.connect(waitingAtMost(Duration.ofSeconds(2)));
        ResponseStream<Dated<Px>> unread = session.historyStream(List.of(IBM), Px.class, WEEK);
        assertTrue(unread.iterator().hasNext());
        awaitUntil(() -> fake.answered().size() == QUEUE * 5, "the answer is queued");

        assertTimeoutPreemptively(Duration.ofSeconds(10), session::close);
    }

    /**
     * Bloomberg's silence is what the request timeout counts, not the reader's: a reader that pauses for longer than
     * the timeout while the answer keeps arriving gets the whole answer.
     */
    @Test
    void aReaderPausingLongerThanTheTimeoutGetsTheWholeAnswer() throws Exception {
        FakeTerminal fake = new FakeTerminal().answersInvented(RequestName.HISTORICAL_DATA, historyInParts(5));
        try (BloombergSession session = fake.connect(waitingAtMost(Duration.ofMillis(200)));
             ResponseStream<Dated<Px>> stream = session.historyStream(List.of(IBM), Px.class, WEEK)) {
            Iterator<Dated<Px>> rows = stream.iterator();
            assertEquals(1.0, rows.next().value().pxLast());
            Thread.sleep(600);
            List<Double> rest = new ArrayList<>();
            rows.forEachRemaining(row -> rest.add(row.value().pxLast()));

            assertEquals(List.of(2.0, 3.0, 4.0, 5.0), rest);
        }
    }

    /**
     * When Bloomberg goes silent, the reader gets what arrived before the silence, then the timeout, and the request
     * is cancelled.
     */
    @Test
    void whenBloombergGoesSilentTheReaderGetsTheBacklogThenTheTimeout() throws Exception {
        FakeTerminal fake = new FakeTerminal().answersInvented(RequestName.HISTORICAL_DATA, historyCutAfter(3));
        try (BloombergSession session = fake.connect(waitingAtMost(Duration.ofMillis(200)));
             ResponseStream<Dated<Px>> stream = session.historyStream(List.of(IBM), Px.class, WEEK)) {
            Thread.sleep(600);
            Iterator<Dated<Px>> rows = stream.iterator();
            List<Double> read = new ArrayList<>();
            RequestTimeoutException e = assertThrows(RequestTimeoutException.class, () -> {
                while (rows.hasNext()) read.add(rows.next().value().pxLast());
            });

            assertEquals(List.of(1.0, 2.0, 3.0), read);
            assertTrue(e.getMessage().contains("PT0.2S"), e.getMessage());
            assertEquals(fake.sends().getFirst().correlationId(), fake.cancelled().getFirst());
        }
    }

    /**
     * A stream its caller lets go of without closing it, as {@code stream().findFirst()} does, is cancelled once it is
     * collected.
     */
    @Test
    void anAbandonedStreamIsCancelledOnceCollected() {
        FakeTerminal fake = new FakeTerminal().answersInvented(RequestName.HISTORICAL_DATA, historyCutAfter(3));
        try (BloombergSession session = fake.connect(waitingAtMost(Duration.ofMinutes(5)))) {
            assertEquals(1.0, session.historyStream(List.of(IBM), Px.class, WEEK).stream().findFirst()
                    .orElseThrow().value().pxLast());
            CorrelationID sent = fake.sends().getFirst().correlationId();

            awaitUntil(() -> {
                System.gc();
                return fake.cancelled().contains(sent);
            }, "the abandoned request is cancelled");
        }
    }

    // ---- closing ------------------------------------------------------------------------------------------------------

    /**
     * Closing the session releases a reader waiting for Bloomberg at once, with the exception of a closed session,
     * and tells Bloomberg to stop.
     */
    @Test
    void closingTheSessionReleasesItsReaderAtOnce() throws Exception {
        FakeTerminal fake = new FakeTerminal().answersAfter(Duration.ofMinutes(1));
        BloombergSession session = fake.connect(waitingAtMost(Duration.ofSeconds(30)));
        CompletableFuture<Throwable> reader = failureOf(() -> session.get(IBM, Fields.PX_LAST));
        awaitUntil(() -> !fake.sends().isEmpty(), "the request is sent");

        session.close();

        Throwable failure = reader.get(2, TimeUnit.SECONDS);
        assertInstanceOf(IllegalStateException.class, failure);
        assertEquals("This session is closed", failure.getMessage());
        assertEquals(List.of(fake.sends().getFirst().correlationId()), fake.cancelled());
    }

    /**
     * Closing an identity's view releases its reader, and cancels its request, while the session goes on.
     */
    @Test
    void closingAViewReleasesItsReaderAndCancelsItsRequest() throws Exception {
        FakeTerminal fake = new FakeTerminal().authorisesWith(Invented.seq("AuthorizationSuccess").build());
        try (BloombergSession session = fake.connect(waitingAtMost(Duration.ofSeconds(30)))) {
            Identity identity = session.authorise(Authorisation.user());
            fake.answersAfter(Duration.ofMinutes(1));
            BloombergSession view = session.as(identity);
            CompletableFuture<Throwable> reader = failureOf(() -> view.get(IBM, Fields.PX_LAST));
            awaitUntil(() -> !fake.sends().isEmpty(), "the request is sent");

            view.close();

            assertInstanceOf(IllegalStateException.class, reader.get(2, TimeUnit.SECONDS));
            assertEquals(List.of(fake.sends().getFirst().correlationId()), fake.cancelled());
        }
    }

    /**
     * A request in flight when Bloomberg ends the session fails as a call on a session Bloomberg ended does, at once.
     */
    @Test
    void aRequestInFlightWhenBloombergEndsTheSessionFailsWithTheSessionsEnd() throws Exception {
        FakeTerminal fake = new FakeTerminal().answersAfter(Duration.ofMinutes(1));
        try (BloombergSession session = fake.connect(waitingAtMost(Duration.ofSeconds(30)))) {
            CompletableFuture<Throwable> reader = failureOf(() -> session.get(IBM, Fields.PX_LAST));
            awaitUntil(() -> !fake.sends().isEmpty(), "the request is sent");

            fake.terminate();

            Throwable failure = reader.get(2, TimeUnit.SECONDS);
            assertInstanceOf(ConnectionException.class, failure);
            assertEquals("Bloomberg ended the session, and gave no reason", failure.getMessage());
        }
    }

    /**
     * A stream closed from another thread, a watchdog's, releases its reader at once.
     */
    @Test
    void closingAStreamFromAnotherThreadReleasesItsReader() throws Exception {
        FakeTerminal fake = new FakeTerminal().answersAfter(Duration.ofMinutes(1))
                .answersInvented(RequestName.HISTORICAL_DATA, historyInParts(1));
        try (BloombergSession session = fake.connect(waitingAtMost(Duration.ofSeconds(30)))) {
            ResponseStream<Dated<Px>> stream = session.historyStream(List.of(IBM), Px.class, WEEK);
            CompletableFuture<Throwable> reader = failureOf(() -> {
                boolean unusedHasNext = stream.iterator().hasNext();
            });
            awaitUntil(() -> !fake.sends().isEmpty(), "the request is sent");
            Thread.sleep(100);

            stream.close();

            Throwable failure = reader.get(2, TimeUnit.SECONDS);
            assertInstanceOf(IllegalStateException.class, failure);
            assertEquals("The stream was closed", failure.getMessage());
            assertEquals(List.of(fake.sends().getFirst().correlationId()), fake.cancelled());
        }
    }

    /**
     * Closing a stream before its end tells Bloomberg to stop.
     */
    @Test
    void closingAStreamEarlyCancelsItsRequest() {
        FakeTerminal fake = new FakeTerminal().answersInvented(RequestName.HISTORICAL_DATA, historyCutAfter(3));
        try (BloombergSession session = fake.connect(waitingAtMost(Duration.ofSeconds(30)))) {
            try (ResponseStream<Dated<Px>> stream = session.historyStream(List.of(IBM), Px.class, WEEK)) {
                stream.iterator().next();
            }

            assertEquals(List.of(fake.sends().getFirst().correlationId()), fake.cancelled());
        }
    }

    /**
     * An interrupt releases the reader, cancels the request and keeps the thread's flag.
     */
    @Test
    void anInterruptedReaderCancelsItsRequestAndKeepsItsFlag() throws Exception {
        FakeTerminal fake = new FakeTerminal().answersAfter(Duration.ofMinutes(1));
        try (BloombergSession session = fake.connect(waitingAtMost(Duration.ofSeconds(30)))) {
            AtomicReference<Boolean> flag = new AtomicReference<>();
            CompletableFuture<Throwable> failure = new CompletableFuture<>();
            Thread reader = Thread.ofPlatform().start(() -> {
                try {
                    session.get(IBM, Fields.PX_LAST);
                    failure.complete(new AssertionError("answered"));
                } catch (Throwable t) {
                    flag.set(Thread.currentThread().isInterrupted());
                    failure.complete(t);
                }
            });
            awaitUntil(() -> !fake.sends().isEmpty(), "the request is sent");

            reader.interrupt();

            assertInstanceOf(BloombergException.class, failure.get(2, TimeUnit.SECONDS));
            assertTrue(flag.get());
            assertEquals(List.of(fake.sends().getFirst().correlationId()), fake.cancelled());
        }
    }

    /**
     * A thread already interrupted sends nothing, not even the opening of the request's service: its request would be
     * cancelled at its first read anyway. It throws as an interrupt during the call does.
     */
    @Test
    void aRequestOnAnInterruptedThreadIsNotSent() {
        FakeTerminal fake = new FakeTerminal();
        try (BloombergSession session = fake.connect()) {
            List<String> opened = List.copyOf(fake.openedServices());
            Thread.currentThread().interrupt();
            try {
                BloombergException e = assertThrows(BloombergException.class, () -> session.get(IBM, Fields.PX_LAST));
                assertInstanceOf(InterruptedException.class, e.getCause());
                assertTrue(Thread.currentThread().isInterrupted(), "the flag is kept");
            } finally {
                Thread.interrupted();
            }

            assertEquals(List.of(), fake.sent());
            assertEquals(opened, fake.openedServices());
        }
    }

    /**
     * The same for an authorisation, through blpapi's options or as a Server API request.
     */
    @Test
    void anAuthorisationOnAnInterruptedThreadIsNotSent() {
        FakeTerminal fake = new FakeTerminal().authorisesWith(Invented.seq("AuthorizationSuccess").build());
        try (BloombergSession session = fake.connect()) {
            List<String> opened = List.copyOf(fake.openedServices());
            Thread.currentThread().interrupt();
            try {
                for (Authorisation authorisation
                        : List.of(Authorisation.user(), Authorisation.serverApi(1234, "10.0.0.1"))) {
                    BloombergException e = assertThrows(BloombergException.class,
                            () -> session.authorise(authorisation));
                    assertInstanceOf(InterruptedException.class, e.getCause());
                    assertTrue(Thread.currentThread().isInterrupted(), "the flag is kept");
                }
            } finally {
                Thread.interrupted();
            }

            assertEquals(List.of(), fake.authorisations());
            assertEquals(opened, fake.openedServices());
        }
    }

    /**
     * A reader released by a close on another thread gets an exception made on its own thread, whose trace shows where
     * it was reading; what the close gave it is the cause.
     */
    @Test
    void aReaderReleasedFromAnotherThreadGetsATraceOfItsOwn() throws Exception {
        FakeTerminal fake = new FakeTerminal().answersAfter(Duration.ofMinutes(1))
                .answersInvented(RequestName.HISTORICAL_DATA, historyInParts(1));
        BloombergSession session = fake.connect(waitingAtMost(Duration.ofSeconds(30)));
        ResponseStream<Dated<Px>> stream = session.historyStream(List.of(IBM), Px.class, WEEK);
        Thread.ofVirtual().start(session::close).join();

        IllegalStateException e = assertThrows(IllegalStateException.class, () -> stream.iterator().hasNext());

        assertEquals("This session is closed", e.getMessage());
        assertInstanceOf(IllegalStateException.class, e.getCause());
        assertTrue(Arrays.stream(e.getStackTrace())
                        .anyMatch(frame -> frame.getMethodName().equals(
                                "aReaderReleasedFromAnotherThreadGetsATraceOfItsOwn")),
                "not the reader's trace: " + Arrays.toString(e.getStackTrace()));
    }

    /**
     * Closing the session stops a reader in the middle of what Bloomberg sent as closing the stream does: its next read
     * gets the session's end, not the rest of the message, nor the other messages of the event.
     */
    @Test
    void closingTheSessionStopsAReaderInTheMiddleOfAMessage() {
        FakeTerminal fake = new FakeTerminal().answersInvented(RequestName.HISTORICAL_DATA, List.of(Invented.event(
                Event.EventType.PARTIAL_RESPONSE, Invented.message(history(1, 2)), Invented.message(history(3)))));
        BloombergSession session = fake.connect(waitingAtMost(Duration.ofSeconds(30)));
        ResponseStream<Dated<Px>> stream = session.historyStream(List.of(IBM), Px.class, WEEK);
        Iterator<Dated<Px>> rows = stream.iterator();
        assertEquals(1.0, rows.next().value().pxLast());

        session.close();

        IllegalStateException e = assertThrows(IllegalStateException.class, rows::hasNext);
        assertEquals("This session is closed", e.getMessage());
    }

    // ---- the backlog limit ------------------------------------------------------------------------------------------

    /**
     * A request whose events the library cannot estimate the size of is counted at the default size and read as any
     * other. blpapi takes a time at an offset of 25 hours, which no {@code java.time} offset is.
     */
    @Test
    void aRequestWhoseEventSizeCannotBeEstimatedIsReadAsAnyOther() {
        FakeTerminal fake = new FakeTerminal().answersInvented(RequestName.INTRADAY_BAR,
                Invented.seq("IntradayBarResponse").with(Invented.seq("barData")
                        .with(Invented.arr("barTickData"))).build());
        try (BloombergSession session = fake.connect(waitingAtMost(Duration.ofSeconds(30)));
             ResponseStream<Map<String, @Nullable Object>> stream = session.request("//blp/refdata",
                     "IntradayBarRequest", Map.of("security", IBM, "eventType", "TRADE", "interval", 1,
                             "startDateTime", "2021-01-04T14:00:00+25:00",
                             "endDateTime", "2021-01-04T15:00:00+25:00"))) {

            assertEquals(1, stream.toList().size());
            assertEquals(List.of(), fake.cancelled());
        }
    }

    /**
     * A response that holds more unread than the connection's limit is cancelled, and its reader told why, with a
     * warning logged on the way.
     */
    @Test
    void aBacklogPastTheLimitFailsTheStreamAfterAWarning() {
        long limit = 10 * eventSize(WEEK);
        FakeTerminal fake = new FakeTerminal().answersInvented(RequestName.HISTORICAL_DATA, historyInParts(20));
        PrintStream out = System.out;
        ByteArrayOutputStream log = new ByteArrayOutputStream();
        System.setOut(new PrintStream(log, true, StandardCharsets.UTF_8));
        try (BloombergSession session = fake.connect(waitingAtMost(Duration.ofSeconds(30)).backlogLimit(limit));
             ResponseStream<Dated<Px>> stream = session.historyStream(List.of(IBM), Px.class, WEEK)) {
            CorrelationID sent = fake.sends().getFirst().correlationId();
            awaitUntil(() -> fake.cancelled().contains(sent), "the request is cancelled");

            BloombergException e = assertThrows(BloombergException.class, () -> stream.iterator().hasNext());

            assertTrue(e.getMessage().contains("passed the limit of " + limit + " bytes, set by Connection.backlogLimit"),
                    e.getMessage());
        } finally {
            System.setOut(out);
        }
        String logged = log.toString(StandardCharsets.UTF_8);
        assertTrue(logged.contains("WARN") && logged.contains("80% of the limit of " + limit + " bytes"), logged);
    }

    /**
     * A history of 3,000 securities, one part each, read slowly, is held whole under the default limit of a JVM of
     * the test's size.
     */
    @Test
    void aLongHistoryReadSlowlyIsNotFailedUnderTheDefaultLimit() throws Exception {
        int securities = 3000;
        Connection connection = waitingAtMost(Duration.ofSeconds(30));
        assertTrue(securities * eventSize(WEEK) < connection.backlogLimit(),
                "the default limit of this JVM, " + connection.backlogLimit() + " bytes, is too small for the test");
        FakeTerminal fake = new FakeTerminal().answersInvented(RequestName.HISTORICAL_DATA, historyInParts(securities));
        try (BloombergSession session = fake.connect(connection);
             ResponseStream<Dated<Px>> stream = session.historyStream(List.of(IBM), Px.class, WEEK)) {
            Iterator<Dated<Px>> rows = stream.iterator();
            rows.next();
            Thread.sleep(1000);
            int read = 1;
            while (rows.hasNext()) {
                rows.next();
                read++;
            }

            assertEquals(securities, read);
            assertEquals(List.of(), fake.cancelled());
        }
    }

    /**
     * blpapi refuses to cancel a request while its session is stopping; the stream still ends, and its reader is still
     * released.
     */
    @Test
    void aCancelBlpapiRefusesStillEndsTheStream() throws Exception {
        FakeTerminal fake = new FakeTerminal().answersAfter(Duration.ofMinutes(1))
                .answersInvented(RequestName.HISTORICAL_DATA, historyInParts(1))
                .throwsOnce(FakeTerminal.Call.CANCEL, new IllegalStateException("Session Not Started"));
        try (BloombergSession session = fake.connect(waitingAtMost(Duration.ofSeconds(30)))) {
            ResponseStream<Dated<Px>> stream = session.historyStream(List.of(IBM), Px.class, WEEK);
            CompletableFuture<Throwable> reader = failureOf(() -> {
                boolean unusedHasNext = stream.iterator().hasNext();
            });
            Thread.sleep(100);

            stream.close();

            assertInstanceOf(IllegalStateException.class, reader.get(2, TimeUnit.SECONDS));
            assertEquals(List.of(), fake.cancelled());
        }
    }

    // ---- failures -------------------------------------------------------------------------------------------------

    /**
     * A tick that cannot be read fails the stream: the request is cancelled, and a reader that catches the exception
     * and reads on is told again rather than seeing the end of a shorter series.
     */
    @Test
    void aTickThatCannotBeReadFailsTheStreamForGood() {
        FakeTerminal fake = new FakeTerminal().answersInvented(RequestName.INTRADAY_TICK, List.of(
                ticks(Event.EventType.PARTIAL_RESPONSE, tick(0, 1), tick(null, 2),
                        tick(2, 3))));
        try (BloombergSession session = fake.connect(waitingAtMost(Duration.ofSeconds(30)));
             ResponseStream<Tick> stream = session.ticks(IBM, HOUR)) {
            Iterator<Tick> ticks = stream.iterator();
            assertEquals(1.0, ticks.next().value());

            RuntimeException first = assertThrows(RuntimeException.class, ticks::next);

            assertEquals(List.of(fake.sends().getFirst().correlationId()), fake.cancelled());
            assertEquals(first, assertThrows(RuntimeException.class, ticks::hasNext));
        }
    }

    // ---- history streams ------------------------------------------------------------------------------------------

    /**
     * A history stream sends its request when it is made, as the other streams do.
     */
    @Test
    void aHistoryStreamIsSentWhenItIsMade() {
        FakeTerminal fake = new FakeTerminal().answersInvented(RequestName.HISTORICAL_DATA, historyInParts(1));
        try (BloombergSession session = fake.connect()) {
            ResponseStream<Dated<Px>> stream = session.historyStream(List.of(IBM), Px.class, WEEK);

            assertEquals(1, fake.sent().size());
            stream.close();
        }
    }

    /**
     * A record whose fields need several requests, one per set of overrides, cannot be streamed row by row: the
     * answers would have to be joined first.
     */
    @Test
    void aHistoryStreamRefusesARecordThatNeedsSeveralRequests() {
        FakeTerminal fake = new FakeTerminal();
        try (BloombergSession session = fake.connect()) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> session.historyStream(List.of(IBM), TwoGroups.class, WEEK));

            assertTrue(e.getMessage().contains("2 requests"), e.getMessage());
            assertEquals(List.of(), fake.sent());
        }
    }

    /**
     * Two spellings of one override key with one value are one set of overrides, so one request, which a stream can
     * send.
     */
    @Test
    void aHistoryStreamTakesARecordWhoseOverridesDifferOnlyInSpelling() {
        FakeTerminal fake = new FakeTerminal().answersInvented(RequestName.HISTORICAL_DATA, historyInParts(1));
        try (BloombergSession session = fake.connect()) {
            session.historyStream(List.of(IBM), OneGroupSpeltTwice.class, WEEK).close();

            assertEquals(1, fake.sent().size());
        }
    }

    @Test
    void aHistoryStreamRefusesARecordWithNoComponent() {
        FakeTerminal fake = new FakeTerminal();
        try (BloombergSession session = fake.connect()) {
            assertThrows(IllegalArgumentException.class, () -> session.historyStream(List.of(IBM), Nothing.class, WEEK));
            assertEquals(List.of(), fake.sent());
        }
    }

    // ---- helpers --------------------------------------------------------------------------------------------------

    /**
     * Runs a call on a thread of its own, and what it threw, or an error if it returned.
     */
    private static CompletableFuture<Throwable> failureOf(Runnable call) {
        CompletableFuture<Throwable> failure = new CompletableFuture<>();
        Thread.ofPlatform().daemon().start(() -> {
            try {
                call.run();
                failure.complete(new AssertionError("the call returned"));
            } catch (Throwable t) {
                failure.complete(t);
            }
        });
        return failure;
    }

    private static void awaitUntil(BooleanSupplier condition, String what) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) throw new AssertionError("Not seen within 10 s: " + what);
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        }
    }
}
