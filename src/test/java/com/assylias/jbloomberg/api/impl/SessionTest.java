package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.Authorisation;
import com.assylias.jbloomberg.api.AuthorisationException;
import com.assylias.jbloomberg.api.Bar;
import com.assylias.jbloomberg.api.Bars;
import com.assylias.jbloomberg.api.BloombergDataException;
import com.assylias.jbloomberg.api.BloombergException;
import com.assylias.jbloomberg.api.BloombergSession;
import com.assylias.jbloomberg.api.Connection;
import com.assylias.jbloomberg.api.ConnectionException;
import com.assylias.jbloomberg.api.DataError;
import com.assylias.jbloomberg.api.Dated;
import com.assylias.jbloomberg.api.Field;
import com.assylias.jbloomberg.api.FieldData;
import com.assylias.jbloomberg.api.FieldError;
import com.assylias.jbloomberg.api.Fields;
import com.assylias.jbloomberg.api.History;
import com.assylias.jbloomberg.api.Identity;
import com.assylias.jbloomberg.api.Missing;
import com.assylias.jbloomberg.api.MissingValueException;
import com.assylias.jbloomberg.api.Ref;
import com.assylias.jbloomberg.api.RequestException;
import com.assylias.jbloomberg.api.RequestTimeoutException;
import com.assylias.jbloomberg.api.ResponseStream;
import com.assylias.jbloomberg.api.Result;
import com.assylias.jbloomberg.api.SecurityError;
import com.assylias.jbloomberg.api.SessionState;
import com.assylias.jbloomberg.api.Subscription;
import com.assylias.jbloomberg.api.SubscriptionEvent;
import com.assylias.jbloomberg.api.SubscriptionOptions;
import com.assylias.jbloomberg.api.Tick;
import com.assylias.jbloomberg.api.TickType;
import com.assylias.jbloomberg.api.Ticks;
import com.assylias.jbloomberg.api.testing.FakeBloombergSession;
import com.bloomberglp.blpapi.Element;
import com.bloomberglp.blpapi.Request;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;

import java.io.IOException;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Ported from {@code DefaultBloombergSessionTest}.
 * <p>
 * Its unit half (bbcomm missing, starting twice, submitting before the session is started, a startup failure, a
 * service that will not open, the authorisation flows) is here, adjusted to the new lifecycle: connecting blocks
 * until the session is started, so "submit before start" cannot be expressed and "connect fails" takes its place.
 * Its terminal half (the tests tagged {@code requires-bloomberg}) is here too, as unit tests, because a request round
 * trip no longer needs a terminal to exercise.
 * <p>
 * Every answer is the one Bloomberg gave to the request the library builds, found by that request's key, with the
 * values a test asserts on substituted into it. The securities, fields, windows and date ranges are therefore pinned,
 * in {@link RecordedWindows} for the ones a request carries as dates, so that the same request finds the same file on
 * every run.
 */
@Tag("unit")
@Timeout(value = 30, unit = TimeUnit.SECONDS)
@SuppressWarnings("deprecation")
public class SessionTest {

    /**
     * The securities the recordings are of: an index for bars, a currency for ticks, and three shares for the
     * reference and historical responses.
     */
    private static final String INDEX = "SPX Index";
    private static final String CURRENCY = "EUR Curncy";
    private static final String EQUITY = "IBM US Equity";
    private static final String OTHER_EQUITY = "SIE GY Equity";
    private static final String THIRD_EQUITY = "VOD LN Equity";

    /**
     * The session sequence recorded by logging a terminal out by hand and logging it back in, with blpapi's restart
     * on: the connection and each service going down and coming back.
     */
    private static final String OUTAGE = OutageRecording.nameOf(OutageRecording.SESSION_NAME, true);

    /**
     * A ticker Bloomberg does not know, and a field it does not know.
     */
    private static final String UNKNOWN_SECURITY = "XXX";
    private static final Field<Double> UNKNOWN_FIELD = Field.of("XXX", Double.class);

    /**
     * The fields of the reference recording that answers for a scalar of each kind: a price, a name and a count.
     */
    private static final List<Field<?>> SEVERAL_FIELDS = List.of(Fields.PX_LAST, Fields.NAME, Fields.EQY_SH_OUT);

    /**
     * The override the recordings carry, which says the currency a price is converted to.
     */
    private static final String CURRENCY_OVERRIDE = "EQY_FUND_CRNCY";

    /**
     * What the field search asks for: a mnemonic, which Bloomberg answers with the fields spelled after it.
     */
    private static final String SEARCH = "PX_LAST";

    /**
     * Hourly bars over a window, which is the request every bar recording answers.
     */
    private static Bars hourly(RecordedWindows.Window window) {
        return Bars.between(window.from(), window.to(), Duration.ofHours(1));
    }

    /**
     * The week of daily history every historical recording answers.
     */
    private static History week() {
        return History.between(RecordedWindows.HISTORY.from(), RecordedWindows.HISTORY.to());
    }

    /**
     * The overrides a request carries, as field id to value.
     */
    private static Map<String, String> overridesOf(Request request) {
        Element overrides = request.asElement().getElement("overrides");
        Map<String, String> values = new LinkedHashMap<>();
        for (int i = 0; i < overrides.numValues(); i++) {
            Element override = overrides.getValueAsElement(i);
            values.put(override.getElementAsString("fieldId"), override.getElementAsString("value"));
        }
        return values;
    }

