package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.Authorisation;
import com.assylias.jbloomberg.api.Bar;
import com.assylias.jbloomberg.api.Bars;
import com.assylias.jbloomberg.api.BloombergSession;
import com.assylias.jbloomberg.api.Connection;
import com.assylias.jbloomberg.api.Dated;
import com.assylias.jbloomberg.api.Field;
import com.assylias.jbloomberg.api.FieldData;
import com.assylias.jbloomberg.api.History;
import com.assylias.jbloomberg.api.Overriding;
import com.assylias.jbloomberg.api.Ref;
import com.assylias.jbloomberg.api.ResponseStream;
import com.assylias.jbloomberg.api.Result;
import com.assylias.jbloomberg.api.Status;
import com.assylias.jbloomberg.api.Subscription;
import com.assylias.jbloomberg.api.SubscriptionEvent;
import com.assylias.jbloomberg.api.SubscriptionOptions;
import com.assylias.jbloomberg.api.Tick;
import com.assylias.jbloomberg.api.TickType;
import com.assylias.jbloomberg.api.Ticks;
import com.assylias.jbloomberg.api.testing.FakeBloombergSession;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Ported from {@code packageInfo.PackageInfoTest}, which ran the examples in the package documentation against a
 * terminal and printed the results, so it only ever ran on a machine with one, and nothing checked its output.
 * <p>
 * The same examples run here against the recordings of the requests they make, and assert on what they produce: the
 * documentation is checked by the build rather than by whoever happens to read it. The dates the examples used to
 * take from the clock are the pinned ones of {@link RecordedWindows}, so that each example asks the same question on
 * every run.
 * <p>
 * The tests named {@code readme...} hold the examples of the README and of the package documentation as they are
 * written there, run against the published {@link FakeBloombergSession}, which answers any security and date a test
 * scripts: a change of the API that breaks an example breaks the build. Keep them in step with the documents.
 */
@Tag("unit")
@Timeout(value = 30, unit = TimeUnit.SECONDS)
public class DocumentedExamplesTest {

    record IndexQuote(@Nullable Double lastPrice, @Nullable Double ask, @Nullable Integer askSize) {}

    /**
     * The securities and the day the examples ask about, which are the ones the recordings answer for.
     */
    private static final String INDEX = "SPX Index";
    private static final String EQUITY = "IBM US Equity";
    private static final String OTHER_EQUITY = "SIE GY Equity";
    private static final String UNKNOWN_SECURITY = "XXX";

    @Test
    public void referenceExample() {
        FakeTerminal terminal = new FakeTerminal()
                .answers(RequestName.REFERENCE_DATA, values -> values.set(INDEX, "CRNCY_ADJ_PX_LAST", 620_000d));

        try (BloombergSession session = terminal.connect()) {
            Field<Double> priceInYen = Field.of("CRNCY_ADJ_PX_LAST", Double.class).override("EQY_FUND_CRNCY", "JPY");
            double value = session.get(INDEX, priceInYen);

            assertEquals(620_000d, value);
        }
    }

    @Test
    public void bulkReferenceExample() {
        record Dividend(LocalDate declaredDate, LocalDate exDate, double dividendAmount, String dividendType) {}
        record Dividends(@Field.Name("DVD_HIST") List<Dividend> history) {}

        String from = RecordedWindows.DIVIDENDS.from().format(Requests.REQUEST_DATE);
        String to = RecordedWindows.DIVIDENDS.to().format(Requests.REQUEST_DATE);
        FakeTerminal terminal = new FakeTerminal()
                .answers(RequestName.REFERENCE_DATA, values -> values
                        .set(EQUITY, "DVD_HIST", 0, "Dividend Amount", 1.25)
                        .set(EQUITY, "DVD_HIST", 0, "Dividend Type", "Regular Cash"));

        try (BloombergSession session = terminal.connect()) {
            Dividends byRecord = session.get(EQUITY, Dividends.class,
                    Ref.defaults().override("DVD_START_DT", from).override("DVD_END_DT", to));
            assertEquals(1.25, byRecord.history().get(0).dividendAmount());
            assertEquals("Regular Cash", byRecord.history().get(0).dividendType());

            Field<List<Dividend>> dvdHist = Field.bulk("DVD_HIST", Dividend.class)
                    .override("DVD_START_DT", from)
                    .override("DVD_END_DT", to);
            List<Dividend> byField = session.get(EQUITY, dvdHist);
            assertEquals(byRecord.history(), byField);
        }
    }

