package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.Bar;
import com.assylias.jbloomberg.api.BloombergDataException;
import com.assylias.jbloomberg.api.BloombergSession;
import com.assylias.jbloomberg.api.Element;
import com.assylias.jbloomberg.api.Field;
import com.assylias.jbloomberg.api.Missing;
import com.assylias.jbloomberg.api.MissingValueException;
import com.assylias.jbloomberg.api.Overriding;
import com.assylias.jbloomberg.api.ResponseStream;
import com.assylias.jbloomberg.api.Tick;
import com.assylias.jbloomberg.api.TickType;
import com.assylias.jbloomberg.api.Ticks;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Ticks and bars read into a record of the caller's: each component reads the element of its name, or the one
 * {@link Element} names, so an element a request option adds reaches the caller although {@link Tick} and {@link Bar}
 * have no place for it.
 */
@Tag("unit")
class IntradayRecordsTest {

    private static final String CURRENCY = "EUR Curncy";
    private static final String INDEX = "SPX Index";
    private static final String EQUITY = "IBM US Equity";
    private static final String UNKNOWN_SECURITY = "XXX";

    record Trade(Instant time, TickType type, double value, long size) {}

    record Priced(@Element("value") double price) {}

    record Typed(TickType type, @Element("type") String bloombergType) {}

    record WithYield(Instant time, double yield) {}

    record WithCount(Instant time, double value, long tradeCount) {}

    record Coded(double value, String exchangeCode, @Nullable String conditionCodes) {}

    record WithTradeId(Instant time, double value, @Nullable String tradeId) {}

    record Hourly(Instant time, double close, long volume, int numEvents) {}

    record HourlyYield(Instant time, double yield) {}

    record Named(@Field.Name("VALUE") double value) {}

    record Overridden(@Overriding("EQY_FUND_CRNCY=JPY") double value) {}

    record Listed(List<String> conditionCodes) {}

    record DecimalTrade(BigDecimal value, @Nullable BigDecimal yield) {}

    // ---- ticks ----------------------------------------------------------------------------------------------------

    @Test
    void aRecordReadsWhatATickReads() {
        try (BloombergSession session = new FakeTerminal().connect()) {
            List<Tick> ticks = ticks(session);
            List<Trade> trades = records(session, Trade.class, trades());

            assertFalse(trades.isEmpty());
            assertEquals(ticks.stream().map(t -> new Trade(t.time(), t.type(), t.value(), t.size())).toList(), trades);
        }
    }

    /**
     * A tick's price is a double: a {@code BigDecimal} component reads the decimal it prints as, and one no tick carries
     * reads null under either policy.
     */
    @Test
    void aBigDecimalComponentReadsTheDecimalATickPrintsAs() {
        try (BloombergSession session = new FakeTerminal().connect()) {
            List<BigDecimal> prices = ticks(session).stream()
                    .map(t -> BigDecimal.valueOf(t.value()).stripTrailingZeros()).toList();
            List<DecimalTrade> trades = records(session, DecimalTrade.class, trades());
            List<DecimalTrade> filled = records(session, DecimalTrade.class, trades().missing(Missing.NAN));

            assertFalse(trades.isEmpty());
            assertEquals(prices, trades.stream().map(t -> t.value().stripTrailingZeros()).toList());
            assertTrue(trades.stream().allMatch(t -> t.yield() == null), "a tick carries a yield");
            assertTrue(filled.stream().allMatch(t -> t.yield() == null), "NAN filled a BigDecimal");
        }
    }

    @Test
    void anElementAnnotationNamesTheElementAComponentReads() {
        try (BloombergSession session = new FakeTerminal().connect()) {
            List<Tick> ticks = ticks(session);

            assertEquals(ticks.stream().map(Tick::value).toList(),
                    records(session, Priced.class, trades()).stream().map(Priced::price).toList());
        }
    }

