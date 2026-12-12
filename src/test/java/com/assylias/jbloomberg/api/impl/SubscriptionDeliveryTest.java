package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.BloombergSession;
import com.assylias.jbloomberg.api.Conflation;
import com.assylias.jbloomberg.api.Field;
import com.assylias.jbloomberg.api.Status;
import com.assylias.jbloomberg.api.Subscription;
import com.assylias.jbloomberg.api.SubscriptionEvent;
import com.assylias.jbloomberg.api.SubscriptionOptions;
import com.bloomberglp.blpapi.CorrelationID;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What reaches a subscription's consumer, and when: the buffer of each security, what conflation keeps, the end of a
 * security and of the subscription, and a consumer that is slow, blocks, throws or leaves its thread interrupted.
 * <p>
 * The double delivers a pushed message on the pushing thread, so a consumer held on an event lets a test queue exactly
 * the messages it wants behind it before letting it go.
 */
@Tag("unit")
@Timeout(value = 30, unit = TimeUnit.SECONDS)
public class SubscriptionDeliveryTest {

    private static final String SECURITY = "ESA Index";
    private static final String OTHER_SECURITY = "SIE GY Equity";
    private static final Field<Double> LAST_PRICE = Field.of("LAST_PRICE", Double.class);
    private static final Field<Double> ASK = Field.of("ASK", Double.class);
    private static final String SUBSCRIPTION_THROUGH_THE_OUTAGE =
            OutageRecording.nameOf(OutageRecording.SUBSCRIPTION_NAME, true);

    record Quote(@Nullable Double lastPrice, @Nullable Double ask, @Nullable Integer askSize) {}

    /**
     * Records every event and holds the consumer's thread on the n-th update it receives until released.
     */
    private static final class Held<T> implements Consumer<SubscriptionEvent<T>> {
        final List<SubscriptionEvent<T>> events = new CopyOnWriteArrayList<>();
        final CountDownLatch holding = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        private final int holdOn;
        private int updates;

        Held(int holdOn) {
            this.holdOn = holdOn;
        }

        @Override
        public void accept(SubscriptionEvent<T> event) {
            events.add(event);
            if (event instanceof SubscriptionEvent.Update<T> && ++updates == holdOn) {
                holding.countDown();
                await(release);
            }
        }