    /**
     * The error a call reports for a security whose record it could not build.
     */
    private static FieldError missingValueFor(Result<?> result, String security) {
        return result.fieldErrors().stream()
                .filter(error -> security.equals(error.security()) && "MISSING_VALUE".equals(error.category()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("No missing value reported for " + security + " in " + result.errors()));
    }

    private static SecurityError errorFor(Result<?> result, String security) {
        return result.securityErrors().stream()
                .filter(error -> security.equals(error.security()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("No error for " + security + " in " + result.errors()));
    }

    // ---- connecting -----------------------------------------------------------------------------------------------

    @Test
    public void connectBlocksUntilTheSessionIsStarted() {
        try (BloombergSession session = new FakeTerminal().connect()) {
            assertEquals(SessionState.STARTED, session.state());
        }
    }

    /**
     * Was {@code testStart_noBbComm}. bbcomm is only started when the connection asks for it and the terminal is on
     * this machine, which is the change: 3.x started it for every local session whether the caller wanted it or not.
     */
    @Test
    public void connectFailsWhenBbcommCannotBeStarted() {
        Connection connection = Connection.desktop().autoStartBbcomm(true);
        ConnectionException e = assertThrows(ConnectionException.class,
                () -> Sessions.connect(connection, (options, handler) -> new FakeTerminal().session(), null, (host, deadline) -> {
                    throw new ConnectionException("bbcomm could not be started", null);
                }));
        assertTrue(e.getMessage().matches(".*bbcomm.*"), e.getMessage());
    }

    /**
     * Was {@code testSubmit_SessionStartupFailure}: a session that Bloomberg refuses to start is not a session, so
     * connecting fails instead of every later request failing.
     */
    @Test
    public void connectFailsWhenBloombergRefuses() {
        ConnectionException e = assertThrows(ConnectionException.class, () -> new FakeTerminal().startupFails().connect());
        assertTrue(e.getMessage().matches(".*[Ss]ession.*"), e.getMessage());
    }

    /**
     * Was {@code testSubmit_SessionThrows}.
     */
    @Test
    public void connectFailsWhenTheBloombergApiThrows() {
        ConnectionException e = assertThrows(ConnectionException.class,
                () -> new FakeTerminal().startThrows(new IOException("no route to host")).connect());
        assertInstanceOf(IOException.class, e.getCause());
    }

    @Test
    public void connectingTwiceMakesTwoSessions() throws Exception {
        FakeTerminal terminal = new FakeTerminal();
        try (BloombergSession first = terminal.connect(); BloombergSession second = terminal.connect()) {
            assertEquals(SessionState.STARTED, first.state());
            assertEquals(SessionState.STARTED, second.state());
            assertEquals(2, terminal.starts());
        }
    }

    @Test
    public void everyStateChangeReachesTheListener() throws Exception {
        List<SessionState> states = new CopyOnWriteArrayList<>();
        FakeTerminal terminal = new FakeTerminal();
        try (BloombergSession session = terminal.connect(
                Connection.desktop().onStateChange(change -> states.add(change.state())))) {
            terminal.pushState(OutageRecording.nameOf(OutageRecording.SESSION_NAME, false), "SessionConnectionUp");
            assertEquals(SessionState.CONNECTION_UP, session.state());
        }
        assertTrue(states.contains(SessionState.STARTING), states.toString());
        assertTrue(states.contains(SessionState.STARTED), states.toString());
        assertTrue(states.contains(SessionState.CONNECTION_UP), states.toString());
        assertEquals(SessionState.TERMINATED, states.get(states.size() - 1));
    }

    @Test
    public void aConnectionGoingDownReachesTheListener() throws Exception {
        List<SessionState> states = new CopyOnWriteArrayList<>();
        FakeTerminal terminal = new FakeTerminal();
        try (BloombergSession session = terminal.connect(
                Connection.desktop().onStateChange(change -> states.add(change.state())))) {
            terminal.pushState(OUTAGE, "SessionConnectionDown");
            assertEquals(SessionState.CONNECTION_DOWN, session.state());
        }
        assertTrue(states.contains(SessionState.CONNECTION_DOWN), states.toString());
        assertEquals(SessionState.TERMINATED, states.get(states.size() - 1));
    }

    /**
     * The same outage takes each service down and brings it back up. That is the connection's own news said once per
     * service, and the session is told it by its session status, so a service status changes nothing.
     */
    @Test
    public void aServiceGoingDownAndComingBackChangesNothing() throws Exception {
        List<SessionState> states = new CopyOnWriteArrayList<>();
        FakeTerminal terminal = new FakeTerminal();
        try (BloombergSession session = terminal.connect(
                Connection.desktop().onStateChange(change -> states.add(change.state())))) {
            ((DefaultSession) session).awaitDelivery();
            int said = states.size();

            terminal.pushState(OUTAGE, "ServiceDown");
            terminal.pushState(OUTAGE, "ServiceUp");
            ((DefaultSession) session).awaitDelivery();

            assertEquals(said, states.size(), states.toString());
            assertEquals(SessionState.STARTED, session.state());
        }
    }

    @Test
    public void closingStopsTheBloombergSession() throws Exception {
        FakeTerminal terminal = new FakeTerminal();
        BloombergSession session = terminal.connect();
        session.close();

        assertEquals(1, terminal.stops());
        assertEquals(SessionState.TERMINATED, session.state());
    }

    @Test
    public void closingTwiceStopsTheBloombergSessionOnce() throws Exception {
        FakeTerminal terminal = new FakeTerminal();
        BloombergSession session = terminal.connect();
        session.close();
        session.close();

        assertEquals(1, terminal.stops());
    }

    @Test
    public void aClosedSessionRefusesRequests() {
        BloombergSession session = new FakeTerminal().connect();
        session.close();

        IllegalStateException e = assertThrows(IllegalStateException.class, () -> session.get(EQUITY, Fields.PX_LAST));
        assertTrue(e.getMessage().matches(".*closed.*"), e.getMessage());
    }

    /**
     * Was {@code testSubmit_ServiceNotOpened}.
     */
    @Test
    public void aServiceThatWillNotOpenIsAnError() {
        try (BloombergSession session = new FakeTerminal().serviceDoesNotOpen().connect()) {
            BloombergException e = assertThrows(BloombergException.class,
                    () -> session.get(List.of(EQUITY), List.of(Fields.PX_LAST)));
            assertTrue(e.getMessage().contains("could not be opened"), e.getMessage());
        }
    }

    /**
     * Was {@code testSubmit_ServiceThrows}.
     */
    @Test
    public void aServiceThatThrowsIsAnError() {
        try (BloombergSession session = new FakeTerminal().openServiceThrows(new IllegalStateException("down")).connect()) {
            assertThrows(IllegalStateException.class, () -> session.get(List.of(EQUITY), List.of(Fields.PX_LAST)));
        }
    }

    // ---- reference data -------------------------------------------------------------------------------------------

    @Test
    public void aReferenceRequestRoundTrip() {
        FakeTerminal terminal = new FakeTerminal()
                .answers(RequestName.REFERENCE_DATA, values -> values.set(EQUITY, "PX_LAST", 123.5));

        try (BloombergSession session = terminal.connect()) {
            Result<Map<String, FieldData>> result = session.get(List.of(EQUITY), List.of(Fields.PX_LAST));
            assertEquals(123.5, result.value().get(EQUITY).get(Fields.PX_LAST));
            assertTrue(result.isComplete());
        }
    }

    /**
     * Single-security calls are strict: the value itself, or an exception.
     */
    @Test
    public void aSingleSecurityAndFieldGetsTheValueItself() {
        FakeTerminal terminal = new FakeTerminal()
                .answers(RequestName.REFERENCE_DATA, values -> values.set(EQUITY, "PX_LAST", 123.5));

        try (BloombergSession session = terminal.connect()) {
            assertEquals(123.5, session.get(EQUITY, Fields.PX_LAST));
            assertEquals(123.5, session.get(EQUITY, SEVERAL_FIELDS).get(Fields.PX_LAST));
        }
    }

    record Price(double pxLast) {}

    @Test
    public void aRecordRequestAsksForItsComponentsFields() {
        FakeTerminal terminal = new FakeTerminal()
                .answers(RequestName.REFERENCE_DATA, values -> values.set(EQUITY, "PX_LAST", 123.5));

        try (BloombergSession session = terminal.connect()) {
            assertEquals(new Price(123.5), session.get(EQUITY, Price.class));
        }
    }

    /**
     * The point of the redesign: a security Bloomberg says nothing about is an error, not a key that is quietly
     * absent. An ETL that loses a ticker hears about it the same night. Its block is taken out of the recording;
     * no recording shows Bloomberg leaving a security out, which is why the test carries the label.
     */
    @Test
    @Unrecorded("No recording shows Bloomberg leaving a security out of a response: the block is removed to see how the "
            + "library reports a security it hears nothing about")
    public void aSecurityWithNoAnswerAtAllIsReportedAsAnError() {
        FakeTerminal terminal = new FakeTerminal().answers(RequestName.REFERENCE_DATA, values -> values
                .set(EQUITY, "PX_LAST", 123.5)
                .remove(OTHER_EQUITY));

        try (BloombergSession session = terminal.connect()) {
            Result<Map<String, FieldData>> result =
                    session.get(List.of(EQUITY, OTHER_EQUITY, UNKNOWN_SECURITY), List.of(Fields.PX_LAST));

            assertFalse(result.isComplete());
            assertEquals("NO_DATA", errorFor(result, OTHER_EQUITY).category());
            assertEquals("BAD_SEC", errorFor(result, UNKNOWN_SECURITY).category(), "what Bloomberg did report");
            assertEquals(123.5, result.value().get(EQUITY).get(Fields.PX_LAST));
        }
    }

    /**
     * The same report from the record forms of the collection call, with and without options. Replays
     * {@code ReferenceDataRequest/IBM_US_Equity+SIE_GY_Equity-PX_LAST-4b4257d6b42b} with the {@code SIE GY Equity}
     * block removed.
     */
    @Test
    @Unrecorded("No recording shows Bloomberg leaving a security out of a response: the block is removed to see how the "
            + "library reports a security it hears nothing about")
    public void aSecurityWithNoAnswerIsReportedByEveryReferenceForm() {
        FakeTerminal terminal = new FakeTerminal().answers(RequestName.REFERENCE_DATA, values -> values
                .set(EQUITY, "PX_LAST", 123.5)
                .remove(OTHER_EQUITY));
        List<String> securities = List.of(EQUITY, OTHER_EQUITY);

        try (BloombergSession session = terminal.connect()) {
            Result<Map<String, Price>> records = session.get(securities, Price.class);
            assertEquals(new Price(123.5), records.value().get(EQUITY));
            assertEquals("NO_DATA", errorFor(records, OTHER_EQUITY).category());

            Result<Map<String, Price>> withOptions = session.get(securities, Price.class, Ref.defaults());
            assertEquals(new Price(123.5), withOptions.value().get(EQUITY));
            assertEquals("NO_DATA", errorFor(withOptions, OTHER_EQUITY).category());

            Result<Map<String, FieldData>> rows = session.get(securities, List.of(Fields.PX_LAST), Ref.defaults());
            assertEquals(123.5, rows.value().get(EQUITY).get(Fields.PX_LAST));
            assertEquals("NO_DATA", errorFor(rows, OTHER_EQUITY).category());
        }
    }

    /**
     * A value Bloomberg does not return costs its own security its place in the answer and no other security
     * anything: the collection call reports it and carries on. Replays
     * {@code ReferenceDataRequest/IBM_US_Equity+SIE_GY_Equity-PX_LAST-4b4257d6b42b} with the {@code PX_LAST} of
     * {@code IBM US Equity} taken out of its {@code fieldData}, which is how Bloomberg omits a value.
     */
    @Test
    public void aMissingRequiredValueLeavesOutOnlyItsOwnSecurity() {
        FakeTerminal terminal = new FakeTerminal().answers(RequestName.REFERENCE_DATA, values -> values
                .remove(EQUITY, "PX_LAST")
                .set(OTHER_EQUITY, "PX_LAST", 123.5));

        try (BloombergSession session = terminal.connect()) {
            Result<Map<String, Price>> result = session.get(List.of(EQUITY, OTHER_EQUITY), Price.class);

            assertEquals(new Price(123.5), result.value().get(OTHER_EQUITY), "the other security answers as it would have");
            assertFalse(result.value().containsKey(EQUITY));
            assertEquals(1, result.errors().size());
            FieldError error = result.fieldErrors().get(0);
            assertEquals("MISSING_VALUE", error.category());
            assertEquals(EQUITY, error.security());
            assertEquals("PX_LAST", error.field().name());
        }
    }

    /**
     * Single-security calls stay strict: with nothing to return they throw, and say which field was missing. Replays
     * {@code ReferenceDataRequest/IBM_US_Equity-PX_LAST-bb1d557af20d} with its {@code PX_LAST} taken out.
     */
    @Test
    public void aMissingRequiredValueStillThrowsForASingleSecurity() {
        FakeTerminal terminal = new FakeTerminal()
                .answers(RequestName.REFERENCE_DATA, values -> values.remove(EQUITY, "PX_LAST"));

        try (BloombergSession session = terminal.connect()) {
            MissingValueException e = assertThrows(MissingValueException.class, () -> session.get(EQUITY, Price.class));

            assertEquals(EQUITY, e.security());
            assertEquals("PX_LAST", e.field().name());
        }
    }

    @Test
    @Unrecorded("No recording shows Bloomberg leaving a security out of a response: the block is removed to see how the "
            + "library reports a security it hears nothing about")
    public void aMissingSingleValueSaysWhy() {
        FakeTerminal terminal = new FakeTerminal()
                .answers(RequestName.REFERENCE_DATA, values -> values.remove(EQUITY));

        try (BloombergSession session = terminal.connect()) {
            BloombergDataException e = assertThrows(BloombergDataException.class,
                    () -> session.get(EQUITY, Fields.PX_LAST));
            assertFalse(e instanceof MissingValueException, "a security Bloomberg said nothing about is not a missing value");
            assertEquals(EQUITY, e.errors().get(0).security());
            assertEquals("NO_DATA", e.errors().get(0).category());
        }
    }

    @Test
    @Unrecorded("No recording shows Bloomberg leaving a security out of a response: the block is removed to see how the "
            + "library reports a security it hears nothing about")
    public void aMissingSingleRecordThrowsWithTheErrors() {
        FakeTerminal terminal = new FakeTerminal()
                .answers(RequestName.REFERENCE_DATA, values -> values.remove(EQUITY));

        try (BloombergSession session = terminal.connect()) {
            BloombergDataException e = assertThrows(BloombergDataException.class,
                    () -> session.get(EQUITY, Price.class));
            assertEquals("NO_DATA", e.errors().get(0).category());
        }
    }

    /**
     * Was {@code testParse_NoTickerErrorResponse}: Bloomberg rejecting the request itself, as opposed to one of its
     * securities. The library refuses to build a request that names no security, so the one that provokes the
     * refusal goes out through the any-request path.
     */
    @Test
    public void aResponseErrorFailsTheRequest() {
        try (BloombergSession session = new FakeTerminal().connect()) {
            RequestException e = assertThrows(RequestException.class, () -> {
                try (ResponseStream<Map<String, Object>> rows = session.request(ServiceUri.REFERENCE_DATA.uri(),
                        RequestName.REFERENCE_DATA.toString(), Map.of("fields", List.of(Fields.PX_LAST.name())))) {
                    rows.forEach(row -> { });
                }
            });
            assertEquals("BAD_ARGS", e.category());
        }
    }

    @Test
    public void requestOverridesAreSentWithTheRequest() {
        FakeTerminal terminal = new FakeTerminal();

        try (BloombergSession session = terminal.connect()) {
            session.get(List.of(EQUITY), List.of(Fields.CRNCY_ADJ_PX_LAST), Ref.defaults().override(CURRENCY_OVERRIDE, "USD"));

            assertEquals(1, terminal.sent().size());
            assertEquals(Map.of(CURRENCY_OVERRIDE, "USD"), overridesOf(terminal.sent().get(0)));
        }
    }

    /**
     * Bloomberg has no per-field overrides on the wire. Two handles for the same field with different overrides
     * cannot travel in one request without one silently taking the other's value, so they travel in two, and each
     * gets its own answer.
     */
    @Test
    public void fieldsWithDifferentOverridesAreSeparateRequests() {
        Field<Double> inDollars = Fields.CRNCY_ADJ_PX_LAST.override(CURRENCY_OVERRIDE, "USD");
        Field<Double> inEuros = Fields.CRNCY_ADJ_PX_LAST.override(CURRENCY_OVERRIDE, "EUR");
        FakeTerminal terminal = new FakeTerminal();

        try (BloombergSession session = terminal.connect()) {
            FieldData row = session.get(EQUITY, List.of(inDollars, inEuros, Fields.PX_LAST));

            assertEquals(3, terminal.sent().size(), "one request per override set, and one for the field without any");
            assertNotNull(row.get(inDollars));
            assertNotNull(row.get(inEuros), "the second handle gets its own answer rather than nothing");
            assertEquals(Map.of(CURRENCY_OVERRIDE, "USD"), overridesOf(terminal.sent().get(0)));
            assertEquals(Map.of(CURRENCY_OVERRIDE, "EUR"), overridesOf(terminal.sent().get(1)));
        }
    }

    /**
     * A field that overrides a key the request also overrides, with another value, cannot be answered as either
     * expects: the call is refused before anything is sent, naming the key and both values.
     */
    @Test
    public void aFieldAndTheRequestOverridingOneKeyWithTwoValuesAreRefused() {
        Field<Double> inEuros = Fields.CRNCY_ADJ_PX_LAST.override("eqy_fund_crncy", "EUR");
        FakeTerminal terminal = new FakeTerminal();

        try (BloombergSession session = terminal.connect()) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> session.get(
                    List.of(EQUITY), List.of(inEuros), Ref.defaults().override(CURRENCY_OVERRIDE, "USD")));
            assertTrue(e.getMessage().contains(CURRENCY_OVERRIDE) && e.getMessage().contains("EUR")
                    && e.getMessage().contains("USD"), e.getMessage());
            assertEquals(List.of(), terminal.sent());

            session.get(List.of(EQUITY), List.of(inEuros), Ref.defaults().override(CURRENCY_OVERRIDE, "EUR"));
            assertEquals(Map.of(CURRENCY_OVERRIDE, "EUR"), overridesOf(terminal.sent().get(0)),
                    "the same value on both is one override, sent once");
        }
    }

