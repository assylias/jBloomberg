package com.assylias.jbloomberg.facts;

import com.assylias.jbloomberg.api.Bar;
import com.assylias.jbloomberg.api.Bars;
import com.assylias.jbloomberg.api.Bloomberg;
import com.assylias.jbloomberg.api.BloombergSession;
import com.assylias.jbloomberg.api.Connection;
import com.assylias.jbloomberg.api.ResponseStream;
import com.bloomberglp.blpapi.Element;
import com.bloomberglp.blpapi.Session;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * What the {@code value} of an intraday bar is (Desktop API, blpapi 3.26.10.1, first observed in November 2026): the
 * hourly trade bars of a future quoted in index points with a contract multiplier ({@code ES1 Index}, the front
 * contract) and of an equity quoted in pence ({@code VOD LN Equity}), over two hours of the most recent weekday. The
 * value of a bar divided by its volume is compared with the bar's low and high, and the contract multiplier and the quote unit of
 * each security are read from reference data. The bars, as {@link Bar} and as a record, are written to
 * {@code build/terminal-facts/bar-value.txt}.
 * <p>
 * Each security is asked for twice, once for each form of bars. The window is the two hours before 12:00 UTC of the
 * most recent weekday, so the test skips itself when that day was a holiday. It sends intraday requests, so it needs
 * the group {@code intraday} as well. Run with
 * {@code ./gradlew test -Pgroups=requires-bloomberg,intraday --tests "*BarValueFactsTest"}.
 */
@Tag("requires-bloomberg")
@Tag("intraday")
@SuppressWarnings("deprecation")
class BarValueFactsTest {

    private static final String FUTURE = "ES1 Index";
    private static final String EQUITY = "VOD LN Equity";

    /**
     * The same components as {@link Bar}, read by name.
     */
    record Hourly(Instant time, double open, double high, double low, double close, long volume, int numEvents,
                  double value) {
    }

    @Test
    @Timeout(value = 5, unit = TimeUnit.MINUTES)
    void theValueOfABarIsTheSumOfPriceTimesSizeInTheQuoteUnitWithoutTheContractMultiplier() throws Exception {
        Instant to = lastWindowEnd();
        Instant from = to.minus(Duration.ofHours(2));
        Bars options = Bars.between(from, to, Duration.ofMinutes(60));
        Map<String, List<Bar>> bars = new LinkedHashMap<>();
        try (BloombergSession session = Bloomberg.connect(Connection.desktop())) {
            for (String security : List.of(FUTURE, EQUITY)) {
                List<Bar> asBars = session.bars(security, options);
                List<Hourly> asRecords;
                try (ResponseStream<Hourly> stream = session.bars(security, Hourly.class, options)) {
                    asRecords = stream.stream().toList();
                }
                assertEquals(asBars.size(), asRecords.size(), security);
                for (int i = 0; i < asBars.size(); i++) {
                    Bar b = asBars.get(i);
                    assertEquals(new Hourly(b.time(), b.open(), b.high(), b.low(), b.close(), b.volume(), b.numEvents(),
                            b.value()), asRecords.get(i), security);
                }
                bars.put(security, asBars);
            }
        }
        Map<String, Map<String, String>> reference = reference();

        Blpapi.report("bar-value", "window " + from + " to " + to + ", interval 60 minutes");
        for (Map.Entry<String, List<Bar>> e : bars.entrySet()) {
            Blpapi.report("bar-value", e.getKey() + " reference " + reference.get(e.getKey()));
            for (Bar b : e.getValue()) {
                double ratio = b.volume() == 0 ? Double.NaN : b.value() / b.volume();
                Blpapi.report("bar-value", e.getKey() + " " + b + " value/volume=" + ratio + " low=" + b.low()
                        + " high=" + b.high());
            }
        }
        assertEquals("GBp", reference.get(EQUITY).get("CRNCY"));
        assertEquals("50.0", reference.get(FUTURE).get("FUT_CONT_SIZE"));
        for (Map.Entry<String, List<Bar>> e : bars.entrySet()) {
            assumeFalse(e.getValue().isEmpty(), "no bar of " + e.getKey() + " on " + from + ": a holiday?");
            assertTrue(e.getValue().stream().anyMatch(b -> b.volume() > 0), e.getKey());
            for (Bar b : e.getValue()) {
                if (b.volume() == 0) continue;
                double ratio = b.value() / b.volume();
                assertTrue(ratio >= b.low() - 1e-6 && ratio <= b.high() + 1e-6,
                        e.getKey() + ": value / volume " + ratio + " is outside [" + b.low() + ", " + b.high() + "] in " + b);
            }
        }
    }

    private static Map<String, Map<String, String>> reference() throws Exception {
        Session session = Blpapi.desktop(null, Blpapi.REFDATA);
        try {
            List<String> fields = List.of("PX_LAST", "CRNCY", "FUT_CONT_SIZE", "PRICE_MULTIPLIER", "QUOTE_UNITS");
            Map<String, Element> data = Blpapi.reference(session, List.of(FUTURE, EQUITY), fields, Map.of());
            Map<String, Map<String, String>> out = new LinkedHashMap<>();
            for (Map.Entry<String, Element> e : data.entrySet()) {
                Map<String, String> values = new LinkedHashMap<>();
                for (String field : fields) {
                    if (Blpapi.hasValue(e.getValue(), field)) values.put(field, e.getValue().getElementAsString(field));
                }
                out.put(e.getKey(), values);
            }
            return out;
        } finally {
            session.stop();
        }
    }

    /**
     * 12:00 UTC of the most recent weekday that has ended, at least two hours before now.
     */
    private static Instant lastWindowEnd() {
        Instant now = Instant.now();
        LocalDate day = LocalDate.ofInstant(now, ZoneOffset.UTC);
        while (true) {
            Instant end = day.atTime(LocalTime.NOON).toInstant(ZoneOffset.UTC);
            boolean weekday = day.getDayOfWeek() != DayOfWeek.SATURDAY && day.getDayOfWeek() != DayOfWeek.SUNDAY;
            if (weekday && !end.isAfter(now)) return end;
            day = day.minusDays(1);
        }
    }
}
