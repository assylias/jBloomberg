package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.BloombergSession;
import com.assylias.jbloomberg.api.DataError;
import com.assylias.jbloomberg.api.ResponseStream;
import com.assylias.jbloomberg.api.SecurityError;
import com.bloomberglp.blpapi.Element;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The errors of an answer to {@link BloombergSession#request}: they are in each message as Bloomberg sent them, and in
 * {@link ResponseStream#errors()}.
 */
@Tag("unit")
public class AnyRequestErrorsTest {

    private static final String IBM = "IBM US Equity";

    /**
     * Recording ReferenceDataRequest/IBM_US_Equity+SIE_GY_Equity-PX_LAST-8cedb5ea6acb: XXX has a security error.
     */
    @Test
    public void theSecurityErrorsOfAReferenceAnswerAreReported() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("securities", List.of("IBM US Equity", "SIE GY Equity", "XXX"));
        body.put("fields", List.of("PX_LAST"));
        try (BloombergSession session = new FakeTerminal().connect();
             ResponseStream<Map<String, Object>> rows = session.request("//blp/refdata", "ReferenceDataRequest", body)) {
            assertEquals(1, rows.toList().size());
            List<DataError> errors = rows.errors();
            assertEquals(1, errors.size(), errors.toString());
            assertEquals("XXX", errors.get(0).security());
            assertEquals("BAD_SEC", errors.get(0).category());
        }
    }

    /**
     * Recording IntradayBarRequest/XXX-4c2f9805c769: a response error BAD_SEC, which the typed {@code bars} reports as
     * the security's error.
     */
    @Test
    public void anUnknownSecurityOfAnIntradayRequestIsReportedNotThrown() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("security", "XXX");
        body.put("startDateTime", RecordedWindows.BARS.from());
        body.put("endDateTime", RecordedWindows.BARS.to());
        body.put("eventType", "TRADE");
        body.put("interval", 60);
        body.put("gapFillInitialBar", false);
        body.put("adjustmentNormal", false);
        body.put("adjustmentAbnormal", false);
        body.put("adjustmentSplit", false);
        body.put("adjustmentFollowDPDF", true);
        try (BloombergSession session = new FakeTerminal().connect();
             ResponseStream<Map<String, Object>> rows = session.request("//blp/refdata", "IntradayBarRequest", body)) {
            List<Map<String, Object>> messages = rows.toList();
            assertEquals(1, messages.size());
            assertTrue(messages.get(0).containsKey("responseError"), messages.toString());
            SecurityError error = assertInstanceOf(SecurityError.class, rows.errors().get(0));
            assertEquals("XXX", error.security());
            assertEquals("BAD_SEC", error.category());
        }
    }

    /**
     * A field Bloomberg sends without a value reads null in the message, and costs the answer nothing else.
     */
    @Test
    @Unrecorded("No recorded reference answer holds a field sent without a value")
    public void aFieldSentWithoutAValueReadsNull() {
        Recording.Element security = new Recording.Element("securityData", "SEQUENCE", false, false, null, List.of(
                new Recording.Element("security", "STRING", false, false, JsonNodeFactory.instance.textNode(IBM), null,
                        null),
                new Recording.Element("fieldData", "SEQUENCE", false, false, null, List.of(
                        new Recording.Element("PX_LAST", "FLOAT64", false, true, null, null, null)), null)), null);
        Element response = Recordings.element(new Recording.Element("ReferenceDataResponse", "SEQUENCE", false, false,
                null, List.of(new Recording.Element("securityData", "SEQUENCE", true, false, null, null,
                        List.of(security))), null));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("securities", List.of(IBM));
        body.put("fields", List.of("PX_LAST"));
        try (BloombergSession session = new FakeTerminal().answersInvented(RequestName.REFERENCE_DATA, response).connect();
             ResponseStream<Map<String, Object>> rows = session.request("//blp/refdata", "ReferenceDataRequest", body)) {
            Map<String, Object> fieldData = new LinkedHashMap<>();
            fieldData.put("PX_LAST", null);
            Map<String, Object> block = new LinkedHashMap<>();
            block.put("security", IBM);
            block.put("fieldData", fieldData);
            assertEquals(List.of(Map.of("securityData", List.of(block))), rows.toList());
            assertEquals(List.of(), rows.errors());
        }
    }
}