    /**
     * Two handles for the same field with different scales share a request and both receive the value.
     */
    @Test
    public void fieldsThatDifferOnlyByScaleShareARequestAndBothGetValues() {
        Field<Double> millions = Fields.EQY_SH_OUT;
        Field<Double> shares = Fields.EQY_SH_OUT.scaled(1e6);
        FakeTerminal terminal = new FakeTerminal()
                .answers(RequestName.REFERENCE_DATA, values -> values.set(EQUITY, "EQY_SH_OUT", 900.5));

        try (BloombergSession session = terminal.connect()) {
            FieldData row = session.get(EQUITY, List.of(Fields.PX_LAST, Fields.NAME, millions, shares));

            assertEquals(1, terminal.sent().size());
            assertEquals(900.5, row.get(millions));
            assertEquals(900_500_000d, row.get(shares));
        }
    }

    // ---- history --------------------------------------------------------------------------------------------------

    @Test
    public void aHistoricalRequestRoundTrip() {
        FakeTerminal terminal = new FakeTerminal().answers(RequestName.HISTORICAL_DATA, values -> values
                .set(EQUITY, RecordedWindows.HISTORY.from(), "PX_LAST", 123.5)
                .set(EQUITY, RecordedWindows.HISTORY.from().plusDays(1), "PX_LAST", 125.5));

        try (BloombergSession session = terminal.connect()) {
            NavigableMap<LocalDate, Double> series = session.history(EQUITY, Fields.PX_LAST, week());

            assertEquals(5, series.size(), "the trading days of the week asked for");
            assertEquals(123.5, series.get(RecordedWindows.HISTORY.from()));
            assertEquals(125.5, series.get(RecordedWindows.HISTORY.from().plusDays(1)));
        }
    }