    @Test
    public void historicalExample() {
        LocalDate to = RecordedWindows.AS_OF;
        FakeTerminal terminal = new FakeTerminal()
                .answers(RequestName.HISTORICAL_DATA, values -> values.set(INDEX, to, "PX_LAST", 4246.59));

        try (BloombergSession session = terminal.connect()) {
            History options = History.between(to.minusDays(7), to)
                    .fill(History.Fill.NIL_VALUE)
                    .days(History.Days.ALL_CALENDAR_DAYS);
            NavigableMap<LocalDate, Double> closes = session.history(INDEX, Field.of("PX_LAST", Double.class), options);

            assertEquals(6, closes.size(), "a value on each of the week's trading days");
            assertEquals(4246.59, closes.get(to));
        }
    }

    @Test
    public void intradayBarExample() {
        FakeTerminal terminal = new FakeTerminal().answers(RequestName.INTRADAY_BAR, bars -> bars
                .set(0, "close", 4246.59)
                .set(0, "volume", 1_000_000));

        try (BloombergSession session = terminal.connect()) {
            RecordedWindows.Window week = RecordedWindows.BARS;
            Bars options = Bars.between(week.from(), week.to(), Duration.ofHours(1));
            List<Bar> bars = session.bars(INDEX, options);

            assertEquals(4246.59, bars.get(0).close());
            assertEquals(1_000_000, bars.get(0).volume());
        }
    }

    @Test
    public void intradayTickExample() {
        FakeTerminal terminal = new FakeTerminal().answers(RequestName.INTRADAY_TICK, ticks -> ticks
                .set(0, "value", 4246.59)
                .set(0, "exchangeCode", "UN"));

        try (BloombergSession session = terminal.connect()) {
            RecordedWindows.Window window = RecordedWindows.TICKS_WITH_CODES;
            Ticks options = Ticks.between(window.from(), window.to(), TickType.TRADE)
                    .conditionCodes(true)
                    .exchangeCodes(true);
            List<Tick> ticks;
            try (ResponseStream<Tick> rows = session.ticks(EQUITY, options)) {
                ticks = rows.stream().toList();
            }

            assertEquals(4246.59, ticks.get(0).value());
            assertEquals("UN", ticks.get(0).exchangeCode());
        }
    }

    @Test
    public void subscriptionExample() throws Exception {
        FakeTerminal terminal = new FakeTerminal();
        CountDownLatch received = new CountDownLatch(1);
        List<IndexQuote> quotes = new java.util.concurrent.CopyOnWriteArrayList<>();

        try (BloombergSession session = terminal.connect();
             Subscription<IndexQuote> subscription = session.subscribe(List.of("ESA Index"), IndexQuote.class, SubscriptionOptions.defaults(), event -> {
                 if (event instanceof SubscriptionEvent.Update<IndexQuote> update) {
                     quotes.add(update.snapshot());
                     received.countDown();
                 }
             })) {
            terminal.push(terminal.correlationIdOf("ESA Index"), quote -> quote
                    .set("LAST_PRICE", 4246.59)
                    .set("ASK", 4246.75)
                    .set("ASK_SIZE", 12));

            assertTrue(received.await(5, TimeUnit.SECONDS));
            assertEquals(new IndexQuote(4246.59, 4246.75, 12), quotes.get(0));
            assertEquals(4246.59, subscription.latest("ESA Index").lastPrice());
        }
    }

