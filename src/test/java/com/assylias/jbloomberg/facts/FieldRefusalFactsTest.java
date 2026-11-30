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

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * How {@code //blp/refdata} refuses a field or an override it cannot serve, seen through blpapi alone (Desktop API,
 * blpapi 3.26.10.1, first observed in December 2026). Each answer is written to
 * {@code build/terminal-facts/field-refusals.txt}.
 * <p>
 * Run with {@code ./gradlew test -Pgroups=requires-bloomberg --tests "*FieldRefusalFactsTest"}.
 */
@Tag("requires-bloomberg")
@SuppressWarnings("deprecation")
class FieldRefusalFactsTest {

    private static final String APIFLDS = "//blp/apiflds";
    private static final List<String> SECURITIES = List.of("IBM US Equity", "EUR Curncy", "CL1 Comdty");
    private static final List<String> FIELDS = List.of("PX_LAST", "PX_LAZT", "XXX", "NAME");

    @Test
    @Timeout(value = 3, unit = TimeUnit.MINUTES)
    void aHistoryRefusesAnUnknownFieldAndANonHistoricalFieldAlikeButForTheMessage() throws Exception {
        // In a history, a misspelt or unknown field and a real field that has no history get the same exception,
        // BAD_FLD / NOT_APPLICABLE_TO_HIST_DATA / code 1, with nothing else in it but the message: "Invalid field" for
        // the unknown ones, "Not valid historical field" for the other. The same for a share, a currency and a future.
        Session session = Blpapi.desktop(null, Blpapi.REFDATA);
        try {
            for (String security : SECURITIES) {
                Element data = history(session, security, FIELDS, Map.of()).getElement("securityData");
                assertTrue(data.getElement("fieldData").numValues() > 0, "no PX_LAST: " + data);
                Map<String, Element> refused = exceptions(data);
                assertEquals(List.of("PX_LAZT", "XXX", "NAME"), List.copyOf(refused.keySet()), security);
                for (Map.Entry<String, Element> e : refused.entrySet()) {
                    String message = e.getKey().equals("NAME") ? "Not valid historical field" : "Invalid field";
                    assertError(e.getValue(), "BAD_FLD", "NOT_APPLICABLE_TO_HIST_DATA", 1, message);
                }
            }
        } finally {
            session.stop();
        }
    }

    @Test
    @Timeout(value = 3, unit = TimeUnit.MINUTES)
    void aHistoricalFieldThatDoesNotApplyToTheSecurityIsNoExceptionInAHistory() throws Exception {
        // A real historical field that the security does not have, a market value of a currency, is no field exception
        // in a history: its rows simply have no value for it.
        Session session = Blpapi.desktop(null, Blpapi.REFDATA);
        try {
            Element data = history(session, "EUR Curncy", List.of("PX_LAST", "CUR_MKT_CAP"), Map.of())
                    .getElement("securityData");
            assertEquals(0, data.getElement("fieldExceptions").numValues(), data.toString());
            Element rows = data.getElement("fieldData");
            assertTrue(rows.numValues() > 0, "no PX_LAST: " + data);
            for (int i = 0; i < rows.numValues(); i++) {
                assertFalse(rows.getValueAsElement(i).hasElement("CUR_MKT_CAP"), rows.toString());
            }
        } finally {
            session.stop();
        }
    }

    @Test
    @Timeout(value = 3, unit = TimeUnit.MINUTES)
    void aReferenceRequestAndTheFieldServiceTellAnUnknownFieldApart() throws Exception {
        // Outside a history an unknown field is named as such: a reference request refuses it with BAD_FLD /
        // INVALID_FIELD / code 9 / "Field not valid" and returns NAME, and //blp/apiflds answers it with a field error
        // of code -103, "Unknown Field Id/Mnemonic", while it describes NAME.
        Session session = Blpapi.desktop(null, Blpapi.REFDATA, APIFLDS);
        try {
            for (String security : SECURITIES) {
                Element data = reference(session, security, FIELDS, Map.of()).getElement("securityData").getValueAsElement(0);
                Map<String, Element> refused = exceptions(data);
                assertEquals(List.of("PX_LAZT", "XXX"), List.copyOf(refused.keySet()), security);
                for (Element error : refused.values()) assertError(error, "BAD_FLD", "INVALID_FIELD", 9, "Field not valid");
                assertTrue(Blpapi.hasValue(data.getElement("fieldData"), "NAME"), data.toString());
            }

            Request request = session.getService(APIFLDS).createRequest("FieldInfoRequest");
            FIELDS.forEach(field -> request.append("id", field));
            request.set("returnFieldDocumentation", false);
            Element answer = send(session, request, "field-info");
            Map<String, Element> byField = new LinkedHashMap<>();
            Element fields = answer.getElement("fieldData");
            for (int i = 0; i < fields.numValues(); i++) {
                Element one = fields.getValueAsElement(i);
                byField.put(one.hasElement("fieldInfo") ? one.getElement("fieldInfo").getElementAsString("mnemonic")
                        : one.getElementAsString("id"), one);
            }
            for (String unknown : List.of("PX_LAZT", "XXX")) {
                Element error = byField.get(unknown).getElement("fieldError");
                assertEquals("BAD_FLD", error.getElementAsString("category"));
                assertEquals(-103, error.getElementAsInt32("code"));
                assertEquals("Unknown Field Id/Mnemonic", error.getElementAsString("message"));
            }
            assertTrue(byField.get("NAME").hasElement("fieldInfo"), answer.toString());
        } finally {
            session.stop();
        }
    }

