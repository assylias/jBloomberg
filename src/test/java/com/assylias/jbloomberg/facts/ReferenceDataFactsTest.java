package com.assylias.jbloomberg.facts;

import com.bloomberglp.blpapi.CorrelationID;
import com.bloomberglp.blpapi.Datetime;
import com.bloomberglp.blpapi.Element;
import com.bloomberglp.blpapi.Event;
import com.bloomberglp.blpapi.Message;
import com.bloomberglp.blpapi.Request;
import com.bloomberglp.blpapi.Session;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Currency;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What {@code //blp/refdata} returns for reference data requests, seen through blpapi alone (Desktop API, blpapi
 * 3.26.10.1, first observed in November 2026).
 * <p>
 * Run with {@code ./gradlew test -Pgroups=requires-bloomberg --tests "*ReferenceDataFactsTest"}.
 */
@Tag("requires-bloomberg")
@SuppressWarnings("deprecation")
class ReferenceDataFactsTest {

    /**
     * The time zone of the times of a reference data request is the terminal's own (its TZDF setting), not UTC, and the
     * request option {@code useUTCTime} changes nothing: the same request with the option true and false returns the
     * same times. The terminal's setting cannot be read through the API, so the test reads it from a time that is fresh
     * at any hour, the last update of a pair that trades around the clock, and asserts what holds whatever the
     * setting: the difference to UTC is a whole number of quarter hours, and it is the same with and without the
     * option. The difference is written to {@code build/terminal-facts/reference-times.txt}: zero says nothing (the
     * setting may be London in winter), another value shows the times follow the setting. The times of the
     * subscriptions, in contrast, are UTC with {@code useGMT} whatever the setting. A reference date-time has either a
     * date or a time part, never both. First observed in November 2026: with the setting on New York a pair's times came back five hours before UTC, with and without the option; with London, equal to UTC.
     */
    @Test
    @Timeout(value = 3, unit = TimeUnit.MINUTES)
    void referenceTimesFollowTheTerminalSettingAndUseUtcTimeChangesNothing() throws Exception {
        Session session = Blpapi.desktop(null, Blpapi.REFDATA);
        try {
            List<String> securities = List.of("XBTUSD Curncy");
            List<String> fields = List.of("LAST_UPDATE");
            Instant beforeDefault = Instant.now();
            Element byDefault = Blpapi.reference(session, securities, fields, Map.of()).get("XBTUSD Curncy");
            Instant beforeFalse = Instant.now();
            Element notUtc = Blpapi.reference(session, securities, fields, Map.of("useUTCTime", false)).get("XBTUSD Curncy");
            Instant beforeTrue = Instant.now();
            Element utc = Blpapi.reference(session, securities, fields, Map.of("useUTCTime", true)).get("XBTUSD Curncy");
            assertNotNull(byDefault);
            assertNotNull(notUtc);
            assertNotNull(utc);
            Datetime defaultTime = byDefault.getElement("LAST_UPDATE").getValueAsDatetime();
            Datetime falseTime = notUtc.getElement("LAST_UPDATE").getValueAsDatetime();
            Datetime trueTime = utc.getElement("LAST_UPDATE").getValueAsDatetime();
            for (Datetime time : List.of(defaultTime, falseTime, trueTime)) {
                assertTrue(time.hasParts(Datetime.TIME), "no time part: " + time + " (was the pair quiet?)");
                assertTrue(!time.hasParts(Datetime.DATE), "a date and a time: " + time);
            }
            double offsetDefault = Blpapi.secondsAfterUtc(defaultTime, beforeDefault.plusSeconds(1));
            double offsetFalse = Blpapi.secondsAfterUtc(falseTime, beforeFalse.plusSeconds(1));
            double offsetTrue = Blpapi.secondsAfterUtc(trueTime, beforeTrue.plusSeconds(1));
            for (double offset : new double[]{offsetDefault, offsetFalse, offsetTrue}) {
                double toQuarterHour = Math.abs(offset - Math.round(offset / 900.0) * 900.0);
                assertTrue(toQuarterHour < 90, "the difference to UTC is " + offset + " s: not a time zone offset");
            }
            assertEquals(offsetDefault, offsetFalse, 90, "the default and useUTCTime=false differ");
            assertEquals(offsetFalse, offsetTrue, 90, "useUTCTime=true changes the time");
            Blpapi.report("reference-times", "reference LAST_UPDATE of a pair trading around the clock is "
                    + Math.round(offsetTrue / 900.0) / 4.0 + " h from UTC (default " + defaultTime + ", useUTCTime=false "
                    + falseTime + ", useUTCTime=true " + trueTime + ")");
        } finally {
            session.stop();
        }
    }