    @Test
    public void aHistoricalRequestForAnUnknownSecurityThrows() {
        try (BloombergSession session = new FakeTerminal().connect()) {
            History options = week();
            BloombergDataException e = assertThrows(BloombergDataException.class,
                    () -> session.history(UNKNOWN_SECURITY, Fields.PX_LAST, options));
            assertEquals("BAD_SEC", e.errors().get(0).category());
            assertThrows(BloombergDataException.class, () -> session.history(UNKNOWN_SECURITY, Price.class, options));
        }
    }

    /**
     * A record whose every field Bloomberg refuses gives no date at all: the single-security call throws with
     * Bloomberg's error, as the field form does, rather than return an empty series that reads as "no data in the
     * range". Replays {@code HistoricalDataRequest/IBM_US_Equity-NAME-f3b0847cd82e}, where NAME is not a historical
     * field.
     */
    @Test
    public void aSingleSecurityHistoryWhoseEveryFieldIsRefusedThrows() {
        record OnlyName(@Nullable String name) {}

        try (BloombergSession session = new FakeTerminal().connect()) {
            BloombergDataException e = assertThrows(BloombergDataException.class,
                    () -> session.history(EQUITY, OnlyName.class, week()));

            FieldError refused = assertInstanceOf(FieldError.class, e.errors().get(0));
            assertEquals("NAME", refused.field().name());
            assertEquals("BAD_FLD", refused.category());
            assertEquals("NOT_APPLICABLE_TO_HIST_DATA", refused.subcategory());
        }
    }

    /**
     * A value a single-security history cannot read is never a date dropped in silence, by either form: the call
     * throws with the error, which names the date. Replays the week of {@code IBM US Equity} with one price that is
     * not a whole number and four that are, read as an {@code Integer}.
     */
    @Test
    public void aSingleSecurityHistoryWithAnUnreadableValueThrowsNamingTheDate() {
        record WholePrice(@Nullable Integer pxLast) {}
        LocalDate unreadable = RecordedWindows.HISTORY.from();
        FakeTerminal terminal = new FakeTerminal().answers(RequestName.HISTORICAL_DATA, values -> {
            values.set(EQUITY, unreadable, "PX_LAST", 123.5);
            for (int day = 1; day < 5; day++) values.set(EQUITY, unreadable.plusDays(day), "PX_LAST", 124.0 + day);
        });

        try (BloombergSession session = terminal.connect()) {
            for (Executable call : List.<Executable>of(
                    () -> session.history(EQUITY, Field.of("PX_LAST", Integer.class), week()),
                    () -> session.history(EQUITY, WholePrice.class, week()))) {
                BloombergDataException e = assertThrows(BloombergDataException.class, call);

                FieldError error = assertInstanceOf(FieldError.class, e.errors().get(0));
                assertEquals("BAD_RESPONSE", error.category());
                assertEquals(List.of(unreadable), error.dates());
            }
        }
    }

    /**
     * Every series is a read-only view, whichever form returned it.
     */
    @Test
    public void historySeriesCannotBeModified() {
        try (BloombergSession session = new FakeTerminal().connect()) {
            NavigableMap<LocalDate, Price> byRecord = session.history(EQUITY, Price.class, week());
            NavigableMap<LocalDate, Double> byField = session.history(EQUITY, Fields.PX_LAST, week());
            Map<String, NavigableMap<LocalDate, Price>> records = session.history(List.of(EQUITY), Price.class, week()).value();

            assertThrows(UnsupportedOperationException.class, () -> byRecord.put(LocalDate.MAX, new Price(1.0)));
            assertThrows(UnsupportedOperationException.class, () -> byField.put(LocalDate.MAX, 1.0));
            assertThrows(UnsupportedOperationException.class, () -> records.get(EQUITY).put(LocalDate.MAX, new Price(1.0)));
            assertThrows(UnsupportedOperationException.class, () -> records.remove(EQUITY));
        }
    }