    @Test
    public void errorsExample() {
        FakeTerminal terminal = new FakeTerminal()
                .answers(RequestName.REFERENCE_DATA, values -> values.set(EQUITY, "PX_LAST", 123.5));

        try (BloombergSession session = terminal.connect()) {
            Field<Double> pxLast = Field.of("PX_LAST", Double.class);
            List<String> reported = new ArrayList<>();
            Result<Map<String, FieldData>> result =
                    session.get(List.of(EQUITY, OTHER_EQUITY, UNKNOWN_SECURITY), List.of(pxLast));
            Map<String, FieldData> data = result.valueReporting(errors -> errors.forEach(e -> reported.add(e.security() + ": " + e.message())));

            assertEquals(123.5, data.get(EQUITY).get(pxLast));
            assertEquals(1, reported.size(), reported.toString());
            assertTrue(reported.get(0).startsWith(UNKNOWN_SECURITY + ": Unknown/Invalid Security"), reported.get(0));
        }
    }

    private static final Logger log = LoggerFactory.getLogger(DocumentedExamplesTest.class);

    @Test
    public void readmeConnectionExample() {
        Connection connection = Connection.desktop().requestTimeout(Duration.ofSeconds(30));
        Connection bpipe = Connection.server("bpipe.example.com", 8194)
                .sessionIdentity(Authorisation.application("myApp"));

        assertEquals(Duration.ofSeconds(30), connection.requestTimeout());
        assertEquals(List.of(new Connection.Host("bpipe.example.com", 8194)), bpipe.hosts());
        assertEquals(Authorisation.application("myApp"), bpipe.sessionIdentity());
    }

    @Test
    public void readmeReferenceExample() {
        try (FakeBloombergSession session = new FakeBloombergSession()
                .reference(EQUITY, Map.of("PX_LAST", 123.5, "NAME", "IBM", "EQY_SH_OUT", 900.5, "BEST_EPS", 10.5))
                .reference(OTHER_EQUITY, "NAME", "Siemens")
                .reference(EQUITY, "DVD_HIST", List.of(Map.of("Declared Date", LocalDate.of(2026, 1, 27),
                        "Ex-Date", LocalDate.of(2026, 2, 10), "Dividend Amount", 1.68,
                        "Dividend Type", "Regular Cash")))) {

            record Quote(
                    double pxLast,
                    @Nullable String name,
                    @Field.Scale(1e6) @Nullable Double eqyShOut,
                    @Overriding("BEST_FPERIOD_OVERRIDE=1FY") @Nullable Double bestEps) {}

            // Single security (strict: returns the record or throws BloombergDataException)
            Quote ibm = session.get("IBM US Equity", Quote.class);

            // Multiple securities (tolerant: returns successful values plus structured errors)
            Result<Map<String, Quote>> result = session.get(List.of("IBM US Equity", "SIE GY Equity"), Quote.class);
            Map<String, Quote> quotes = result.valueReporting(errors ->
                    errors.forEach(e -> log.warn("{} {}: {}", e.security(), e.category(), e.message())));

            // Bulk reference data (e.g. dividend history or index members)
            record Dividend(LocalDate declaredDate, LocalDate exDate, double dividendAmount, String dividendType) {}
            Field<List<Dividend>> dvdHist = Field.bulk("DVD_HIST", Dividend.class)
                    .override("DVD_START_DT", "20260101")
                    .override("DVD_END_DT", "20260630");
            List<Dividend> dividends = session.get("IBM US Equity", dvdHist);

            // Dynamic fields via Field<T> and FieldData
            Field<Double> pxLast = Field.of("PX_LAST", Double.class);
            Field<String> name = Field.of("NAME", String.class);
            FieldData data = session.get("IBM US Equity", List.of(pxLast, name));

            assertEquals(new Quote(123.5, "IBM", 900_500_000d, 10.5), ibm);
            assertEquals(Map.of(EQUITY, ibm), quotes, "the other equity has no PX_LAST, which a double requires");
            assertEquals("MISSING_VALUE", result.errors().get(0).category());
            assertEquals(List.of(new Dividend(LocalDate.of(2026, 1, 27), LocalDate.of(2026, 2, 10), 1.68, "Regular Cash")),
                    dividends);
            assertEquals(Map.of("PX_LAST", 123.5, "NAME", "IBM"), data.asMap());
        }
    }

