package com.assylias.jbloomberg.facts;

import com.assylias.jbloomberg.facts.Blpapi.Feed;
import com.assylias.jbloomberg.facts.Blpapi.Seen;
import com.bloomberglp.blpapi.CorrelationID;
import com.bloomberglp.blpapi.Event;
import com.bloomberglp.blpapi.EventQueue;
import com.bloomberglp.blpapi.Request;
import com.bloomberglp.blpapi.Session;
import com.bloomberglp.blpapi.Subscription;
import com.bloomberglp.blpapi.SubscriptionList;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What blpapi sends through a logout of the Bloomberg terminal and the login that follows (Desktop API, blpapi
 * 3.26.10.1, first observed in November 2026, with a logout of about 25 seconds). A person must act: the test says
 * when to log the terminal out and back in, in its output and in {@code build/terminal-facts/outage.txt}, and waits up
 * to ten minutes each time. A terminal that logs out does not close blpapi's connection; the outage shows only to a
 * session that asks something, so the test sends a small reference data request every ten seconds.
 * <p>
 * Run one test at a time, with {@code ./gradlew test -Pgroups=manual --tests "*OutageBehaviourTest.withAutoRestart" -i}
 * and {@code --tests "*OutageBehaviourTest.withoutAutoRestart"}.
 * <p>
 * The facts, with the session set to restart by itself ({@code withAutoRestart}): at {@code SessionConnectionDown}
 * every live subscription gets {@code SubscriptionStreamsDeactivated}, and none gets {@code SubscriptionFailure} or
 * {@code SubscriptionTerminated}; subscribing and resubscribing while down throw nothing and are carried out when the
 * connection is back; after {@code SessionConnectionUp} each subscription gets {@code SubscriptionStreamsActivated}
 * and a new initial summary. With the session not restarting ({@code withoutAutoRestart}): {@code SessionTerminated}
 * follows {@code SessionConnectionDown} at once with an empty reason, no subscription message is sent at all, and
 * subscribing afterwards throws an {@link IllegalStateException}.
 */
@Tag("manual")
@SuppressWarnings("deprecation")
class OutageBehaviourTest {

    private static final String NAME = "outage";
    private static final List<String> SECURITIES = List.of("ESA Index", "IBM US Equity");