    /**
     * An answer over securities lists them in the order they were asked for, whatever order Bloomberg answered in, and
     * then any it was not asked for.
     */
    @Test
    public void anAnswerOverSecuritiesKeepsTheRequestOrder() {
        Map<String, Double> answered = new LinkedHashMap<>();
        answered.put(THIRD_EQUITY, 3.0);
        answered.put("OTHER Equity", 4.0);
        answered.put(EQUITY, 1.0);
        answered.put(OTHER_EQUITY, 2.0);

        Result<Map<String, Double>> result = DefaultSession.complete(new Result<>(answered, List.of()),
                List.of(EQUITY, OTHER_EQUITY, THIRD_EQUITY));

        assertEquals(List.of(EQUITY, OTHER_EQUITY, THIRD_EQUITY, "OTHER Equity"), List.copyOf(result.value().keySet()));
        assertThrows(UnsupportedOperationException.class, () -> result.value().remove(EQUITY));
    }

    /**
     * The history paths report an absent security the way the reference path does. Replays
     * {@code HistoricalDataRequest/IBM_US_Equity+SIE_GY_Equity-PX_LAST-d2f99946738a}, the week of three securities,
     * with the {@code VOD LN Equity} block removed; the same answer serves the field form and the record form, since
     * both send the same request.
     */
    @Test
    @Unrecorded("No recording shows Bloomberg leaving a security out of a response: the block is removed to see how the "
            + "library reports a security it hears nothing about")
    public void aSecurityWithNoAnswerIsReportedByEveryHistoryForm() {
        FakeTerminal terminal = new FakeTerminal()
                .answers(RequestName.HISTORICAL_DATA, values -> values.remove(THIRD_EQUITY));
        List<String> securities = List.of(EQUITY, OTHER_EQUITY, THIRD_EQUITY);

        try (BloombergSession session = terminal.connect()) {
            Result<Map<String, NavigableMap<LocalDate, Double>>> series = session.history(securities, Fields.PX_LAST, week());
            assertEquals(5, series.value().get(EQUITY).size(), "the securities that answered still carry their data");
            assertEquals("NO_DATA", errorFor(series, THIRD_EQUITY).category());

            Result<Map<String, NavigableMap<LocalDate, Price>>> records =
                    session.history(securities, Price.class, week());
            assertEquals(5, records.value().get(EQUITY).size());
            assertEquals("NO_DATA", errorFor(records, THIRD_EQUITY).category());
        }
    }

    /**
     * A record of a history is one date, so a field Bloomberg refuses costs the dates its record needs it on and
     * nothing more: the security keeps its place in the answer, with whatever dates did map, and Bloomberg's own error
     * says why, once, in every form. The single-security call throws a missing value carrying that error and the date.
     * <p>
     * Replays {@code HistoricalDataRequest/IBM_US_Equity-PX_LAST+DVD_HIST-3039a9be157e} as it was recorded: XXX is
     * refused as not a historical field, so the one row carries a date and a price and no value for XXX.
     */
    @Test
    public void aRefusedRequiredFieldLeavesOutOnlyItsOwnRowsAndIsReportedOnce() {
        record PriceAndRefusedField(double pxLast, List<Fields.Dividend> dvdHist,
                                    @Field.Name("XXX") double refused) {}
        History asOf = History.between(RecordedWindows.AS_OF, RecordedWindows.AS_OF)
                .fill(History.Fill.PREVIOUS_VALUE)
                .days(History.Days.ALL_CALENDAR_DAYS);

        try (BloombergSession session = new FakeTerminal().connect()) {
            Result<Map<String, NavigableMap<LocalDate, PriceAndRefusedField>>> result =
                    session.history(List.of(EQUITY), PriceAndRefusedField.class, asOf);

            assertTrue(result.value().containsKey(EQUITY), "the security keeps its place and its other dates");
            assertTrue(result.value().get(EQUITY).isEmpty(), "the row with no value for XXX is left out");
            assertEquals(List.of("BAD_FLD DVD_HIST", "BAD_FLD XXX"), described(result.errors()));

            List<Dated<PriceAndRefusedField>> rows = new ArrayList<>();
            List<DataError> streamed;
            try (ResponseStream<Dated<PriceAndRefusedField>> stream = session.historyStream(List.of(EQUITY), PriceAndRefusedField.class, asOf)) {
                stream.forEach(rows::add);
                streamed = stream.errors();
            }
            assertTrue(rows.isEmpty());
            assertEquals(List.of("BAD_FLD DVD_HIST", "BAD_FLD XXX"), described(streamed));

            MissingValueException e = assertThrows(MissingValueException.class,
                    () -> session.history(EQUITY, PriceAndRefusedField.class, asOf));
            assertEquals("XXX", e.field().name());
            assertEquals(RecordedWindows.AS_OF, e.date());
            assertEquals("NOT_APPLICABLE_TO_HIST_DATA", e.reason().subcategory());
        }
    }

    private static List<String> described(List<DataError> errors) {
        return errors.stream().map(e -> e.category() + (e instanceof FieldError f ? " " + f.field().name() : "")).sorted().toList();
    }

    /**
     * A value Bloomberg sends on some dates and not on others costs a record history the dates without it, and one
     * error names the field and every such date.
     */
    @Test
    public void aValueMissingOnSomeDatesIsReportedOnceWithItsDates() {
        record PriceAndVolume(double pxLast, double volume) {}
        LocalDate first = LocalDate.of(2026, 1, 5);
        FakeBloombergSession session = new FakeBloombergSession()
                .history(EQUITY, Fields.PX_LAST, Map.of(first, 10.0, first.plusDays(1), 11.0, first.plusDays(2), 12.0,
                        first.plusDays(3), 13.0))
                .history(EQUITY, Field.of("VOLUME", Double.class), Map.of(first, 100.0, first.plusDays(3), 103.0));
        History days = History.between(first, first.plusDays(3));

        Result<Map<String, NavigableMap<LocalDate, PriceAndVolume>>> result =
                session.history(List.of(EQUITY), PriceAndVolume.class, days);

        assertEquals(List.of(first, first.plusDays(3)), List.copyOf(result.value().get(EQUITY).keySet()));
        assertEquals(1, result.errors().size(), result.errors().toString());
        FieldError missing = missingValueFor(result, EQUITY);
        assertEquals("VOLUME", missing.field().name());
        assertEquals(List.of(first.plusDays(1), first.plusDays(2)), missing.dates());

        MissingValueException e = assertThrows(MissingValueException.class,
                () -> session.history(EQUITY, PriceAndVolume.class, days));
        assertEquals(first.plusDays(1), e.date());
        assertNull(e.reason());
    }

    static volatile double refusedPrice = Double.NaN;

    record Guarded(double pxLast) {
        Guarded {
            if (pxLast == refusedPrice) throw new IllegalArgumentException("refused " + pxLast);
        }
    }

    /**
     * A record whose constructor refuses the values of one security costs that security alone its place in a
     * collection call, which reports why; the single-security call throws that error. Replays
     * {@code ReferenceDataRequest/IBM_US_Equity+SIE_GY_Equity-PX_LAST-4b4257d6b42b}.
     */
    @Test
    public void aRecordThatRefusesOneSecuritysValuesCostsOnlyThatSecurity() {
        FakeTerminal terminal = new FakeTerminal().answers(RequestName.REFERENCE_DATA, values -> values
                .set(EQUITY, "PX_LAST", 123.5)
                .set(OTHER_EQUITY, "PX_LAST", -1.0));
        refusedPrice = -1.0;
        try (BloombergSession session = terminal.connect()) {
            Result<Map<String, Guarded>> result = session.get(List.of(EQUITY, OTHER_EQUITY), Guarded.class);

            assertEquals(Map.of(EQUITY, new Guarded(123.5)), result.value());
            SecurityError refused = errorFor(result, OTHER_EQUITY);
            assertEquals("BAD_RESPONSE", refused.category());
            assertTrue(refused.message().contains("refused -1.0"), refused.message());
        } finally {
            refusedPrice = Double.NaN;
        }
    }