    @Test
    public void readmeHistoryExample() {
        Field<Double> close = Field.of("PX_LAST", Double.class);
        LocalDate monday = LocalDate.of(2026, 8, 24);
        try (FakeBloombergSession session = new FakeBloombergSession()
                .history(EQUITY, close, Map.of(LocalDate.of(2026, 1, 30), 118.0, monday, 120.0))
                .history(EQUITY, Field.of("PX_OPEN", Double.class), Map.of(monday, 119.0))
                .history(EQUITY, Field.of("PX_HIGH", Double.class), Map.of(monday, 121.0))
                .history(EQUITY, Field.of("PX_LOW", Double.class), Map.of(monday, 118.5))
                .history(EQUITY, Field.of("PX_VOLUME", Double.class), Map.of(monday, 1_000_000d))
                .history(OTHER_EQUITY, close, Map.of(monday, 99.5))
                .servingAsScripted()) {

            Field<Double> pxLast = Field.of("PX_LAST", Double.class);
            History monthly = History.between(LocalDate.of(2026, 1, 1), LocalDate.of(2026, 6, 30))
                    .monthly()
                    .adjusted();
            NavigableMap<LocalDate, Double> closes = session.history("IBM US Equity", pxLast, monthly);

            record DailyBar(double pxOpen, double pxHigh, double pxLow, double pxLast, long pxVolume) {}
            History daily = History.between(LocalDate.of(2026, 8, 24), LocalDate.of(2026, 8, 30)).adjusted();
            NavigableMap<LocalDate, DailyBar> series = session.history("IBM US Equity", DailyBar.class, daily);

            List<String> streamed = new ArrayList<>();
            try (ResponseStream<Dated<DailyBar>> stream = session.historyStream(List.of("IBM US Equity", "SIE GY Equity"), DailyBar.class, daily)) {
                for (Dated<DailyBar> point : stream) {
                    streamed.add(point.security() + " " + point.date() + " -> " + point.value().pxLast());
                }
                assertEquals(OTHER_EQUITY, stream.errors().get(0).security(), "the other equity has only a close");
            }

            assertEquals(Map.of(LocalDate.of(2026, 1, 30), 118.0), closes);
            assertEquals(Map.of(monday, new DailyBar(119.0, 121.0, 118.5, 120.0, 1_000_000)), series);
            assertEquals(List.of("IBM US Equity 2026-08-24 -> 120.0"), streamed);
        }
    }

    @Test
    public void readmeWithExample() {
        Field<Double> pxLast = Field.of("PX_LAST", Double.class);
        LocalDate from = LocalDate.of(2026, 8, 24);
        LocalDate to = LocalDate.of(2026, 8, 28);
        try (FakeBloombergSession session = new FakeBloombergSession()
                .history(EQUITY, pxLast, Map.of(to, 4.25))
                .servingAsScripted()) {

            History yields = History.between(from, to).with("pricingOption", "PRICING_OPTION_YIELD");

            assertEquals(Map.of(to, 4.25), session.history(EQUITY, pxLast, yields));
            assertEquals(Map.of("pricingOption", "PRICING_OPTION_YIELD"),
                    session.requests().get(0).options(History.class).elements());
            assertThrows(IllegalArgumentException.class,
                    () -> session.history(EQUITY, pxLast, History.between(from, to).with("pricingOptoin", "PRICING_OPTION_YIELD")),
                    "an element Bloomberg's definition of the request does not have");
        }
    }

