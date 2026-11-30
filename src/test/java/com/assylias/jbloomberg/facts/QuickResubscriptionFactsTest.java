package com.assylias.jbloomberg.facts;

import com.assylias.jbloomberg.facts.Blpapi.Feed;
import com.bloomberglp.blpapi.CorrelationID;
import com.bloomberglp.blpapi.Session;
import com.bloomberglp.blpapi.Subscription;
import com.bloomberglp.blpapi.SubscriptionList;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What {@code //blp/mktdata} sends when a subscription is resubscribed with more fields in quick succession, seen
 * through blpapi alone (Desktop API, blpapi 3.26.10.1, first observed in December 2026). The security is a
 * cryptocurrency pair that trades around the clock. Each case runs three times, on a subscription of its own; the
 * status messages of each run are written to {@code build/terminal-facts/quick-resubscription.txt}.
 * <p>
 * Run with {@code ./gradlew test -Pgroups=requires-bloomberg --tests "*QuickResubscriptionFactsTest"}.
 */
@Tag("requires-bloomberg")
@SuppressWarnings("deprecation")
class QuickResubscriptionFactsTest {

    private static final String REPORT = "quick-resubscription";
    private static final String SECURITY = "XBTUSD Curncy";
    private static final Duration WINDOW = Duration.ofSeconds(15);
    private static final int RUNS = 3;

    private static SubscriptionList list(long correlation, String... fields) {
        SubscriptionList list = new SubscriptionList();
        list.add(new Subscription(SECURITY, List.of(fields), List.of("useGMT"), new CorrelationID(correlation)));
        return list;
    }

    /**
     * The status messages of a subscription from that position of the feed on, in arrival order.
     */
    private static List<String> statuses(Feed feed, long correlation, int from) {
        return feed.of(correlation).stream()
                .filter(s -> s.seq() >= from && !s.isData())
                .map(Blpapi.Seen::messageType)
                .toList();
    }

    /**
     * Resubscribed right after it was subscribed, before its {@code SubscriptionStarted} has arrived, a subscription
     * is started and its streams activated, and then the resubscription is started and swapped on its own: a second
     * {@code SubscriptionStarted}, then one stop and one start of the streams.
     */
    @Test
    @Timeout(value = 3, unit = TimeUnit.MINUTES)
    void aResubscriptionAskedBeforeTheStartIsStartedAndSwappedAfterIt() throws Exception {
        Feed feed = new Feed();
        Session session = Blpapi.desktop(feed, Blpapi.MKTDATA);
        try {
            for (long cid = 1; cid <= RUNS; cid++) {
                int from = feed.all().size();
                session.subscribe(list(cid, "LAST_PRICE"));
                session.resubscribe(list(cid, "LAST_PRICE", "BID"));
                Thread.sleep(WINDOW.toMillis());
                List<String> statuses = statuses(feed, cid, from);
                Blpapi.report(REPORT, "resubscribed before the start, run " + cid + ": " + statuses);
                assertEquals(List.of("SubscriptionStarted", "SubscriptionStreamsActivated", "SubscriptionStarted",
                        "SubscriptionStreamsDeactivated", "SubscriptionStreamsActivated"), statuses);
            }
        } finally {
            session.stop();
        }
    }

    /**
     * Resubscribed twice in a row once it is live, a subscription is started and swapped once per resubscription, the
     * second after the first is over: the messages of the two are never interleaved.
     */
    @Test
    @Timeout(value = 3, unit = TimeUnit.MINUTES)
    void twoResubscriptionsInARowAreEachStartedAndSwappedInTurn() throws Exception {
        Feed feed = new Feed();
        Session session = Blpapi.desktop(feed, Blpapi.MKTDATA);
        try {
            for (long cid = 1; cid <= RUNS; cid++) {
                long c = cid;
                session.subscribe(list(cid, "LAST_PRICE"));
                assertTrue(feed.await(s -> s.has(c) && s.marketDataEvent().equals("SUMMARY/INITPAINT"),
                        Duration.ofSeconds(30)), "no initial summary");
                Thread.sleep(1_000);
                int from = feed.all().size();
                session.resubscribe(list(cid, "LAST_PRICE", "BID"));
                session.resubscribe(list(cid, "LAST_PRICE", "BID", "ASK"));
                Thread.sleep(WINDOW.toMillis());
                List<String> statuses = statuses(feed, cid, from);
                Blpapi.report(REPORT, "two resubscriptions in a row, run " + cid + ": " + statuses);
                assertEquals(List.of("SubscriptionStarted", "SubscriptionStreamsDeactivated",
                        "SubscriptionStreamsActivated", "SubscriptionStarted", "SubscriptionStreamsDeactivated",
                        "SubscriptionStreamsActivated"), statuses);
            }
        } finally {
            session.stop();
        }
    }
}
