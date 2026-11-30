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

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * What //blp/refdata adds to the ticks of an {@code IntradayTickRequest} when the request sets
 * {@code includeTradeId}, {@code includeDirtyTicks} and {@code includeNonPlottableEvents}, seen through blpapi alone:
 * the names of the elements each event type carries beyond {@code time}, {@code type}, {@code value} and
 * {@code size}, and the event types the request brings. Names only: no value is written, since a trade id is private.
 * <p>
 * Run with {@code ./gradlew test -Pgroups=requires-bloomberg,intraday --tests "*IntradayTickFactsTest"} (it sends an
 * intraday request, so it needs the group {@code intraday}); it sends one request,
 * IBM US Equity, trades, bids and asks, one minute from 15:00 UTC on the last weekday before today, and writes what it
 * found to {@code build/terminal-facts}.
 */
@Tag("requires-bloomberg")
@Tag("intraday")
@SuppressWarnings("deprecation")
class IntradayTickFactsTest {

    private static final Set<String> TICK = Set.of("time", "type", "value", "size");

    @Test
    @Timeout(value = 3, unit = TimeUnit.MINUTES)
    void theElementsTheIncludeOptionsAddByEventType() throws Exception {
        ZonedDateTime start = lastWeekday().atTime(15, 0).atZone(ZoneOffset.UTC);
        Session session = Blpapi.desktop(null, Blpapi.REFDATA);
        try {
            Request request = session.getService(Blpapi.REFDATA).createRequest("IntradayTickRequest");
            request.set("security", "IBM US Equity");
            request.append("eventTypes", "TRADE");
            request.append("eventTypes", "BID");
            request.append("eventTypes", "ASK");
            request.set("startDateTime", utc(start));
            request.set("endDateTime", utc(start.plusMinutes(1)));
            request.set("includeTradeId", true);
            request.set("includeDirtyTicks", true);
            request.set("includeNonPlottableEvents", true);
            session.sendRequest(request, new CorrelationID(9_200));

            Map<String, Set<String>> added = new TreeMap<>();
            Map<String, Integer> counts = new TreeMap<>();
            answer(session, added, counts);

            StringBuilder report = new StringBuilder("IBM US Equity " + start + " + 1 min:");
            counts.forEach((type, count) -> report.append(' ').append(type).append(" x").append(count)
                    .append(' ').append(added.get(type)).append(';'));
            Blpapi.report("intraday-ticks", report.toString());
            assumeFalse(counts.isEmpty(), "no tick in the minute, a holiday? " + report);
            assertTrue(added.values().stream().anyMatch(names -> !names.isEmpty()),
                    "the options added no element: " + report);
        } finally {
            session.stop();
        }
    }

    private static LocalDate lastWeekday() {
        LocalDate day = LocalDate.now(ZoneOffset.UTC).minusDays(1);
        while (day.getDayOfWeek() == DayOfWeek.SATURDAY || day.getDayOfWeek() == DayOfWeek.SUNDAY) day = day.minusDays(1);
        return day;
    }

    private static String utc(ZonedDateTime time) {
        return time.withZoneSameInstant(ZoneOffset.UTC).format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss"));
    }

    /**
     * Reads the response to its end, collecting per event type how many ticks came and the names of their elements
     * other than those every tick has.
     */
    private static void answer(Session session, Map<String, Set<String>> added, Map<String, Integer> counts)
            throws Exception {
        while (true) {
            Event event = session.nextEvent(60_000);
            assertTrue(event.eventType() != Event.EventType.TIMEOUT, "no answer to the intraday tick request in 60 s");
            if (event.eventType() != Event.EventType.RESPONSE && event.eventType() != Event.EventType.PARTIAL_RESPONSE) {
                continue;
            }
            for (Message m : event) {
                if (m.hasElement("responseError")) throw new AssertionError(Blpapi.oneLine(m));
                Element ticks = m.getElement("tickData").getElement("tickData");
                for (int i = 0; i < ticks.numValues(); i++) {
                    Element tick = ticks.getValueAsElement(i);
                    String type = tick.hasElement("type") ? tick.getElementAsString("type") : "(no type)";
                    counts.merge(type, 1, Integer::sum);
                    Set<String> names = added.computeIfAbsent(type, t -> new TreeSet<>());
                    for (int j = 0; j < tick.numElements(); j++) {
                        String name = tick.getElement(j).name().toString();
                        if (!TICK.contains(name)) names.add(name);
                    }
                }
            }
            if (event.eventType() == Event.EventType.RESPONSE) return;
        }
    }
}
