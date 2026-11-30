package com.assylias.jbloomberg.api.testing;

import com.assylias.jbloomberg.api.Adjustment;
import com.assylias.jbloomberg.api.Authorisation;
import com.assylias.jbloomberg.api.Bar;
import com.assylias.jbloomberg.api.Bars;
import com.assylias.jbloomberg.api.BloombergDataException;
import com.assylias.jbloomberg.api.Ccy;
import com.assylias.jbloomberg.api.Conflation;
import com.assylias.jbloomberg.api.DataError;
import com.assylias.jbloomberg.api.Dated;
import com.assylias.jbloomberg.api.Field;
import com.assylias.jbloomberg.api.FieldData;
import com.assylias.jbloomberg.api.FieldError;
import com.assylias.jbloomberg.api.Fields;
import com.assylias.jbloomberg.api.History;
import com.assylias.jbloomberg.api.Missing;
import com.assylias.jbloomberg.api.MissingValueException;
import com.assylias.jbloomberg.api.RequestException;
import com.assylias.jbloomberg.api.Overriding;
import com.assylias.jbloomberg.api.Ref;
import com.assylias.jbloomberg.api.ResponseStream;
import com.assylias.jbloomberg.api.Result;
import com.assylias.jbloomberg.api.SessionChange;
import com.assylias.jbloomberg.api.SessionState;
import com.assylias.jbloomberg.api.Status;
import com.assylias.jbloomberg.api.Subscription;
import com.assylias.jbloomberg.api.SubscriptionEvent;
import com.assylias.jbloomberg.api.SubscriptionOptions;
import com.assylias.jbloomberg.api.Tick;
import com.assylias.jbloomberg.api.TickType;
import com.assylias.jbloomberg.api.Ticks;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The consumer-facing double: a session a consumer's tests run against without a
 * terminal. Each test here is the shape of a consumer test.
 */
@Tag("unit")
public class FakeBloombergSessionTest {

    record Quote(@Nullable Double lastPrice, @Nullable Double bid, @Nullable Double ask) {}

    record Price(double pxLast) {}

    private static final LocalDate DATE = LocalDate.of(2021, 6, 15);

    @Test
    public void scriptedReferenceDataIsAnswered() {
        FakeBloombergSession session = new FakeBloombergSession()
                .reference("IBM US Equity", Fields.PX_LAST, 123.5)
                .reference("IBM US Equity", "NAME", "IBM Inc");

        assertEquals(123.5, session.get("IBM US Equity", Fields.PX_LAST));
        assertEquals("IBM Inc", session.get("IBM US Equity", Fields.NAME));
        assertEquals(new Price(123.5), session.get("IBM US Equity", Price.class));
        FieldData data = session.get("IBM US Equity", List.of(Fields.PX_LAST, Fields.NAME));
        assertEquals(Map.of("PX_LAST", 123.5, "NAME", "IBM Inc"), data.asMap());
    }

    @Test
    public void aScriptedValueAnswersEveryHandleOfItsField() {
        FakeBloombergSession session = new FakeBloombergSession().reference("IBM US Equity", "EQY_SH_OUT", 900.5);

        assertEquals(900.5, session.get("IBM US Equity", Fields.EQY_SH_OUT));
        assertEquals(900_500_000d, session.get("IBM US Equity", Fields.EQY_SH_OUT.scaled(1e6)));
        assertEquals("900.5", session.get("IBM US Equity", Field.of("EQY_SH_OUT", String.class)));
    }

    @Test
    public void scriptedErrorsAreReported() {
        FakeBloombergSession session = new FakeBloombergSession()
                .reference("IBM US Equity", Fields.PX_LAST, 123.5)
                .notApplicable("IBM US Equity", Fields.NAME)
                .securityError("XXX", "BAD_SEC", "Unknown/Invalid Security");

        Result<Map<String, FieldData>> result = session.get(List.of("IBM US Equity", "XXX"), List.of(Fields.PX_LAST, Fields.NAME));
        assertEquals("BAD_SEC", result.securityErrors().get(0).category());
        assertEquals("BAD_FLD", result.fieldErrors().get(0).category());
        FieldData data = result.value().get("IBM US Equity");
        assertNull(data.get(Fields.NAME));
        assertEquals("BAD_FLD", assertThrows(MissingValueException.class, () -> data.require(Fields.NAME)).reason().category());
        assertFalse(result.value().containsKey("XXX"));
    }

    @Test
    public void theMissingPolicyApplies() {
        FakeBloombergSession session = new FakeBloombergSession().reference("IBM US Equity", "NAME", "IBM Inc");

        assertThrows(MissingValueException.class, () -> session.get("IBM US Equity", Price.class));
        assertTrue(Double.isNaN(session.get("IBM US Equity", Price.class, Ref.defaults().missing(Missing.NAN)).pxLast()));
        Result<Map<String, Price>> left = session.get(List.of("IBM US Equity"), Price.class);
        assertTrue(left.value().isEmpty());
        assertEquals("MISSING_VALUE", left.fieldErrors().get(0).category());
        assertEquals("PX_LAST", left.fieldErrors().get(0).field().name());
    }

    @Test
    public void scriptedHistoryIsAnsweredWithinTheRange() {
        FakeBloombergSession session = new FakeBloombergSession()
                .history("IBM US Equity", Fields.PX_LAST, Map.of(DATE.minusDays(1), 120.0, DATE, 123.5, DATE.plusDays(1), 125.0));

        NavigableMap<LocalDate, Double> series = session.history("IBM US Equity", Fields.PX_LAST, History.between(DATE.minusDays(1), DATE));
        assertEquals(List.of(DATE.minusDays(1), DATE), List.copyOf(series.keySet()));
        assertEquals(123.5, series.get(DATE));

        Map<LocalDate, Price> prices = session.history("IBM US Equity", Price.class, History.between(DATE, DATE));
        assertEquals(Map.of(DATE, new Price(123.5)), prices);

        List<Dated<Price>> rows = new ArrayList<>();
        try (ResponseStream<Dated<Price>> stream = session.historyStream(List.of("IBM US Equity"), Price.class, History.between(DATE, DATE.plusDays(1)))) {
            stream.forEach(rows::add);
        }
        assertEquals(2, rows.size());
    }

    @Test
    public void previousValueFillServesTheLastHistoricalValueAtOrBeforeTheDate() {
        FakeBloombergSession session = new FakeBloombergSession()
                .reference("IBM US Equity", Fields.PX_LAST, 130.0)
                .reference("IBM US Equity", Fields.NAME, "IBM Inc")
                .history("IBM US Equity", Fields.PX_LAST, Map.of(DATE.minusDays(3), 123.5));

        History oneDay = History.between(DATE, DATE)
                .days(History.Days.ALL_CALENDAR_DAYS)
                .fill(History.Fill.PREVIOUS_VALUE);
        assertEquals(Map.of(DATE, 123.5), session.history("IBM US Equity", Fields.PX_LAST, oneDay),
                "the value carried forward");
        BloombergDataException noHistory = assertThrows(BloombergDataException.class,
                () -> session.history("IBM US Equity", Fields.NAME, oneDay));
        assertEquals("BAD_FLD", noHistory.errors().get(0).category(), "Bloomberg keeps no history of a name");
        assertEquals(Map.of(DATE, new Price(123.5)), session.history("IBM US Equity", Price.class, oneDay));
    }