    /**
     * With {@link Missing#NAN}, the same row maps, with NaN where Bloomberg sent no value. Replays the same recording.
     */
    @Test
    public void missingNanFillsTheRowOfAHistory() {
        record PriceAndRefusedField(double pxLast, List<Fields.Dividend> dvdHist,
                                    @Field.Name("XXX") double refused) {}
        History asOf = History.between(RecordedWindows.AS_OF, RecordedWindows.AS_OF)
                .fill(History.Fill.PREVIOUS_VALUE)
                .days(History.Days.ALL_CALENDAR_DAYS)
                .missing(Missing.NAN);

        try (BloombergSession session = new FakeTerminal().connect()) {
            NavigableMap<LocalDate, PriceAndRefusedField> rows = session.history(EQUITY, PriceAndRefusedField.class, asOf);

            assertEquals(1, rows.size());
            PriceAndRefusedField row = rows.firstEntry().getValue();
            assertFalse(Double.isNaN(row.pxLast()));
            assertTrue(Double.isNaN(row.refused()));
        }
    }

    // ---- intraday -------------------------------------------------------------------------------------------------

    @Test
    public void aBarRequestRoundTrip() {
        FakeTerminal terminal = new FakeTerminal().answers(RequestName.INTRADAY_BAR, bars -> bars.set(0, "close", 4.0));

        try (BloombergSession session = terminal.connect()) {
            List<Bar> bars = session.bars(INDEX, hourly(RecordedWindows.BARS));

            assertFalse(bars.isEmpty());
            assertEquals(4, bars.get(0).close());
            assertFalse(bars.get(0).time().isBefore(RecordedWindows.BARS.from()));
        }
    }

    @Test
    public void aBarRequestForAnUnknownSecurityThrows() {
        try (BloombergSession session = new FakeTerminal().connect()) {
            Bars options = hourly(RecordedWindows.BARS);
            BloombergDataException e = assertThrows(BloombergDataException.class,
                    () -> session.bars(UNKNOWN_SECURITY, options));
            assertEquals(UNKNOWN_SECURITY, e.errors().get(0).security());
        }
    }

    @Test
    public void aTickRequestForAnUnknownSecurityThrowsOnIteration() {
        Ticks options = Ticks.between(RecordedWindows.TICKS.from(), RecordedWindows.TICKS.to(), TickType.TRADE);

        try (BloombergSession session = new FakeTerminal().connect()) {
            BloombergDataException e = assertThrows(BloombergDataException.class, () -> {
                for (Tick ignored : session.ticks(UNKNOWN_SECURITY, options)) {
                    // never reached
                }
            });
            assertEquals(UNKNOWN_SECURITY, e.errors().get(0).security());
            assertEquals("BAD_SEC", e.errors().get(0).category());
        }
    }

    @Test
    public void aTickRequestRoundTrip() {
        FakeTerminal terminal = new FakeTerminal();
        Ticks options = Ticks.between(RecordedWindows.TICKS.from(), RecordedWindows.TICKS.to(), TickType.TRADE);

        try (BloombergSession session = terminal.connect();
             ResponseStream<Tick> rows = session.ticks(CURRENCY, options)) {
            List<Tick> ticks = rows.stream().toList();

            assertEquals(1, terminal.sent().size());
            assertFalse(ticks.isEmpty());
            for (int i = 1; i < ticks.size(); i++) {
                assertFalse(ticks.get(i).time().isBefore(ticks.get(i - 1).time()));
            }
        }
    }

    @Test
    public void ticksStream() {
        FakeTerminal terminal = new FakeTerminal();
        Ticks options = Ticks.between(RecordedWindows.TICKS.from(), RecordedWindows.TICKS.to(), TickType.TRADE);

        try (BloombergSession session = terminal.connect();
             ResponseStream<Tick> rows = session.ticks(CURRENCY, options)) {
            List<Tick> ticks = new ArrayList<>();
            rows.forEach(ticks::add);
            assertFalse(ticks.isEmpty());
        }
    }

    @Test
    public void dynamicFieldDataSubscriptionAcceptsTypedFieldCollections() throws Exception {
        FakeTerminal terminal = new FakeTerminal();
        Field<Double> askSize = Field.of("ASK_SIZE", Double.class);
        List<Field<Double>> fields = List.of(Fields.LAST_PRICE, Fields.ASK, askSize);
        CountDownLatch received = new CountDownLatch(1);
        List<FieldData> snapshots = new CopyOnWriteArrayList<>();

        try (BloombergSession session = terminal.connect();
             Subscription<FieldData> sub = session.subscribe(List.of("ESA Index"), fields, SubscriptionOptions.defaults(), event -> {
                 if (event instanceof SubscriptionEvent.Update<FieldData> update) {
                     snapshots.add(update.snapshot());
                     received.countDown();
                 }
             })) {
            terminal.push(terminal.correlationIdOf("ESA Index"), quote -> quote
                    .set("LAST_PRICE", 4246.59)
                    .set("ASK", 4246.75)
                    .set("ASK_SIZE", 12));

            assertTrue(received.await(5, TimeUnit.SECONDS));
            assertEquals(java.util.Set.of("ESA Index"), sub.securities());
            assertEquals(4246.59, snapshots.get(0).get(Fields.LAST_PRICE));
            assertEquals(4246.75, snapshots.get(0).get(Fields.ASK));
            assertEquals(12.0, snapshots.get(0).get(askSize));
            assertEquals(4246.59, sub.latest("ESA Index").get(Fields.LAST_PRICE));
        }
    }

    @Test
    public void dynamicFieldDataSubscriptionDeliversSnapshots() throws Exception {
        FakeTerminal terminal = new FakeTerminal();
        List<Field<?>> fields = List.of(Fields.LAST_PRICE, Fields.ASK, Fields.ASK_SIZE);
        CountDownLatch received = new CountDownLatch(1);
        List<FieldData> snapshots = new CopyOnWriteArrayList<>();

        try (BloombergSession session = terminal.connect();
             Subscription<FieldData> sub = session.subscribe(List.of("ESA Index"), fields, SubscriptionOptions.defaults(), event -> {
                 if (event instanceof SubscriptionEvent.Update<FieldData> update) {
                     snapshots.add(update.snapshot());
                     received.countDown();
                 }
             })) {
            terminal.push(terminal.correlationIdOf("ESA Index"), quote -> quote
                    .set("LAST_PRICE", 4246.59)
                    .set("ASK", 4246.75)
                    .set("ASK_SIZE", 12));

            assertTrue(received.await(5, TimeUnit.SECONDS));
            assertEquals(java.util.Set.of("ESA Index"), sub.securities());
            assertEquals(4246.59, snapshots.get(0).get(Fields.LAST_PRICE));
            assertEquals(4246.75, snapshots.get(0).get(Fields.ASK));
            assertEquals(12, snapshots.get(0).get(Fields.ASK_SIZE));
            assertEquals(4246.59, sub.latest("ESA Index").get(Fields.LAST_PRICE));
        }
    }

    // ---- timeouts -------------------------------------------------------------------------------------------------

    @Test
    public void aRequestBloombergNeverAnswersTimesOut() {
        FakeTerminal terminal = new FakeTerminal().timesOut(RequestName.REFERENCE_DATA);

        try (BloombergSession session = terminal.connect()) {
            assertThrows(RequestTimeoutException.class, () -> session.get(EQUITY, Fields.PX_LAST));
        }
    }

