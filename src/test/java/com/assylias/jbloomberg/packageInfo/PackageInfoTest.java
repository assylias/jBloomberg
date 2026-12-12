package com.assylias.jbloomberg.packageInfo;

import com.assylias.jbloomberg.api.*;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("requires-bloomberg")
public class PackageInfoTest {

    private static BloombergSession session;

    @BeforeAll
    public static void beforeClass() {
        session = Bloomberg.connect();
    }

    @AfterAll
    public static void afterClass() {
        session.close();
    }

    @Test
    public void test_ReferenceExample() {
        Field<Double> priceInYen = Field.of("CRNCY_ADJ_PX_LAST", Double.class).override("EQY_FUND_CRNCY", "JPY");
        double result = session.get("SPX Index", priceInYen);
        System.out.println("SPX in Yen = " + result);
        assertTrue(result > 0 && Double.isFinite(result), "SPX in yen: " + result);
    }

    @Test
    public void test_HistoricalExample() {
        LocalDate now = LocalDate.now(ZoneId.systemDefault());
        History options = History.between(now.minusDays(7), now)
                .fill(History.Fill.NIL_VALUE)
                .days(History.Days.ALL_CALENDAR_DAYS);
        Map<LocalDate, Double> result = session.history("SPX Index", Field.of("PX_LAST", Double.class), options);
        assertFalse(result.isEmpty(), "no price in the last week");
        for (Map.Entry<LocalDate, Double> e : result.entrySet()) {
            LocalDate dt = e.getKey();
            double price = e.getValue();
            System.out.println("[" + dt + "] " + price);
            assertFalse(dt.isBefore(now.minusDays(7)) || dt.isAfter(now), dt + " is outside the window");
        }
    }

    @Test
    @Tag("intraday")
    public void test_IntradayBarExample() {
        Instant now = Instant.now();
        Bars options = Bars.between(now.minus(Duration.ofDays(7)), now, Duration.ofHours(1))
                .adjustment(Adjustment.only(Adjustment.Type.SPLITS)).fillInitialBar(true);
        List<Bar> result = session.bars("SPX Index", options);
        assertFalse(result.isEmpty(), "no bar in the last week");
        for (Bar bar : result) {
            Instant dt = bar.time();
            double price = bar.close();
            System.out.println("[" + dt + "] " + price);
            assertTrue(price > 0, "bar at " + dt + " closes at " + price);
        }
    }

    @Test
    @Tag("intraday")
    public void test_IntradayTickExample() {
        Instant now = Instant.now();
        Ticks options = Ticks.between(now.minus(Duration.ofMinutes(30)), now, TickType.BID, TickType.TRADE, TickType.ASK)
                .conditionCodes(true);
        try (ResponseStream<Tick> result = session.ticks("EUR Curncy", options)) {
            for (Tick tick : result) {
                Instant dt = tick.time();
                double price = tick.value();
                System.out.println("[" + dt + "] " + tick.type() + " " + price);
                assertFalse(dt.isBefore(now.minus(Duration.ofMinutes(30))) || dt.isAfter(now), dt + " is outside the window");
                assertTrue(Set.of(TickType.BID, TickType.TRADE, TickType.ASK).contains(tick.type()), tick.type().toString());
            }
        }
    }


    @Test
    public void test_SubscriptionExample() throws InterruptedException {
        record Quote(@Nullable Double lastPrice, @Nullable Double ask, @Nullable Integer askSize, Integer bid) {}
        List<Object> events = new CopyOnWriteArrayList<>();
        Subscription<Quote> subscription = session.subscribe(List.of("ESA Index"), Quote.class,
                SubscriptionOptions.defaults().conflation(Conflation.LATEST), event -> {
                    System.out.println(event);
                    events.add(event);
                });
        try {
            Thread.sleep(3000);
        } finally {
            subscription.close();
        }
        assertFalse(events.isEmpty(), "nothing arrived in 3 s, not even the first values");
    }
}