    @Test
    @Timeout(value = 3, unit = TimeUnit.MINUTES)
    void anUnknownOverrideFieldFailsAReferenceRequestAndAHistoryWithDifferentErrors() throws Exception {
        // An override naming an unknown field fails the whole request with BAD_ARGS, but the two requests word it
        // differently: a reference request says code 9, no subcategory, "Invalid override field: XXX_OVERRIDE"; a
        // history says code 27, INVALID_OVERRIDE_FIELD, "Invalid override field id specified", without the name.
        Session session = Blpapi.desktop(null, Blpapi.REFDATA);
        try {
            Element reference = reference(session, "IBM US Equity", List.of("PX_LAST"), Map.of("XXX_OVERRIDE", "1"));
            assertFalse(reference.hasElement("securityData"), reference.toString());
            Element error = reference.getElement("responseError");
            assertEquals("BAD_ARGS", error.getElementAsString("category"));
            assertEquals(9, error.getElementAsInt32("code"));
            assertFalse(error.hasElement("subcategory"), error.toString());
            assertTrue(error.getElementAsString("message").startsWith("Invalid override field: XXX_OVERRIDE "), error.toString());

            Element history = history(session, "IBM US Equity", List.of("PX_LAST"), Map.of("XXX_OVERRIDE", "1"));
            assertFalse(history.hasElement("securityData"), history.toString());
            error = history.getElement("responseError");
            assertEquals("BAD_ARGS", error.getElementAsString("category"));
            assertEquals(27, error.getElementAsInt32("code"));
            assertEquals("INVALID_OVERRIDE_FIELD", error.getElementAsString("subcategory"));
            assertTrue(error.getElementAsString("message").startsWith("Invalid override field id specified "), error.toString());
        } finally {
            session.stop();
        }
    }

    @Test
    @Timeout(value = 3, unit = TimeUnit.MINUTES)
    void aKnownFieldThatIsNoOverrideOfTheRequestIsIgnored() throws Exception {
        // An override naming a known field that does not apply, shares outstanding on a currency, or that is no override
        // at all, NAME, is ignored without a word: no response error, no field exception, and the same prices as
        // without the override.
        Session session = Blpapi.desktop(null, Blpapi.REFDATA);
        try {
            for (Map.Entry<String, Map<String, String>> e : Map.of(
                    "EUR Curncy", Map.of("EQY_SH_OUT", "1000"),
                    "IBM US Equity", Map.of("NAME", "X")).entrySet()) {
                Element data = reference(session, e.getKey(), List.of("PX_LAST"), e.getValue())
                        .getElement("securityData").getValueAsElement(0);
                assertEquals(0, data.getElement("fieldExceptions").numValues(), data.toString());
                assertTrue(Blpapi.hasValue(data.getElement("fieldData"), "PX_LAST"), data.toString());

                Element overridden = history(session, e.getKey(), List.of("PX_LAST"), e.getValue()).getElement("securityData");
                Element plain = history(session, e.getKey(), List.of("PX_LAST"), Map.of()).getElement("securityData");
                assertEquals(0, overridden.getElement("fieldExceptions").numValues(), overridden.toString());
                assertTrue(plain.getElement("fieldData").numValues() > 0, plain.toString());
                assertEquals(plain.getElement("fieldData").toString(), overridden.getElement("fieldData").toString());
            }
        } finally {
            session.stop();
        }
    }

    @Test
    @Timeout(value = 3, unit = TimeUnit.MINUTES)
    void aValidOverrideIsAppliedAndAValueItCannotReadDropsTheFieldSilently() throws Exception {
        // A valid override is applied without a word: in December 2026 BEST_EPS with BEST_FPERIOD_OVERRIDE 2FY differed
        // from the default, which 1FY repeated. Live estimates move, so the values are written to the facts file and
        // not compared. The same override with a value it cannot read, ZZZ, is no error either: the overridden field is
        // just missing from the answer, with no field exception, while the other fields come back.
        Session session = Blpapi.desktop(null, Blpapi.REFDATA);
        try {
            String byDefault = bestEps(session, Map.of());
            String oneYear = bestEps(session, Map.of("BEST_FPERIOD_OVERRIDE", "1FY"));
            String twoYears = bestEps(session, Map.of("BEST_FPERIOD_OVERRIDE", "2FY"));
            Blpapi.report("field-refusals", "BEST_EPS of IBM US Equity: default " + byDefault + ", 1FY " + oneYear
                    + ", 2FY " + twoYears);

            Element data = reference(session, "IBM US Equity", List.of("BEST_EPS", "PX_LAST"),
                    Map.of("BEST_FPERIOD_OVERRIDE", "ZZZ")).getElement("securityData").getValueAsElement(0);
            assertEquals(0, data.getElement("fieldExceptions").numValues(), data.toString());
            assertFalse(data.getElement("fieldData").hasElement("BEST_EPS"), data.toString());
            assertTrue(Blpapi.hasValue(data.getElement("fieldData"), "PX_LAST"), data.toString());

            Element history = history(session, "IBM US Equity", List.of("BEST_EPS"), Map.of("BEST_FPERIOD_OVERRIDE", "ZZZ"))
                    .getElement("securityData");
            assertEquals(0, history.getElement("fieldExceptions").numValues(), history.toString());
            assertEquals(0, history.getElement("fieldData").numValues(), history.toString());
        } finally {
            session.stop();
        }
    }

