package com.assylias.jbloomberg.facts;

import com.assylias.jbloomberg.facts.Blpapi.Feed;
import com.assylias.jbloomberg.facts.Blpapi.Seen;
import com.bloomberglp.blpapi.CorrelationID;
import com.bloomberglp.blpapi.Datetime;
import com.bloomberglp.blpapi.Element;
import com.bloomberglp.blpapi.Session;
import com.bloomberglp.blpapi.Subscription;
import com.bloomberglp.blpapi.SubscriptionList;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What {@code //blp/mktdata} does with a subscription, seen through blpapi alone (Desktop API, blpapi 3.26.10.1,
 * first observed in November 2026). The security is a cryptocurrency pair that trades around the clock, so that the
 * tests have updates to look at at any hour.
 * <p>
 * Run with {@code ./gradlew test -Pgroups=requires-bloomberg --tests "*SubscriptionBehaviourTest"}.
 */
@Tag("requires-bloomberg")
@SuppressWarnings("deprecation")
class SubscriptionBehaviourTest {

    private static final String SECURITY = "XBTUSD Curncy";

    private static Subscription subscription(List<String> fields, List<String> options, long correlation) {
        return new Subscription(SECURITY, fields, options, new CorrelationID(correlation));
    }

    private static void subscribe(Session session, Subscription... subscriptions) throws Exception {
        SubscriptionList list = new SubscriptionList();
        for (Subscription s : subscriptions) list.add(s);
        session.subscribe(list);
    }

    /**
     * An option Bloomberg does not know or cannot read is not reported: {@code SubscriptionStarted} lists no exception,
     * no {@code SubscriptionFailure} follows, and the option has no effect. A valid option does act: with
     * {@code interval=5.0} the updates are conflated to about one every five seconds. First observed in November 2026.
     */
    @Test
    @Timeout(value = 3, unit = TimeUnit.MINUTES)
    void anUnknownOrInvalidOptionIsAcceptedSilentlyAndAValidOneActs() throws Exception {
        Feed feed = new Feed();
        Session session = Blpapi.desktop(feed, Blpapi.MKTDATA);
        try {
            List<String> fields = List.of("LAST_PRICE", "BID", "ASK");
            subscribe(session,
                    subscription(fields, List.of(), 1),
                    subscription(fields, List.of("interval=5.0"), 2),
                    subscription(fields, List.of("delayd"), 3),
                    subscription(fields, List.of("foo=bar"), 4),
                    subscription(fields, List.of("interval=abc"), 5));
            for (long cid = 1; cid <= 5; cid++) {
                long c = cid;
                assertTrue(feed.await(s -> s.is("SubscriptionStarted") && s.has(c), Duration.ofSeconds(30)),
                        "no SubscriptionStarted for correlation " + cid);
            }
            Thread.sleep(15_000);
            for (long cid = 1; cid <= 5; cid++) {
                for (Seen s : feed.of(cid)) {
                    assertFalse(s.is("SubscriptionFailure"), "correlation " + cid + " failed: " + Blpapi.oneLine(s.message()));
                    if (s.is("SubscriptionStarted")) {
                        assertEquals(0, s.element().getElement("exceptions").numValues(),
                                "correlation " + cid + " reported an exception: " + Blpapi.oneLine(s.message()));
                    }
                }
            }
            long control = feed.of(1).stream().filter(Seen::isData).count();
            long conflated = feed.of(2).stream().filter(Seen::isData).count();
            for (long cid = 3; cid <= 5; cid++) {
                long count = feed.of(cid).stream().filter(Seen::isData).count();
                assertTrue(count > control / 2, "correlation " + cid + " got " + count + " updates against " + control
                        + " for no option: the option should have had no effect");
            }
            assertTrue(control > 30, "the control subscription got only " + control + " updates in 15 s");
            assertTrue(conflated >= 1 && conflated * 5 < control,
                    "interval=5.0 got " + conflated + " updates against " + control + " for no option");
        } finally {
            session.stop();
        }
    }