    @Test
    public void scriptedBarsAndTicksAreAnsweredWithinTheRange() {
        Instant t0 = Instant.parse("2021-06-15T13:30:00Z");
        FakeBloombergSession session = new FakeBloombergSession()
                .bars("SPX Index", List.of(new Bar(t0, 1, 2, 3, 4, 100, 5, 6), new Bar(t0.plusSeconds(3600), 1, 2, 3, 5, 100, 5, 6)))
                .ticks("SPX Index", List.of(new Tick(t0, TickType.TRADE, 4200.5, 100, null, null),
                        new Tick(t0.plusSeconds(1), TickType.BID, 4200.0, 100, null, null)))
                .securityError("BAD Equity", "BAD_SEC", "Unknown/Invalid Security");

        List<Bar> bars = session.bars("SPX Index", Bars.between(t0, t0.plusSeconds(60), Duration.ofMinutes(1)));
        assertEquals(1, bars.size());

        List<Tick> ticks;
        try (ResponseStream<Tick> rows = session.ticks("SPX Index", Ticks.between(t0, t0.plusSeconds(60), TickType.TRADE))) {
            ticks = rows.stream().toList();
        }
        assertEquals(1, ticks.size());
        assertEquals(TickType.TRADE, ticks.get(0).type());

        assertThrows(BloombergDataException.class,
                () -> session.bars("BAD Equity", Bars.between(t0, t0.plusSeconds(60), Duration.ofMinutes(1))));
        assertThrows(BloombergDataException.class, () -> {
            for (Tick ignored : session.ticks("BAD Equity", Ticks.between(t0, t0.plusSeconds(60), TickType.TRADE))) {
                // never reached
            }
        });
    }

    record Traded(Instant time, double value, long size) {}

    record Closed(Instant time, double close) {}

    @Test
    public void scriptedBarsAndTicksAreReadIntoRecords() {
        Instant t0 = Instant.parse("2021-06-15T13:30:00Z");
        FakeBloombergSession session = new FakeBloombergSession()
                .bars("SPX Index", List.of(new Bar(t0, 1, 2, 3, 4, 100, 5, 6)))
                .ticks("SPX Index", List.of(new Tick(t0, TickType.TRADE, 4200.5, 100, null, null)));

        try (ResponseStream<Traded> rows = session.ticks("SPX Index", Traded.class,
                Ticks.between(t0, t0.plusSeconds(60), TickType.TRADE))) {
            assertEquals(List.of(new Traded(t0, 4200.5, 100)), rows.toList());
        }
        try (ResponseStream<Closed> rows = session.bars("SPX Index", Closed.class,
                Bars.between(t0, t0.plusSeconds(60), Duration.ofMinutes(1)))) {
            assertEquals(List.of(new Closed(t0, 4)), rows.toList());
        }
    }

    /**
     * A consumer that keeps every event but the status changes.
     */
    private static <T> java.util.function.Consumer<SubscriptionEvent<T>> withoutStatus(List<SubscriptionEvent<T>> kept) {
        return e -> {
            if (!(e instanceof SubscriptionEvent.StatusChanged<T>)) kept.add(e);
        };
    }

