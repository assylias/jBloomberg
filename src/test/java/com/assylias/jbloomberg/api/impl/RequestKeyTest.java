package com.assylias.jbloomberg.api.impl;

import com.bloomberglp.blpapi.Datetime;
import com.bloomberglp.blpapi.Element;
import com.bloomberglp.blpapi.Name;
import com.bloomberglp.blpapi.Request;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("unit")
public class RequestKeyTest {

    private static final Name SECURITIES = Name.getName("securities");
    private static final Name FIELDS = Name.getName("fields");
    private static final Name OVERRIDES = Name.getName("overrides");
    private static final Name FIELD_ID = Name.getName("fieldId");
    private static final Name VALUE = Name.getName("value");

    @Test
    public void aRequestOfTheExtractRefusesAnUnknownElementAWrongTypeAndAnUnknownEnumerationValue() {
        Request history = new FakeTerminal().service(ServiceUri.REFERENCE_DATA.uri())
                .createRequest(RequestName.HISTORICAL_DATA.toString());
        Element body = history.asElement();

        assertThrows(Exception.class, () -> body.setElement(Name.getName("notAnElement"), true));
        assertThrows(Exception.class, () -> body.setElement(Name.getName("maxDataPoints"), "two"));
        assertThrows(Exception.class, () -> body.setElement(Name.getName("periodicitySelection"), "HOURLY"));
        body.setElement(Name.getName("periodicitySelection"), "MONTHLY");
    }

    @Test
    public void theKeyDoesNotDependOnTheOrderOfWritesNorOnTheOrderOfOverrides() {
        Request first = reference();
        first.getElement(SECURITIES).appendValue("IBM US Equity");
        first.getElement(FIELDS).appendValue("PX_LAST");
        override(first, "B", "2");
        override(first, "A", "1");
        Request second = reference();
        override(second, "A", "1");
        override(second, "B", "2");
        second.getElement(FIELDS).appendValue("PX_LAST");
        second.getElement(SECURITIES).appendValue("IBM US Equity");

        assertEquals(RequestKey.key(first), RequestKey.key(second));
        assertEquals("""
                ReferenceDataRequest
                service: //blp/refdata
                identity: session
                securities[0] = IBM US Equity
                fields[0] = PX_LAST
                overrides[0].fieldId = A
                overrides[0].value = 1
                overrides[1].fieldId = B
                overrides[1].value = 2
                """,
                RequestKey.canonicalText(first));
    }

    @Test
    public void anyDifferentValueChangesTheKey() {
        Request ibm = reference();
        ibm.getElement(SECURITIES).appendValue("IBM US Equity");
        Request other = reference();
        other.getElement(SECURITIES).appendValue("SIE GY Equity");

        assertNotEquals(RequestKey.key(ibm), RequestKey.key(other));
    }

    @Test
    public void theKeyNamesTheServiceTheRequestWasCreatedFrom() {
        Request info = new FakeTerminal().service(ServiceUri.FIELD_INFORMATION.uri())
                .createRequest(RequestName.FIELD_INFO.toString());
        info.getElement(Name.getName("id")).appendValue("PX_LAST");

        assertTrue(RequestKey.canonicalText(info).startsWith("FieldInfoRequest\nservice: //blp/apiflds\n"),
                RequestKey.canonicalText(info));
    }

    @Test
    public void aRequestSentAsAUserIsNotTheSameRequestAsOneSentAsTheSession() {
        Request request = reference();
        request.getElement(SECURITIES).appendValue("IBM US Equity");

        assertNotEquals(RequestKey.key(request), RequestKey.key(request, true));
        assertTrue(RequestKey.canonicalText(request, true).contains("\nidentity: user\n"),
                RequestKey.canonicalText(request, true));
    }

    @Test
    public void aDateTimeIsSpeltOutInFull() {
        Request bars = new FakeTerminal().service(ServiceUri.REFERENCE_DATA.uri())
                .createRequest(RequestName.INTRADAY_BAR.toString());
        Datetime start = new Datetime(2026, 9, 3, 13, 0, 0, 0);
        start.setTimezoneOffsetMinutes(0);
        bars.asElement().setElement(Name.getName("startDateTime"), start);
        bars.asElement().setElement(Name.getName("endDateTime"), start);

        assertTrue(RequestKey.canonicalText(bars).contains("startDateTime = 2026-09-03T13:00:00.000000000+00:00\n"),
                RequestKey.canonicalText(bars));
    }

    @Test
    public void theRequestSaysWhatItAsksAbout() {
        Request request = reference();
        for (String security : List.of("IBM US Equity", "SIE GY Equity", "VOD LN Equity")) {
            request.getElement(SECURITIES).appendValue(security);
        }
        request.getElement(FIELDS).appendValue("PX_LAST");

        assertEquals(RequestName.REFERENCE_DATA.toString(), RequestKey.operation(request));
        assertEquals(List.of("IBM US Equity", "SIE GY Equity", "VOD LN Equity"), RequestKey.securities(request));
        assertEquals(List.of("PX_LAST"), RequestKey.fields(request));
        assertEquals("IBM US Equity+SIE GY Equity-PX_LAST", RequestKey.shortDescription(request));
    }

    private static Request reference() {
        return new FakeTerminal().service(ServiceUri.REFERENCE_DATA.uri())
                .createRequest(RequestName.REFERENCE_DATA.toString());
    }

    private static void override(Request request, String fieldId, String value) {
        Element override = request.getElement(OVERRIDES).appendElement();
        override.setElement(FIELD_ID, fieldId);
        override.setElement(VALUE, value);
    }
}
