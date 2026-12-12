package com.assylias.jbloomberg.facts;

import com.assylias.jbloomberg.facts.Blpapi.Feed;
import com.assylias.jbloomberg.facts.Blpapi.Seen;
import com.bloomberglp.blpapi.CorrelationID;
import com.bloomberglp.blpapi.Session;
import com.bloomberglp.blpapi.Subscription;
import com.bloomberglp.blpapi.SubscriptionList;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What {@code //blp/mktdata} does when a live subscription is resubscribed with another {@code interval}, under the
 * same correlation id and with the same fields, seen through blpapi alone on the Desktop API (blpapi 3.26.10.1, first
 * observed in November 2026). The security is a cryptocurrency pair that trades around the clock. What each step
 * brought is written to {@code build/terminal-facts/throttle-change.txt}.
 * <p>
 * Run with {@code ./gradlew test -Pgroups=requires-bloomberg --tests "*ThrottleChangeFactsTest"}.
 */
@Tag("requires-bloomberg")
@SuppressWarnings("deprecation")
class ThrottleChangeFactsTest {

    private static final String REPORT = "throttle-change";
    private static final String SECURITY = "XBTUSD Curncy";
    private static final List<String> FIELDS = List.of("LAST_PRICE", "BID", "ASK");
    private static final Duration WINDOW = Duration.ofSeconds(15);
    private static final List<String> A_SWAP = List.of("SubscriptionStarted", "SubscriptionStreamsDeactivated",
            "SubscriptionStreamsActivated");

    /**
     * What arrived for the subscription during one step: its status messages in order, and, after the last of them,
     * how many data messages came, in how long, and whether the initial summary was painted again.
     */
    private record Step(String name, List<String> statuses, int data, Duration over, boolean repainted) {

        double perSecond() {
            return data * 1000.0 / Math.max(1, over.toMillis());
        }

        @Override
        public String toString() {
            return SECURITY + " " + name + ": statuses " + statuses + ", then " + data + " data messages in "
                    + over.toMillis() + " ms (" + String.format("%.1f", perSecond()) + "/s), initial summary painted "
                    + (repainted ? "again" : "not again");
        }
    }

    private static SubscriptionList list(List<String> options) {
        SubscriptionList list = new SubscriptionList();
        list.add(new Subscription(SECURITY, FIELDS, options, new CorrelationID(1)));
        return list;
    }

    /**
     * Resubscribed from no interval to {@code interval=1.0}, and back, the subscription is started again, its streams
     * are stopped and started once each, as for a resubscription with more fields, and the initial summary is painted
     * again. From then on the updates come at the new rate: about one a second with the interval (15 in 14 s when
     * first observed, against 47 a second before), and as they happen without it again (39 a second).
     */
    @Test
    @Timeout(value = 3, unit = TimeUnit.MINUTES)
    void aResubscriptionWithAnotherIntervalSwapsTheStreamsRepaintsAndChangesTheRate() throws Exception {
        Feed feed = new Feed();
        Session session = Blpapi.desktop(feed, Blpapi.MKTDATA);
        try {
            session.subscribe(list(List.of("useGMT")));
            assertTrue(feed.await(s -> s.marketDataEvent().equals("SUMMARY/INITPAINT"), Duration.ofSeconds(30)),
                    "no initial summary");
            Step none = step(feed, "no interval", () -> {});
            Step one = step(feed, "resubscribed with interval=1.0",
                    () -> session.resubscribe(list(List.of("useGMT", "interval=1.0"))));
            Step back = step(feed, "resubscribed without interval",
                    () -> session.resubscribe(list(List.of("useGMT"))));
            Blpapi.report(REPORT, none.toString());
            Blpapi.report(REPORT, one.toString());
            Blpapi.report(REPORT, back.toString());

            assertEquals(A_SWAP, one.statuses());
            assertEquals(A_SWAP, back.statuses());
            assertTrue(one.repainted() && back.repainted(), "no initial summary after a resubscription");
            assertTrue(one.perSecond() <= 2, "more than one update a second with interval=1.0: " + one);
            assertTrue(none.perSecond() > 3 * one.perSecond(), "no interval " + none + " against " + one);
            assertTrue(back.perSecond() > 3 * one.perSecond(), "no interval again " + back + " against " + one);
        } finally {
            session.stop();
        }
    }

    private interface Call {
        void run() throws Exception;
    }

    /**
     * Makes the call, waits, and says what arrived for the subscription after it.
     */
    private static Step step(Feed feed, String name, Call call) throws Exception {
        int from = feed.all().size();
        call.run();
        Thread.sleep(WINDOW.toMillis());
        List<Seen> seen = feed.all();
        List<String> statuses = new ArrayList<>();
        int afterStatuses = from;
        for (int i = from; i < seen.size(); i++) {
            Seen s = seen.get(i);
            if (s.has(1) && !s.isData()) {
                statuses.add(s.messageType());
                afterStatuses = i + 1;
            }
        }
        int data = 0;
        boolean repainted = false;
        Instant last = null;
        for (int i = afterStatuses; i < seen.size(); i++) {
            Seen s = seen.get(i);
            if (!s.has(1) || !s.isData()) continue;
            data++;
            repainted |= s.marketDataEvent().equals("SUMMARY/INITPAINT");
            last = s.at();
        }
        Instant since = afterStatuses > from ? seen.get(afterStatuses - 1).at()
                : from < seen.size() ? seen.get(from).at() : Instant.now();
        return new Step(name, statuses, data, Duration.between(since, last == null ? since : last), repainted);
    }
}