    // ---- the field catalogue --------------------------------------------------------------------------------------

    @Test
    public void fieldInfoIsFetchedFromTheFieldServiceAndCached() {
        FakeTerminal terminal = new FakeTerminal();

        try (BloombergSession session = terminal.connect()) {
            Optional<Field.Info> info = session.fieldInfo("px last");
            Optional<Field.Info> cached = session.fieldInfo("PX_LAST");

            assertTrue(info.isPresent());
            assertEquals("PX_LAST", info.get().name());
            assertEquals(Double.class, info.get().type());
            assertTrue(info.get().categories().isEmpty(), "a field-information answer carries no categories");
            assertEquals(1, terminal.sent(RequestName.FIELD_INFO).size(), "one lookup, cached");
            assertEquals(info, cached, "the cached answer is the one Bloomberg gave");
        }
    }

    @Test
    public void anUnknownFieldHasNoInfo() {
        try (BloombergSession session = new FakeTerminal().connect()) {
            assertTrue(session.fieldInfo(UNKNOWN_FIELD.name()).isEmpty());
        }
    }

    @Test
    public void fieldSearchAsksTheFieldService() {
        FakeTerminal terminal = new FakeTerminal();

        try (BloombergSession session = terminal.connect()) {
            List<Field.Info> found = session.fieldSearch(SEARCH);
            assertFalse(found.isEmpty());
            assertEquals(SEARCH, terminal.sent().get(0).asElement().getElementAsString("searchSpec"));
        }
    }

    // ---- any request ----------------------------------------------------------------------------------------------

    /**
     * The escape hatch: any operation of any service, with the body as a tree of values and the answer as messages.
     */
    @Test
    public void anyRequestIsSentAsGivenAndAnsweredAsTrees() throws Exception {
        FakeTerminal terminal = new FakeTerminal();

        try (BloombergSession session = terminal.connect()) {
            List<Map<String, Object>> messages = new ArrayList<>();
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("query", "IBM");
            body.put("maxResults", 10);
            try (ResponseStream<Map<String, Object>> rows = session.request("//blp/instruments", "instrumentListRequest", body)) {
                rows.forEach(messages::add);
            }

            assertEquals(1, messages.size());
            List<?> results = (List<?>) messages.get(0).get("results");
            assertEquals("IBM US<equity>", ((Map<?, ?>) results.get(0)).get("security"));
            assertEquals(List.of("//blp/instruments"), terminal.openedServices());
            Element sent = terminal.sent().get(0).asElement();
            assertEquals("IBM", sent.getElementAsString("query"));
            assertEquals(10, sent.getElementAsInt32("maxResults"));
        }
    }

    // ---- authorisation --------------------------------------------------------------------------------------------

    /**
     * The Server API and B-PIPE flows. A desktop terminal authorises no identity of its own: it answers an
     * authorisation request with nothing at all, so the outcomes below are chosen by each test; the entitlements and
     * the answers to a user are recorded on a Server API host.
     */
    @Nested
    @Unrecorded("Each test chooses the outcome of its authorisations, which a desktop terminal never gives")
    class AuthorisationFlows {

        private Element authorised() {
            return Invented.seq("AuthorizationSuccess").build();
        }

        private Element refused(String subcategory, String message) {
            return Invented.seq("AuthorizationFailure")
                    .with(Invented.errorInfo("reason", "NO_AUTH", subcategory, 11, message))
                    .build();
        }

        /**
         * Was {@code testAuthorise_ServerApi}. A user named by UUID and address is the one identity blpapi's
         * {@code AuthOptions} refuses on its own, so it goes as an authorisation request, the Server API's way.
         */
        @Test
        public void serverApiAuthorisation() {
            FakeTerminal terminal = new FakeTerminal().authorisesWith(authorised());

            try (BloombergSession session = terminal.connect()) {
                Identity identity = session.authorise(Authorisation.serverApi(1234, "10.0.0.1"));

                Element sent = terminal.authorisationRequest().asElement();
                assertEquals(1234, sent.getElementAsInt32("uuid"));
                assertEquals("10.0.0.1", sent.getElementAsString("ipAddress"));
                assertTrue(terminal.authorisations().isEmpty(), "not through AuthOptions");
                assertTrue(terminal.openedServices().contains("//blp/apiauth"), terminal.openedServices().toString());
                assertEquals(Authorisation.serverApi(1234, "10.0.0.1"), identity.authorisation());
            }
        }

        /**
         * The identity a Server API authorisation returns stays authorised, so a request made as it is answered.
         */
        @Test
        public void aServerApiIdentityStaysAuthorised() {
            FakeTerminal terminal = new FakeTerminal()
                    .authorisesWith(authorised())
                    .answers(RequestName.REFERENCE_DATA, values -> values.set(EQUITY, "PX_LAST", 123.5));

            try (BloombergSession session = terminal.connect()) {
                Identity identity = session.authorise(Authorisation.serverApi(1234, "10.0.0.1"));

                assertEquals(123.5, session.as(identity).get(EQUITY, Fields.PX_LAST));
            }
        }

        /**
         * Bloomberg's revocation of a Server API identity reaches the session's handler rather than a queue nobody
         * reads.
         */
        @Test
        public void theRevocationOfAServerApiIdentityReachesTheSessionsHandler() {
            FakeTerminal terminal = new FakeTerminal().authorisesWith(authorised());

            try (BloombergSession session = terminal.connect()) {
                session.authorise(Authorisation.serverApi(1234, "10.0.0.1"));
                terminal.revoke(terminal.identities().get(0));

                List<String> handled = new ArrayList<>();
                for (com.bloomberglp.blpapi.Event event : terminal.handled()) {
                    for (com.bloomberglp.blpapi.Message message : event) handled.add(message.messageType().toString());
                }
                assertTrue(handled.contains("AuthorizationRevoked"), handled.toString());
            }
        }

        @Test
        public void aServerApiAuthorisationBloombergNeverAnswersTimesOut() {
            try (BloombergSession session = new FakeTerminal().connect(
                    Connection.desktop().requestTimeout(Duration.ofMillis(50)))) {
                assertThrows(RequestTimeoutException.class,
                        () -> session.authorise(Authorisation.serverApi(1234, "10.0.0.1")));
            }
        }

        @Test
        public void anEmrsIdGoesAsAnAuthId() {
            FakeTerminal terminal = new FakeTerminal().authorisesWith(authorised());

            try (BloombergSession session = terminal.connect()) {
                session.authorise(Authorisation.user(Authorisation.AuthUser.manual("user@firm", "10.0.0.1")));

                Element sent = terminal.authorisationRequest().asElement();
                assertEquals("user@firm", sent.getElementAsString("authId"));
                assertEquals("10.0.0.1", sent.getElementAsString("ipAddress"));
            }
        }

        /**
         * Only {@link Authorisation#serverApi(int, String)} names a UUID: a user id goes as given, digits or not.
         */
        @Test
        public void aUserIdOfDigitsGoesAsGiven() {
            FakeTerminal terminal = new FakeTerminal().authorisesWith(authorised());

            try (BloombergSession session = terminal.connect()) {
                for (String userId : List.of("1234", "99999999999")) {
                    session.authorise(Authorisation.user(Authorisation.AuthUser.manual(userId, "10.0.0.1")));

                    Element sent = terminal.authorisationRequest().asElement();
                    assertEquals(userId, sent.getElementAsString("authId"));
                }
            }
        }