    /**
     * A record the real session would refuse for a subscription, here one with a primitive component, is refused by
     * the double too, so that a test does not pass on code that fails against a terminal.
     */
    @Test
    public void aSubscriptionRecordWithAPrimitiveComponentIsRefused() {
        FakeBloombergSession session = new FakeBloombergSession();
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> session.subscribe(List.of("ABC"), Price.class, SubscriptionOptions.defaults(), event -> {}));
        assertTrue(e.getMessage().contains("@Nullable Double pxLast"), e.getMessage());
    }

    @Test
    public void publishedMessagesReachSubscriptions() {
        FakeBloombergSession session = new FakeBloombergSession();
        List<SubscriptionEvent<Quote>> events = new ArrayList<>();
        Subscription<Quote> subscription = session.subscribe(List.of("ABC"), Quote.class, SubscriptionOptions.defaults(), withoutStatus(events));

        List<SubscriptionEvent<FieldData>> fieldDataEvents = new ArrayList<>();
        List<Field<?>> dynamicFields = List.of(Fields.LAST_PRICE, Fields.BID, Fields.ASK);
        Subscription<FieldData> fieldDataSubscription = session.subscribe(List.of("ABC"), dynamicFields, SubscriptionOptions.defaults(), withoutStatus(fieldDataEvents));

        assertInstanceOf(Status.Pending.class, subscription.status("ABC"));
        assertNull(subscription.latest("ABC"));

        session.publish("ABC", Map.of("BID", 9.0));
        assertEquals(List.of(new Quote(null, 9.0, null)), events.stream()
                .map(e -> ((SubscriptionEvent.Update<Quote>) e).snapshot()).toList(), "the fields not sent read null");
        assertInstanceOf(Status.Live.class, subscription.status("ABC"));
        assertEquals(1, fieldDataEvents.size());
        assertEquals(9.0, fieldDataSubscription.latest("ABC").get(Fields.BID));

        session.publish("ABC", Map.of("LAST_PRICE", 10.0, "ASK", 11.0));
        assertEquals(2, events.size());
        SubscriptionEvent.Update<Quote> update = (SubscriptionEvent.Update<Quote>) events.get(1);
        assertEquals(new Quote(10.0, 9.0, 11.0), update.snapshot());
        assertEquals(Set.of(Field.of("LAST_PRICE", Double.class), Field.of("ASK", Double.class)), update.changed());
        assertEquals(new Quote(10.0, 9.0, 11.0), subscription.latest("ABC"));
        assertInstanceOf(Status.Live.class, subscription.status("ABC"));

        assertEquals(2, fieldDataEvents.size());
        assertEquals(10.0, fieldDataSubscription.latest("ABC").get(Fields.LAST_PRICE));
        assertEquals(9.0, fieldDataSubscription.latest("ABC").get(Fields.BID));
        assertEquals(11.0, fieldDataSubscription.latest("ABC").get(Fields.ASK));
        assertInstanceOf(Status.Live.class, fieldDataSubscription.status("ABC"));
    }

    @Test
    public void conflationFailuresAndTerminationBehaveLikeTheRealSession() {
        FakeBloombergSession session = new FakeBloombergSession();
        List<SubscriptionEvent<Quote>> events = new ArrayList<>();
        Subscription<Quote> subscription = session.subscribe(List.of("ABC", "XYZ"), Quote.class,
                SubscriptionOptions.defaults().conflation(Conflation.CHANGED_ONLY), withoutStatus(events));

        session.publish("ABC", Map.of("LAST_PRICE", 10.0));
        session.publish("ABC", Map.of("LAST_PRICE", 10.0));
        assertEquals(1, events.size(), "an unchanged message is skipped under CHANGED_ONLY");

        session.fail("XYZ", "BAD_SEC", "Unknown/Invalid Security");
        assertInstanceOf(SubscriptionEvent.Failed.class, events.get(1));
        assertEquals(Set.of("ABC"), subscription.securities());

        subscription.close();
        assertInstanceOf(SubscriptionEvent.Terminated.class, events.get(2));
        session.publish("ABC", Map.of("LAST_PRICE", 11.0));
        assertEquals(3, events.size(), "nothing after termination");
    }

    @Test
    public void aConnectionLossMarksTheSubscription() {
        FakeBloombergSession session = new FakeBloombergSession();
        Subscription<Quote> subscription = session.subscribe(List.of("ABC"), Quote.class, SubscriptionOptions.defaults(), e -> {});
        session.publish("ABC", Map.of("LAST_PRICE", 10.0));

        session.state(SessionState.CONNECTION_DOWN);

        assertInstanceOf(Status.Disconnected.class, subscription.status("ABC"));
        assertEquals(SessionState.CONNECTION_DOWN, session.state());
        assertEquals(new Quote(10.0, null, null), subscription.latest("ABC"));

        session.state(SessionState.CONNECTION_UP);

        assertInstanceOf(Status.Live.class, subscription.status("ABC"));
    }

    record Eps(@Field.Name("BEST_EPS") @Overriding("BEST_FPERIOD_OVERRIDE=1FY") double thisYear,
               @Field.Name("BEST_EPS") @Overriding("BEST_FPERIOD_OVERRIDE=2FY") double nextYear) {}

    @Test
    public void everyCallIsRecordedOnceWithItsOverridesAndOptions() {
        Field.Info info = new Field.Info("PX_LAST", "PX_LAST", "Last price", Double.class, List.of("Price"), false, List.of());
        FakeBloombergSession session = new FakeBloombergSession()
                .reference("IBM US Equity", Fields.PX_LAST, 123.5)
                .reference("IBM US Equity", "BEST_EPS", 8.25)
                .fieldInfo(info)
                .responds("instrumentListRequest", List.of(Map.of("security", "IBM US<equity>")));
        Ref inYen = Ref.defaults().override("EQY_FUND_CRNCY", "JPY");
        SubscriptionOptions throttled = SubscriptionOptions.defaults().throttle(Duration.ofSeconds(1));

        session.get(List.of("IBM US Equity"), List.of(Fields.PX_LAST));
        session.get(List.of("IBM US Equity"), List.of(Fields.PX_LAST), inYen);
        session.get("IBM US Equity", Eps.class);
        session.fieldInfo("PX_LAST");
        session.fieldSearch("last");
        session.request("//blp/instruments", "instrumentListRequest", Map.of("query", "IBM")).close();
        Subscription<Quote> subscription = session.subscribe(List.of("ABC"), Quote.class, throttled, e -> {});
        subscription.add("DEF");
        subscription.remove("ABC");
        subscription.throttle(Duration.ofSeconds(2));
        subscription.close();

        List<FakeBloombergSession.Request> requests = session.requests();
        assertEquals(List.of("reference", "reference", "reference", "fieldInfo", "fieldSearch",
                        "instrumentListRequest", "subscribe", "add", "remove", "throttle", "close"),
                requests.stream().map(FakeBloombergSession.Request::operation).toList(),
                "one entry per call, override groups included");
        assertEquals(Map.of(), requests.get(0).overrides());
        assertEquals(Map.of("EQY_FUND_CRNCY", "JPY"), requests.get(1).overrides());
        assertEquals(inYen, requests.get(1).options(Ref.class));
        assertNull(requests.get(1).options(History.class), "options of another type");
        assertEquals(List.of("BEST_EPS", "BEST_EPS"), requests.get(2).fields(), "one per component");
        assertEquals(List.of("PX_LAST"), requests.get(3).fields());
        assertEquals("last", requests.get(4).options(String.class));
        assertEquals(new FakeBloombergSession.Raw("//blp/instruments", Map.of("query", "IBM")),
                requests.get(5).options(FakeBloombergSession.Raw.class));
        assertEquals(throttled, requests.get(6).options(SubscriptionOptions.class));
        assertEquals(List.of("LAST_PRICE", "BID", "ASK"), requests.get(6).fields());
        assertEquals(List.of("DEF"), requests.get(7).securities());
        assertEquals(List.of("ABC"), requests.get(8).securities());
        assertEquals(List.of("DEF"), requests.get(9).securities());
        assertEquals(Duration.ofSeconds(2), requests.get(9).options(Duration.class));
        assertEquals(List.of("DEF"), requests.get(10).securities(), "what the subscription still held");
    }

    @Test
    public void whatTheFakeCannotDoIsNotReportedAsBloombergsAnswer() {
        FakeBloombergSession session = new FakeBloombergSession();

        assertThrows(UnsupportedOperationException.class, () -> session.authorise(Authorisation.user()));
        IllegalStateException unscripted = assertThrows(IllegalStateException.class,
                () -> session.request("//blp/instruments", "instrumentListRequest", Map.of("query", "IBM")));
        assertTrue(unscripted.getMessage().contains("responds("), unscripted.getMessage());
        UnsupportedOperationException unrecorded = assertThrows(UnsupportedOperationException.class,
                () -> session.responds("curveListRequest", List.of(Map.of("curve", "YCSW0023 Index"))));
        assertFalse(unrecorded.getMessage().contains("gradlew"), unrecorded.getMessage());
    }

    @Test
    public void theEscapeHatchAndTheCatalogueAreScriptable() {
        Field.Info info = new Field.Info("PX_LAST", "PX_LAST", "Last price", Double.class, List.of("Price"), false, List.of());
        FakeBloombergSession session = new FakeBloombergSession()
                .fieldInfo(info)
                .responds("instrumentListRequest", List.of(Map.of("security", "IBM US<equity>")));

        assertEquals(info, session.fieldInfo("px last").orElseThrow());
        assertEquals(List.of(info), session.fieldSearch("last"));
        List<Map<String, Object>> messages = new ArrayList<>();
        session.request("//blp/instruments", "instrumentListRequest", Map.of("query", "IBM")).forEach(messages::add);
        List<?> results = (List<?>) messages.get(0).get("results");
        assertEquals("IBM US<equity>", ((Map<?, ?>) results.get(0)).get("security"));
    }

    @Test
    public void closingTheSessionTerminatesSubscriptions() {
        FakeBloombergSession session = new FakeBloombergSession();
        List<SubscriptionEvent<Quote>> outer = new ArrayList<>();
        session.subscribe(List.of("ABC"), Quote.class, SubscriptionOptions.defaults(), outer::add);

        session.close();
        assertInstanceOf(SubscriptionEvent.Terminated.class, outer.get(0));
        assertEquals(SessionState.TERMINATED, session.state());
        assertThrows(IllegalStateException.class, () -> session.get("ABC", Fields.PX_LAST));
    }

    @Test
    public void aSecurityNothingWasScriptedForIsUnknownToBloomberg() {
        Instant t0 = Instant.parse("2021-06-15T13:30:00Z");
        FakeBloombergSession session = new FakeBloombergSession().reference("IBM US Equity", Fields.PX_LAST, 123.5);

        Result<Map<String, FieldData>> result = session.get(List.of("IBM US Equity", "TYPO Equity"), List.of(Fields.PX_LAST));
        assertEquals(123.5, result.value().get("IBM US Equity").get(Fields.PX_LAST));
        assertEquals("BAD_SEC", result.securityErrors().get(0).category());
        assertEquals("TYPO Equity", result.securityErrors().get(0).security());
        BloombergDataException history = assertThrows(BloombergDataException.class,
                () -> session.history("TYPO Equity", Fields.PX_LAST, History.between(DATE, DATE)));
        assertEquals("BAD_SEC", history.errors().get(0).category());
        BloombergDataException bars = assertThrows(BloombergDataException.class,
                () -> session.bars("TYPO Equity", Bars.between(t0, t0.plusSeconds(60), Duration.ofMinutes(1))));
        assertEquals("BAD_SEC", bars.errors().get(0).category());
        assertEquals(List.of(), session.bars("IBM US Equity", Bars.between(t0, t0.plusSeconds(60), Duration.ofMinutes(1))),
                "a security Bloomberg knows, with no bar in the range");
    }

    @Test
    public void previousValueFillCarriesTheLastValueToEveryDayAsked() {
        LocalDate saturday = LocalDate.of(2021, 6, 5);
        FakeBloombergSession session = new FakeBloombergSession().history("IBM US Equity", Fields.PX_LAST,
                Map.of(saturday, 1.0, saturday.plusDays(1), 2.0, saturday.plusDays(2), 3.0, saturday.plusDays(10), 4.0));

        History noValueInside = History.between(saturday.plusDays(3), saturday.plusDays(5))
                .days(History.Days.ALL_CALENDAR_DAYS).fill(History.Fill.PREVIOUS_VALUE);
        assertEquals(Map.of(saturday.plusDays(3), 3.0, saturday.plusDays(4), 3.0, saturday.plusDays(5), 3.0),
                session.history("IBM US Equity", Fields.PX_LAST, noValueInside));
        History valuesInside = History.between(saturday.plusDays(1), saturday.plusDays(4))
                .days(History.Days.ALL_CALENDAR_DAYS).fill(History.Fill.PREVIOUS_VALUE);
        assertEquals(Map.of(saturday.plusDays(1), 2.0, saturday.plusDays(2), 3.0, saturday.plusDays(3), 3.0,
                saturday.plusDays(4), 3.0), session.history("IBM US Equity", Fields.PX_LAST, valuesInside));
        History weekdays = History.between(saturday, saturday.plusDays(4))
                .days(History.Days.NON_TRADING_WEEKDAYS).fill(History.Fill.PREVIOUS_VALUE);
        assertEquals(Map.of(saturday.plusDays(2), 3.0, saturday.plusDays(3), 3.0, saturday.plusDays(4), 3.0),
                session.history("IBM US Equity", Fields.PX_LAST, weekdays));
        History activeDays = History.between(saturday.plusDays(1), saturday.plusDays(4)).fill(History.Fill.PREVIOUS_VALUE);
        assertEquals(Map.of(saturday.plusDays(1), 2.0, saturday.plusDays(2), 3.0),
                session.history("IBM US Equity", Fields.PX_LAST, activeDays), "only the days the security traded");
    }

    @Test
    public void theTestsMistakesInPublishingFailTheTest() {
        FakeBloombergSession session = new FakeBloombergSession();
        List<SubscriptionEvent<Quote>> events = new ArrayList<>();
        session.subscribe(List.of("IBM US Equity"), Quote.class, SubscriptionOptions.defaults(), withoutStatus(events));

        IllegalArgumentException typo = assertThrows(IllegalArgumentException.class,
                () -> session.publish("IBM US Equty", Map.of("LAST_PRICE", 1.0)));
        assertTrue(typo.getMessage().contains("IBM US Equity"), typo.getMessage());
        assertThrows(IllegalArgumentException.class, () -> session.fail("IBM US Equty", "BAD_SEC", "Unknown/Invalid Security"));
        assertThrows(IllegalArgumentException.class, () -> session.publish("IBM US Equity", Map.of("NOT_A_FIELD", 1.0)));

        IllegalArgumentException notSent = assertThrows(IllegalArgumentException.class,
                () -> session.publish("IBM US Equity", Map.of("LAST_PRICE", "abc")));
        assertTrue(notSent.getMessage().contains("Float64"), "Bloomberg sends a number there: " + notSent.getMessage());
        assertTrue(events.isEmpty());
    }

    @Test
    public void theSessionStatesAreTheOnesBloombergCanReach() {
        FakeBloombergSession session = new FakeBloombergSession();
        List<SubscriptionEvent<Quote>> events = new ArrayList<>();
        session.subscribe(List.of("ABC"), Quote.class, SubscriptionOptions.defaults(), withoutStatus(events));

        assertThrows(IllegalArgumentException.class, () -> session.state(SessionState.STARTING));
        assertThrows(IllegalArgumentException.class, () -> session.state(SessionState.STARTED));
        session.state(SessionState.TERMINATED);
        assertInstanceOf(SubscriptionEvent.Terminated.class, events.get(0));
        assertThrows(IllegalStateException.class, () -> session.state(SessionState.STARTED));
        assertEquals(SessionState.TERMINATED, session.state());
        assertThrows(IllegalStateException.class, () -> session.publish("ABC", Map.of("LAST_PRICE", 1.0)));

        FakeBloombergSession closed = new FakeBloombergSession();
        closed.close();
        assertThrows(IllegalStateException.class, () -> closed.state(SessionState.CONNECTION_UP));
        assertEquals(SessionState.TERMINATED, closed.state());
    }

    @Test
    public void aScriptedFieldDescriptionReadsBackAsScriptedOrIsRefused() {
        Field.Info date = new Field.Info("DVD_EX_DT", "DVD_EX_DT", "Ex-Date", LocalDate.class, List.of(), false, List.of());
        FakeBloombergSession session = new FakeBloombergSession().fieldInfo(date);

        assertEquals(date, session.fieldInfo("DVD_EX_DT").orElseThrow());
        Field.Info bulk = new Field.Info("DVD_HIST", "DVD_HIST", "Dividend history", List.class, List.of(), true, List.of());
        Field.Info count = new Field.Info("NUM_OF_EMPLOYEES", "NUM_OF_EMPLOYEES", "Employees", Integer.class, List.of(), false,
                List.of());
        session.fieldInfo(bulk).fieldInfo(count);
        assertEquals(bulk, session.fieldInfo("DVD_HIST").orElseThrow());
        assertEquals(count, session.fieldInfo("NUM_OF_EMPLOYEES").orElseThrow());
        assertThrows(IllegalArgumentException.class, () -> session.fieldInfo(new Field.Info("LAST_UPDATE_DATE_TIME",
                "LAST_UPDATE_DATE_TIME", "Last update", OffsetDateTime.class, List.of(), false, List.of())));
    }

    @Test
    public void anErrorCanBeScriptedForAnOverride() {
        FakeBloombergSession session = new FakeBloombergSession()
                .reference("IBM US Equity", Fields.PX_LAST, 123.5)
                .invalidField("IBM US Equity", Field.of("EQY_FUND_CRNCY", String.class));

        RequestException refused = assertThrows(RequestException.class, () -> session.get(List.of("IBM US Equity"),
                List.of(Fields.PX_LAST), Ref.defaults().override("EQY_FUND_CRNCY", "XXX")));
        assertEquals("BAD_ARGS", refused.category());
        assertTrue(refused.getMessage().contains("Invalid override field: EQY_FUND_CRNCY"), refused.getMessage());
        assertEquals(List.of(), session.get(List.of("IBM US Equity"), List.of(Fields.PX_LAST)).fieldErrors(),
                "a request without the override");
    }

    @Test
    public void theLatestScriptForASecurityAndFieldWins() {
        FakeBloombergSession session = new FakeBloombergSession()
                .notApplicable("IBM US Equity", Fields.NAME)
                .reference("IBM US Equity", Fields.NAME, "IBM Inc")
                .securityError("XXX Equity", "BAD_SEC", "Unknown/Invalid Security")
                .reference("XXX Equity", Fields.PX_LAST, 1.0)
                .reference("IBM US Equity", Fields.PX_LAST, 123.5)
                .reference("IBM US Equity", "PX_LAST", null);

        assertEquals("IBM Inc", session.get("IBM US Equity", Fields.NAME));
        assertEquals(1.0, session.get("XXX Equity", Fields.PX_LAST));
        MissingValueException noValue = assertThrows(MissingValueException.class,
                () -> session.get("IBM US Equity", Fields.PX_LAST));
        assertNull(noValue.reason(), "a valid field with no value: no error, as Bloomberg reports none");
        session.notApplicable("IBM US Equity", Fields.NAME);
        assertEquals("BAD_FLD", assertThrows(MissingValueException.class,
                () -> session.get("IBM US Equity", Fields.NAME)).reason().category());
    }

    @Test
    public void creatingAFakeClaimsNoConnection() {
        PrintStream out = System.out;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
        try {
            new FakeBloombergSession().close();
        } finally {
            System.setOut(out);
        }
        String log = captured.toString(StandardCharsets.UTF_8);
        assertFalse(log.contains("localhost"), log);
    }

    @Test
    public void optionsTheFakeDoesNotApplyFailUnlessTheTestServesAsScripted() {
        Instant t0 = Instant.parse("2021-06-15T13:30:00Z");
        FakeBloombergSession session = new FakeBloombergSession()
                .history("IBM US Equity", Fields.PX_LAST, Map.of(DATE.minusDays(1), 1.0, DATE, 2.0))
                .bars("SPX Index", List.of(new Bar(t0, 1, 2, 3, 4, 100, 5, 6), new Bar(t0.plusSeconds(60), 1, 2, 3, 4, 100, 5, 6)))
                .ticks("SPX Index", List.of(new Tick(t0, TickType.TRADE, 4200.5, 100, "R6", "N")));
        History twoDays = History.between(DATE.minusDays(1), DATE);
        Bars hourly = Bars.between(t0, t0.plusSeconds(3600), Duration.ofHours(1));

        UnsupportedOperationException monthly = assertThrows(UnsupportedOperationException.class,
                () -> session.history("IBM US Equity", Fields.PX_LAST, twoDays.monthly()));
        assertTrue(monthly.getMessage().contains("MONTHLY") && monthly.getMessage().contains("servingAsScripted()"),
                monthly.getMessage());
        assertThrows(UnsupportedOperationException.class,
                () -> session.history("IBM US Equity", Fields.PX_LAST, twoDays.maxPoints(1)));
        assertThrows(UnsupportedOperationException.class,
                () -> session.history("IBM US Equity", Fields.PX_LAST, twoDays.currency(Ccy.of("EUR"))));
        assertThrows(UnsupportedOperationException.class,
                () -> session.history("IBM US Equity", Fields.PX_LAST, twoDays.adjustment(Adjustment.none())));
        assertThrows(UnsupportedOperationException.class,
                () -> session.get("IBM US Equity", List.of(Fields.PX_LAST), Ref.defaults().with("returnEids", true)));
        assertThrows(UnsupportedOperationException.class, () -> session.bars("SPX Index", hourly),
                "one-minute bars asked for hourly");
        assertThrows(UnsupportedOperationException.class,
                () -> session.bars("SPX Index", Bars.between(t0, t0.plusSeconds(60), Duration.ofMinutes(1)).eventType(Bars.EventType.BID)));

        Ticks trades = Ticks.between(t0, t0.plusSeconds(1), TickType.TRADE);
        try (ResponseStream<Tick> plain = session.ticks("SPX Index", trades);
             ResponseStream<Tick> coded = session.ticks("SPX Index", trades.conditionCodes(true).exchangeCodes(true))) {
            assertEquals(List.of(new Tick(t0, TickType.TRADE, 4200.5, 100, null, null)), plain.toList(),
                    "codes only when asked for");
            assertEquals(List.of(new Tick(t0, TickType.TRADE, 4200.5, 100, "R6", "N")), coded.toList());
        }

        session.servingAsScripted();
        assertEquals(2, session.history("IBM US Equity", Fields.PX_LAST, twoDays.monthly()).size());
        assertEquals(2, session.bars("SPX Index", hourly).size());
        assertEquals(twoDays.monthly(), session.requests().get(session.requests().size() - 2).options(History.class));
    }

    @Test
    public void theStateListenerIsToldOnAThreadOfItsOwnAndNamesTheFake() {
        List<SessionChange> changes = new CopyOnWriteArrayList<>();
        List<Thread> threads = new CopyOnWriteArrayList<>();
        FakeBloombergSession session = new FakeBloombergSession(change -> {
            changes.add(change);
            threads.add(Thread.currentThread());
        });

        session.state(SessionState.CONNECTION_DOWN);

        assertEquals(List.of(SessionState.STARTING, SessionState.CONNECTION_UP, SessionState.STARTED, SessionState.CONNECTION_DOWN),
                changes.stream().map(SessionChange::state).toList());
        for (SessionChange change : changes) assertSame(session, change.session());
        assertFalse(threads.contains(Thread.currentThread()));
        session.close();
        assertEquals(SessionState.TERMINATED, changes.get(changes.size() - 1).state());
    }

    @Test
    public void aSubscriptionThatWidensASharedOneIsServedItsFields() {
        FakeBloombergSession session = new FakeBloombergSession();
        session.subscribe(List.of("IBM US Equity"), List.of(Fields.LAST_PRICE), SubscriptionOptions.defaults(), e -> {});
        Subscription<FieldData> bids = session.subscribe(List.of("IBM US Equity"), List.of(Fields.BID),
                SubscriptionOptions.defaults(), e -> {});

        session.publish("IBM US Equity", Map.of("BID", 9.0));

        assertEquals(9.0, bids.latest("IBM US Equity").get(Fields.BID));
    }

    @Test
    public void aSecurityAddedToASubscriptionWidensTheSharedOne() {
        FakeBloombergSession session = new FakeBloombergSession();
        session.subscribe(List.of("IBM US Equity"), List.of(Fields.LAST_PRICE), SubscriptionOptions.defaults(), e -> {});
        Subscription<FieldData> quotes = session.subscribe(List.of("MSFT US Equity"),
                List.of(Fields.LAST_PRICE, Fields.BID), SubscriptionOptions.defaults(), e -> {});

        quotes.add("IBM US Equity");
        session.publish("IBM US Equity", Map.of("BID", 9.0));

        assertEquals(9.0, quotes.latest("IBM US Equity").get(Fields.BID));
    }

    @Test
    public void aThrottleChangeThatJoinsASharedSubscriptionWidensIt() {
        FakeBloombergSession session = new FakeBloombergSession();
        SubscriptionOptions everySecond = SubscriptionOptions.defaults().throttle(Duration.ofSeconds(1));
        session.subscribe(List.of("IBM US Equity"), List.of(Fields.LAST_PRICE), everySecond, e -> {});
        Subscription<FieldData> quotes = session.subscribe(List.of("IBM US Equity"),
                List.of(Fields.LAST_PRICE, Fields.BID), SubscriptionOptions.defaults(), e -> {});

        quotes.throttle(Duration.ofSeconds(1));
        session.publish("IBM US Equity", Map.of("BID", 9.0));

        assertEquals(9.0, quotes.latest("IBM US Equity").get(Fields.BID));
    }

    record Split(LocalDate exDate, long shares) {}

    @Test
    public void aReferenceValueOfEveryTypeAFieldIsReadAsReadsBack() {
        LocalDateTime updated = LocalDateTime.of(2026, 8, 25, 10, 0, 15);
        Field<LocalDateTime> lastUpdate = Field.of("LAST_UPDATE", LocalDateTime.class);
        Field<BigDecimal> price = Field.of("PX_LAST", BigDecimal.class);
        FakeBloombergSession session = new FakeBloombergSession()
                .reference("IBM US Equity", price, new BigDecimal("123.45"))
                .reference("IBM US Equity", lastUpdate, updated);

        assertAll(() -> assertEquals(new BigDecimal("123.45"), session.get("IBM US Equity", price)),
                () -> assertEquals(updated, session.get("IBM US Equity", lastUpdate)));
    }

    @Test
    public void aWholeNumberCanBeScriptedInAHistory() {
        Field<Integer> trades = Field.of("NUM_TRADES", Integer.class);
        FakeBloombergSession session = new FakeBloombergSession()
                .history("IBM US Equity", trades, Map.of(DATE, 42))
                .history("IBM US Equity", Fields.PX_VOLUME, Map.of(DATE, 1_000_000L));

        History day = History.between(DATE, DATE);
        assertEquals(Map.of(DATE, 42), session.history("IBM US Equity", trades, day));
        assertEquals(Map.of(DATE, 1_000_000L), session.history("IBM US Equity", Fields.PX_VOLUME, day));
    }

    @Test
    public void theRowsOfABulkFieldCanBeScriptedAsRecords() {
        Field<List<Split>> splits = Field.bulk("EQY_SPLIT_HIST", Split.class);
        Fields.Dividend dividend = new Fields.Dividend(DATE, DATE, DATE, DATE, 1.68, "Quarter", "Regular Cash");
        FakeBloombergSession session = new FakeBloombergSession()
                .reference("IBM US Equity", Fields.DVD_HIST, List.of(dividend))
                .reference("IBM US Equity", splits, List.of(new Split(DATE, 2)));

        assertEquals(List.of(dividend), session.get("IBM US Equity", Fields.DVD_HIST));
        assertEquals(List.of(new Split(DATE, 2)), session.get("IBM US Equity", splits));
    }

    @Test
    public void aWholeNumberCanBeScriptedInABulkRow() {
        Field<List<Split>> splits = Field.bulk("EQY_SPLIT_HIST", Split.class);
        FakeBloombergSession session = new FakeBloombergSession()
                .reference("IBM US Equity", "EQY_SPLIT_HIST", List.of(Map.of("Ex Date", DATE, "Shares", 2)));

        assertEquals(List.of(new Split(DATE, 2)), session.get("IBM US Equity", splits));
    }

    record DecimalQuote(BigDecimal pxLast, @Nullable BigDecimal pxBid) {}

    record DecimalLast(@Nullable BigDecimal lastPrice) {}

    record Payment(LocalDate exDate, LocalDate payDate, BigDecimal divAmount) {}

    /**
     * Bloomberg sends a price as a double: a {@code BigDecimal} component reads the decimal the double prints as, in a
     * reference record, a history record, the rows of a bulk field and a subscription's snapshots.
     */
    @Test
    public void aBigDecimalComponentReadsTheDecimalADoublePrintsAs() {
        Payment payment = new Payment(DATE, DATE.plusDays(14), new BigDecimal("0.52"));
        FakeBloombergSession session = new FakeBloombergSession()
                .reference("IBM US Equity", "PX_LAST", 0.52)
                .reference("IBM US Equity", Field.bulk("DVD_HIST", Payment.class), List.of(payment))
                .history("IBM US Equity", Field.of("PX_LAST", BigDecimal.class), Map.of(DATE, new BigDecimal("101.1")));
        List<SubscriptionEvent<DecimalLast>> events = new ArrayList<>();
        session.subscribe(List.of("IBM US Equity"), DecimalLast.class, SubscriptionOptions.defaults(),
                withoutStatus(events));
        session.publish("IBM US Equity", Map.of("LAST_PRICE", 101.17));

        assertAll(
                () -> assertEquals(new DecimalQuote(new BigDecimal("0.52"), null),
                        session.get("IBM US Equity", DecimalQuote.class)),
                () -> assertEquals(Map.of(DATE, new DecimalQuote(new BigDecimal("101.1"), null)),
                        session.history("IBM US Equity", DecimalQuote.class, History.between(DATE, DATE))),
                () -> assertEquals(List.of(payment),
                        session.get("IBM US Equity", Field.bulk("DVD_HIST", Payment.class))),
                () -> assertEquals(new BigDecimal("101.17"),
                        ((SubscriptionEvent.Update<DecimalLast>) events.get(0)).snapshot().lastPrice()));
    }

    /**
     * A {@code BigDecimal} has no {@code NaN}: a missing one reads null under either policy, as a {@code Long} does.
     */
    @Test
    public void aMissingBigDecimalComponentReadsNullUnderEitherPolicy() {
        FakeBloombergSession session = new FakeBloombergSession().reference("IBM US Equity", "PX_LAST", 1.5);

        assertAll(
                () -> assertNull(session.get("IBM US Equity", DecimalQuote.class).pxBid()),
                () -> assertNull(session.get("IBM US Equity", DecimalQuote.class,
                        Ref.defaults().missing(Missing.NAN)).pxBid()));
    }

    @Test
    public void theOverridesOfEachFieldAreRecorded() {
        Field<Double> bestEps = Fields.BEST_EPS;
        FakeBloombergSession session = new FakeBloombergSession().reference("IBM US Equity", bestEps, 8.25);

        session.get("IBM US Equity", bestEps.override("BEST_FPERIOD_OVERRIDE", "1FY"));
        session.get("IBM US Equity", List.of(bestEps.override("BEST_FPERIOD_OVERRIDE", "2FY")), Ref.defaults());
        session.get("IBM US Equity", Eps.class);

        List<FakeBloombergSession.Request> requests = session.requests();
        Map<String, String> thisYear = Map.of("BEST_FPERIOD_OVERRIDE", "1FY");
        Map<String, String> nextYear = Map.of("BEST_FPERIOD_OVERRIDE", "2FY");
        assertEquals(List.of(thisYear), requests.get(0).fieldOverrides());
        assertEquals(Map.of(), requests.get(0).overrides(), "the call as a whole has none");
        assertEquals(List.of(nextYear), requests.get(1).fieldOverrides());
        assertEquals(List.of(thisYear, nextYear), requests.get(2).fieldOverrides(), "one per component");
    }

    @Test
    public void aFieldErrorIsReportedByAHistoricalRequest() {
        FakeBloombergSession session = new FakeBloombergSession()
                .history("IBM US Equity", Fields.PX_LAST, Map.of(DATE, 1.0))
                .invalidField("IBM US Equity", "PX_VOLUME");

        Result<Map<String, NavigableMap<LocalDate, Long>>> result = session.history(List.of("IBM US Equity"),
                Fields.PX_VOLUME, History.between(DATE, DATE));

        assertEquals(1, result.errors().size(), result.toString());
        assertEquals("BAD_FLD", result.errors().get(0).category());
        assertEquals("Invalid field", result.errors().get(0).message());
    }

    @Test
    public void aSecurityBloombergRejectsIsNotAMissingValue() {
        FakeBloombergSession session = new FakeBloombergSession()
                .securityError("XXX", "BAD_SEC", "Unknown/Invalid Security");

        BloombergDataException unknown = assertThrows(BloombergDataException.class, () -> session.get("XXX", Fields.PX_LAST));
        assertFalse(unknown instanceof MissingValueException, unknown.toString());
        assertEquals("BAD_SEC", unknown.errors().get(0).category());
    }

    /**
     * Bloomberg refuses a field it does not know and a field that does not apply to the security with the same
     * category, and tells them apart by the subcategory: only the second is a missing value.
     */
    @Test
    public void aFieldScriptedAsNotApplicableIsAMissingValue() {
        FakeBloombergSession session = new FakeBloombergSession()
                .notApplicable("EUR Curncy", Fields.EQY_SH_OUT)
                .invalidField("EUR Curncy", "CIE_DES_NUM_LINES");

        MissingValueException absent = assertThrows(MissingValueException.class,
                () -> session.get("EUR Curncy", Fields.EQY_SH_OUT));
        assertEquals("NOT_APPLICABLE_TO_REF_DATA", absent.errors().get(0).subcategory());
        BloombergDataException unknown = assertThrows(BloombergDataException.class,
                () -> session.get("EUR Curncy", Field.of("CIE_DES_NUM_LINES", Integer.class)));
        assertFalse(unknown instanceof MissingValueException, unknown.toString());
        assertEquals("INVALID_FIELD", unknown.errors().get(0).subcategory());
    }

    /**
     * In a history Bloomberg refuses a field it does not know as it refuses a field it keeps no history of: only the
     * message differs.
     */
    @Test
    public void aHistoricalRequestTellsTheTwoRefusalsApartOnlyByTheirMessage() {
        FakeBloombergSession session = new FakeBloombergSession()
                .notApplicable("EUR Curncy", Fields.EQY_SH_OUT)
                .invalidField("EUR Curncy", Fields.PX_VOLUME);
        History day = History.between(DATE, DATE);

        List<FieldError> notApplicable = session.history(List.of("EUR Curncy"), Fields.EQY_SH_OUT, day).fieldErrors();
        List<FieldError> unknown = session.history(List.of("EUR Curncy"), Fields.PX_VOLUME, day).fieldErrors();

        assertEquals("NOT_APPLICABLE_TO_HIST_DATA", notApplicable.get(0).subcategory());
        assertEquals("NOT_APPLICABLE_TO_HIST_DATA", unknown.get(0).subcategory());
        assertEquals("Not valid historical field", notApplicable.get(0).message());
        assertEquals("Invalid field", unknown.get(0).message());
    }

    @Test
    public void aFieldScriptedAsInvalidGetsBloombergsHistoricalRefusal() {
        FakeBloombergSession session = new FakeBloombergSession().invalidField("EUR Curncy", "CIE_DES_NUM_LINES");
        Field<Double> unknown = Field.of("CIE_DES_NUM_LINES", Double.class);

        Result<Map<String, NavigableMap<LocalDate, Double>>> result = session.history(List.of("EUR Curncy"), unknown,
                History.between(DATE, DATE));

        FieldError refused = result.fieldErrors().get(0);
        assertAll(
                () -> assertEquals(1, result.errors().size(), result.toString()),
                () -> assertEquals("BAD_FLD", refused.category()),
                () -> assertEquals("NOT_APPLICABLE_TO_HIST_DATA", refused.subcategory()),
                () -> assertEquals(1, refused.code()),
                () -> assertEquals("Invalid field", refused.message()));
    }

    /**
     * Bloomberg refuses a history whose override it does not know with an error of its own, not the one it gives a
     * reference request.
     */
    @Test
    public void anInvalidFieldRefusesAHistoryThatOverridesItAsBloombergDoes() {
        FakeBloombergSession session = new FakeBloombergSession()
                .history("IBM US Equity", Fields.PX_LAST, Map.of(DATE, 1.0))
                .invalidField("IBM US Equity", "EQY_FUND_CRNCY");
        History day = History.between(DATE, DATE);

        RequestException refused = assertThrows(RequestException.class, () -> session.history(List.of("IBM US Equity"),
                Fields.PX_LAST, day.override("EQY_FUND_CRNCY", "XXX")));

        assertAll(
                () -> assertEquals("BAD_ARGS", refused.category()),
                () -> assertEquals("INVALID_OVERRIDE_FIELD", refused.subcategory()),
                () -> assertEquals(27, refused.code()),
                () -> assertTrue(refused.getMessage().contains("Invalid override field id specified"),
                        refused.getMessage()));
        assertEquals(Map.of(DATE, 1.0), session.history("IBM US Equity", Fields.PX_LAST, day), "a history without the override");
    }

    /**
     * The test names the kind of refusal, and the fake answers with Bloomberg's recorded words for it: no text the test
     * writes can turn a field that does not apply into one Bloomberg does not know.
     */
    @Test
    public void aFieldScriptedAsNotApplicableGetsBloombergsRefusal() {
        FakeBloombergSession session = new FakeBloombergSession().notApplicable("EUR Curncy", Fields.EQY_SH_OUT);

        DataError reference = assertThrows(MissingValueException.class,
                () -> session.get("EUR Curncy", Fields.EQY_SH_OUT)).errors().get(0);
        FieldError history = session.history(List.of("EUR Curncy"), Fields.EQY_SH_OUT, History.between(DATE, DATE))
                .fieldErrors().get(0);

        assertAll(
                () -> assertEquals("BAD_FLD", reference.category()),
                () -> assertEquals("NOT_APPLICABLE_TO_REF_DATA", reference.subcategory()),
                () -> assertEquals("Field not applicable to security", reference.message()),
                () -> assertEquals("BAD_FLD", history.category()),
                () -> assertEquals("NOT_APPLICABLE_TO_HIST_DATA", history.subcategory()),
                () -> assertEquals("Not valid historical field", history.message()));
    }

    @Test
    public void aFieldScriptedAsInvalidGetsBloombergsRefusal() {
        FakeBloombergSession session = new FakeBloombergSession().invalidField("EUR Curncy", "CIE_DES_NUM_LINES");

        BloombergDataException unknown = assertThrows(BloombergDataException.class,
                () -> session.get("EUR Curncy", Field.of("CIE_DES_NUM_LINES", Integer.class)));

        assertFalse(unknown instanceof MissingValueException, unknown.toString());
        DataError refused = unknown.errors().get(0);
        assertAll(
                () -> assertEquals("BAD_FLD", refused.category()),
                () -> assertEquals("INVALID_FIELD", refused.subcategory()),
                () -> assertEquals("Field not valid", refused.message()));
    }

    /**
     * Bloomberg refuses a request whose override it does not know; a field that does not apply to the security is one
     * it knows.
     */
    @Test
    public void onlyAnInvalidFieldRefusesARequestThatOverridesIt() {
        FakeBloombergSession session = new FakeBloombergSession()
                .reference("IBM US Equity", Fields.PX_LAST, 123.5)
                .notApplicable("IBM US Equity", "EQY_FUND_CRNCY");

        FieldData data = session.get("IBM US Equity", List.of(Fields.PX_LAST), Ref.defaults().override("EQY_FUND_CRNCY", "EUR"));

        assertEquals(123.5, data.get(Fields.PX_LAST));
    }

    /**
     * Bloomberg can refuse a field in reference data and still keep its history: neither script erases the other,
     * whichever comes first.
     */
    @Test
    public void aFieldRefusedInReferenceDataMayHaveAHistory() {
        Map<LocalDate, Long> volumes = Map.of(DATE, 1_000_000L);
        FakeBloombergSession errorFirst = new FakeBloombergSession()
                .notApplicable("IBM US Equity", Fields.PX_VOLUME)
                .history("IBM US Equity", Fields.PX_VOLUME, volumes);
        FakeBloombergSession historyFirst = new FakeBloombergSession()
                .history("IBM US Equity", Fields.PX_VOLUME, volumes)
                .notApplicable("IBM US Equity", Fields.PX_VOLUME);

        for (FakeBloombergSession session : List.of(errorFirst, historyFirst)) {
            Result<Map<String, FieldData>> reference = session.get(List.of("IBM US Equity"), List.of(Fields.PX_VOLUME));
            assertEquals(1, reference.fieldErrors().size(), reference.toString());
            assertEquals("BAD_FLD", reference.fieldErrors().get(0).category());
            assertEquals(volumes, session.history("IBM US Equity", Fields.PX_VOLUME, History.between(DATE, DATE)));
        }
    }

    @Test
    public void aScriptedTimeKeepsItsFractionOfASecond() {
        Field<LocalTime> start = Field.of("TRADING_DAY_START_TIME_EOD", LocalTime.class);
        LocalTime open = LocalTime.of(9, 30, 15, 123_000_000);
        FakeBloombergSession session = new FakeBloombergSession().reference("IBM US Equity", start, open);

        assertEquals(open, session.get("IBM US Equity", start));
    }

    @Test
    public void aPublishedFieldWithNoValueFailsSayingWhy() {
        FakeBloombergSession session = new FakeBloombergSession();
        session.subscribe(List.of("IBM US Equity"), List.of(Fields.LAST_PRICE), SubscriptionOptions.defaults(), e -> {});
        Map<String, @Nullable Object> noValue = new HashMap<>();
        noValue.put("LAST_PRICE", null);

        IllegalArgumentException empty = assertThrows(IllegalArgumentException.class,
                () -> session.publish("IBM US Equity", noValue));
        assertTrue(empty.getMessage().contains("LAST_PRICE") && empty.getMessage().contains("no value"),
                empty.getMessage());
    }

    @Test
    public void aPublishedFieldTheFixturesCannotSendFailsSayingWhy() {
        FakeBloombergSession session = new FakeBloombergSession();
        session.subscribe(List.of("IBM US Equity"), List.of(Field.of("EID", Integer.class)), SubscriptionOptions.defaults(),
                e -> {});

        IllegalArgumentException outside = assertThrows(IllegalArgumentException.class,
                () -> session.publish("IBM US Equity", Map.of("EID", 14005)));
        assertTrue(outside.getMessage().contains("EID") && outside.getMessage().contains("//blp/mktdata"),
                outside.getMessage());
    }

    @Test
    public void aScriptedRawMessageHoldsOnlyWhatWasScripted() {
        FakeBloombergSession session = new FakeBloombergSession()
                .responds("instrumentListRequest", List.of(Map.of("security", "AAPL US<equity>")));

        List<Map<String, Object>> messages = new ArrayList<>();
        session.request("//blp/instruments", "instrumentListRequest", Map.of("query", "AAPL")).forEach(messages::add);

        List<?> results = (List<?>) messages.get(0).get("results");
        assertEquals(1, results.size(), results.toString());
        assertEquals("AAPL US<equity>", ((Map<?, ?>) results.get(0)).get("security"));
    }

    @Test
    public void aListOfARawMessageCanBeScriptedEntryByEntry() {
        FakeBloombergSession session = new FakeBloombergSession().responds("instrumentListRequest", List.of(Map.of(
                "results", List.of(Map.of("security", "AAPL US<equity>", "description", "Apple Inc"),
                        Map.of("security", "AAPL UW<equity>", "description", "Apple Inc (Nasdaq)")))));

        List<Map<String, Object>> messages = new ArrayList<>();
        session.request("//blp/instruments", "instrumentListRequest", Map.of("query", "AAPL")).forEach(messages::add);

        assertEquals(List.of(Map.of("security", "AAPL US<equity>", "description", "Apple Inc"),
                        Map.of("security", "AAPL UW<equity>", "description", "Apple Inc (Nasdaq)")),
                messages.get(0).get("results"));
    }
}
