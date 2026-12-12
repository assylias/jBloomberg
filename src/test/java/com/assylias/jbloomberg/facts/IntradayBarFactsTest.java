package com.assylias.jbloomberg.facts;

import com.bloomberglp.blpapi.CorrelationID;
import com.bloomberglp.blpapi.Element;
import com.bloomberglp.blpapi.Event;
import com.bloomberglp.blpapi.Message;
import com.bloomberglp.blpapi.Request;
import com.bloomberglp.blpapi.Session;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What {@code //blp/refdata} answers to an {@code IntradayBarRequest}, seen through blpapi alone (Desktop API, blpapi
 * 3.26.10.1, first observed in November 2026).
 * <p>
 * It sends intraday requests, so it needs the group {@code intraday} as well. Run with
 * {@code ./gradlew test -Pgroups=requires-bloomberg,intraday --tests "*IntradayBarFactsTest"}.
 */
@Tag("requires-bloomberg")
@Tag("intraday")
@SuppressWarnings("deprecation")
class IntradayBarFactsTest {

    /**
     * {@code BID_BEST} and {@code ASK_BEST} are accepted as the {@code eventType} of an {@code IntradayBarRequest}.
     * The test asks for 5-minute bars of IBM US Equity over the last seven days, which always include trading
     * sessions, with each of the two values, and expects at least one bar and no error. First observed in November 2026:
     * 12 bars of each over one hour of a session.
     */
    @Test
    @Timeout(value = 3, unit = TimeUnit.MINUTES)
    void bestBidAndBestAskAreAcceptedAsTheEventTypeOfBars() throws Exception {
        ZonedDateTime end = ZonedDateTime.now(ZoneOffset.UTC);
        ZonedDateTime start = end.minusDays(7);
        Session session = Blpapi.desktop(null, Blpapi.REFDATA);
        try {
            List<String> outcomes = new ArrayList<>();
            for (String eventType : List.of("BID_BEST", "ASK_BEST")) {
                Request request = session.getService(Blpapi.REFDATA).createRequest("IntradayBarRequest");
                request.set("security", "IBM US Equity");
                request.set("eventType", eventType);
                request.set("interval", 5);
                request.set("startDateTime", utc(start));
                request.set("endDateTime", utc(end));
                session.sendRequest(request, new CorrelationID(9_100));
                outcomes.add(eventType + ": " + answer(session));
            }
            Blpapi.report("intraday-bars", String.join("; ", outcomes));
            for (String outcome : outcomes) assertTrue(outcome.matches("\\w+: [1-9]\\d* bars"), outcomes.toString());
        } finally {
            session.stop();
        }
    }

    private static String utc(ZonedDateTime time) {
        return time.withZoneSameInstant(ZoneOffset.UTC).format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss"));
    }

    private static String answer(Session session) throws Exception {
        int bars = 0;
        while (true) {
            Event event = session.nextEvent(60_000);
            assertTrue(event.eventType() != Event.EventType.TIMEOUT, "no answer to the intraday bar request in 60 s");
            if (event.eventType() != Event.EventType.RESPONSE && event.eventType() != Event.EventType.PARTIAL_RESPONSE) {
                continue;
            }
            for (Message m : event) {
                if (m.hasElement("responseError")) {
                    Element error = m.getElement("responseError");
                    return "error " + error.getElementAsString("category") + "/" + error.getElementAsString("subcategory")
                            + "/" + error.getElementAsString("message");
                }
                if (!m.hasElement("barData")) return Blpapi.oneLine(m);
                bars += m.getElement("barData").getElement("barTickData").numValues();
            }
            if (event.eventType() == Event.EventType.RESPONSE) return bars + " bars";
        }
    }
}
