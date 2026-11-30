package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.Bars;
import com.assylias.jbloomberg.api.TickType;
import com.assylias.jbloomberg.api.Ticks;
import com.bloomberglp.blpapi.CorrelationID;
import com.bloomberglp.blpapi.Event;
import com.bloomberglp.blpapi.EventQueue;
import com.bloomberglp.blpapi.Request;
import com.bloomberglp.blpapi.Session;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What one event of a response weighs on the heap while it is held unread, for each kind of request, against what the
 * backlog limit counts it as ({@link Drain#eventSize}, an estimate made from the request). Each test takes every event
 * of a response off its queue without decoding it, then measures the heap the held events keep after a full
 * collection.
 * <p>
 * The estimate is checked to be no lower than the measurement, and within four times it, so that a limit counted
 * from it neither lets the heap run out nor fails a stream far too early.
 * <p>
 * Run with {@code ./gradlew test -Pgroups=requires-bloomberg --tests "*ResponseSizeTest"}. The intraday tests send an
 * {@code IntradayTickRequest} and an {@code IntradayBarRequest}: run them only when the terminal is free for them.
 */
@Tag("requires-bloomberg")
@SuppressWarnings("deprecation")
class ResponseSizeTest {

    private static final String IBM = "IBM US Equity";
    private static final List<String> TWENTY_FIELDS = List.of("PX_LAST", "NAME", "CRNCY", "PX_OPEN", "PX_HIGH",
            "PX_LOW", "PX_VOLUME", "CUR_MKT_CAP", "EQY_SH_OUT", "PE_RATIO", "TICKER", "ID_ISIN", "COUNTRY",
            "INDUSTRY_SECTOR", "SECURITY_DES", "LAST_UPDATE", "BID", "ASK", "VOLUME_AVG_30D", "DVD_SH_LAST");
    private static final List<String> FIVE_FIELDS = List.of("PX_LAST", "PX_OPEN", "PX_HIGH", "PX_LOW", "PX_VOLUME");

    /**
     * Bloomberg answers ten securities per event: 500 securities of twenty fields.
     */
    @Test
    @Timeout(value = 3, unit = TimeUnit.MINUTES)
    void referenceData() throws Exception {
        Request request = request(RequestName.REFERENCE_DATA);
        for (int i = 0; i < 500; i++) request.append("securities", IBM);
        for (String field : TWENTY_FIELDS) request.append("fields", field);
        check(RequestName.REFERENCE_DATA, request);
    }

    /**
     * One security per event: 50 securities, a year of five fields each.
     */
    @Test
    @Timeout(value = 3, unit = TimeUnit.MINUTES)
    void historicalData() throws Exception {
        Request request = request(RequestName.HISTORICAL_DATA);
        for (int i = 0; i < 50; i++) request.append("securities", IBM);
        for (String field : FIVE_FIELDS) request.append("fields", field);
        request.set("startDate", LocalDate.now(ZoneId.systemDefault()).minusYears(1).format(DateTimeFormatter.BASIC_ISO_DATE));
        request.set("endDate", LocalDate.now(ZoneId.systemDefault()).minusDays(1).format(DateTimeFormatter.BASIC_ISO_DATE));
        check(RequestName.HISTORICAL_DATA, request);
    }

    /**
     * One security per event: 10 securities, twenty years of five fields each.
     */
    @Test
    @Timeout(value = 3, unit = TimeUnit.MINUTES)
    void longHistoricalData() throws Exception {
        Request request = request(RequestName.HISTORICAL_DATA);
        for (int i = 0; i < 10; i++) request.append("securities", IBM);
        for (String field : FIVE_FIELDS) request.append("fields", field);
        request.set("startDate", LocalDate.now(ZoneId.systemDefault()).minusYears(20).format(DateTimeFormatter.BASIC_ISO_DATE));
        request.set("endDate", LocalDate.now(ZoneId.systemDefault()).minusDays(1).format(DateTimeFormatter.BASIC_ISO_DATE));
        check(RequestName.HISTORICAL_DATA, request);
    }

    /**
     * Two days of trades of a currency, about 5,000 ticks per event.
     */
    @Test
    @Timeout(value = 5, unit = TimeUnit.MINUTES)
    void intradayTicks() throws Exception {
        Instant to = Instant.now().minus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.HOURS);
        Request request = request(RequestName.INTRADAY_TICK);
        Requests.ticks(request, "EUR Curncy", Ticks.between(to.minus(Duration.ofDays(2)), to, TickType.TRADE));
        check(RequestName.INTRADAY_TICK, request);
    }

    /**
     * A month of one-minute bars of a currency.
     */
    @Test
    @Timeout(value = 5, unit = TimeUnit.MINUTES)
    void intradayBars() throws Exception {
        Instant to = Instant.now().minus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.HOURS);
        Request request = request(RequestName.INTRADAY_BAR);
        Requests.bars(request, "EUR Curncy", Bars.between(to.minus(Duration.ofDays(30)), to, Duration.ofMinutes(1)));
        check(RequestName.INTRADAY_BAR, request);
    }

    private static Request request(RequestName name) {
        return DesktopTerminal.SHARED.service(ServiceUri.REFERENCE_DATA.uri()).createRequest(name.toString());
    }

    private static void check(RequestName name, Request request) throws Exception {
        Session session = DesktopTerminal.SHARED.session();
        EventQueue queue = new EventQueue();
        long before = settledHeap();
        session.sendRequest(request, queue, new CorrelationID());
        List<Event> held = new ArrayList<>();
        while (true) {
            Event event = queue.nextEvent(120_000);
            assertNotEquals(Event.EventType.TIMEOUT, event.eventType(), "no answer in 120 s");
            held.add(event);
            if (event.eventType() == Event.EventType.RESPONSE) break;
        }
        long perEvent = (settledHeap() - before) / held.size();
        long estimate = Drain.eventSize(request);
        System.out.println(name + ": " + held.size() + " events held unread, about " + perEvent + " bytes each; counted as "
                + estimate);
        assertTrue(held.size() >= 5, "too few events to measure: " + held.size());
        assertTrue(perEvent <= estimate, name + " events weigh " + perEvent + " bytes, more than the " + estimate
                + " counted");
        assertTrue(perEvent * 4 >= estimate, name + " events weigh " + perEvent + " bytes, under a quarter of the "
                + estimate + " counted");
    }

    private static long settledHeap() {
        for (int i = 0; i < 3; i++) System.gc();
        Runtime runtime = Runtime.getRuntime();
        return runtime.totalMemory() - runtime.freeMemory();
    }
}
