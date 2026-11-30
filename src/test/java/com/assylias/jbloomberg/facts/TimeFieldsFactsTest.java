package com.assylias.jbloomberg.facts;

import com.assylias.jbloomberg.facts.Blpapi.Feed;
import com.assylias.jbloomberg.facts.Blpapi.Seen;
import com.bloomberglp.blpapi.CorrelationID;
import com.bloomberglp.blpapi.Element;
import com.bloomberglp.blpapi.Session;
import com.bloomberglp.blpapi.Subscription;
import com.bloomberglp.blpapi.SubscriptionList;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the time stamp fields {@code TRADE_UPDATE_STAMP_RT}, {@code BID_UPDATE_STAMP_RT}, {@code ASK_UPDATE_STAMP_RT},
 * {@code EVENT_TIME} and {@code TIME} cost a subscription, seen through blpapi alone on the Desktop API (blpapi
 * 3.26.10.1, first observed in November 2026): the quotes they add to a price subscription, how two subscriptions of one
 * security on one session share their traffic, and what {@code //blp/mktvwap} does with them. The message counts are
 * written to {@code build/terminal-facts/time-fields.txt}.
 * <p>
 * Run with {@code ./gradlew test -Pgroups=requires-bloomberg --tests "*TimeFieldsFactsTest"} while the markets of the
 * securities are open: the counts depend on the activity of the moment.
 */
@Tag("requires-bloomberg")
@SuppressWarnings("deprecation")
class TimeFieldsFactsTest {

    private static final String REPORT = "time-fields";
    private static final List<String> TIME_FIELDS = List.of("TRADE_UPDATE_STAMP_RT", "BID_UPDATE_STAMP_RT",
            "ASK_UPDATE_STAMP_RT", "EVENT_TIME", "TIME");
    private static final List<String> SECURITIES = List.of("EUR Curncy", "ESA Index", "XBTUSD Curncy");
    private static final Duration WINDOW = Duration.ofSeconds(30);

    private static List<String> withTimeFields(List<String> fields) {
        List<String> all = new ArrayList<>(fields);
        all.addAll(TIME_FIELDS);
        return all;
    }

    /**
     * A subscription to {@code LAST_PRICE} alone receives trades and summaries and no quote; the same subscription with
     * the time stamp fields receives every bid and ask quote as well. Each runs 30 seconds, one after the other on one
     * session. When first observed: {@code EUR Curncy} 693 messages without, 1,265 with (631 of them quotes);
     * {@code XBTUSD Curncy} 551 and 1,221 (594 quotes); {@code ESA Index} 1,833 and 2,165 (78 quotes).
     * The quotes are about half the messages of a currency pair with the time fields, which double its traffic.
     */
    @Test
    @Timeout(value = 3, unit = TimeUnit.MINUTES)
    void theTimeFieldsAddTheQuotesToAPriceSubscription() throws Exception {
        Feed feed = new Feed();
        Session session = Blpapi.desktop(feed, Blpapi.MKTDATA);
        try {
            int n = SECURITIES.size();
            for (boolean stamped : new boolean[]{false, true}) {
                SubscriptionList list = new SubscriptionList();
                for (int i = 0; i < n; i++) {
                    List<String> fields = stamped ? withTimeFields(List.of("LAST_PRICE")) : List.of("LAST_PRICE");
                    list.add(new Subscription(SECURITIES.get(i), fields, List.of("useGMT"),
                            new CorrelationID(i + 1 + (stamped ? n : 0))));
                }
                session.subscribe(list);
                Thread.sleep(WINDOW.toMillis());
                session.unsubscribe(list);
            }
            for (int i = 0; i < n; i++) {
                Map<String, Integer> plain = eventsOf(feed, i + 1);
                Map<String, Integer> stamped = eventsOf(feed, i + 1 + n);
                Blpapi.report(REPORT, SECURITIES.get(i) + ", " + WINDOW.toSeconds() + " s each, one after the other: "
                        + "LAST_PRICE alone " + total(plain) + " messages " + plain + "; with the time fields "
                        + total(stamped) + " messages " + stamped);
            }
            for (int i = 0; i < n; i++) {
                String security = SECURITIES.get(i);
                Map<String, Integer> plain = eventsOf(feed, i + 1);
                Map<String, Integer> stamped = eventsOf(feed, i + 1 + n);
                assertTrue(plain.containsKey("TRADE/NEW"), security + " had no trade in " + WINDOW + ": " + plain);
                assertFalse(hasQuotes(plain), security + ": quotes with LAST_PRICE alone: " + plain);
                assertTrue(hasQuotes(stamped), security + ": no quote with the time fields: " + stamped);
                if (security.endsWith("Curncy")) {
                    assertTrue(quotes(stamped) * 10 >= total(stamped) * 3, security + ": the quotes are under 30% of the "
                            + "messages with the time fields: " + stamped);
                }
            }
        } finally {
            session.stop();
        }
    }

    /**
     * Two subscriptions of one security on one session both receive the events of the union of their fields: side by
     * side with one that asks for the time stamp fields, a subscription to {@code LAST_PRICE} alone receives the quotes
     * too, the same messages as the other. On two sessions each receives its own.
     */
    @Test
    @Timeout(value = 3, unit = TimeUnit.MINUTES)
    void twoSubscriptionsOfASecurityOnOneSessionReceiveTheEventsOfBoth() throws Exception {
        Feed feed = new Feed();
        Feed other = new Feed();
        Session session = Blpapi.desktop(feed, Blpapi.MKTDATA);
        Session second = Blpapi.desktop(other, Blpapi.MKTDATA);
        try {
            String security = "XBTUSD Curncy";
            SubscriptionList both = new SubscriptionList();
            both.add(new Subscription(security, List.of("LAST_PRICE"), List.of("useGMT"), new CorrelationID(1)));
            both.add(new Subscription(security, withTimeFields(List.of("LAST_PRICE")), List.of("useGMT"),
                    new CorrelationID(2)));
            session.subscribe(both);
            Thread.sleep(15_000);
            session.unsubscribe(both);
            Map<String, Integer> plainBeside = eventsOf(feed, 1);
            Blpapi.report(REPORT, security + " side by side on one session, 15 s: LAST_PRICE alone " + plainBeside
                    + "; with the time fields " + eventsOf(feed, 2));

            SubscriptionList plain = new SubscriptionList();
            plain.add(new Subscription(security, List.of("LAST_PRICE"), List.of("useGMT"), new CorrelationID(3)));
            SubscriptionList stamped = new SubscriptionList();
            stamped.add(new Subscription(security, withTimeFields(List.of("LAST_PRICE")), List.of("useGMT"),
                    new CorrelationID(4)));
            session.subscribe(plain);
            second.subscribe(stamped);
            Thread.sleep(15_000);
            Map<String, Integer> plainApart = eventsOf(feed, 3);
            Map<String, Integer> stampedApart = eventsOf(other, 4);
            Blpapi.report(REPORT, security + " side by side on two sessions, 15 s: LAST_PRICE alone " + plainApart
                    + "; with the time fields " + stampedApart);

            assertTrue(hasQuotes(plainBeside), "no quote for LAST_PRICE alone beside the time fields: " + plainBeside);
            assertTrue(hasQuotes(stampedApart), "no quote with the time fields: " + stampedApart);
            assertFalse(hasQuotes(plainApart), "quotes for LAST_PRICE alone on a session of its own: " + plainApart);
        } finally {
            session.stop();
            second.stop();
        }
    }

    /**
     * {@code //blp/mktvwap}, subscribed with the full topic as the security, accepts the time stamp fields: it starts
     * the subscription and refuses none of them. But its messages carry none of them: a time field declared on
     * it stays null.
     */
    @Test
    @Timeout(value = 3, unit = TimeUnit.MINUTES)
    void theVwapServiceAcceptsTheTimeFieldsAndSendsNone() throws Exception {
        Feed feed = new Feed();
        Session session = Blpapi.desktop(feed, Blpapi.MKTDATA, "//blp/mktvwap");
        try {
            String topic = "//blp/mktvwap/ticker/IBM US Equity";
            List<String> fields = List.of("RT_PX_VWAP", "LAST_PRICE");
            SubscriptionList list = new SubscriptionList();
            list.add(new Subscription(topic, withTimeFields(fields), List.of("useGMT"), new CorrelationID(1)));
            session.subscribe(list);
            assertTrue(feed.await(s -> s.has(1) && (s.is("SubscriptionStarted") || s.is("SubscriptionFailure")),
                    Duration.ofSeconds(30)), "neither started nor failed");
            Thread.sleep(20_000);
            List<String> statuses = new ArrayList<>();
            List<String> refused = new ArrayList<>();
            List<String> timesCarried = new ArrayList<>();
            int data = 0;
            for (Seen s : feed.of(1)) {
                if (s.isData()) {
                    data++;
                    for (String time : TIME_FIELDS) {
                        if (Blpapi.hasValue(s.element(), time) && !timesCarried.contains(time)) timesCarried.add(time);
                    }
                    continue;
                }
                statuses.add(s.messageType());
                if (s.is("SubscriptionStarted")) {
                    Element exceptions = s.element().getElement("exceptions");
                    for (int i = 0; i < exceptions.numValues(); i++) {
                        Element exception = exceptions.getValueAsElement(i);
                        refused.add(exception.getElementAsString("fieldId") + " "
                                + exception.getElement("reason").getElementAsString("category"));
                    }
                }
                if (s.is("SubscriptionFailure")) refused.add(Blpapi.oneLine(s.message()));
            }
            Blpapi.report(REPORT, topic + " with the time fields, " + fields + ": " + statuses + ", refused " + refused
                    + ", " + data + " data messages in 20 s, time fields carried " + timesCarried);
            assertTrue(statuses.contains("SubscriptionStarted"), "not started: " + statuses + " " + refused);
            assertTrue(refused.isEmpty(), "refused: " + refused);
            assertTrue(data > 0, "no data message");
            assertTrue(timesCarried.isEmpty(), "time fields carried: " + timesCarried);
        } finally {
            session.stop();
        }
    }

    /**
     * The messages of a subscription by market data event type and subtype ({@code TRADE/NEW}, {@code QUOTE/BID}...).
     */
    private static Map<String, Integer> eventsOf(Feed feed, long cid) {
        Map<String, Integer> events = new TreeMap<>();
        for (Seen s : feed.of(cid)) {
            if (s.isData()) events.merge(s.marketDataEvent(), 1, Integer::sum);
        }
        return events;
    }

    private static boolean hasQuotes(Map<String, Integer> events) {
        return events.keySet().stream().anyMatch(e -> e.startsWith("QUOTE"));
    }

    private static int quotes(Map<String, Integer> events) {
        return events.entrySet().stream().filter(e -> e.getKey().startsWith("QUOTE")).mapToInt(Map.Entry::getValue)
                .sum();
    }

    private static int total(Map<String, Integer> events) {
        return events.values().stream().mapToInt(Integer::intValue).sum();
    }
}