    /**
     * The elements an option adds reach the components of their names, and a component that only some ticks carry,
     * as only some trades of a share carry condition codes, reads null on the others.
     */
    @Test
    void aComponentReadsTheElementAnOptionAdds() {
        try (BloombergSession session = new FakeTerminal().connect()) {
            List<Tick> ticks;
            try (ResponseStream<Tick> rows = session.ticks(EQUITY, coded())) {
                ticks = rows.toList();
            }
            List<Coded> coded;
            try (ResponseStream<Coded> rows = session.ticks(EQUITY, Coded.class, coded())) {
                coded = rows.toList();
            }

            assertEquals(ticks.stream().map(t -> new Coded(t.value(), t.exchangeCode(), t.conditionCodes())).toList(),
                    coded);
            assertTrue(coded.stream().anyMatch(c -> c.conditionCodes() != null), "no trade carries condition codes");
            assertTrue(coded.stream().anyMatch(c -> c.conditionCodes() == null), "every trade carries condition codes");
        }
    }

    @Test
    void aNullableComponentNoTickCarriesReadsNull() {
        try (BloombergSession session = new FakeTerminal().connect()) {
            List<WithTradeId> trades = records(session, WithTradeId.class, trades());

            assertFalse(trades.isEmpty());
            assertTrue(trades.stream().allMatch(trade -> trade.tradeId() == null));
        }
    }

    /**
     * A primitive component no tick carries fails at the first tick, and the failure ends the stream, as a request for
     * one security throws. The message names the element and says why it may be absent, without naming an option.
     */
    @Test
    void aPrimitiveComponentNoTickCarriesFailsTheStream() {
        try (BloombergSession session = new FakeTerminal().connect();
             ResponseStream<WithYield> rows = session.ticks(CURRENCY, WithYield.class, trades())) {
            Iterator<WithYield> iterator = rows.iterator();

            MissingValueException e = assertThrows(MissingValueException.class, iterator::next);

            assertEquals(CURRENCY, e.security());
            assertTrue(e.getMessage().contains("yield"), e.getMessage());
            assertTrue(e.getMessage().contains("only when the request sets the option that adds it"), e.getMessage());
            assertSame(e, assertThrows(MissingValueException.class, iterator::hasNext), "the stream has ended");
        }
    }

    @Test
    void missingNanPutsNanInAFloatingPointComponent() {
        try (BloombergSession session = new FakeTerminal().connect()) {
            int count = ticks(session).size();
            List<WithYield> rows = records(session, WithYield.class, trades().missing(Missing.NAN));

            assertEquals(count, rows.size());
            assertTrue(rows.stream().allMatch(row -> Double.isNaN(row.yield())));
        }
    }

    @Test
    void missingNanStillFailsAnIntegralComponent() {
        try (BloombergSession session = new FakeTerminal().connect();
             ResponseStream<WithCount> rows = session.ticks(CURRENCY, WithCount.class, trades().missing(Missing.NAN))) {
            MissingValueException e = assertThrows(MissingValueException.class, rows::toList);

            assertTrue(e.getMessage().contains("tradeCount"), e.getMessage());
        }
    }

    /**
     * An event type the enum does not name, such as those {@code includeNonPlottableEvents} adds, is
     * {@link TickType#OTHER}, its name readable as a string, and the ticks after it are read.
     */
    @Test
    void anUnknownEventTypeIsOtherAndTheStreamGoesOn() {
        FakeTerminal terminal = new FakeTerminal().answers(RequestName.INTRADAY_TICK,
                ticks -> ticks.set(0, "type", "SOMETHING_NEW"));

        int count;
        try (BloombergSession recorded = new FakeTerminal().connect()) {
            count = ticks(recorded).size();
        }
        try (BloombergSession session = terminal.connect()) {
            List<Typed> rows = records(session, Typed.class, trades());
            List<Tick> ticks = ticks(session);

            assertEquals(count, rows.size());
            assertEquals(new Typed(TickType.OTHER, "SOMETHING_NEW"), rows.get(0));
            assertEquals(new Typed(TickType.TRADE, "TRADE"), rows.get(1));
            assertEquals(count, ticks.size());
            assertEquals(TickType.OTHER, ticks.get(0).type());
        }
    }

    @Test
    void anInvalidSecurityFailsTheRecordStreamAsItFailsTicks() {
        try (BloombergSession session = new FakeTerminal().connect();
             ResponseStream<Trade> rows = session.ticks(UNKNOWN_SECURITY, Trade.class, trades())) {
            BloombergDataException e = assertThrows(BloombergDataException.class, rows::toList);

            assertEquals("BAD_SEC", e.errors().get(0).category());
            assertEquals(e.errors(), rows.errors());
        }
    }