        void awaitHolding() {
            try {
                assertTrue(holding.await(5, TimeUnit.SECONDS), "the consumer never received update " + holdOn);
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        }

        /**
         * The events of the security other than status changes.
         */
        List<SubscriptionEvent<T>> of(String security) {
            return events.stream()
                    .filter(e -> e.security().equals(security) && !(e instanceof SubscriptionEvent.StatusChanged<T>))
                    .toList();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(20, TimeUnit.SECONDS)) throw new AssertionError("never released");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void awaitUntil(BooleanSupplier condition, String what) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) throw new AssertionError("Timed out waiting for: " + what);
            Thread.onSpinWait();
        }
    }

    private static void awaitDelivery(BloombergSession session) {
        ((DefaultSession) session).awaitDelivery();
    }

    private static void pushPrice(FakeTerminal terminal, CorrelationID id, double price) {
        terminal.push(id, quote -> quote.set("LAST_PRICE", price));
    }

    private static SubscriptionEvent.Update<Quote> update(String security, double price, List<SubscriptionEvent<Quote>> events) {
        for (SubscriptionEvent<Quote> event : events) {
            if (event instanceof SubscriptionEvent.Update<Quote> update && update.security().equals(security)
                    && update.snapshot().lastPrice() == price) {
                return update;
            }
        }
        throw new AssertionError("No update of " + security + " at " + price + " in " + events);
    }

    /**
     * Each event as a short text: {@code U1.0} for an update at that last price, {@code O2} for an overflow of two,
     * {@code F} for a failure, {@code T} and {@code TS} for an end by the caller and by the session.
     */
    private static List<String> shape(List<SubscriptionEvent<Quote>> events) {
        List<String> shape = new ArrayList<>();
        for (SubscriptionEvent<Quote> event : events) {
            shape.add(switch (event) {
                case SubscriptionEvent.Update<Quote> u -> "U" + u.snapshot().lastPrice();
                case SubscriptionEvent.Overflow<Quote> o -> "O" + o.dropped();
                case SubscriptionEvent.Failed<Quote> f -> "F";
                case SubscriptionEvent.Terminated<Quote> t -> t.bySession() ? "TS" : "T";
                case SubscriptionEvent.StatusChanged<Quote> s -> "S" + s.status().getClass().getSimpleName();
            });
        }
        return shape;
    }

    // ---- the buffer -------------------------------------------------------------------------------------------------

    @Test
    public void aBusySecurityDoesNotFillTheBufferOfAnother() {
        FakeTerminal terminal = new FakeTerminal();
        Held<Quote> consumer = new Held<>(1);
        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of(SECURITY, OTHER_SECURITY), Quote.class,
                    SubscriptionOptions.defaults().bufferSize(2), consumer);
            CorrelationID busy = terminal.correlationIdOf(SECURITY);
            pushPrice(terminal, busy, 1.0);
            consumer.awaitHolding();
            for (int i = 2; i <= 6; i++) pushPrice(terminal, busy, i);
            pushPrice(terminal, terminal.correlationIdOf(OTHER_SECURITY), 7.0);
            consumer.release.countDown();
            awaitDelivery(session);

            assertEquals(List.of("U7.0"), shape(consumer.of(OTHER_SECURITY)));
        }
    }

    @Test
    public void aFullBufferDropsTheOldestUpdatesOfTheSecurity() {
        FakeTerminal terminal = new FakeTerminal();
        Held<Quote> consumer = new Held<>(1);
        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults().bufferSize(2), consumer);
            CorrelationID id = terminal.correlationIdOf(SECURITY);
            pushPrice(terminal, id, 1.0);
            consumer.awaitHolding();
            for (int i = 2; i <= 5; i++) pushPrice(terminal, id, i);
            consumer.release.countDown();
            awaitDelivery(session);

            assertEquals(List.of("U1.0", "O2", "U4.0", "U5.0"), shape(consumer.of(SECURITY)));
        }
    }

    @Test
    public void aFullBufferStillDeliversTheSecuritysStatusAndFailure() {
        FakeTerminal terminal = new FakeTerminal();
        Held<Quote> consumer = new Held<>(1);
        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults().bufferSize(1), consumer);
            CorrelationID id = terminal.correlationIdOf(SECURITY);
            pushPrice(terminal, id, 1.0);
            consumer.awaitHolding();
            pushPrice(terminal, id, 2.0);
            pushPrice(terminal, id, 3.0);
            terminal.pushRecordedStatus(id, "SubscriptionTerminated");
            consumer.release.countDown();
            awaitDelivery(session);

            assertEquals(List.of("SLive", "U1.0", "O1", "U3.0", "SFailed", "F"), shape(consumer.events));
        }
    }

    // ---- conflation ---------------------------------------------------------------------------------------------------

    /**
     * Under {@code LATEST} an update that replaces a pending one takes its place in the queue, ahead of what other
     * securities sent meanwhile.
     */
    @Test
    public void latestPutsTheNewestUpdateInThePlaceOfThePendingOne() {
        FakeTerminal terminal = new FakeTerminal();
        Held<Quote> consumer = new Held<>(1);
        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of(SECURITY, OTHER_SECURITY), Quote.class,
                    SubscriptionOptions.defaults().conflation(Conflation.LATEST), consumer);
            CorrelationID id = terminal.correlationIdOf(SECURITY);
            CorrelationID other = terminal.correlationIdOf(OTHER_SECURITY);
            pushPrice(terminal, id, 1.0);
            consumer.awaitHolding();
            pushPrice(terminal, id, 2.0);
            pushPrice(terminal, other, 10.0);
            pushPrice(terminal, id, 3.0);
            pushPrice(terminal, other, 11.0);
            pushPrice(terminal, id, 4.0);
            consumer.release.countDown();
            awaitDelivery(session);

            List<SubscriptionEvent<Quote>> delivered = consumer.events.stream()
                    .filter(e -> !(e instanceof SubscriptionEvent.StatusChanged<Quote>)).toList();
            assertEquals(List.of("U1.0", "O2", "U4.0", "O1", "U11.0"), shape(delivered));
            assertEquals(List.of(SECURITY, SECURITY, SECURITY, OTHER_SECURITY, OTHER_SECURITY),
                    delivered.stream().map(SubscriptionEvent::security).toList());
        }
    }

    @Test
    public void latestNeverPutsAnUpdateAheadOfTheSecuritysFailure() {
        FakeTerminal terminal = new FakeTerminal();
        Held<Quote> consumer = new Held<>(1);
        try (BloombergSession session = terminal.connect()) {
            Subscription<Quote> subscription = session.subscribe(List.of(SECURITY, OTHER_SECURITY), Quote.class,
                    SubscriptionOptions.defaults().conflation(Conflation.LATEST), consumer);
            pushPrice(terminal, terminal.correlationIdOf(OTHER_SECURITY), 10.0);
            consumer.awaitHolding();
            CorrelationID id = terminal.correlationIdOf(SECURITY);
            pushPrice(terminal, id, 1.0);
            terminal.pushRecordedStatus(id, "SubscriptionTerminated");
            subscription.add(SECURITY);
            List<com.bloomberglp.blpapi.Subscription> subscribed = terminal.subscribed();
            pushPrice(terminal, subscribed.get(subscribed.size() - 1).correlationID(), 2.0);
            consumer.release.countDown();
            awaitDelivery(session);

            assertEquals(List.of("U1.0", "F", "U2.0"), shape(consumer.of(SECURITY)));
        }
    }

    /**
     * Under {@code LATEST} the count of replaced updates comes just before the update that replaced them, not before an
     * earlier update of the security that a status change separates from it.
     */
    @Test
    public void latestCountsTheReplacedUpdatesBeforeTheUpdateThatReplacedThem() {
        FakeTerminal terminal = new FakeTerminal();
        Held<Quote> consumer = new Held<>(1);
        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of(SECURITY), Quote.class,
                    SubscriptionOptions.defaults().conflation(Conflation.LATEST), consumer);
            CorrelationID id = terminal.correlationIdOf(SECURITY);
            pushPrice(terminal, id, 1.0);
            consumer.awaitHolding();
            pushPrice(terminal, id, 2.0);
            terminal.pushRecordedStatus(id, SUBSCRIPTION_THROUGH_THE_OUTAGE, "SubscriptionStreamsDeactivated");
            pushPrice(terminal, id, 3.0);
            pushPrice(terminal, id, 4.0);
            pushPrice(terminal, id, 5.0);
            consumer.release.countDown();
            awaitDelivery(session);

            assertEquals(List.of("SLive", "U1.0", "U2.0", "SDisconnected", "SLive", "O2", "U5.0"),
                    shape(consumer.events));
        }
    }

    /**
     * An update that stands for messages merged into it or dropped before it lists every field those messages changed,
     * so that a consumer that recomputes only what changed misses nothing.
     */
    @Test
    public void latestListsTheFieldsChangedByEveryMessageItMerged() {
        FakeTerminal terminal = new FakeTerminal();
        Held<Quote> consumer = new Held<>(1);
        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of(SECURITY), Quote.class,
                    SubscriptionOptions.defaults().conflation(Conflation.LATEST), consumer);
            CorrelationID id = terminal.correlationIdOf(SECURITY);
            terminal.push(id, quote -> quote.set("LAST_PRICE", 1.0).set("ASK", 4.0));
            consumer.awaitHolding();
            terminal.push(id, quote -> quote.set("LAST_PRICE", 1.0).set("ASK", 5.0));
            terminal.push(id, quote -> quote.set("LAST_PRICE", 1.0).set("ASK", 5.0));
            consumer.release.countDown();
            awaitDelivery(session);

            List<SubscriptionEvent<Quote>> events = consumer.of(SECURITY);
            SubscriptionEvent.Update<Quote> last = (SubscriptionEvent.Update<Quote>) events.get(events.size() - 1);
            assertEquals(5.0, last.snapshot().ask());
            assertEquals(Set.of(ASK), last.changed());
        }
    }

    @Test
    public void anUpdateAfterADropListsTheFieldsTheDroppedMessageChanged() {
        FakeTerminal terminal = new FakeTerminal();
        Held<Quote> consumer = new Held<>(1);
        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults().bufferSize(1), consumer);
            CorrelationID id = terminal.correlationIdOf(SECURITY);
            terminal.push(id, quote -> quote.set("LAST_PRICE", 1.0).set("ASK", 4.0));
            consumer.awaitHolding();
            terminal.push(id, quote -> quote.set("LAST_PRICE", 1.0).set("ASK", 5.0));
            terminal.push(id, quote -> quote.set("LAST_PRICE", 2.0).set("ASK", 5.0));
            consumer.release.countDown();
            awaitDelivery(session);

            assertEquals(Set.of(ASK, LAST_PRICE), update(SECURITY, 2.0, consumer.events).changed());
        }
    }

    // ---- the end of a security and of the subscription ----------------------------------------------------------------

    @Test
    public void removingASecurityEndsItAfterItsQueuedEvents() {
        FakeTerminal terminal = new FakeTerminal();
        Held<Quote> consumer = new Held<>(1);
        try (BloombergSession session = terminal.connect()) {
            Subscription<Quote> subscription = session.subscribe(List.of(SECURITY, OTHER_SECURITY), Quote.class,
                    SubscriptionOptions.defaults(), consumer);
            CorrelationID id = terminal.correlationIdOf(SECURITY);
            pushPrice(terminal, id, 1.0);
            consumer.awaitHolding();
            pushPrice(terminal, id, 2.0);
            subscription.remove(SECURITY);
            pushPrice(terminal, id, 3.0);
            consumer.release.countDown();
            awaitDelivery(session);

            assertEquals(List.of("U1.0", "U2.0", "T"), shape(consumer.of(SECURITY)));
            assertEquals(List.of("SLive"), shape(consumer.events.stream()
                    .filter(e -> e instanceof SubscriptionEvent.StatusChanged<Quote>).toList()));
            assertInstanceOf(Status.NotSubscribed.class, subscription.status(SECURITY));
        }
    }

    @Test
    public void removingAFailedSecurityTellsNothingMore() {
        FakeTerminal terminal = new FakeTerminal();
        List<SubscriptionEvent<Quote>> events = new CopyOnWriteArrayList<>();
        try (BloombergSession session = terminal.connect()) {
            Subscription<Quote> subscription = session.subscribe(List.of(SECURITY), Quote.class,
                    SubscriptionOptions.defaults(), events::add);
            CorrelationID id = terminal.correlationIdOf(SECURITY);
            pushPrice(terminal, id, 1.0);
            terminal.pushRecordedStatus(id, "SubscriptionTerminated");
            subscription.remove(SECURITY);
            awaitDelivery(session);

            assertEquals(List.of("SLive", "U1.0", "SFailed", "F"), shape(events));
        }
    }

    @Test
    public void aDropCountDoesNotOutliveTheRemovalOfItsSecurity() {
        FakeTerminal terminal = new FakeTerminal();
        Held<Quote> consumer = new Held<>(1);
        try (BloombergSession session = terminal.connect()) {
            Subscription<Quote> subscription = session.subscribe(List.of(SECURITY, OTHER_SECURITY), Quote.class,
                    SubscriptionOptions.defaults().bufferSize(1), consumer);
            pushPrice(terminal, terminal.correlationIdOf(OTHER_SECURITY), 10.0);
            consumer.awaitHolding();
            CorrelationID id = terminal.correlationIdOf(SECURITY);
            pushPrice(terminal, id, 1.0);
            pushPrice(terminal, id, 2.0);
            subscription.remove(SECURITY);
            subscription.add(SECURITY);
            List<com.bloomberglp.blpapi.Subscription> subscribed = terminal.subscribed();
            pushPrice(terminal, subscribed.get(subscribed.size() - 1).correlationID(), 3.0);
            consumer.release.countDown();
            awaitDelivery(session);

            assertEquals(List.of("O1", "U2.0", "T", "U3.0"), shape(consumer.of(SECURITY)));
        }
    }

    @Test
    public void closingDiscardsTheUndeliveredUpdatesAndEndsEverySecurity() throws Exception {
        FakeTerminal terminal = new FakeTerminal();
        Held<Quote> consumer = new Held<>(1);
        try (BloombergSession session = terminal.connect()) {
            Subscription<Quote> subscription = session.subscribe(List.of(SECURITY, OTHER_SECURITY), Quote.class,
                    SubscriptionOptions.defaults(), consumer);
            CorrelationID id = terminal.correlationIdOf(SECURITY);
            pushPrice(terminal, id, 1.0);
            consumer.awaitHolding();
            for (int i = 2; i <= 5; i++) pushPrice(terminal, id, i);
            pushPrice(terminal, terminal.correlationIdOf(OTHER_SECURITY), 9.0);

            Thread closer = Thread.ofPlatform().start(subscription::close);
            awaitUntil(() -> subscription.status(SECURITY) instanceof Status.NotSubscribed, "the close has begun");
            consumer.release.countDown();
            closer.join();
            int deliveredWhenClosed = consumer.events.size();

            assertEquals(List.of("U1.0", "T"), shape(consumer.of(SECURITY)));
            assertEquals(List.of("T"), shape(consumer.of(OTHER_SECURITY)));
            Thread.sleep(50);
            assertEquals(deliveredWhenClosed, consumer.events.size(), "nothing is delivered after close() returns");
        }
    }

    @Test
    public void closingFromTheConsumerStopsAfterTheCurrentEvent() {
        FakeTerminal terminal = new FakeTerminal();
        List<SubscriptionEvent<Quote>> events = new CopyOnWriteArrayList<>();
        CountDownLatch holding = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch terminated = new CountDownLatch(1);
        Subscription<?>[] self = new Subscription<?>[1];
        try (BloombergSession session = terminal.connect()) {
            self[0] = session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults(), e -> {
                events.add(e);
                if (e instanceof SubscriptionEvent.Terminated<Quote>) terminated.countDown();
                if (e instanceof SubscriptionEvent.Update<Quote>) {
                    holding.countDown();
                    await(release);
                    self[0].close();
                }
            });
            CorrelationID id = terminal.correlationIdOf(SECURITY);
            pushPrice(terminal, id, 1.0);
            await(holding);
            pushPrice(terminal, id, 2.0);
            pushPrice(terminal, id, 3.0);
            release.countDown();
            await(terminated);

            assertEquals(List.of("SLive", "U1.0", "T"), shape(events));
        }
    }

    // ---- a consumer that is slow, blocks, throws or is interrupted -----------------------------------------------------

    @Test
    public void aConsumerThatLeavesItsThreadInterruptedKeepsReceiving() throws Exception {
        FakeTerminal terminal = new FakeTerminal();
        CountDownLatch updates = new CountDownLatch(2);
        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults(), e -> {
                if (e instanceof SubscriptionEvent.Update<Quote>) updates.countDown();
                Thread.currentThread().interrupt();
            });
            CorrelationID id = terminal.correlationIdOf(SECURITY);
            pushPrice(terminal, id, 1.0);
            awaitUntil(() -> updates.getCount() == 1, "the first update");
            Thread.sleep(20);
            pushPrice(terminal, id, 2.0);

            assertTrue(updates.await(5, TimeUnit.SECONDS), "the second update was never delivered");
        }
    }

    @Test
    public void aConsumerThatThrowsACheckedExceptionKeepsReceiving() throws Exception {
        FakeTerminal terminal = new FakeTerminal();
        CountDownLatch updates = new CountDownLatch(2);
        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults(), e -> {
                if (e instanceof SubscriptionEvent.Update<Quote>) {
                    updates.countDown();
                    throw SubscriptionDeliveryTest.<RuntimeException>sneaky(new IOException("undeclared"));
                }
            });
            CorrelationID id = terminal.correlationIdOf(SECURITY);
            pushPrice(terminal, id, 1.0);
            awaitUntil(() -> updates.getCount() == 1, "the first update");
            pushPrice(terminal, id, 2.0);

            assertTrue(updates.await(5, TimeUnit.SECONDS), "the second update was never delivered");
        }
    }

    /**
     * An error is no failure of one event: the subscription is closed, and the error goes on to the uncaught-exception
     * handler of the subscription's thread rather than being swallowed.
     */
    @Test
    public void aConsumerThatThrowsAnErrorEndsItsSubscription() throws Exception {
        FakeTerminal terminal = new FakeTerminal();
        List<SubscriptionEvent<Quote>> events = new CopyOnWriteArrayList<>();
        CompletableFuture<Throwable> uncaught = new CompletableFuture<>();
        Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, e) -> uncaught.complete(e));
        try (BloombergSession session = terminal.connect()) {
            Subscription<Quote> subscription = session.subscribe(List.of(SECURITY), Quote.class,
                    SubscriptionOptions.defaults(), e -> {
                        events.add(e);
                        if (e instanceof SubscriptionEvent.Update<Quote>) {
                            throw new StackOverflowError("the consumer's");
                        }
                    });
            pushPrice(terminal, terminal.correlationIdOf(SECURITY), 1.0);

            assertEquals("the consumer's", uncaught.get(5, TimeUnit.SECONDS).getMessage());
            assertEquals(Set.of(), subscription.securities());
            assertEquals(List.of("SLive", "U1.0"), shape(events));
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous);
        }
    }

    // The type parameter is how a checked exception is thrown without being declared
    @SuppressWarnings({"unchecked", "TypeParameterUnusedInFormals"})
    private static <E extends Throwable> E sneaky(Throwable t) throws E {
        throw (E) t;
    }

    /**
     * A consumer that is still on its second event holds its own thread only: the Bloomberg thread queues behind it
     * and serves the other subscriptions.
     */
    @Test
    public void aConsumerBlockedOnItsSecondEventHoldsUpNoOtherSubscription() throws Exception {
        FakeTerminal terminal = new FakeTerminal();
        Held<Quote> blocked = new Held<>(2);
        CountDownLatch other = new CountDownLatch(1);
        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults(), blocked);
            session.subscribe(List.of(OTHER_SECURITY), Quote.class, SubscriptionOptions.defaults(), e -> {
                if (e instanceof SubscriptionEvent.Update<Quote>) other.countDown();
            });
            CorrelationID id = terminal.correlationIdOf(SECURITY);
            pushPrice(terminal, id, 1.0);
            pushPrice(terminal, id, 2.0);
            blocked.awaitHolding();

            Thread dispatcher = Thread.ofPlatform().daemon().start(() -> {
                pushPrice(terminal, id, 3.0);
                pushPrice(terminal, terminal.correlationIdOf(OTHER_SECURITY), 10.0);
            });
            assertTrue(other.await(5, TimeUnit.SECONDS), "the other subscription waited for the blocked consumer");
            blocked.release.countDown();
            dispatcher.join();
        }
    }

    @Test
    public void awaitingDeliveryWaitsForTheEventTheConsumerIsOn() {
        FakeTerminal terminal = new FakeTerminal();
        List<Double> done = new CopyOnWriteArrayList<>();
        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults(), e -> {
                if (!(e instanceof SubscriptionEvent.Update<Quote> u)) return;
                if (u.snapshot().lastPrice() == 2.0) sleep(300);
                done.add(u.snapshot().lastPrice());
            });
            CorrelationID id = terminal.correlationIdOf(SECURITY);
            pushPrice(terminal, id, 1.0);
            pushPrice(terminal, id, 2.0);
            awaitDelivery(session);

            assertEquals(List.of(1.0, 2.0), done);
        }
    }

    @Test
    public void closeReturnsOnceTheConsumerHasBeenTold() {
        FakeTerminal terminal = new FakeTerminal();
        List<SubscriptionEvent<Quote>> events = new CopyOnWriteArrayList<>();
        try (BloombergSession session = terminal.connect()) {
            Subscription<Quote> subscription = session.subscribe(List.of(SECURITY), Quote.class,
                    SubscriptionOptions.defaults(), e -> {
                        sleep(100);
                        events.add(e);
                    });
            CorrelationID id = terminal.correlationIdOf(SECURITY);
            pushPrice(terminal, id, 1.0);
            pushPrice(terminal, id, 2.0);
            subscription.close();

            assertInstanceOf(SubscriptionEvent.Terminated.class, events.get(events.size() - 1), events.toString());
        }
    }

    /**
     * A wait for delivery, which a double makes after every message it hands over, gives up on a consumer that does not
     * return rather than hang the test that drives it.
     */
    @Test
    public void awaitingDeliveryGivesUpOnAConsumerThatDoesNotReturn() {
        FakeTerminal terminal = new FakeTerminal();
        Held<Quote> consumer = new Held<>(1);
        try (BloombergSession session = terminal.connect()) {
            SubscriptionImpl<Quote> subscription = (SubscriptionImpl<Quote>) session.subscribe(List.of(SECURITY),
                    Quote.class, SubscriptionOptions.defaults(), consumer);
            pushPrice(terminal, terminal.correlationIdOf(SECURITY), 1.0);
            consumer.awaitHolding();

            IllegalStateException e = assertThrows(IllegalStateException.class,
                    () -> subscription.awaitDelivery(Duration.ofMillis(200)));
            assertTrue(e.getMessage().contains("200"), e.getMessage());
            consumer.release.countDown();
        }
    }

    /**
     * Closing a session gives all its subscriptions' consumers one second together to be told, not one second each.
     */
    @Test
    public void closingTheSessionWaitsOnceForAllItsBlockedConsumers() {
        FakeTerminal terminal = new FakeTerminal();
        List<Held<Quote>> consumers = List.of(new Held<>(1), new Held<>(1), new Held<>(1));
        BloombergSession session = terminal.connect();
        for (Held<Quote> consumer : consumers) {
            session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults(), consumer);
        }
        pushPrice(terminal, terminal.correlationIdOf(SECURITY), 1.0);
        consumers.forEach(Held::awaitHolding);

        long start = System.nanoTime();
        session.close();
        long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        consumers.forEach(c -> c.release.countDown());

        assertTrue(millis < 1_800, "close() took " + millis + " ms");
        assertFalse(millis < 900, "close() gave the consumers " + millis + " ms only");
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
