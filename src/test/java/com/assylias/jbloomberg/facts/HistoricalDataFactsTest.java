package com.assylias.jbloomberg.facts;

import com.bloomberglp.blpapi.CorrelationID;
import com.bloomberglp.blpapi.Element;
import com.bloomberglp.blpapi.Event;
import com.bloomberglp.blpapi.Message;
import com.bloomberglp.blpapi.Request;
import com.bloomberglp.blpapi.Session;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What {@code //blp/refdata} returns for historical data requests, seen through blpapi alone (Desktop API, blpapi
 * 3.26.10.1, first observed in November 2026).
 * <p>
 * Run with {@code ./gradlew test -Pgroups=requires-bloomberg --tests "*HistoricalDataFactsTest"}.
 */
@Tag("requires-bloomberg")
@SuppressWarnings("deprecation")
class HistoricalDataFactsTest {

    /**
     * The {@code currency} of a historical request takes Bloomberg's minor-unit codes and codes outside ISO 4217 as
     * they are written: {@code GBp} gives a London share its own price in pence and a New York share its price in
     * pounds times 100; {@code ZAr}, {@code KWd} and {@code CNH} (offshore yuan) are accepted too. A code Bloomberg
     * does not know fails the whole request with a response error, {@code BAD_ARGS} / {@code INVALID_CURRENCY}. The
     * minor-unit codes themselves are those {@code ReferenceDataFactsTest} reads from {@code CRNCY}. First observed in
     * November 2026, over a week of {@code PX_LAST} of {@code VOD LN Equity} and {@code IBM US Equity}.
     */
    @Test
    @Timeout(value = 3, unit = TimeUnit.MINUTES)
    void theCurrencyTakesMinorUnitCodesAndCnh() throws Exception {
        Session session = Blpapi.desktop(null, Blpapi.REFDATA);
        try {
            LocalDate to = LocalDate.now(ZoneId.systemDefault()).minusDays(1);
            LocalDate from = to.minusDays(10);
            String london = "VOD LN Equity";
            String newYork = "IBM US Equity";

            Map<LocalDate, Double> native_ = prices(session, london, from, to, null);
            assertFalse(native_.isEmpty(), "no price of " + london + " over " + from + " to " + to);
            assertEquals(native_, prices(session, london, from, to, "GBp"), "a London share in GBp is its own price");

            Map<LocalDate, Double> pounds = prices(session, newYork, from, to, "GBP");
            Map<LocalDate, Double> pence = prices(session, newYork, from, to, "GBp");
            assertFalse(pounds.isEmpty());
            assertEquals(pounds.keySet(), pence.keySet());
            pounds.forEach((date, price) -> assertEquals(100 * price, pence.get(date), 1e-6 * 100 * price,
                    newYork + " on " + date + " in GBp is not 100 times its price in GBP"));

            for (String code : List.of("CNH", "ZAr", "KWd")) {
                assertFalse(prices(session, newYork, from, to, code).isEmpty(), code + " gave no price");
            }

            Element error = response(session, newYork, from, to, "QQQ");
            assertTrue(error.hasElement("responseError"), "an unknown currency was accepted: " + error);
            assertEquals("BAD_ARGS", error.getElement("responseError").getElementAsString("category"));
            assertEquals("INVALID_CURRENCY", error.getElement("responseError").getElementAsString("subcategory"));
        } finally {
            session.stop();
        }
    }

    private static Map<LocalDate, Double> prices(Session session, String security, LocalDate from, LocalDate to,
                                                 @Nullable String currency) throws Exception {
        Element response = response(session, security, from, to, currency);
        assertFalse(response.hasElement("responseError"), "currency " + currency + " was refused: " + response);
        Element securityData = response.getElement("securityData");
        assertFalse(securityData.hasElement("securityError"), security + " was refused: " + response);
        Element rows = securityData.getElement("fieldData");
        Map<LocalDate, Double> prices = new TreeMap<>();
        for (int i = 0; i < rows.numValues(); i++) {
            Element row = rows.getValueAsElement(i);
            var date = row.getElementAsDatetime("date");
            prices.put(LocalDate.of(date.year(), date.month(), date.dayOfMonth()), row.getElementAsFloat64("PX_LAST"));
        }
        return prices;
    }

    private static Element response(Session session, String security, LocalDate from, LocalDate to,
                                    @Nullable String currency) throws Exception {
        Request request = session.getService(Blpapi.REFDATA).createRequest("HistoricalDataRequest");
        request.append("securities", security);
        request.append("fields", "PX_LAST");
        request.set("startDate", from.format(DateTimeFormatter.BASIC_ISO_DATE));
        request.set("endDate", to.format(DateTimeFormatter.BASIC_ISO_DATE));
        if (currency != null) request.set("currency", currency);
        session.sendRequest(request, new CorrelationID(9_100));
        while (true) {
            Event event = session.nextEvent(60_000);
            assertTrue(event.eventType() != Event.EventType.TIMEOUT, "no answer to the historical request in 60 s");
            if (event.eventType() != Event.EventType.RESPONSE) continue;
            for (Message m : event) return m.asElement();
        }
    }
}