    /**
     * The BEST_EPS of IBM under those overrides, as Bloomberg wrote it.
     */
    private static String bestEps(Session session, Map<String, String> overrides) throws Exception {
        Element data = reference(session, "IBM US Equity", List.of("BEST_EPS"), overrides).getElement("securityData")
                .getValueAsElement(0);
        assertEquals(0, data.getElement("fieldExceptions").numValues(), data.toString());
        assertTrue(Blpapi.hasValue(data.getElement("fieldData"), "BEST_EPS"), data.toString());
        return data.getElement("fieldData").getElementAsString("BEST_EPS");
    }

    /**
     * The field exceptions of one security, by field, checking that each holds a field and an error and nothing else.
     */
    private static Map<String, Element> exceptions(Element securityData) {
        Map<String, Element> byField = new LinkedHashMap<>();
        Element exceptions = securityData.getElement("fieldExceptions");
        for (int i = 0; i < exceptions.numValues(); i++) {
            Element exception = exceptions.getValueAsElement(i);
            assertEquals(List.of("fieldId", "errorInfo"), names(exception), exception.toString());
            byField.put(exception.getElementAsString("fieldId"), exception.getElement("errorInfo"));
        }
        return byField;
    }

    private static void assertError(Element error, String category, String subcategory, int code, String message) {
        assertEquals(List.of("source", "code", "category", "message", "subcategory"), names(error), error.toString());
        assertEquals(category, error.getElementAsString("category"), error.toString());
        assertEquals(subcategory, error.getElementAsString("subcategory"), error.toString());
        assertEquals(code, error.getElementAsInt32("code"), error.toString());
        assertEquals(message, error.getElementAsString("message"), error.toString());
    }

    private static List<String> names(Element element) {
        List<String> names = new ArrayList<>();
        for (int i = 0; i < element.numElements(); i++) names.add(element.getElement(i).name().toString());
        return names;
    }

    private static Element history(Session session, String security, List<String> fields, Map<String, String> overrides)
            throws Exception {
        LocalDate to = LocalDate.now(ZoneId.systemDefault()).minusDays(1);
        Request request = session.getService(Blpapi.REFDATA).createRequest("HistoricalDataRequest");
        request.append("securities", security);
        fields.forEach(field -> request.append("fields", field));
        request.set("startDate", to.minusDays(10).format(DateTimeFormatter.BASIC_ISO_DATE));
        request.set("endDate", to.format(DateTimeFormatter.BASIC_ISO_DATE));
        override(request, overrides);
        return send(session, request, "history " + security + " " + fields + " " + overrides);
    }

    private static Element reference(Session session, String security, List<String> fields, Map<String, String> overrides)
            throws Exception {
        Request request = session.getService(Blpapi.REFDATA).createRequest("ReferenceDataRequest");
        request.append("securities", security);
        fields.forEach(field -> request.append("fields", field));
        override(request, overrides);
        return send(session, request, "reference " + security + " " + fields + " " + overrides);
    }

    private static void override(Request request, Map<String, String> overrides) {
        overrides.forEach((field, value) -> {
            Element override = request.getElement("overrides").appendElement();
            override.setElement("fieldId", field);
            override.setElement("value", value);
        });
    }

    /**
     * The one message of the answer to a request, written to the report as it came.
     */
    private static Element send(Session session, Request request, String label) throws Exception {
        session.sendRequest(request, new CorrelationID(9_200));
        List<Message> messages = new ArrayList<>();
        while (true) {
            Event event = session.nextEvent(60_000);
            assertTrue(event.eventType() != Event.EventType.TIMEOUT, "no answer to " + label + " in 60 s");
            if (event.eventType() != Event.EventType.RESPONSE && event.eventType() != Event.EventType.PARTIAL_RESPONSE) {
                continue;
            }
            for (Message message : event) messages.add(message);
            if (event.eventType() == Event.EventType.RESPONSE) break;
        }
        for (Message message : messages) Blpapi.report("field-refusals", label + " | " + Blpapi.oneLine(message));
        assertEquals(1, messages.size(), label);
        return messages.get(0).asElement();
    }
}