    @Test
    public void readmeIntradayExample() {
        Instant from = Instant.parse("2026-08-28T14:00:00Z");
        Instant to = from.plus(Duration.ofHours(1));
        try (FakeBloombergSession session = new FakeBloombergSession()
                .bars(INDEX, List.of(new Bar(from, 4240, 4250, 4235, 4246.59, 1_000_000, 500, 4.2e9)))
                .ticks(EQUITY, List.of(new Tick(from, TickType.TRADE, 250.5, 100, "R6", "N"),
                        new Tick(from.plusSeconds(1), TickType.BID, 250.4, 300, null, "N")))
                .servingAsScripted()) {

            // Intraday OHLCV bars
            Bars barOptions = Bars.between(from, to, Duration.ofMinutes(5))
                    .adjusted()
                    .fillInitialBar(true);
            List<Bar> bars = session.bars("SPX Index", barOptions);

            // Streaming intraday ticks
            Ticks tickOptions = Ticks.between(from, to, TickType.TRADE, TickType.BID, TickType.ASK)
                    .conditionCodes(true)
                    .exchangeCodes(true);
            List<Tick> read = new ArrayList<>();
            try (ResponseStream<Tick> ticks = session.ticks("IBM US Equity", tickOptions)) {
                for (Tick tick : ticks) {
                    read.add(tick);
                }
            }

            // Ticks into a record of your own: each component reads the tick's element of the same name
            record Trade(Instant time, double value, long size, @Nullable String exchangeCode) {}
            List<Trade> traded = new ArrayList<>();
            try (ResponseStream<Trade> trades = session.ticks("IBM US Equity", Trade.class,
                    Ticks.between(from, to, TickType.TRADE).exchangeCodes(true))) {
                trades.forEach(traded::add);
            }

            assertEquals(4246.59, bars.get(0).close());
            assertEquals(List.of(TickType.TRADE, TickType.BID), read.stream().map(Tick::type).toList());
            assertEquals("R6", read.get(0).conditionCodes());
            assertEquals(List.of(new Trade(from, 250.5, 100, "N")), traded);
        }
    }

    @Test
    public void readmeSubscriptionExample() {
        try (FakeBloombergSession session = new FakeBloombergSession()) {
            record LiveQuote(@Nullable Double lastPrice, @Nullable Double bid, @Nullable Double ask) {}

            SubscriptionOptions options = SubscriptionOptions.defaults();
            Subscription<LiveQuote> sub = session.subscribe(List.of("ESA Index"), LiveQuote.class, options, event -> {
                if (event instanceof SubscriptionEvent.Update<LiveQuote> update) {
                    System.out.println(update.security() + " @ " + update.received() + ": " + update.snapshot());
                } else if (event instanceof SubscriptionEvent.Overflow<LiveQuote> overflow) {
                    System.out.println(overflow.security() + ": " + overflow.dropped() + " updates dropped");
                } else if (event instanceof SubscriptionEvent.Failed<LiveQuote> failed) {
                    System.out.println(failed.security() + " failed: " + failed.error().message());
                }
            });

            assertNull(sub.latest("ESA Index"), "no snapshot before the security's first message");
            assertInstanceOf(Status.Pending.class, sub.status("ESA Index"));

            session.publish("ESA Index", Map.of("LAST_PRICE", 4246.5, "BID", 4246.25));

            // later, from any thread: null until the security's first message has arrived
            LiveQuote latest = sub.latest("ESA Index");
            assertEquals(new LiveQuote(4246.5, 4246.25, null), latest);

            session.fail("ESA Index", "BAD_SEC", "Unknown/Invalid Security");
            assertInstanceOf(Status.Failed.class, sub.status("ESA Index"));
            sub.close();
        }
    }

    @Test
    public void readmeFakeExample() {
        Field<Double> pxLast = Field.of("PX_LAST", Double.class);
        FakeBloombergSession session = new FakeBloombergSession()
                .reference("IBM US Equity", pxLast, 123.5)
                .history("IBM US Equity", pxLast, Map.of(LocalDate.of(2026, 8, 28), 120.0))
                .securityError("INVALID", "BAD_SEC", "Unknown/Invalid Security");

        Subscription<FieldData> quotes = session.subscribe(List.of("IBM US Equity"), List.of(Field.of("LAST_PRICE", Double.class)),
                SubscriptionOptions.defaults(), event -> { });
        session.publish("IBM US Equity", Map.of("LAST_PRICE", 124.0));

        try (session) {
            LocalDate day = LocalDate.of(2026, 8, 28);
            assertEquals(123.5, session.get(EQUITY, pxLast));
            assertEquals(Map.of(day, 120.0), session.history(EQUITY, pxLast, History.between(day, day)));
            assertEquals("BAD_SEC", session.get(List.of("INVALID"), List.of(pxLast)).errors().get(0).category());
            assertEquals(124.0, quotes.latest(EQUITY).get(Field.of("LAST_PRICE", Double.class)));
        }
    }
}
