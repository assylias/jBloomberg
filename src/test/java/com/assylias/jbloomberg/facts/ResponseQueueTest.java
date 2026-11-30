package com.assylias.jbloomberg.facts;

import com.bloomberglp.blpapi.CorrelationID;
import com.bloomberglp.blpapi.Event;
import com.bloomberglp.blpapi.EventQueue;
import com.bloomberglp.blpapi.Message;
import com.bloomberglp.blpapi.Request;
import com.bloomberglp.blpapi.Session;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * How blpapi hands over the answer of a request sent with an event queue of its own, seen through blpapi alone
 * (Desktop API, blpapi 3.26.10.1, first observed in November 2026).
 * <p>
 * Run with {@code ./gradlew test -Pgroups=requires-bloomberg --tests "*ResponseQueueTest"}.
 */
@Tag("requires-bloomberg")
@SuppressWarnings("deprecation")
class ResponseQueueTest {

    private static final String IBM = "IBM US Equity";

    /**
     * A historical data request is answered with one event per security, so asking for the same security 600 times
     * gives a response of 600 events, more than the queue of a request holds.
     */
    private static final int MORE_EVENTS_THAN_A_QUEUE_HOLDS = 600;

    /**
     * A request's queue that nobody reads holds back every other answer of the session once it is full: a one-security
     * reference request sent on a queue of its own gets no answer while the full queue is left alone, and gets it as
     * soon as that queue is purged. First observed in November 2026 with an intraday tick request, where an unrelated
     * request timed out after 20 s and stopping the session did not return.
     */
    @Test
    @Timeout(value = 3, unit = TimeUnit.MINUTES)
    void aFullUnreadQueueHoldsBackEveryOtherAnswerOfTheSession() throws Exception {
        Session session = Blpapi.desktop(null, Blpapi.REFDATA);
        EventQueue unread = new EventQueue();
        CorrelationID unreadId = new CorrelationID();
        try {
            session.sendRequest(history(session, MORE_EVENTS_THAN_A_QUEUE_HOLDS), unread, unreadId);
            Thread.sleep(5000);

            EventQueue other = new EventQueue();
            session.sendRequest(reference(session, List.of(IBM), List.of("PX_LAST")), other, new CorrelationID());
            Event held = other.nextEvent(15_000);
            assertEquals(Event.EventType.TIMEOUT, held.eventType(), "the other request was answered");

            unread.purge();
            Event released = other.nextEvent(15_000);
            assertNotEquals(Event.EventType.TIMEOUT, released.eventType(), "the other request was still held back");
            Blpapi.report("response-queues", "an unread queue of a " + MORE_EVENTS_THAN_A_QUEUE_HOLDS
                    + "-event response held back another request for 15 s, which was answered once that queue was purged");
        } finally {
            session.cancel(unreadId);
            unread.purge();
            session.stop();
        }
    }

    /**
     * An event taken off its queue and left undecoded for a minute reads the same as one read at once: what blpapi
     * hands over is the whole event, which the reader may decode when it likes.
     */
    @Test
    @Timeout(value = 3, unit = TimeUnit.MINUTES)
    void anEventHeldForAMinuteReadsAsOneReadAtOnce() throws Exception {
        Session session = Blpapi.desktop(null, Blpapi.REFDATA);
        try {
            List<String> securities = List.of(IBM, "VOD LN Equity", "SIE GY Equity");
            List<String> fields = List.of("NAME", "CRNCY", "ID_ISIN");
            List<Event> held = events(session, reference(session, securities, fields));
            List<String> readAtOnce = new ArrayList<>();
            for (Event event : events(session, reference(session, securities, fields))) {
                for (Message message : event) readAtOnce.add(message.getElement("securityData").toString());
            }

            Thread.sleep(60_000);

            List<String> readLater = new ArrayList<>();
            for (Event event : held) {
                for (Message message : event) readLater.add(message.getElement("securityData").toString());
            }
            assertTrue(!readAtOnce.isEmpty(), "nothing was answered");
            assertEquals(readAtOnce, readLater);
        } finally {
            session.stop();
        }
    }

    private static Request history(Session session, int securities) {
        Request request = session.getService(Blpapi.REFDATA).createRequest("HistoricalDataRequest");
        for (int i = 0; i < securities; i++) request.append("securities", IBM);
        request.append("fields", "PX_LAST");
        request.set("startDate", LocalDate.now(ZoneId.systemDefault()).minusDays(10).format(DateTimeFormatter.BASIC_ISO_DATE));
        request.set("endDate", LocalDate.now(ZoneId.systemDefault()).minusDays(1).format(DateTimeFormatter.BASIC_ISO_DATE));
        return request;
    }

    private static Request reference(Session session, List<String> securities, List<String> fields) {
        Request request = session.getService(Blpapi.REFDATA).createRequest("ReferenceDataRequest");
        for (String security : securities) request.append("securities", security);
        for (String field : fields) request.append("fields", field);
        return request;
    }

    /**
     * Every event of the answer, taken off its queue and left undecoded.
     */
    private static List<Event> events(Session session, Request request) throws Exception {
        EventQueue queue = new EventQueue();
        session.sendRequest(request, queue, new CorrelationID());
        List<Event> events = new ArrayList<>();
        while (true) {
            Event event = queue.nextEvent(60_000);
            assertNotEquals(Event.EventType.TIMEOUT, event.eventType(), "no answer in 60 s");
            events.add(event);
            if (event.eventType() == Event.EventType.RESPONSE) return events;
        }
    }
}