        /**
         * Every other identity goes through blpapi's own {@code AuthOptions}; what the session sees is the outcome on
         * its handler.
         */
        @Test
        public void everyOtherKindOfIdentityGoesThroughAuthOptions() {
            FakeTerminal terminal = new FakeTerminal().authorisesWith(authorised());

            try (BloombergSession session = terminal.connect()) {
                session.authorise(Authorisation.user());
                session.authorise(Authorisation.user(Authorisation.AuthUser.activeDirectory("mail")));
                session.authorise(Authorisation.application("myApp"));
                session.authorise(Authorisation.userAndApplication(Authorisation.AuthUser.logon(), "myApp"));
                session.authorise(Authorisation.userAndApplication(Authorisation.AuthUser.manual("1234", "10.0.0.1"), "myApp"));
                session.authorise(Authorisation.token("tok-42"));

                assertEquals(6, terminal.authorisations().size());
            }
        }

        @Test
        public void anAuthOptionsFailureSaysWhy() {
            FakeTerminal terminal = new FakeTerminal()
                    .authorisesWith(refused("INVALID_APP", "Application not registered"));

            try (BloombergSession session = terminal.connect()) {
                AuthorisationException e = assertThrows(AuthorisationException.class,
                        () -> session.authorise(Authorisation.application("myApp")));
                assertEquals("NO_AUTH", e.category());
                assertTrue(e.getMessage().contains("Application not registered"), e.getMessage());
            }
        }

        /**
         * Was {@code testAuthorise_Failure}, which asserted on a string buried two exception levels down.
         */
        @Test
        public void anAuthorisationFailureSaysWhy() {
            FakeTerminal terminal = new FakeTerminal().authorisesWith(refused("INVALID_USER", "User not found"));

            try (BloombergSession session = terminal.connect()) {
                AuthorisationException e = assertThrows(AuthorisationException.class,
                        () -> session.authorise(Authorisation.serverApi(1234, "10.0.0.1")));
                assertEquals("NO_AUTH", e.category());
                assertTrue(e.getMessage().contains("User not found"), e.getMessage());
            }
        }

        @Test
        public void anAuthorisationBloombergNeverAnswersTimesOut() {
            try (BloombergSession session = new FakeTerminal().connect(
                    Connection.desktop().requestTimeout(Duration.ofMillis(50)))) {
                assertThrows(RequestTimeoutException.class, () -> session.authorise(Authorisation.user()));
            }
        }

        @Test
        @Timeout(10)
        public void withNoTimeoutALateAuthorisationIsAwaited() {
            FakeTerminal terminal = new FakeTerminal().authorisesWith(authorised()).answersAfter(Duration.ofMillis(200));

            try (BloombergSession session = terminal.connect(
                    Connection.desktop().connectTimeout(Duration.ofSeconds(5)).requestTimeout(Connection.NO_TIMEOUT))) {
                assertEquals(Authorisation.user(), session.authorise(Authorisation.user()).authorisation());
            }
        }

        @Test
        @Timeout(10)
        public void withNoTimeoutALateRequestIsAwaited() {
            FakeTerminal terminal = new FakeTerminal().answersAfter(Duration.ofMillis(200));

            try (BloombergSession session = terminal.connect(
                    Connection.desktop().connectTimeout(Duration.ofSeconds(5)).requestTimeout(Connection.NO_TIMEOUT))) {
                assertNotNull(session.get(EQUITY, Fields.PX_LAST));
            }
        }

        /**
         * Was {@code UserEntitlementsResultParserTest}, which needed a terminal. Entitlements are fetched on first use;
         * the recorded answer keeps three of the user's ids, as stand-ins.
         */
        @Test
        public void entitlementsAreFetchedWhenAskedFor() {
            FakeTerminal terminal = new FakeTerminal().authorisesWith(authorised());

            try (BloombergSession session = terminal.connect()) {
                Identity identity = session.authorise(Authorisation.serverApi(1234, "10.0.0.1"));
                assertEquals(0, terminal.sent().size(), "authorising costs no data request");
                assertEquals(java.util.Set.of(1, 2, 3), identity.entitlements());
                assertEquals(1, terminal.sent().size());
                assertEquals(1234, terminal.sent(RequestName.USER_ENTITLEMENTS).get(0).asElement()
                        .getElement("userInfo").getElementAsInt32("uuid"));
            }
        }

        @Test
        public void anIdentityWithoutAUuidHasNoEntitlementsToLookUp() {
            FakeTerminal terminal = new FakeTerminal().authorisesWith(authorised());

            try (BloombergSession session = terminal.connect()) {
                assertTrue(session.authorise(Authorisation.user()).entitlements().isEmpty());
                assertTrue(terminal.sent().isEmpty());
            }
        }

        @Test
        public void runningAsAnIdentitySendsIt() throws Exception {
            FakeTerminal terminal = new FakeTerminal()
                    .authorisesWith(authorised())
                    .answers(RequestName.REFERENCE_DATA, values -> values.set(EQUITY, "PX_LAST", 123.5));

            try (BloombergSession session = terminal.connect()) {
                Identity identity = session.authorise(Authorisation.serverApi(1234, "10.0.0.1"));
                BloombergSession asUser = session.as(identity);
                asUser.get(List.of(EQUITY), List.of(Fields.PX_LAST));

                assertEquals(1, terminal.sends().size());
                assertSame(terminal.identities().get(0), terminal.sends().get(0).identity());
            }
        }

        @Test
        public void asRejectsAnIdentityItDidNotIssue() {
            try (BloombergSession session = new FakeTerminal().connect()) {
                Identity foreign = new Identity() {
                    @Override public Authorisation authorisation() { return Authorisation.user(); }
                    @Override public java.util.Set<Integer> entitlements() { return java.util.Set.of(); }
                    @Override public boolean hasEntitlements(String service, java.util.Collection<Integer> eids) { return false; }
                    @Override public java.util.Optional<SeatType> seatType() { return java.util.Optional.empty(); }
                    @Override public java.util.Optional<com.assylias.jbloomberg.api.SessionChange.Reason> revocation() { return java.util.Optional.empty(); }
                };
                assertThrows(IllegalArgumentException.class, () -> session.as(foreign));
            }
        }

        /**
         * A session identity is authorised while the session starts, and the session is not started until it is.
         */
        @Test
        public void aSessionIdentityIsAuthorisedAtStart() {
            FakeTerminal terminal = new FakeTerminal().authorisesWith(authorised());
            Connection connection = Connection.server("bpipe", 8194).sessionIdentity(Authorisation.application("myApp"));

            try (BloombergSession session = terminal.connect(connection)) {
                assertEquals(SessionState.STARTED, session.state());
            }
        }

        @Test
        public void aRefusedSessionIdentityFailsTheConnection() throws Exception {
            FakeTerminal terminal = new FakeTerminal()
                    .authorisesWith(refused("INVALID_APP", "Application not registered"));
            Connection connection = Connection.server("bpipe", 8194).sessionIdentity(Authorisation.application("myApp"));

            AuthorisationException e = assertThrows(AuthorisationException.class, () -> terminal.connect(connection));
            assertTrue(e.getMessage().contains("Application not registered"), e.getMessage());
            assertEquals(1, terminal.stops());
        }

        @Test
        public void aSessionIdentityBloombergNeverAnswersFailsTheConnection() {
            FakeTerminal terminal = new FakeTerminal();
            Connection connection = Connection.server("bpipe", 8194)
                    .sessionIdentity(Authorisation.application("myApp"))
                    .connectTimeout(Duration.ofMillis(100));

            assertThrows(ConnectionException.class, () -> terminal.connect(connection));
        }
    }
}