    /**
     * A security quoted in a minor unit has a currency code with a lower-case last letter in {@code CRNCY}: {@code GBp}
     * for pence, {@code ZAr} for South African cents, {@code ILs} for agorot, {@code KWd} for fils, {@code BWp} for
     * thebe. {@code QUOTED_CRNCY} is the same code. Upper-casing it gives the ISO 4217 code of the major unit, which
     * the JDK knows. Securities quoted in a major unit have an upper-case code, including those of markets where a minor
     * unit is conceivable (Oman, Bahrain). {@code PX_POS_MULT_FACTOR} is 1 for all of them: it is not the factor between
     * the minor and the major unit and cannot be used to find it. First observed in November 2026.
     */
    @Test
    @Timeout(value = 3, unit = TimeUnit.MINUTES)
    void minorUnitCurrencyCodesHaveALowerCaseLastLetter() throws Exception {
        Map<String, String> expected = Map.of(
                "VOD LN Equity", "GBp",
                "NPN SJ Equity", "ZAr",
                "TEVA IT Equity", "ILs",
                "ABK KK Equity", "KWd",
                "FNBB BG Equity", "BWp",
                "IBM US Equity", "USD",
                "OTEL OM Equity", "OMR",
                "BBK BI Equity", "BHD");
        Map<String, Integer> fractionDigits = Map.of(
                "VOD LN Equity", 2, "NPN SJ Equity", 2, "TEVA IT Equity", 2, "ABK KK Equity", 3, "FNBB BG Equity", 2);
        Session session = Blpapi.desktop(null, Blpapi.REFDATA);
        try {
            Map<String, Element> data = Blpapi.reference(session, List.copyOf(expected.keySet()),
                    List.of("CRNCY", "QUOTED_CRNCY", "PX_POS_MULT_FACTOR"), Map.of());
            for (Map.Entry<String, String> e : expected.entrySet()) {
                String security = e.getKey();
                Element fieldData = data.get(security);
                assertNotNull(fieldData, security + " was refused");
                String code = fieldData.getElementAsString("CRNCY");
                assertEquals(e.getValue(), code, security);
                assertEquals(code, fieldData.getElementAsString("QUOTED_CRNCY"), security);
                assertEquals(1.0, fieldData.getElementAsFloat64("PX_POS_MULT_FACTOR"), security);
                Integer digits = fractionDigits.get(security);
                if (digits != null) {
                    assertEquals(code.toUpperCase(Locale.ROOT), code.substring(0, 2) + Character.toUpperCase(code.charAt(2)), security);
                    assertEquals(digits, Currency.getInstance(code.toUpperCase(Locale.ROOT)).getDefaultFractionDigits(), security);
                } else {
                    assertEquals(code.toUpperCase(Locale.ROOT), code, security + " is quoted in a major unit");
                }
            }
        } finally {
            session.stop();
        }
    }

    /**
     * An override whose field id Bloomberg does not know fails the whole request: the answer is a {@code responseError}
     * of category {@code BAD_ARGS} whose message names the override, and no security gets any data. A request with a
     * known override and an unknown one fails the same way. It is never a field exception of the requested fields.
     * First observed in November 2026.
     */
    @Test
    @Timeout(value = 3, unit = TimeUnit.MINUTES)
    void anUnknownOverrideFieldFailsTheWholeRequest() throws Exception {
        Session session = Blpapi.desktop(null, Blpapi.REFDATA);
        try {
            for (Map<String, String> overrides : List.of(Map.of("BEST_FPERIOD_OVERRIDEX", "1FY"),
                    Map.of("BEST_FPERIOD_OVERRIDE", "1FY", "NOT_A_FIELD_XYZ", "3"))) {
                Element response = only(session, List.of("IBM US Equity", "MSFT US Equity"),
                        List.of("PX_LAST", "BEST_EPS"), overrides);
                String unknown = overrides.containsKey("NOT_A_FIELD_XYZ") ? "NOT_A_FIELD_XYZ" : "BEST_FPERIOD_OVERRIDEX";
                assertTrue(response.hasElement("responseError"), "not a response error: " + response);
                assertTrue(!response.hasElement("securityData"), "data came back: " + response);
                Element error = response.getElement("responseError");
                assertEquals("BAD_ARGS", error.getElementAsString("category"));
                assertTrue(error.getElementAsString("message").contains("Invalid override field: " + unknown),
                        error.getElementAsString("message"));
            }
        } finally {
            session.stop();
        }
    }