    @Test
    @Timeout(value = 30, unit = TimeUnit.MINUTES)
    void withAutoRestart() throws Exception {
        Feed feed = new Feed();
        Session session = Blpapi.desktop(feed, true, Blpapi.MKTDATA, Blpapi.REFDATA);
        try {
            subscribeAndLogOut(session, feed);
            assertTrue(feed.any(s -> s.is("SessionConnectionDown")), "no SessionConnectionDown");
            Seen down = feed.where(s -> s.is("SessionConnectionDown")).get(0);

            session.subscribe(list("EUR Curncy", 3));
            session.resubscribe(list("ESA Index", 1, "VOLUME"));

            Blpapi.report(NAME, "LOG THE TERMINAL BACK IN NOW (waiting up to 10 minutes)");
            assertTrue(probeUntil(session, feed, s -> s.is("SessionConnectionUp") && s.seq() > down.seq(), Duration.ofMinutes(10)),
                    "no SessionConnectionUp");
            Seen up = feed.where(s -> s.is("SessionConnectionUp") && s.seq() > down.seq()).get(0);
            assertTrue(feed.await(s -> s.is("SubscriptionStreamsActivated") && s.has(3), Duration.ofSeconds(60)),
                    "the subscription made while down was not started");
            Thread.sleep(20_000);

            for (long cid = 1; cid <= 2; cid++) {
                long c = cid;
                assertTrue(feed.any(s -> s.seq() > down.seq() && s.has(c)
                                && s.is("SubscriptionStreamsDeactivated")), "correlation " + cid + " was not deactivated");
                assertTrue(feed.any(s -> s.seq() > up.seq() && s.has(c)
                                && s.is("SubscriptionStreamsActivated")), "correlation " + cid + " was not activated again");
                assertTrue(feed.any(s -> s.seq() > down.seq() && s.has(c)
                                && s.isData() && s.marketDataEvent().equals("SUMMARY/INITPAINT")),
                        "correlation " + cid + " got no new summary");
            }
            assertFalse(feed.any(s -> s.seq() > down.seq() && (s.is("SubscriptionFailure") || s.is("SubscriptionTerminated"))
                    && s.correlation() != null && s.correlation() <= 2), "a live subscription failed or was terminated");
            assertFalse(feed.any(s -> s.is("SessionTerminated")), "the session terminated");
        } finally {
            session.stop();
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.MINUTES)
    void withoutAutoRestart() throws Exception {
        Feed feed = new Feed();
        Session session = Blpapi.desktop(feed, false, Blpapi.MKTDATA, Blpapi.REFDATA);
        try {
            subscribeAndLogOut(session, feed);
            assertTrue(feed.await(s -> s.is("SessionTerminated"), Duration.ofSeconds(60)), "no SessionTerminated");
            Seen down = feed.where(s -> s.is("SessionConnectionDown")).get(0);
            Seen terminated = feed.where(s -> s.is("SessionTerminated")).get(0);
            assertTrue(terminated.seq() > down.seq(), "SessionTerminated before SessionConnectionDown");
            assertEquals(0, terminated.element().getElement("reason").numElements(), "the reason is not empty");
            assertThrows(IllegalStateException.class, () -> session.subscribe(list("EUR Curncy", 3)));
            assertFalse(feed.any(s -> s.is("SubscriptionFailure") || s.is("SubscriptionTerminated")),
                    "a subscription message was sent");
            Blpapi.report(NAME, "LOG THE TERMINAL BACK IN, for what follows");
        } finally {
            try {
                session.stop();
            } catch (RuntimeException ignored) {
                // the session is already over
            }
        }
    }

    /**
     * Subscriptions started every 100 ms from the request to log out until the connection is down, so that some are
     * still being resolved when it goes, and a resubscription asked for while it is down. Run with
     * {@code ./gradlew test -Pgroups=manual --tests "*OutageBehaviourTest.subscribingAndResubscribingDuringALogout" -i}.
     * <p>
     * The library relies on two answers. A subscription ended while the connection is down
     * ({@code SubscriptionFailure} or {@code SubscriptionTerminated}) is not served again after the login, so failing
     * its security is right; the output lists which ones were ended, if any. And a resubscription asked for while the
     * connection is down gets neither a {@code SubscriptionStarted} nor a swap of streams once it is back: only the
     * {@code SubscriptionStreamsActivated} that ends the outage.
     */
    @Test
    @Timeout(value = 30, unit = TimeUnit.MINUTES)
    void subscribingAndResubscribingDuringALogout() throws Exception {
        Feed feed = new Feed();
        Session session = Blpapi.desktop(feed, true, Blpapi.MKTDATA, Blpapi.REFDATA);
        AtomicBoolean stop = new AtomicBoolean();
        Thread subscriber = null;
        try {
            session.subscribe(list("ESA Index", 1));
            assertTrue(feed.await(s -> s.isData() && s.has(1), Duration.ofSeconds(60)), "no data");
            subscriber = Thread.ofPlatform().name("subscribing every 100 ms").start(() -> subscribeEvery100Ms(session,
                    feed, stop));
            Blpapi.report(NAME, "LOG THE TERMINAL OUT NOW (waiting up to 10 minutes)");
            assertTrue(probeUntil(session, feed, s -> s.is("SessionConnectionDown"), Duration.ofMinutes(10)),
                    "the outage was not seen in 10 minutes");
            Thread.sleep(2_000);
            stop.set(true);
            subscriber.join();
            Seen down = feed.where(s -> s.is("SessionConnectionDown")).get(0);

            int beforeTheResubscription = feed.all().size();
            session.resubscribe(list("ESA Index", 1, "VOLUME"));

            Blpapi.report(NAME, "LOG THE TERMINAL BACK IN NOW (waiting up to 10 minutes)");
            assertTrue(probeUntil(session, feed, s -> s.is("SessionConnectionUp") && s.seq() > down.seq(),
                    Duration.ofMinutes(10)), "no SessionConnectionUp");
            Seen up = feed.where(s -> s.is("SessionConnectionUp") && s.seq() > down.seq()).get(0);
            Thread.sleep(20_000);

            List<Seen> ended = feed.where(s -> s.seq() > down.seq() && s.seq() < up.seq()
                    && (s.is("SubscriptionFailure") || s.is("SubscriptionTerminated"))
                    && s.correlation() != null && s.correlation() >= FIRST);
            Blpapi.report(NAME, ended.size() + " subscriptions ended while the connection was down");
            for (Seen seen : ended) {
                Blpapi.report(NAME, "  " + Blpapi.oneLine(seen.message()));
                long cid = java.util.Objects.requireNonNull(seen.correlation());
                assertFalse(feed.any(s -> s.has(cid) && s.seq() > up.seq()
                                && (s.isData() || s.is("SubscriptionStreamsActivated"))),
                        "correlation " + cid + " was served again after Bloomberg ended it");
            }

            List<String> statuses = feed.of(1).stream()
                    .filter(s -> s.seq() >= beforeTheResubscription && s.eventType().equals("SUBSCRIPTION_STATUS"))
                    .map(Seen::messageType).toList();
            Blpapi.report(NAME, "the resubscription made while down was followed by " + statuses);
            assertEquals(List.of("SubscriptionStreamsActivated"), statuses);
        } finally {
            stop.set(true);
            if (subscriber != null) subscriber.join();
            session.stop();
        }
    }

    private static final long FIRST = 100;
    private static final List<String> ROTATION = List.of("EUR Curncy", "GBP Curncy", "JPY Curncy", "IBM US Equity",
            "MSFT US Equity", "XBTUSD Curncy");

    /**
     * Subscribes a security every 100 ms under a new correlation id, and unsubscribes those Bloomberg started five
     * seconds ago, so that few are open at a time.
     */
    private static void subscribeEvery100Ms(Session session, Feed feed, AtomicBoolean stop) {
        for (long cid = FIRST; !stop.get(); cid++) {
            try {
                session.subscribe(list(ROTATION.get((int) (cid % ROTATION.size())), cid));
                long old = cid - 50;
                if (old >= FIRST && feed.any(s -> s.has(old) && s.is("SubscriptionStarted"))) {
                    SubscriptionList list = new SubscriptionList();
                    list.add(new Subscription(ROTATION.get((int) (old % ROTATION.size())), new CorrelationID(old)));
                    session.unsubscribe(list);
                }
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                Blpapi.report(NAME, "subscribing " + cid + " threw " + e);
            }
        }
    }

    private static SubscriptionList list(String security, long correlation, String... more) {
        SubscriptionList list = new SubscriptionList();
        List<String> fields = new java.util.ArrayList<>(List.of("LAST_PRICE", "BID", "ASK"));
        fields.addAll(List.of(more));
        list.add(new Subscription(security, fields, List.of("useGMT"), new CorrelationID(correlation)));
        return list;
    }

    private static void subscribeAndLogOut(Session session, Feed feed) throws Exception {
        for (int i = 0; i < SECURITIES.size(); i++) session.subscribe(list(SECURITIES.get(i), i + 1));
        assertTrue(feed.await(s -> s.isData() && s.has(2), Duration.ofSeconds(60)), "no data");
        Thread.sleep(10_000);
        Blpapi.report(NAME, "LOG THE TERMINAL OUT NOW (waiting up to 10 minutes)");
        assertTrue(probeUntil(session, feed, s -> s.is("SessionConnectionDown") || s.is("SessionTerminated"), Duration.ofMinutes(10)),
                "the outage was not seen in 10 minutes");
    }

    /**
     * Sends a reference data request every ten seconds until a message satisfies the condition or the time is up.
     */
    private static boolean probeUntil(Session session, Feed feed, Predicate<Seen> condition, Duration limit) throws Exception {
        long deadline = System.nanoTime() + limit.toNanos();
        while (!feed.any(condition) && System.nanoTime() < deadline) {
            try {
                Request request = session.getService(Blpapi.REFDATA).createRequest("ReferenceDataRequest");
                request.getElement("securities").appendValue("IBM US Equity");
                request.getElement("fields").appendValue("PX_LAST");
                EventQueue queue = new EventQueue();
                session.sendRequest(request, queue, new CorrelationID());
                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
                while (System.nanoTime() < until) {
                    Event event = queue.nextEvent(1_000);
                    if (event.eventType() == Event.EventType.RESPONSE || event.eventType() == Event.EventType.REQUEST_STATUS) break;
                }
            } catch (RuntimeException e) {
                Blpapi.report(NAME, "the probe threw " + e);
            }
            if (!feed.any(condition)) Thread.sleep(2_000);
        }
        return feed.any(condition);
    }
}