    /**
     * A record no tick can fill is refused before the request is sent: a component that names a Bloomberg field or an
     * override, which a tick has neither of, and a list, which no element of a tick is.
     */
    @Test
    void aRecordATickCannotFillIsRefusedBeforeTheRequest() {
        FakeTerminal terminal = new FakeTerminal();
        try (BloombergSession session = terminal.connect()) {
            IllegalArgumentException named = assertThrows(IllegalArgumentException.class,
                    () -> session.ticks(CURRENCY, Named.class, trades()));
            assertThrows(IllegalArgumentException.class, () -> session.ticks(CURRENCY, Overridden.class, trades()));
            assertThrows(IllegalArgumentException.class, () -> session.ticks(CURRENCY, Listed.class, trades()));
            assertThrows(IllegalArgumentException.class, () -> session.bars(INDEX, Named.class, hourly()));

            assertTrue(named.getMessage().contains("Element"), named.getMessage());
            assertTrue(terminal.sent().isEmpty(), "nothing was sent");
        }
    }

    // ---- bars -----------------------------------------------------------------------------------------------------

    @Test
    void aBarRecordIsStreamed() {
        try (BloombergSession session = new FakeTerminal().connect()) {
            List<Bar> bars = session.bars(INDEX, hourly());
            List<Hourly> rows;
            try (ResponseStream<Hourly> stream = session.bars(INDEX, Hourly.class, hourly())) {
                rows = stream.toList();
            }

            assertFalse(rows.isEmpty());
            assertEquals(bars.stream().map(b -> new Hourly(b.time(), b.close(), b.volume(), b.numEvents())).toList(), rows);
        }
    }

    @Test
    void aPrimitiveComponentNoBarCarriesFailsUnderFailAndIsNanUnderNan() {
        try (BloombergSession session = new FakeTerminal().connect()) {
            int count = session.bars(INDEX, hourly()).size();

            try (ResponseStream<HourlyYield> stream = session.bars(INDEX, HourlyYield.class, hourly())) {
                MissingValueException e = assertThrows(MissingValueException.class, stream::toList);
                assertTrue(e.getMessage().contains("yield"), e.getMessage());
            }
            try (ResponseStream<HourlyYield> stream = session.bars(INDEX, HourlyYield.class, hourly().missing(Missing.NAN))) {
                List<HourlyYield> rows = stream.toList();
                assertEquals(count, rows.size());
                assertTrue(Double.isNaN(rows.get(0).yield()));
            }
        }
    }

    @Test
    void anInvalidSecurityFailsTheBarStream() {
        try (BloombergSession session = new FakeTerminal().connect();
             ResponseStream<Hourly> rows = session.bars(UNKNOWN_SECURITY, Hourly.class, hourly())) {
            BloombergDataException e = assertThrows(BloombergDataException.class, rows::toList);

            assertInstanceOf(com.assylias.jbloomberg.api.SecurityError.class, e.errors().get(0));
            assertEquals("BAD_SEC", e.errors().get(0).category());
        }
    }

    // ---- helpers --------------------------------------------------------------------------------------------------

    private static Ticks coded() {
        return Ticks.between(RecordedWindows.TICKS_WITH_CODES.from(), RecordedWindows.TICKS_WITH_CODES.to(), TickType.TRADE)
                .conditionCodes(true)
                .exchangeCodes(true);
    }

    private static Ticks trades() {
        return Ticks.between(RecordedWindows.TICKS.from(), RecordedWindows.TICKS.to(), TickType.TRADE);
    }

    private static com.assylias.jbloomberg.api.Bars hourly() {
        return com.assylias.jbloomberg.api.Bars.between(RecordedWindows.BARS.from(), RecordedWindows.BARS.to(),
                Duration.ofHours(1));
    }

    private static List<Tick> ticks(BloombergSession session) {
        try (ResponseStream<Tick> rows = session.ticks(CURRENCY, trades())) {
            return rows.toList();
        }
    }

    private static <T extends Record> List<T> records(BloombergSession session, Class<T> type, Ticks options) {
        try (ResponseStream<T> rows = session.ticks(CURRENCY, type, options)) {
            return new ArrayList<>(rows.toList());
        }
    }
}