    /**
     * A field Bloomberg does not know is reported in the {@code exceptions} of {@code SubscriptionStarted}, with the
     * category {@code BAD_FLD}; the subscription itself goes ahead and delivers the other fields. First observed in
     * November 2026.
     */
    @Test
    @Timeout(value = 3, unit = TimeUnit.MINUTES)
    void anUnknownFieldIsListedInTheExceptionsOfSubscriptionStarted() throws Exception {
        Feed feed = new Feed();
        Session session = Blpapi.desktop(feed, Blpapi.MKTDATA);
        try {
            subscribe(session, subscription(List.of("LAST_PRICE", "NOT_A_FIELD"), List.of("useGMT"), 1));
            assertTrue(feed.await(s -> s.is("SubscriptionStarted"), Duration.ofSeconds(30)), "no SubscriptionStarted");
            assertTrue(feed.await(Seen::isData, Duration.ofSeconds(30)), "no update delivered");
            Seen started = feed.where(s -> s.is("SubscriptionStarted")).get(0);
            Element exceptions = started.element().getElement("exceptions");
            assertEquals(1, exceptions.numValues(), Blpapi.oneLine(started.message()));
            Element exception = exceptions.getValueAsElement(0);
            assertEquals("NOT_A_FIELD", exception.getElementAsString("fieldId"));
            assertEquals("BAD_FLD", exception.getElement("reason").getElementAsString("category"));
            assertFalse(feed.any(s -> s.is("SubscriptionFailure")));
        } finally {
            session.stop();
        }
    }

    /**
     * The field list decides which updates are sent at all. With {@code LAST_PRICE} alone, only trades arrive and no
     * quote; with {@code BID} alone, only bid quotes and no trade and no ask quote. The initial summary does not
     * follow the list: it carries every field, requested or not. First observed in November 2026.
     */
    @Test
    @Timeout(value = 3, unit = TimeUnit.MINUTES)
    void theFieldListFiltersTheUpdatesButNotTheInitialSummary() throws Exception {
        Set<String> trades = eventsOfASubscriptionTo("LAST_PRICE");
        Set<String> bids = eventsOfASubscriptionTo("BID");
        assertTrue(trades.contains("TRADE/NEW"), "no trade update with LAST_PRICE only: " + trades);
        assertFalse(trades.stream().anyMatch(e -> e.startsWith("QUOTE")), "quotes with LAST_PRICE only: " + trades);
        assertTrue(bids.contains("QUOTE/BID"), "no bid quote with BID only: " + bids);
        assertFalse(bids.stream().anyMatch(e -> e.startsWith("TRADE") || e.equals("QUOTE/ASK")),
                "other updates with BID only: " + bids);
    }