    /**
     * Bloomberg answers a blank security, a security holding a control character and an empty field name each on its
     * own, under the spelling the request used: the blank security is an unknown security ({@code BAD_SEC}), the one
     * with a line feed is answered with data, the empty field name is a field exception ({@code BAD_FLD}). None of them
     * fails the request or the other securities and fields.
     * First observed in November 2026.
     */
    @Test
    @Timeout(value = 3, unit = TimeUnit.MINUTES)
    void blankSecuritiesControlCharactersAndEmptyFieldNamesFailOnlyThemselves() throws Exception {
        Session session = Blpapi.desktop(null, Blpapi.REFDATA);
        try {
            Element blank = only(session, List.of("IBM US Equity", "   "), List.of("PX_LAST"), Map.of());
            Element blankData = blank.getElement("securityData").getValueAsElement(1);
            assertEquals("   ", blankData.getElementAsString("security"));
            assertEquals("BAD_SEC", blankData.getElement("securityError").getElementAsString("category"));
            assertTrue(Blpapi.hasValue(blank.getElement("securityData").getValueAsElement(0).getElement("fieldData"),
                    "PX_LAST"), "the other security lost its data: " + blank);

            Element control = only(session, List.of("IBM US Equity", "MSFT US Equity\n"), List.of("PX_LAST"), Map.of());
            Element controlData = control.getElement("securityData").getValueAsElement(1);
            assertEquals("MSFT US Equity\n", controlData.getElementAsString("security"));
            assertTrue(Blpapi.hasValue(controlData.getElement("fieldData"), "PX_LAST"), "no data: " + controlData);

            Element empty = only(session, List.of("IBM US Equity"), List.of("PX_LAST", ""), Map.of()).getElement(
                    "securityData").getValueAsElement(0);
            Element exception = empty.getElement("fieldExceptions").getValueAsElement(0);
            assertEquals("", exception.getElementAsString("fieldId"));
            assertEquals("BAD_FLD", exception.getElement("errorInfo").getElementAsString("category"));
            assertTrue(Blpapi.hasValue(empty.getElement("fieldData"), "PX_LAST"), "PX_LAST was lost: " + empty);
        } finally {
            session.stop();
        }
    }

    /**
     * The one message of the answer to a small reference data request.
     */
    private static Element only(Session session, List<String> securities, List<String> fields,
                                Map<String, String> overrides) throws Exception {
        Request request = session.getService(Blpapi.REFDATA).createRequest("ReferenceDataRequest");
        securities.forEach(security -> request.append("securities", security));
        fields.forEach(field -> request.append("fields", field));
        overrides.forEach((key, value) -> {
            Element override = request.getElement("overrides").appendElement();
            override.setElement("fieldId", key);
            override.setElement("value", value);
        });
        session.sendRequest(request, new CorrelationID(9_001));
        List<Element> messages = new ArrayList<>();
        while (true) {
            Event event = session.nextEvent(60_000);
            assertTrue(event.eventType() != Event.EventType.TIMEOUT, "no answer to the reference data request in 60 s");
            if (event.eventType() != Event.EventType.RESPONSE && event.eventType() != Event.EventType.PARTIAL_RESPONSE) {
                continue;
            }
            for (Message message : event) messages.add(message.asElement());
            if (event.eventType() == Event.EventType.RESPONSE) break;
        }
        assertEquals(1, messages.size(), "messages: " + messages);
        return messages.get(0);
    }
}
