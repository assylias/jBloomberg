package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.Bars;
import com.assylias.jbloomberg.api.TickType;
import com.assylias.jbloomberg.api.Ticks;
import com.bloomberglp.blpapi.Request;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The estimate of an event's size, for the requests whose events were measured on a terminal (see
 * {@link ResponseSizeTest}): no lower than the measurement, and within three times it.
 */
@SuppressWarnings("deprecation")
class EventSizeTest {

    private static final Instant TO = Instant.parse("2026-11-20T12:00:00Z");

    @Test
    void referenceData() {
        Request request = request(RequestName.REFERENCE_DATA);
        for (int i = 0; i < 500; i++) request.append("securities", "IBM US Equity");
        for (int i = 0; i < 20; i++) request.append("fields", "F" + i);
        assertWithin(12 << 10, Drain.eventSize(request));
    }

    @Test
    void aYearOfHistory() {
        assertWithin(25 << 10, Drain.eventSize(history(1)));
    }

    @Test
    void twentyYearsOfHistory() {
        assertWithin(1 << 20, Drain.eventSize(history(20)));
    }

    @Test
    void ticks() {
        Request request = request(RequestName.INTRADAY_TICK);
        Requests.ticks(request, "EUR Curncy", Ticks.between(TO.minus(Duration.ofDays(2)), TO, TickType.TRADE));
        assertWithin(375_796, Drain.eventSize(request));
    }

    @Test
    void bars() {
        Request request = request(RequestName.INTRADAY_BAR);
        Requests.bars(request, "EUR Curncy", Bars.between(TO.minus(Duration.ofDays(30)), TO, Duration.ofMinutes(1)));
        assertWithin(870_148, Drain.eventSize(request));
    }

    @Test
    void aShortRangeOfBarsHoldsFewerBars() {
        Request request = request(RequestName.INTRADAY_BAR);
        Requests.bars(request, "EUR Curncy", Bars.between(TO.minus(Duration.ofMinutes(9)), TO, Duration.ofMinutes(1)));
        Request day = request(RequestName.INTRADAY_BAR);
        Requests.bars(day, "EUR Curncy", Bars.between(TO.minus(Duration.ofDays(1)), TO, Duration.ofMinutes(1)));
        assertTrue(Drain.eventSize(request) * 10 < Drain.eventSize(day));
    }

    @Test
    void ticksWithCodesWeighMore() {
        Request plain = request(RequestName.INTRADAY_TICK);
        Requests.ticks(plain, "EUR Curncy", Ticks.between(TO.minus(Duration.ofDays(1)), TO, TickType.TRADE));
        Request coded = request(RequestName.INTRADAY_TICK);
        Requests.ticks(coded, "EUR Curncy", Ticks.between(TO.minus(Duration.ofDays(1)), TO, TickType.TRADE)
                .conditionCodes(true).exchangeCodes(true));
        assertEquals(Drain.eventSize(plain) * 6 / 4.0, (double) Drain.eventSize(coded), 2048);
    }

    @Test
    void aHistoryWithoutAStartDateIsCountedAtTheDefault() {
        assertEquals(64 << 10, Drain.eventSize(request(RequestName.HISTORICAL_DATA)));
    }

    private static Request history(int years) {
        Request request = request(RequestName.HISTORICAL_DATA);
        request.append("securities", "IBM US Equity");
        for (String field : List.of("PX_LAST", "PX_OPEN", "PX_HIGH", "PX_LOW", "PX_VOLUME")) {
            request.append("fields", field);
        }
        LocalDate end = LocalDate.of(2026, 11, 19);
        request.set("startDate", end.minusYears(years).format(DateTimeFormatter.BASIC_ISO_DATE));
        request.set("endDate", end.format(DateTimeFormatter.BASIC_ISO_DATE));
        return request;
    }

    private static Request request(RequestName name) {
        return Schemas.service(name.service().uri()).createRequest(name.toString());
    }

    private static void assertWithin(long measured, long estimate) {
        System.out.println("measured " + measured + ", estimated " + estimate);
        assertTrue(measured <= estimate && estimate <= 3 * measured, "estimated " + estimate + " for " + measured);
    }
}
