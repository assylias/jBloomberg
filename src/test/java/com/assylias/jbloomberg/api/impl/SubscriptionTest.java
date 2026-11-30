package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.BloombergSession;
import com.assylias.jbloomberg.api.Conflation;
import com.assylias.jbloomberg.api.Field;
import com.assylias.jbloomberg.api.Status;
import com.assylias.jbloomberg.api.Subscription;
import com.assylias.jbloomberg.api.SubscriptionEvent;
import com.assylias.jbloomberg.api.SubscriptionOptions;
import com.bloomberglp.blpapi.CorrelationID;
import com.bloomberglp.blpapi.Event;
import com.bloomberglp.blpapi.Message;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Ported from {@code EventsManagerTest}, {@code SubscriptionManagerTest}, {@code SubscriptionBuilderTest},
 * {@code SubscriptionErrorTest} and {@code BloombergSessionAsyncSusbcriptionTest}.
 * <p>
 * Those tests were written against a pipeline that split a Bloomberg message into one event per field and delivered
 * the pieces on a pool of ten threads. Several of them exist precisely to pin down that shape ("one message, all its
 * events delivered together", "listeners only receive their fields") and have no equivalent here, because a message
 * is no longer split: a consumer gets one {@link SubscriptionEvent.Update} per message, with the merged snapshot and
 * the set of fields that changed. The tests below check the guarantees that replace them: order, conflation,
 * isolation between consumers, and unsubscribing.
 * <p>
 * Every message pushed here is one Bloomberg sent, from the recording of the subscription the library builds, with
 * the values the test chose substituted into it. So the securities and the record components are the recorded ones:
 * a test that asked for anything else would have no recording to be answered from.
 */
@Tag("unit")
@Timeout(value = 30, unit = TimeUnit.SECONDS)
public class SubscriptionTest {

    /**
     * The security the live subscription was recorded on, and a second one recorded with the same fields for the
     * tests that watch more than one at a time.
     */
    private static final String SECURITY = "ESA Index";
    private static final String OTHER_SECURITY = "SIE GY Equity";

    /**
     * The ticker Bloomberg refused, recorded with a single field.
     */
    private static final String UNKNOWN_SECURITY = "ZZZZZZ Equity";

    /**
     * The session sequence recorded by logging a terminal out by hand and logging it back in, with blpapi's restart
     * on, and the session recorded with it off, which ends instead of coming back.
     */
    private static final String OUTAGE = OutageRecording.nameOf(OutageRecording.SESSION_NAME, true);
    private static final String OUTAGE_WITHOUT_RESTART = OutageRecording.nameOf(OutageRecording.SESSION_NAME, false);

    /**
     * The subscription that was open through each of those two outages, held on this security with these fields.
     */
    private static final String SUBSCRIPTION_THROUGH_THE_OUTAGE =
            OutageRecording.nameOf(OutageRecording.SUBSCRIPTION_NAME, true);
    private static final String SUBSCRIPTION_THROUGH_THE_OUTAGE_WITHOUT_RESTART =
            OutageRecording.nameOf(OutageRecording.SUBSCRIPTION_NAME, false);

    /**
     * The fields of the recorded subscription, with the types Bloomberg sends them with: a price is a FLOAT64 and a
     * size an INT32.
     */
    record Quote(@Nullable Double lastPrice, @Nullable Double ask, @Nullable Integer askSize) {}

    /**
     * The one field the recording of the unknown ticker was made with.
     */
    record Bid(@Nullable Double bid) {}

    /**
     * A record whose fields are a subset of {@link Quote}'s, for a consumer that joins a subscription without needing
     * anything more of it.
     */
    record Last(@Nullable Double lastPrice) {}

    /**
     * A record with one field more than {@link Quote}, for a consumer whose arrival enlarges a subscription.
     */
    record QuoteWithBid(@Nullable Double lastPrice, @Nullable Double ask, @Nullable Integer askSize, @Nullable Double bid) {}

    /**
     * The record whose second component names a field Bloomberg does not know, which is what its recording was made
     * with.
     */
    record QuoteWithUnknownField(@Nullable Double lastPrice, @Nullable Double notAField) {}

    /**
     * Waits until every subscription of the session has passed on what it was given. The double delivers on the
     * pushing thread, so after a push this is everything that will ever be delivered.
     */
    private static void awaitDelivery(BloombergSession session) {
        ((DefaultSession) session).awaitDelivery();
    }

    private static <T> List<SubscriptionEvent.Update<T>> updates(List<SubscriptionEvent<T>> events) {
        List<SubscriptionEvent.Update<T>> updates = new ArrayList<>();
        for (SubscriptionEvent<T> event : events) {
            if (event instanceof SubscriptionEvent.Update<T> update) updates.add(update);
        }
        return updates;
    }

    // ---- the subscription request ---------------------------------------------------------------------------------

    /**
     * A subscription without a consumer is refused before anything is subscribed, rather than started with every
     * event failing to reach anyone.
     */
    @Test
    public void aSubscriptionWithoutAConsumerIsRefused() {
        FakeTerminal terminal = new FakeTerminal();
        try (BloombergSession session = terminal.connect()) {
            org.junit.jupiter.api.Assertions.assertThrows(NullPointerException.class, () -> session.subscribe(
                    List.of(SECURITY), Quote.class, SubscriptionOptions.defaults(), null));
            org.junit.jupiter.api.Assertions.assertThrows(NullPointerException.class, () -> session.subscribe(
                    List.of(SECURITY), List.of(Field.of("LAST_PRICE", Double.class)), SubscriptionOptions.defaults(),
                    null));
            assertEquals(List.of(), terminal.subscribed());
        }
    }

    /**
     * Was {@code testSubscribe_MustUseGmt}: without it every event time is ambiguous twice a year.
     */
    @Test
    public void everySubscriptionAsksForGmt() {
        FakeTerminal terminal = new FakeTerminal();
        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults(), e -> {});
            assertTrue(terminal.subscribed().get(0).subscriptionString().contains("useGMT"),
                    terminal.subscribed().get(0).subscriptionString());
        }
    }

    /**
     * Was {@code testSubscribe_OneSecurityOneFieldThrottle}: a throttle becomes Bloomberg's own interval option, so
     * the terminal conflates rather than this process.
     */
    @Test
    public void aThrottleBecomesBloombergsInterval() {
        FakeTerminal terminal = new FakeTerminal();
        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults().throttle(Duration.ofSeconds(5)), e -> {});
            String subscription = terminal.subscribed().get(0).subscriptionString();
            assertTrue(List.of(subscription.split("[?&]")).contains("interval=5.0"), subscription);
        }
    }

    @Test
    public void noThrottleMeansNoInterval() {
        FakeTerminal terminal = new FakeTerminal();
        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults(), e -> {});
            assertFalse(terminal.subscribed().get(0).subscriptionString().contains("interval="));
        }
    }

    @Test
    public void anOptionOfTheCallersOwnGoesOnTheSubscriptionString() {
        FakeTerminal terminal = new FakeTerminal();
        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of(SECURITY), Quote.class,
                    SubscriptionOptions.defaults().with("delayed", true).with("a", "b").with("n", 2.5), e -> {});
            String subscription = terminal.subscribed().get(0).subscriptionString();
            assertTrue(List.of(subscription.split("[?&]")).containsAll(List.of("useGMT", "delayed", "a=b", "n=2.5")),
                    subscription);
        }
    }

    /**
     * Two subscriptions share one Bloomberg subscription only when they ask Bloomberg for the same thing, and an
     * option is part of what they ask.
     */
    @Test
    public void anOptionOfTheCallersOwnStopsSharing() {
        FakeTerminal terminal = new FakeTerminal();
        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults(), e -> {});
            session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults().with("delayed", true), e -> {});
            assertEquals(2, terminal.subscribed().size(), terminal.subscribed().toString());
        }
    }

    /**
     * Was {@code testSubscribe_TwoSecuritiesTwoFieldsNoThrottle}. The fields are the record's components: a caller
     * cannot subscribe to a field it has nowhere to put.
     */
    @Test
    public void theFieldsAreTheRecordsComponents() {
        FakeTerminal terminal = new FakeTerminal();
        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of(SECURITY, OTHER_SECURITY), Quote.class, SubscriptionOptions.defaults(), e -> {});

            assertEquals(2, terminal.subscribed().size());
            String subscription = terminal.subscribed().get(0).subscriptionString();
            assertTrue(subscription.contains("LAST_PRICE") && subscription.contains("ASK")
                    && subscription.contains("ASK_SIZE"), subscription);
        }
    }

    /**
     * Bloomberg sends a message whenever a field asked for changes, so every field asked for draws traffic: a
     * subscription asks for the record's fields and nothing else, the time of an event included.
     */
    @Test
    public void aSubscriptionAsksForTheRecordsFieldsAndNoOther() {
        FakeTerminal terminal = new FakeTerminal();
        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults(), e -> {});

            assertEquals("ESA Index?fields=LAST_PRICE,ASK,ASK_SIZE&useGMT",
                    terminal.subscribed().get(0).subscriptionString());
        }
    }

    @Test
    public void securitiesAreListedInTheOrderTheyWereAdded() {
        FakeTerminal terminal = new FakeTerminal();
        try (BloombergSession session = terminal.connect()) {
            Subscription<Quote> subscription = session.subscribe(List.of(OTHER_SECURITY), Quote.class, SubscriptionOptions.defaults(), e -> {});
            subscription.add(SECURITY);
            assertEquals(List.of(OTHER_SECURITY, SECURITY), List.copyOf(subscription.securities()));

            subscription.remove(OTHER_SECURITY);
            subscription.add(OTHER_SECURITY);
            assertEquals(List.of(SECURITY, OTHER_SECURITY), List.copyOf(subscription.securities()));
        }
    }

    @Test
    public void anOverrideOnASubscriptionRecordIsRefusedNamingTheRecordAndTheComponent() {
        FakeTerminal terminal = new FakeTerminal();
        try (BloombergSession session = terminal.connect()) {
            IllegalArgumentException e = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                    () -> session.subscribe(List.of(SECURITY), Overridden.class, SubscriptionOptions.defaults(), x -> {}));

            assertTrue(e.getMessage().contains("The component bestEps of " + Overridden.class.getName()), e.getMessage());
        }
    }

    record Overridden(@com.assylias.jbloomberg.api.Overriding("BEST_FPERIOD_OVERRIDE=1FY") double bestEps) {}

    @Test
    public void addingTheSameSecurityTwiceSubscribesOnce() {
        FakeTerminal terminal = new FakeTerminal();
        try (BloombergSession session = terminal.connect()) {
            Subscription<Quote> subscription = session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults(), e -> {});
            subscription.add(SECURITY);

            assertEquals(1, terminal.subscribed().size());
            assertEquals(Set.of(SECURITY), subscription.securities());
        }
    }

    /**
     * Two consumers of one security cost one subscription on the terminal, one stream from bbcomm and one initial
     * summary. Each of them gets every message of it.
     */
    @Test
    public void twoConsumersOfTheSameSecurityShareOneSubscription() throws Exception {
        FakeTerminal terminal = new FakeTerminal();
        CountDownLatch received = new CountDownLatch(2);

        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults(), e -> {
                if (e instanceof SubscriptionEvent.Update<Quote>) received.countDown();
            });
            session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults(), e -> {
                if (e instanceof SubscriptionEvent.Update<Quote>) received.countDown();
            });

            assertEquals(1, terminal.subscribed().size());
            assertTrue(terminal.resubscribed().isEmpty(), "the second consumer asked for nothing new");

            terminal.push(terminal.correlationIdOf(SECURITY), quote -> quote.set("LAST_PRICE", 10.0));
            assertTrue(received.await(5, TimeUnit.SECONDS), "both consumers see the message");
        }
    }

    /**
     * A consumer whose fields are all being asked for already joins without a word to Bloomberg.
     */
    @Test
    public void aConsumerWhoseFieldsAreAlreadyAskedForJoinsWithoutTraffic() throws Exception {
        FakeTerminal terminal = new FakeTerminal();
        CountDownLatch received = new CountDownLatch(1);

        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults(), e -> {});
            session.subscribe(List.of(SECURITY), Last.class, SubscriptionOptions.defaults(), e -> {
                if (e instanceof SubscriptionEvent.Update<Last>) received.countDown();
            });

            assertEquals(1, terminal.subscribed().size());
            assertTrue(terminal.resubscribed().isEmpty(), terminal.resubscribed().toString());

            terminal.push(terminal.correlationIdOf(SECURITY), quote -> quote.set("LAST_PRICE", 10.0));
            assertTrue(received.await(5, TimeUnit.SECONDS));
        }
    }

    /**
     * A consumer that needs a field nobody has asked for enlarges the one subscription rather than opening a second:
     * one resubscribe, under the correlation id Bloomberg already knows, with the union of both consumers' fields.
     */
    @Test
    public void aConsumerThatNeedsMoreFieldsEnlargesTheSubscriptionOnce() {
        FakeTerminal terminal = new FakeTerminal();

        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults(), e -> {});
            session.subscribe(List.of(SECURITY), QuoteWithBid.class, SubscriptionOptions.defaults(), e -> {});

            assertEquals(1, terminal.subscribed().size());
            assertEquals(1, terminal.resubscribed().size());
            assertEquals(terminal.correlationIdOf(SECURITY), terminal.resubscribed().get(0).correlationID(),
                    "the subscription Bloomberg already knows, not a new one");
            assertEquals("ESA Index?fields=LAST_PRICE,ASK,ASK_SIZE,BID&useGMT",
                    terminal.resubscribed().get(0).subscriptionString());
        }
    }

    /**
     * Bloomberg sends several messages in one event: two summaries, or a stream stopped and its replacement started.
     * The double delivers each recorded event whole, as the library receives it from blpapi.
     */
    @Test
    public void aRecordedEventOfSeveralMessagesIsDeliveredAsOneEvent() throws Exception {
        FakeTerminal terminal = new FakeTerminal();
        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of(SECURITY), Last.class, SubscriptionOptions.defaults(), e -> {});
            CorrelationID id = terminal.correlationIdOf(SECURITY);

            terminal.pushRecorded(id, SubscriptionRecordingTest.RESUBSCRIPTION, 1);
            assertEquals(List.of("MarketDataEvents", "MarketDataEvents"), messageTypes(last(terminal.handled())));

            terminal.pushRecordedStatus(id, SubscriptionRecordingTest.RESUBSCRIPTION, "SubscriptionStreamsDeactivated");
            assertEquals(List.of("SubscriptionStreamsDeactivated", "SubscriptionStreamsActivated"),
                    messageTypes(last(terminal.handled())));
        }
    }

    private static Event last(List<Event> events) {
        return events.get(events.size() - 1);
    }

    private static List<String> messageTypes(Event event) {
        List<String> types = new ArrayList<>();
        for (Message message : event) types.add(message.messageType().toString());
        return types;
    }

    /**
     * The consumer that was there first loses nothing while the subscription is enlarged for a second one. Bloomberg
     * swaps the stream and paints the summary again, so what arrives after the resubscribe is the recorded exchange
     * of one, and the first consumer keeps receiving throughout, live all along.
     */
    @Test
    public void theFirstConsumerKeepsReceivingWhileTheSubscriptionIsEnlarged() throws Exception {
        FakeTerminal terminal = new FakeTerminal();
        List<SubscriptionEvent<Last>> first = new CopyOnWriteArrayList<>();
        CountDownLatch beforeAndAfter = new CountDownLatch(2);
        CountDownLatch joined = new CountDownLatch(1);

        try (BloombergSession session = terminal.connect()) {
            Subscription<Last> early = session.subscribe(List.of(SECURITY), Last.class, SubscriptionOptions.defaults(),
                    e -> {
                        first.add(e);
                        if (e instanceof SubscriptionEvent.Update<Last>) beforeAndAfter.countDown();
                    });
            CorrelationID id = terminal.correlationIdOf(SECURITY);
            terminal.pushRecordedStatus(id, SubscriptionRecordingTest.RESUBSCRIPTION, "SubscriptionStarted");
            terminal.pushRecorded(id, SubscriptionRecordingTest.RESUBSCRIPTION, 0);

            session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults(), e -> {
                if (e instanceof SubscriptionEvent.Update<Quote>) joined.countDown();
            });
            assertEquals(1, terminal.resubscribed().size());

            // What Bloomberg sent for the resubscribe: in one event, the streams of the first stream stop and those of
            // the second serve the subscription; then the summary is painted again.
            terminal.pushRecordedStatus(id, SubscriptionRecordingTest.RESUBSCRIPTION, "SubscriptionStreamsDeactivated");
            assertInstanceOf(Status.Live.class, early.status(SECURITY), "a swapped stream is not an outage");
            terminal.pushRecorded(id, SubscriptionRecordingTest.RESUBSCRIPTION, 7);

            assertTrue(beforeAndAfter.await(5, TimeUnit.SECONDS), "the first consumer was fed before and after");
            assertTrue(joined.await(5, TimeUnit.SECONDS), "and the consumer that joined is fed by the fresh summary");
            assertTrue(first.stream().noneMatch(SubscriptionEvent.Failed.class::isInstance), first.toString());
            assertInstanceOf(Status.Live.class, early.status(SECURITY));
        }
    }

    /**
     * A throttle is Bloomberg's own {@code interval} option, so it changes what Bloomberg sends: two consumers asking
     * for the same security at different rates cannot share one subscription, since no thinning on this side would
     * reproduce the other's.
     */
    @Test
    public void aDifferentThrottleIsADifferentSubscription() {
        FakeTerminal terminal = new FakeTerminal();

        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults(), e -> {});
            session.subscribe(List.of(SECURITY), Quote.class,
                    SubscriptionOptions.defaults().throttle(Duration.ofSeconds(5)), e -> {});

            assertEquals(2, terminal.subscribed().size());
        }
    }

    @Test
    public void theLastConsumerToCloseUnsubscribes() {
        FakeTerminal terminal = new FakeTerminal();

        try (BloombergSession session = terminal.connect()) {
            Subscription<Quote> first = session.subscribe(List.of(SECURITY), Quote.class,
                    SubscriptionOptions.defaults(), e -> {});
            Subscription<Quote> second = session.subscribe(List.of(SECURITY), Quote.class,
                    SubscriptionOptions.defaults(), e -> {});

            first.close();
            assertTrue(terminal.unsubscribed().isEmpty(), "the other consumer is still watching");

            second.close();
            assertEquals(1, terminal.unsubscribed().size());
        }
    }

    @Test
    public void closingTheSessionUnsubscribesASharedSubscriptionOnce() {
        FakeTerminal terminal = new FakeTerminal();

        BloombergSession session = terminal.connect();
        session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults(), e -> {});
        session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults(), e -> {});
        session.close();

        assertEquals(1, terminal.unsubscribed().size());
    }

    /**
     * Conflation and buffering are each consumer's own and happen after the message has been handed to all of them, so
     * a consumer that stops reading holds up nothing but itself, even for a security it shares.
     */
    @Test
    public void aSlowConsumerOfTheSameSecurityDoesNotDelayAnother() throws Exception {
        FakeTerminal terminal = new FakeTerminal();
        CountDownLatch fast = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);

        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults(), e -> {
                try {
                    release.await();
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            });
            session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults(), e -> fast.countDown());

            terminal.push(terminal.correlationIdOf(SECURITY), quote -> quote.set("LAST_PRICE", 1.0));

            assertTrue(fast.await(5, TimeUnit.SECONDS));
            release.countDown();
        }
    }

    @Test
    public void closingUnsubscribes() {
        FakeTerminal terminal = new FakeTerminal();
        try (BloombergSession session = terminal.connect()) {
            Subscription<Quote> subscription = session.subscribe(List.of(SECURITY, OTHER_SECURITY), Quote.class,
                    SubscriptionOptions.defaults(), e -> {});
            subscription.close();

            assertEquals(2, terminal.unsubscribed().size());
            assertTrue(subscription.securities().isEmpty());
        }
    }

    @Test
    public void removingASecurityUnsubscribesOnlyIt() {
        FakeTerminal terminal = new FakeTerminal();
        try (BloombergSession session = terminal.connect()) {
            Subscription<Quote> subscription = session.subscribe(List.of(SECURITY, OTHER_SECURITY), Quote.class,
                    SubscriptionOptions.defaults(), e -> {});
            subscription.remove(SECURITY);

            assertEquals(1, terminal.unsubscribed().size());
            assertEquals(Set.of(OTHER_SECURITY), subscription.securities());
        }
    }

    @Test
    public void anEmptySecurityIsRejected() {
        try (BloombergSession session = new FakeTerminal().connect()) {
            org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                    () -> session.subscribe(List.of(""), Quote.class, SubscriptionOptions.defaults(), e -> {}));
        }
    }

    // ---- delivery -------------------------------------------------------------------------------------------------

    @Test
    public void oneMessageIsOneEventCarryingTheWholeSnapshot() throws Exception {
        FakeTerminal terminal = new FakeTerminal();
        List<SubscriptionEvent<Quote>> events = new CopyOnWriteArrayList<>();
        CountDownLatch received = new CountDownLatch(1);

        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults(), e -> {
                events.add(e);
                received.countDown();
            });
            terminal.push(terminal.correlationIdOf(SECURITY), quote -> quote
                    .set("LAST_PRICE", 10.0)
                    .set("ASK", 11.0)
                    .set("ASK_SIZE", 12));

            assertTrue(received.await(5, TimeUnit.SECONDS));
            awaitDelivery(session);
            SubscriptionEvent.Update<Quote> update = updates(events).get(0);
            assertEquals(new Quote(10.0, 11.0, 12), update.snapshot());
            assertEquals(Set.of(Field.of("LAST_PRICE", Double.class), Field.of("ASK", Double.class),
                    Field.of("ASK_SIZE", Integer.class)), update.changed());
        }
    }

    /**
     * A quote carries the ask and its size but no last price: the tenth recorded event is an ask, its size and its
     * stamp, then a bid. As a security's first message the ask gives a snapshot all the same, the last price it lacks
     * reading null, the bid after it carries no field of the record, and the next message fills the last price in,
     * keeping the ask of the first.
     */
    @Test
    public void aSnapshotLackingAFieldIsDeliveredAndFilledInLater() throws Exception {
        FakeTerminal terminal = new FakeTerminal();
        List<SubscriptionEvent<Quote>> events = new CopyOnWriteArrayList<>();

        try (BloombergSession session = terminal.connect()) {
            Subscription<Quote> subscription = session.subscribe(List.of(SECURITY), Quote.class,
                    SubscriptionOptions.defaults(), events::add);
            CorrelationID id = terminal.correlationIdOf(SECURITY);
            terminal.pushRecorded(id, 9); // an ask and its size, and no last price, then a bid
            assertInstanceOf(Status.Live.class, subscription.status(SECURITY));

            terminal.push(id, quote -> quote.set("LAST_PRICE", 10.0));

            awaitDelivery(session);
            assertEquals(2, updates(events).size());
            Quote first = updates(events).get(0).snapshot();
            assertNull(first.lastPrice());
            assertNotNull(first.ask());
            assertEquals(Set.of(Field.of("ASK", Double.class), Field.of("ASK_SIZE", Integer.class)),
                    updates(events).get(0).changed());
            Quote second = updates(events).get(1).snapshot();
            assertEquals(10.0, second.lastPrice());
            assertEquals(first.ask(), second.ask(), "the ask of the earlier message is still there");
            assertEquals(Set.of(Field.of("LAST_PRICE", Double.class)), updates(events).get(1).changed());
        }
    }

    @Test
    public void messagesReachTheConsumerInOrder() throws Exception {
        int count = 10_000;
        FakeTerminal terminal = new FakeTerminal();
        List<Double> prices = new ArrayList<>(count);
        CountDownLatch received = new CountDownLatch(count);

        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of(SECURITY), Quote.class,
                    SubscriptionOptions.defaults().bufferSize(count * 2), e -> {
                        if (e instanceof SubscriptionEvent.Update<Quote> update) prices.add(update.snapshot().lastPrice());
                        received.countDown();
                    });
            CorrelationID id = terminal.correlationIdOf(SECURITY);
            for (int i = 0; i < count; i++) {
                double price = i;
                terminal.push(id, quote -> quote.set("LAST_PRICE", price));
            }

            assertTrue(received.await(20, TimeUnit.SECONDS), "still waiting for " + received.getCount());
            for (int i = 0; i < count; i++) assertEquals((double) i, prices.get(i));
        }
    }

    @Test
    public void aConsumerThatThrowsKeepsReceiving() throws Exception {
        FakeTerminal terminal = new FakeTerminal();
        AtomicInteger calls = new AtomicInteger();
        CountDownLatch received = new CountDownLatch(2);

        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults(), e -> {
                if (e instanceof SubscriptionEvent.StatusChanged<Quote>) return;
                calls.incrementAndGet();
                received.countDown();
                throw new IllegalStateException("boom");
            });
            CorrelationID id = terminal.correlationIdOf(SECURITY);
            terminal.push(id, quote -> quote.set("LAST_PRICE", 1.0));
            terminal.push(id, quote -> quote.set("LAST_PRICE", 2.0));

            assertTrue(received.await(5, TimeUnit.SECONDS));
            assertEquals(2, calls.get());
        }
    }

    @Test
    public void addingNoSecurityAddsNothing() {
        FakeTerminal terminal = new FakeTerminal();
        try (BloombergSession session = terminal.connect()) {
            Subscription<Quote> subscription = session.subscribe(List.of(SECURITY), Quote.class,
                    SubscriptionOptions.defaults(), e -> { });
            int subscribed = terminal.subscribed().size();

            subscription.add(List.of());

            assertEquals(subscribed, terminal.subscribed().size());
            assertEquals(Set.of(SECURITY), subscription.securities());
        }
    }

    @Test
    public void aSlowConsumerDoesNotDelayAnother() throws Exception {
        FakeTerminal terminal = new FakeTerminal();
        CountDownLatch fast = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);

        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults(), e -> {
                try {
                    release.await();
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            });
            session.subscribe(List.of(OTHER_SECURITY), Quote.class, SubscriptionOptions.defaults(), e -> fast.countDown());

            terminal.push(terminal.correlationIdOf(SECURITY), quote -> quote.set("LAST_PRICE", 1.0));
            terminal.push(terminal.correlationIdOf(OTHER_SECURITY), quote -> quote.set("LAST_PRICE", 1.0));

            assertTrue(fast.await(5, TimeUnit.SECONDS));
            release.countDown();
        }
    }

    @Test
    public void eventsSayWhichSecurityTheyBelongTo() throws Exception {
        FakeTerminal terminal = new FakeTerminal();
        Map<String, Double> bySecurity = new ConcurrentHashMap<>();
        CountDownLatch received = new CountDownLatch(2);

        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of(SECURITY, OTHER_SECURITY), Quote.class, SubscriptionOptions.defaults(), e -> {
                if (e instanceof SubscriptionEvent.Update<Quote> update) {
                    bySecurity.put(update.security(), update.snapshot().lastPrice());
                    received.countDown();
                }
            });
            terminal.push(terminal.correlationIdOf(SECURITY), quote -> quote.set("LAST_PRICE", 123.0));
            terminal.push(terminal.correlationIdOf(OTHER_SECURITY), quote -> quote.set("LAST_PRICE", 456.0));

            assertTrue(received.await(5, TimeUnit.SECONDS));
            assertEquals(Map.of(SECURITY, 123.0, OTHER_SECURITY, 456.0), bySecurity);
        }
    }

    /**
     * After a security's first message, which gives its first snapshot whatever it carries, a message carrying only
     * fields the record does not declare, the time stamps included, is nothing to deliver: the third recorded event
     * is two bids and two asks, with the ask's size and their stamps, and a consumer of the last price alone, sharing
     * the subscription, has nowhere to put any of them.
     */
    @Test
    public void aMessageWithNoDeclaredFieldIsNotDelivered() throws Exception {
        FakeTerminal terminal = new FakeTerminal();
        List<SubscriptionEvent<Last>> events = new CopyOnWriteArrayList<>();

        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults(), e -> {});
            session.subscribe(List.of(SECURITY), Last.class, SubscriptionOptions.defaults(), events::add);
            CorrelationID id = terminal.correlationIdOf(SECURITY);
            terminal.push(id, quote -> quote.set("LAST_PRICE", 10.0));
            terminal.pushRecorded(id, 2);

            awaitDelivery(session);
            assertEquals(1, updates(events).size());
        }
    }

    /**
     * A message that arrives after its security has been dropped belongs to nobody and goes nowhere: the consumer's
     * last event for it is the end.
     */
    @Test
    public void aMessageForASubscriptionThatIsGoneIsDropped() throws Exception {
        FakeTerminal terminal = new FakeTerminal();
        List<SubscriptionEvent<Quote>> events = new CopyOnWriteArrayList<>();

        try (BloombergSession session = terminal.connect()) {
            Subscription<Quote> subscription = session.subscribe(List.of(SECURITY), Quote.class,
                    SubscriptionOptions.defaults(), events::add);
            CorrelationID id = terminal.correlationIdOf(SECURITY);
            subscription.remove(SECURITY);
            terminal.push(id, quote -> quote.set("LAST_PRICE", 1.0));

            awaitDelivery(session);
            assertEquals(List.of(new SubscriptionEvent.Terminated<Quote>(SECURITY, false)), events);
        }
    }

    // ---- conflation -----------------------------------------------------------------------------------------------

    @Test
    public void changedOnlySkipsAMessageThatChangedNothing() throws Exception {
        FakeTerminal terminal = new FakeTerminal();
        List<SubscriptionEvent<Quote>> events = new CopyOnWriteArrayList<>();
        CountDownLatch received = new CountDownLatch(2);

        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of(SECURITY), Quote.class,
                    SubscriptionOptions.defaults().conflation(Conflation.CHANGED_ONLY), e -> {
                        events.add(e);
                        received.countDown();
                    });
            CorrelationID id = terminal.correlationIdOf(SECURITY);
            terminal.push(id, quote -> quote.set("LAST_PRICE", 1.0));
            terminal.push(id, quote -> quote.set("LAST_PRICE", 1.0)); // no change: skipped
            terminal.push(id, quote -> quote.set("LAST_PRICE", 2.0));

            assertTrue(received.await(5, TimeUnit.SECONDS));
            awaitDelivery(session);
            assertEquals(List.of(1.0, 2.0), updates(events).stream().map(u -> u.snapshot().lastPrice()).toList());
        }
    }

    @Test
    public void theDefaultDeliversEveryMessage() throws Exception {
        FakeTerminal terminal = new FakeTerminal();
        List<SubscriptionEvent<Quote>> events = new CopyOnWriteArrayList<>();
        CountDownLatch received = new CountDownLatch(2);

        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults(), e -> {
                if (e instanceof SubscriptionEvent.StatusChanged<Quote>) return;
                events.add(e);
                received.countDown();
            });
            CorrelationID id = terminal.correlationIdOf(SECURITY);
            terminal.push(id, quote -> quote.set("LAST_PRICE", 1.0));
            terminal.push(id, quote -> quote.set("LAST_PRICE", 1.0));

            assertTrue(received.await(5, TimeUnit.SECONDS));
            assertEquals(2, updates(events).size());
            assertTrue(updates(events).get(1).changed().isEmpty(), "the second message changed no value");
        }
    }

    @Test
    public void latestKeepsTheLastMessageAndCountsTheRest() throws Exception {
        FakeTerminal terminal = new FakeTerminal();
        List<SubscriptionEvent<Quote>> events = new CopyOnWriteArrayList<>();
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch first = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(2);

        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of(SECURITY), Quote.class,
                    SubscriptionOptions.defaults().conflation(Conflation.LATEST), e -> {
                        if (e instanceof SubscriptionEvent.StatusChanged<Quote>) return;
                        events.add(e);
                        if (first.getCount() > 0) {
                            first.countDown();
                            try {
                                release.await();
                            } catch (InterruptedException ex) {
                                Thread.currentThread().interrupt();
                            }
                        }
                        done.countDown();
                    });
            CorrelationID id = terminal.correlationIdOf(SECURITY);
            terminal.push(id, quote -> quote.set("LAST_PRICE", 1.0));
            assertTrue(first.await(5, TimeUnit.SECONDS)); // the consumer is now blocked on the first message

            terminal.push(id, quote -> quote.set("LAST_PRICE", 2.0));
            terminal.push(id, quote -> quote.set("LAST_PRICE", 3.0));
            terminal.push(id, quote -> quote.set("LAST_PRICE", 4.0));
            release.countDown();

            assertTrue(done.await(5, TimeUnit.SECONDS));
            awaitDelivery(session);
            List<Double> delivered = updates(events).stream().map(u -> u.snapshot().lastPrice()).toList();
            assertEquals(List.of(1.0, 4.0), delivered, "the intermediate messages were replaced");
            SubscriptionEvent.Overflow<Quote> overflow = (SubscriptionEvent.Overflow<Quote>) events.stream()
                    .filter(SubscriptionEvent.Overflow.class::isInstance).findFirst().orElseThrow();
            assertEquals(2, overflow.dropped());
        }
    }

    @Test
    public void aFullBufferReportsAnOverflow() throws Exception {
        FakeTerminal terminal = new FakeTerminal();
        List<SubscriptionEvent<Quote>> events = new CopyOnWriteArrayList<>();
        CountDownLatch first = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(3);

        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults().bufferSize(1), e -> {
                events.add(e);
                if (first.getCount() > 0) {
                    first.countDown();
                    try {
                        release.await();
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    }
                }
                done.countDown();
            });
            CorrelationID id = terminal.correlationIdOf(SECURITY);
            terminal.push(id, quote -> quote.set("LAST_PRICE", 1.0));
            assertTrue(first.await(5, TimeUnit.SECONDS));

            for (int i = 2; i <= 5; i++) {
                double price = i;
                terminal.push(id, quote -> quote.set("LAST_PRICE", price));
            }
            release.countDown();

            assertTrue(done.await(5, TimeUnit.SECONDS));
            awaitDelivery(session);
            assertTrue(events.stream().anyMatch(SubscriptionEvent.Overflow.class::isInstance), events.toString());
        }
    }

    /**
     * Data blpapi itself dropped, because the session's event thread fell behind, reaches the consumer as an overflow
     * of each security it names, with blpapi's count; its warning that the thread is falling behind is only logged.
     */
    @Test
    @Unrecorded("blpapi makes DataLoss and SlowConsumerWarning itself when its event queue overflows, which no "
            + "recorded session did; the shapes are those SlowConsumerTest saw on a terminal")
    public void dataBlpapiDroppedIsReportedAsAnOverflow() {
        FakeTerminal terminal = new FakeTerminal();
        List<SubscriptionEvent<Quote>> events = new CopyOnWriteArrayList<>();

        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults(), events::add);
            CorrelationID id = terminal.correlationIdOf(SECURITY);
            terminal.push(id, quote -> quote.set("LAST_PRICE", 10.0));
            awaitDelivery(session);
            events.clear();

            terminal.pushInventedAdmin(Invented.message(Invented.seq("SlowConsumerWarning").build()));
            terminal.pushInventedAdmin(Invented.message(Invented.seq("DataLoss")
                    .with(Invented.string("id", "1"))
                    .with(Invented.string("source", "InProc"))
                    .with(Invented.integer("numMessagesDropped", 250))
                    .build(), id));
            awaitDelivery(session);

            assertEquals(List.of(new SubscriptionEvent.Overflow<Quote>(SECURITY, 250)), events);
            assertInstanceOf(Status.Live.class, session.subscribe(List.of(SECURITY), Quote.class,
                    SubscriptionOptions.defaults(), e -> {}).status(SECURITY), "the subscription keeps running");
        }
    }

    // ---- failures -------------------------------------------------------------------------------------------------

    @Test
    public void aFailedSecurityIsReportedAndDropped() throws Exception {
        FakeTerminal terminal = new FakeTerminal();
        List<SubscriptionEvent<Bid>> events = new CopyOnWriteArrayList<>();
        CountDownLatch received = new CountDownLatch(2);

        try (BloombergSession session = terminal.connect()) {
            Subscription<Bid> subscription = session.subscribe(List.of(UNKNOWN_SECURITY), Bid.class,
                    SubscriptionOptions.defaults(), e -> {
                        events.add(e);
                        received.countDown();
                    });
            terminal.pushRecordedStatus(terminal.correlationIdOf(UNKNOWN_SECURITY), "SubscriptionFailure");

            assertTrue(received.await(5, TimeUnit.SECONDS));
            SubscriptionEvent.Failed<Bid> failed = (SubscriptionEvent.Failed<Bid>) events.get(1);
            assertEquals(UNKNOWN_SECURITY, failed.security());
            assertEquals("BAD_SEC", failed.error().category());
            assertEquals(2, failed.error().code());
            assertTrue(failed.error().message().contains("Unknown/Invalid Security"), failed.error().message());

            assertInstanceOf(Status.Failed.class, subscription.status(UNKNOWN_SECURITY));
            assertFalse(subscription.securities().contains(UNKNOWN_SECURITY), "the failed security is not subscribed any more");
        }
    }

    /**
     * A field Bloomberg refuses at subscription start is reported without tearing the subscription down; the other
     * fields keep updating.
     */
    @Test
    public void aRejectedFieldIsReportedAndTheRestKeepsUpdating() throws Exception {
        FakeTerminal terminal = new FakeTerminal();
        CountDownLatch received = new CountDownLatch(1);

        try (BloombergSession session = terminal.connect()) {
            Subscription<QuoteWithUnknownField> subscription = session.subscribe(List.of(SECURITY),
                    QuoteWithUnknownField.class, SubscriptionOptions.defaults(), e -> received.countDown());
            CorrelationID id = terminal.correlationIdOf(SECURITY);
            terminal.pushRecordedStatus(id, "SubscriptionStarted");
            terminal.push(id, quote -> quote.set("LAST_PRICE", 10.0));

            assertTrue(received.await(5, TimeUnit.SECONDS));
            assertEquals(1, subscription.rejectedFields().size(), subscription.rejectedFields().toString());
            assertEquals("NOT_A_FIELD", subscription.rejectedFields().get(0).field().name());
            assertEquals("BAD_FLD", subscription.rejectedFields().get(0).category());
            assertTrue(subscription.securities().contains(SECURITY), "still subscribed");
        }
    }

    @Test
    public void aSecuritysStatusStartsPendingAndBecomesLive() throws Exception {
        FakeTerminal terminal = new FakeTerminal();
        CountDownLatch received = new CountDownLatch(1);

        try (BloombergSession session = terminal.connect()) {
            Subscription<Quote> subscription = session.subscribe(List.of(SECURITY), Quote.class,
                    SubscriptionOptions.defaults(), e -> received.countDown());
            assertInstanceOf(Status.Pending.class, subscription.status(SECURITY));
            assertNull(subscription.latest(SECURITY));
            assertNull(subscription.latestTimed(SECURITY));

            terminal.push(terminal.correlationIdOf(SECURITY), quote -> quote.set("LAST_PRICE", 1.0));
            assertTrue(received.await(5, TimeUnit.SECONDS));

            assertInstanceOf(Status.Live.class, subscription.status(SECURITY));
            assertNotNull(((Status.Live) subscription.status(SECURITY)).lastUpdate());
            assertEquals(1.0, subscription.latest(SECURITY).lastPrice());
            assertEquals(1.0, subscription.latestTimed(SECURITY).value().lastPrice());
            assertEquals(SECURITY, subscription.latestTimed(SECURITY).security());
        }
    }

    @Test
    public void latestSnapshotStartsNullWhilePendingUpdatesOnLiveAndSurvivesDisconnection() throws Exception {
        FakeTerminal terminal = new FakeTerminal();
        CountDownLatch received = new CountDownLatch(1);

        try (BloombergSession session = terminal.connect()) {
            Subscription<Quote> subscription = session.subscribe(List.of(SECURITY), Quote.class,
                    SubscriptionOptions.defaults(), e -> received.countDown());
            CorrelationID id = terminal.correlationIdOf(SECURITY);

            assertInstanceOf(Status.Pending.class, subscription.status(SECURITY));
            assertNull(subscription.latest(SECURITY), "no snapshot before the first message");
            assertNull(subscription.latestTimed(SECURITY));

            terminal.pushRecorded(id, 9); // ask and askSize, then a bid; LAST_PRICE still missing
            assertInstanceOf(Status.Live.class, subscription.status(SECURITY));
            assertNull(subscription.latest(SECURITY).lastPrice());

            terminal.push(id, quote -> quote.set("LAST_PRICE", 10.0));
            assertTrue(received.await(5, TimeUnit.SECONDS));
            assertInstanceOf(Status.Live.class, subscription.status(SECURITY));
            assertEquals(10.0, subscription.latest(SECURITY).lastPrice());
            assertNotNull(subscription.latestTimed(SECURITY));
            assertEquals(10.0, subscription.latestTimed(SECURITY).value().lastPrice());

            terminal.pushState(OUTAGE, "SessionConnectionDown");
            assertInstanceOf(Status.Disconnected.class, subscription.status(SECURITY));
            assertEquals(10.0, subscription.latest(SECURITY).lastPrice(), "latest snapshot is preserved on Disconnected");
            assertEquals(10.0, subscription.latestTimed(SECURITY).value().lastPrice());
        }
    }

    // ---- the connection -------------------------------------------------------------------------------------------

    /**
     * A status says whether the data behind it can be trusted, so an outage has to reach a subscription as it reaches
     * a board: a consumer polling the status through one was told the security was live on a snapshot minutes old.
     */
    @Test
    public void losingTheConnectionMarksEverySecurityDisconnected() throws Exception {
        FakeTerminal terminal = new FakeTerminal();
        CountDownLatch received = new CountDownLatch(1);

        try (BloombergSession session = terminal.connect()) {
            Subscription<Quote> subscription = session.subscribe(List.of(SECURITY), Quote.class,
                    SubscriptionOptions.defaults(), e -> received.countDown());
            terminal.push(terminal.correlationIdOf(SECURITY), quote -> quote.set("LAST_PRICE", 10.0));
            assertTrue(received.await(5, TimeUnit.SECONDS));

            terminal.pushState(OUTAGE, "SessionConnectionDown");
            assertInstanceOf(Status.Disconnected.class, subscription.status(SECURITY));

            terminal.pushState(OUTAGE, "SessionConnectionUp");
            terminal.pushRecordedStatus(terminal.correlationIdOf(SECURITY), SUBSCRIPTION_THROUGH_THE_OUTAGE,
                    "SubscriptionStreamsActivated");
            assertInstanceOf(Status.Live.class, subscription.status(SECURITY));
        }
    }

    /**
     * With blpapi's restart off, a logout ends the session. The subscription it held is told only that its streams
     * stopped, never that it was terminated, so it is the session ending that ends the security.
     */
    @Test
    public void aSessionEndedByALogoutEndsTheSecuritiesItsSubscriptionsHeld() throws Exception {
        FakeTerminal terminal = new FakeTerminal();
        CountDownLatch received = new CountDownLatch(1);
        CountDownLatch ended = new CountDownLatch(1);
        List<SubscriptionEvent<Quote>> events = new CopyOnWriteArrayList<>();

        try (BloombergSession session = terminal.connect()) {
            Subscription<Quote> subscription = session.subscribe(List.of(SECURITY), Quote.class,
                    SubscriptionOptions.defaults(), e -> {
                        events.add(e);
                        if (e instanceof SubscriptionEvent.Update<Quote>) received.countDown();
                        if (e instanceof SubscriptionEvent.Terminated<Quote>) ended.countDown();
                    });
            CorrelationID id = terminal.correlationIdOf(SECURITY);
            terminal.push(id, quote -> quote.set("LAST_PRICE", 10.0));
            assertTrue(received.await(5, TimeUnit.SECONDS));

            terminal.pushState(OUTAGE_WITHOUT_RESTART, "SessionConnectionDown");
            terminal.pushRecordedStatus(id, SUBSCRIPTION_THROUGH_THE_OUTAGE_WITHOUT_RESTART,
                    "SubscriptionStreamsDeactivated");
            assertInstanceOf(Status.Disconnected.class, subscription.status(SECURITY));

            terminal.pushState(OUTAGE_WITHOUT_RESTART, "SessionTerminated");
            assertTrue(ended.await(5, TimeUnit.SECONDS), events.toString());
            assertTrue(events.stream().anyMatch(e -> e instanceof SubscriptionEvent.Terminated<Quote> t
                    && t.bySession()), events.toString());
        }
    }

    /**
     * Bloomberg says it again on the subscription itself: the streams stop serving it when the connection goes and
     * serve it again when the connection is back, and the security follows without losing what it was carrying.
     */
    @Test
    public void theStreamsStoppingAndComingBackMarkTheSecurityAndRestoreIt() throws Exception {
        FakeTerminal terminal = new FakeTerminal();
        CountDownLatch received = new CountDownLatch(1);

        try (BloombergSession session = terminal.connect()) {
            Subscription<Quote> subscription = session.subscribe(List.of(SECURITY), Quote.class,
                    SubscriptionOptions.defaults(), e -> received.countDown());
            CorrelationID id = terminal.correlationIdOf(SECURITY);
            terminal.push(id, quote -> quote.set("LAST_PRICE", 10.0));
            assertTrue(received.await(5, TimeUnit.SECONDS));
            Instant lastUpdate = ((Status.Live) subscription.status(SECURITY)).lastUpdate();

            terminal.pushRecordedStatus(id, SUBSCRIPTION_THROUGH_THE_OUTAGE, "SubscriptionStreamsDeactivated");
            assertInstanceOf(Status.Disconnected.class, subscription.status(SECURITY));

            terminal.pushRecordedStatus(id, SUBSCRIPTION_THROUGH_THE_OUTAGE, "SubscriptionStreamsActivated");
            Status status = subscription.status(SECURITY);
            assertInstanceOf(Status.Live.class, status);
            assertEquals(lastUpdate, ((Status.Live) status).lastUpdate(),
                    "the time of the last message, not of the reconnection");
            assertTrue(subscription.securities().contains(SECURITY), "still subscribed");
        }
    }

    /**
     * The streams stopping and serving again are said once for the subscription and mean the same thing to every
     * consumer sharing it, so both see the outage and both get their security back.
     */
    @Test
    public void theStreamsStoppingReachEveryConsumerOfTheSecurity() throws Exception {
        FakeTerminal terminal = new FakeTerminal();
        CountDownLatch received = new CountDownLatch(2);

        try (BloombergSession session = terminal.connect()) {
            Subscription<Quote> first = session.subscribe(List.of(SECURITY), Quote.class,
                    SubscriptionOptions.defaults(), e -> {
                        if (e instanceof SubscriptionEvent.Update<Quote>) received.countDown();
                    });
            Subscription<Quote> second = session.subscribe(List.of(SECURITY), Quote.class,
                    SubscriptionOptions.defaults(), e -> {
                        if (e instanceof SubscriptionEvent.Update<Quote>) received.countDown();
                    });
            CorrelationID id = terminal.correlationIdOf(SECURITY);
            terminal.push(id, quote -> quote.set("LAST_PRICE", 10.0));
            assertTrue(received.await(5, TimeUnit.SECONDS));

            terminal.pushRecordedStatus(id, SUBSCRIPTION_THROUGH_THE_OUTAGE, "SubscriptionStreamsDeactivated");
            assertInstanceOf(Status.Disconnected.class, first.status(SECURITY));
            assertInstanceOf(Status.Disconnected.class, second.status(SECURITY));

            terminal.pushRecordedStatus(id, SUBSCRIPTION_THROUGH_THE_OUTAGE, "SubscriptionStreamsActivated");
            assertInstanceOf(Status.Live.class, first.status(SECURITY));
            assertInstanceOf(Status.Live.class, second.status(SECURITY));
        }
    }

    /**
     * A consumer that joins a subscription whose streams have stopped has missed the message that said so, and would
     * otherwise wait for a first update that cannot come while reporting that it is merely pending. It is told at
     * once, and the streams serving the subscription again puts it back where it was.
     */
    @Test
    public void aConsumerThatJoinsWhileTheStreamsAreStoppedIsDisconnected() {
        FakeTerminal terminal = new FakeTerminal();

        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults(), e -> {});
            CorrelationID id = terminal.correlationIdOf(SECURITY);
            terminal.pushRecordedStatus(id, SUBSCRIPTION_THROUGH_THE_OUTAGE, "SubscriptionStreamsDeactivated");

            Subscription<Quote> late = session.subscribe(List.of(SECURITY), Quote.class,
                    SubscriptionOptions.defaults(), e -> {});
            assertInstanceOf(Status.Disconnected.class, late.status(SECURITY));

            terminal.pushRecordedStatus(id, SUBSCRIPTION_THROUGH_THE_OUTAGE, "SubscriptionStreamsActivated");
            assertEquals(new Status.Pending(), late.status(SECURITY));
        }
    }

    @Test
    public void closingTheSessionTerminatesItsSubscriptions() throws Exception {
        FakeTerminal terminal = new FakeTerminal();
        List<SubscriptionEvent<Quote>> events = new CopyOnWriteArrayList<>();
        CountDownLatch terminated = new CountDownLatch(1);

        BloombergSession session = terminal.connect();
        session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults(), e -> {
            events.add(e);
            if (e instanceof SubscriptionEvent.Terminated<Quote>) terminated.countDown();
        });
        session.close();

        assertTrue(terminated.await(5, TimeUnit.SECONDS));
        SubscriptionEvent.Terminated<Quote> event = (SubscriptionEvent.Terminated<Quote>) events.get(events.size() - 1);
        assertEquals(SECURITY, event.security());
        assertTrue(event.bySession());
    }
}
