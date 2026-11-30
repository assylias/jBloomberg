package com.assylias.jbloomberg.facts;

import com.assylias.jbloomberg.facts.Blpapi.Feed;
import com.assylias.jbloomberg.facts.Blpapi.Seen;
import com.bloomberglp.blpapi.CorrelationID;
import com.bloomberglp.blpapi.Element;
import com.bloomberglp.blpapi.Event;
import com.bloomberglp.blpapi.EventHandler;
import com.bloomberglp.blpapi.Message;
import com.bloomberglp.blpapi.Session;
import com.bloomberglp.blpapi.SessionOptions;
import com.bloomberglp.blpapi.Subscription;
import com.bloomberglp.blpapi.SubscriptionList;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What blpapi does when the session's event handler falls behind its subscriptions (Desktop API, blpapi 3.26.10.1).
 * The session's event queue is made small and the handler is held for fifteen seconds on its first update, so that
 * blpapi has to drop data. The securities are cryptocurrency pairs, which trade around the clock.
 * <p>
 * Nobody has to act, but the test deliberately stalls a session, so it runs only when asked:
 * {@code ./gradlew test -Pgroups=manual --tests "*SlowConsumerTest" -i}. Its findings are in its output and in
 * {@code build/terminal-facts/slow-consumer.txt}.
 * <p>
 * The library relies on what the assertions say: blpapi announces the data it drops with a {@code DataLoss} admin
 * message that names each subscription by its correlation id and gives the number of messages dropped in
 * {@code numMessagesDropped}.
 */
@Tag("manual")
@SuppressWarnings("deprecation")
class SlowConsumerTest {

    private static final String NAME = "slow-consumer";
    private static final List<String> SECURITIES = List.of("XBTUSD Curncy", "ETHUSD Curncy");

    @Test
    @Timeout(value = 3, unit = TimeUnit.MINUTES)
    void blpapiAnnouncesTheDataItDrops() throws Exception {
        Feed feed = new Feed();
        AtomicBoolean held = new AtomicBoolean();
        EventHandler slow = (event, session) -> {
            if (event.eventType() == Event.EventType.SUBSCRIPTION_DATA && held.compareAndSet(false, true)) {
                Blpapi.report(NAME, "holding the event handler for 15 s");
                try {
                    Thread.sleep(15_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            feed.processEvent(event, session);
        };
        SessionOptions options = new SessionOptions();
        options.setServerHost("localhost");
        options.setServerPort(8194);
        options.setMaxEventQueueSize(100);
        Session session = new Session(options, slow);
        assertTrue(session.start(), "the session did not start: is the Bloomberg terminal running and logged in?");
        try {
            assertTrue(session.openService(Blpapi.MKTDATA), "could not open " + Blpapi.MKTDATA);
            SubscriptionList list = new SubscriptionList();
            for (int i = 0; i < SECURITIES.size(); i++) {
                list.add(new Subscription(SECURITIES.get(i), List.of("LAST_PRICE", "BID", "ASK"), List.of("useGMT"),
                        new CorrelationID(i + 1)));
            }
            session.subscribe(list);

            assertTrue(feed.await(s -> s.is("DataLoss"), Duration.ofSeconds(90)), "no DataLoss in 90 s");
            Thread.sleep(5_000);

            for (Seen seen : feed.where(s -> s.eventType().equals("ADMIN"))) {
                Message message = seen.message();
                List<Object> ids = new ArrayList<>();
                for (int i = 0; i < message.numCorrelationIds(); i++) ids.add(message.correlationID(i));
                Blpapi.report(NAME, seen.messageType() + " correlation ids=" + ids + " " + Blpapi.oneLine(message));
            }
            List<Seen> losses = feed.where(s -> s.is("DataLoss"));
            for (Seen loss : losses) {
                Element element = loss.element();
                assertTrue(element.hasElement("numMessagesDropped", true), "a DataLoss without a count: " + element);
                assertTrue(element.getElementAsInt64("numMessagesDropped") > 0, "a DataLoss of nothing: " + element);
            }
            assertFalse(losses.stream().allMatch(s -> s.message().numCorrelationIds() == 0),
                    "no DataLoss names a subscription");
        } finally {
            session.stop();
        }
    }
}