    /**
     * A subscription resubscribed with more fields, under its own correlation id, is announced by a new
     * {@code SubscriptionStarted}, then its streams are stopped and started again, each once, and then the summary is
     * painted again: a resubscription is a swap of streams, with no failure. First observed in November 2026.
     */
    @Test
    @Timeout(value = 3, unit = TimeUnit.MINUTES)
    void aResubscriptionStopsAndStartsTheStreamsOnceThenPaintsTheSummaryAgain() throws Exception {
        Feed feed = new Feed();
        Session session = Blpapi.desktop(feed, Blpapi.MKTDATA);
        try {
            subscribe(session, subscription(List.of("LAST_PRICE"), List.of("useGMT"), 1));
            assertTrue(feed.await(s -> s.has(1) && s.marketDataEvent().equals("SUMMARY/INITPAINT"),
                    Duration.ofSeconds(30)), "no initial summary");
            int before = feed.all().size();
            SubscriptionList list = new SubscriptionList();
            list.add(subscription(List.of("LAST_PRICE", "BID"), List.of("useGMT"), 1));
            session.resubscribe(list);
            assertTrue(feed.await(s -> s.seq() >= before && s.has(1) && s.marketDataEvent().equals("SUMMARY/INITPAINT"),
                    Duration.ofSeconds(30)), "no summary after the resubscription");
            Thread.sleep(2_000);
            List<String> statuses = feed.of(1).stream()
                    .filter(s -> s.seq() >= before && s.eventType().equals("SUBSCRIPTION_STATUS"))
                    .map(Seen::messageType).toList();
            Blpapi.report("resubscription", String.join(", ", statuses));
            assertEquals(List.of("SubscriptionStarted", "SubscriptionStreamsDeactivated", "SubscriptionStreamsActivated"),
                    statuses);
            int firstPaint = feed.of(1).stream()
                    .filter(s -> s.seq() >= before && s.marketDataEvent().equals("SUMMARY/INITPAINT"))
                    .mapToInt(Seen::seq).min().orElseThrow();
            int activated = feed.of(1).stream()
                    .filter(s -> s.seq() >= before && s.is("SubscriptionStreamsActivated"))
                    .mapToInt(Seen::seq).min().orElseThrow();
            assertTrue(activated < firstPaint, "the summary was painted again before the streams were swapped");
        } finally {
            session.stop();
        }
    }

    private static Set<String> eventsOfASubscriptionTo(String field) throws Exception {
        Feed feed = new Feed();
        Session session = Blpapi.desktop(feed, Blpapi.MKTDATA);
        try {
            subscribe(session, subscription(List.of(field), List.of("useGMT"), 1));
            Thread.sleep(12_000);
            List<Seen> data = feed.where(Seen::isData);
            Set<String> summaryFields = new LinkedHashSet<>();
            Set<String> updates = new LinkedHashSet<>();
            for (Seen s : data) {
                String event = s.marketDataEvent();
                if (event.equals("SUMMARY/INITPAINT")) {
                    Element e = s.element();
                    for (String other : List.of("LAST_PRICE", "BID", "ASK", "OPEN")) {
                        if (e.hasElement(other)) summaryFields.add(other);
                    }
                } else if (event.startsWith("TRADE") || event.startsWith("QUOTE")) {
                    updates.add(event);
                }
            }
            assertEquals(Set.of("LAST_PRICE", "BID", "ASK", "OPEN"), summaryFields,
                    "the initial summary of a subscription to " + field + " only: " + summaryFields);
            return updates;
        } finally {
            session.stop();
        }
    }

    /**
     * With the option {@code useGMT}, the {@code TIME} of an update is UTC whatever the time zone setting of the
     * terminal (TZDF): it equals the current UTC time of day to within a minute. First observed in November 2026.
     */
    @Test
    @Timeout(value = 3, unit = TimeUnit.MINUTES)
    void withUseGmtTheTimeOfAnUpdateIsUtc() throws Exception {
        Feed feed = new Feed();
        Session session = Blpapi.desktop(feed, Blpapi.MKTDATA);
        try {
            subscribe(session, subscription(List.of("LAST_PRICE", "TIME"), List.of("useGMT"), 1));
            assertTrue(feed.await(s -> s.isData() && s.marketDataEvent().startsWith("TRADE") && s.element().hasElement("TIME"),
                    Duration.ofSeconds(30)), "no trade update with a TIME in 30 s");
            Seen update = feed.where(s -> s.isData() && s.marketDataEvent().startsWith("TRADE")
                    && s.element().hasElement("TIME")).get(0);
            Datetime time = update.element().getElement("TIME").getValueAsDatetime();
            assertTrue(time.hasParts(Datetime.TIME), "TIME has no time part: " + time);
            double distance = Blpapi.secondsAfterUtc(time, update.at());
            assertTrue(Math.abs(distance) < 60, "TIME " + time + " is " + distance + " s from the UTC time of day at "
                    + Instant.now());
        } finally {
            session.stop();
        }
    }
}
