package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.BloombergException;
import com.assylias.jbloomberg.api.BloombergSession;
import com.assylias.jbloomberg.api.Connection;
import com.assylias.jbloomberg.api.Field;
import com.assylias.jbloomberg.api.FieldData;
import com.assylias.jbloomberg.api.Status;
import com.assylias.jbloomberg.api.Subscription;
import com.assylias.jbloomberg.api.SubscriptionEvent;
import com.assylias.jbloomberg.api.SubscriptionOptions;
import com.bloomberglp.blpapi.CorrelationID;
import com.bloomberglp.blpapi.NotFoundException;
import com.bloomberglp.blpapi.SubscriptionList;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Consumers sharing one Bloomberg subscription: what a consumer that joins is given, and what two threads, or a
 * thread and Bloomberg, leave behind when they change a subscription at the same time.
 * <p>
 * The races are forced, never left to timing: a blpapi call is held at a gate the test opens, or a sink of the test's
 * own starts the competing call from inside the window and waits until that call is parked on the lock that orders it.
 */
@Tag("unit")
@Timeout(value = 60, unit = TimeUnit.SECONDS)
public class SharedSubscriptionTest {

    private static final String ESA = "ESA Index";
    private static final String SIE = "SIE GY Equity";
    private static final Field<Double> LAST_PRICE = Field.of("LAST_PRICE", Double.class);
    private static final Field<Double> BID = Field.of("BID", Double.class);
    private static final AtomicInteger NUMBER = new AtomicInteger(9000);

    /**
     * The fields of the recorded ESA and SIE subscriptions.
     */
    record Quote(@Nullable Double lastPrice, @Nullable Double ask, @Nullable Integer askSize) {}

    /**
     * A subset of {@link Quote} whose one field is the ask.
     */
    record AskOnly(@Nullable Double ask) {}

    /**
     * The fields of the recorded refusal of {@code NOT_A_FIELD}.
     */
    record NeedsAnUnknownField(@Nullable Double lastPrice, @Nullable Double notAField) {}

    // ---- helpers ----------------------------------------------------------------------------------------------------

    /**
     * A session's subscriptions over the double, with a hook a test can run inside the next blpapi call of a name.
     */
    private static final class Hooked {
        final FakeTerminal terminal = new FakeTerminal();
        final Map<String, Consumer<SubscriptionList>> before = new ConcurrentHashMap<>();
        final Subscriptions subscriptions = new Subscriptions(new RecordedSession(hooked(terminal, before)));

        SubscriptionImpl<FieldData> fieldData(Consumer<SubscriptionEvent<FieldData>> consumer, Field<?>... fields) {
            return fieldData(SubscriptionOptions.defaults(), consumer, fields);
        }

        SubscriptionImpl<FieldData> fieldData(SubscriptionOptions options, Consumer<SubscriptionEvent<FieldData>> consumer,
                                              Field<?>... fields) {
            return new SubscriptionImpl<>(Snapshots.forFieldData(List.of(fields)), options, consumer, subscriptions,
                    null, NUMBER.incrementAndGet(), closed -> {});
        }

        CorrelationID idOf(String security) {
            return terminal.correlationIdOf(security);
        }

        CorrelationID lastIdOf(String security) {
            CorrelationID last = null;
            for (com.bloomberglp.blpapi.Subscription s : terminal.subscribed()) {
                if (s.subscriptionString().startsWith(security + "?")) last = s.correlationID();
            }
            return java.util.Objects.requireNonNull(last, security + " was never subscribed");
        }
    }

    /**
     * The calls of a terminal, each preceded by the hook registered for its name, once.
     */
    private static RecordedSession.Terminal hooked(RecordedSession.Terminal terminal,
                                                   Map<String, Consumer<SubscriptionList>> before) {
        return (RecordedSession.Terminal) Proxy.newProxyInstance(RecordedSession.Terminal.class.getClassLoader(),
                new Class<?>[] {RecordedSession.Terminal.class}, (proxy, method, args) -> {
                    Consumer<SubscriptionList> hook = before.remove(method.getName());
                    if (hook != null) hook.accept((SubscriptionList) args[0]);
                    try {
                        return method.invoke(terminal, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    /**
     * A hook that holds the call until the test opens the gate.
     */
    private static Consumer<SubscriptionList> gate(CountDownLatch entered, CountDownLatch open) {
        return gate(entered, open, 10);
    }

    private static Consumer<SubscriptionList> gate(CountDownLatch entered, CountDownLatch open, long seconds) {
        return list -> {
            entered.countDown();
            awaitQuietly(open, seconds);
        };
    }

    private static void awaitQuietly(CountDownLatch latch) {
        awaitQuietly(latch, 10);
    }

    private static void awaitQuietly(CountDownLatch latch, long seconds) {
        try {
            if (!latch.await(seconds, TimeUnit.SECONDS)) throw new AssertionError("the gate was never opened");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void await(CountDownLatch latch, String what) throws InterruptedException {
        await(latch, what, 10);
    }

    private static void await(CountDownLatch latch, String what, long seconds) throws InterruptedException {
        assertTrue(latch.await(seconds, TimeUnit.SECONDS), "timed out waiting for " + what);
    }

    private static void awaitUntil(BooleanSupplier condition, String what) {
        awaitUntil(condition, what, 10);
    }

    private static void awaitUntil(BooleanSupplier condition, String what, long seconds) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) throw new AssertionError("Timed out waiting until " + what);
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Interrupted waiting until " + what, e);
            }
        }
    }

    /**
     * Waits until the thread is parked: waiting for a lock another thread holds, or done.
     */
    private static void awaitParked(Thread thread, String what) {
        awaitUntil(() -> thread.getState() == Thread.State.WAITING || !thread.isAlive(), what);
    }

    private static Thread start(String name, Runnable task) {
        return Thread.ofPlatform().name(name).daemon().start(task);
    }

    private static void join(Thread thread) throws InterruptedException {
        join(thread, 10);
    }

    private static void join(Thread thread, long seconds) throws InterruptedException {
        thread.join(seconds * 1000);
        assertFalse(thread.isAlive(), thread.getName() + " is still running");
    }

    private static SubscriptionMessage update(String field, double value) {
        return SubscriptionMessage.of(Map.of(field, value), Instant.now());
    }

    private static SubscriptionMessage badSecurity() {
        return SubscriptionMessage.error("SubscriptionFailure",
                new ErrorInfo("BAD_SEC", null, 2, "Unknown/Invalid Security"), Instant.now());
    }

    /**
     * The events of that security other than its status changes, which {@link SubscriptionStatusTest} is about.
     */
    private static <T> List<SubscriptionEvent<T>> of(List<SubscriptionEvent<T>> events, String security) {
        return events.stream().filter(e -> e.security().equals(security))
                .filter(e -> !(e instanceof SubscriptionEvent.StatusChanged<T>)).toList();
    }

    private static Set<CorrelationID> stillSubscribed(FakeTerminal terminal) {
        Set<CorrelationID> live = new HashSet<>();
        terminal.subscribed().forEach(s -> live.add(s.correlationID()));
        terminal.unsubscribed().forEach(live::remove);
        return live;
    }

    /**
     * A sink that keeps what it is given.
     */
    private static class Kept implements Subscriptions.Sink {
        final List<SubscriptionMessage> messages = new CopyOnWriteArrayList<>();

        @Override
        public boolean onMessage(String security, SubscriptionMessage message) {
            messages.add(message);
            return true;
        }
    }

    // ---- a consumer joining ----------------------------------------------------------------------------------------

    /**
     * A consumer that joins a subscription whose fields already cover its own causes no Bloomberg call, so Bloomberg
     * paints it no summary; it is given the values the subscription holds instead, and so holds the same snapshot as
     * the first consumer, the ask the summary carried included.
     */
    @Test
    public void aConsumerJoiningASubscriptionStartsFromTheValuesItHolds() throws Exception {
        FakeTerminal terminal = new FakeTerminal();
        try (BloombergSession session = terminal.connect()) {
            Subscription<Quote> first = session.subscribe(List.of(ESA), Quote.class, SubscriptionOptions.defaults(), e -> {});
            CorrelationID id = terminal.correlationIdOf(ESA);
            terminal.pushRecorded(id, 1); // the summary, its last message carrying LAST_PRICE, ASK and ASK_SIZE
            ((DefaultSession) session).awaitDelivery();
            assertNotNull(java.util.Objects.requireNonNull(first.latest(ESA)).ask(), "the recorded summary carries an ask");

            Subscription<Quote> joiner = session.subscribe(List.of(ESA), Quote.class, SubscriptionOptions.defaults(), e -> {});
            assertEquals(1, terminal.subscribed().size(), "the joiner caused no subscribe");
            assertEquals(0, terminal.resubscribed().size(), "the joiner caused no resubscribe");

            terminal.pushRecorded(id, 3); // a trade carrying LAST_PRICE only
            ((DefaultSession) session).awaitDelivery();
            assertEquals(first.latest(ESA), joiner.latest(ESA));
        }
    }

    /**
     * The same for a field only the summary carried: the joiner is live at once with the first consumer's value of
     * it, rather than reading null until a tick that may never come.
     */
    @Test
    public void aConsumerJoiningIsLiveAtOnceOnAFieldOnlyTheSummaryCarried() throws Exception {
        FakeTerminal terminal = new FakeTerminal();
        List<SubscriptionEvent<AskOnly>> events = new CopyOnWriteArrayList<>();
        try (BloombergSession session = terminal.connect()) {
            Subscription<Quote> first = session.subscribe(List.of(ESA), Quote.class, SubscriptionOptions.defaults(), e -> {});
            terminal.pushRecorded(terminal.correlationIdOf(ESA), 1);
            ((DefaultSession) session).awaitDelivery();

            Subscription<AskOnly> joiner = session.subscribe(List.of(ESA), AskOnly.class, SubscriptionOptions.defaults(), events::add);
            ((DefaultSession) session).awaitDelivery();

            assertEquals(0, terminal.resubscribed().size());
            assertInstanceOf(Status.Live.class, joiner.status(ESA));
            assertNotNull(java.util.Objects.requireNonNull(first.latest(ESA)).ask());
            assertEquals(java.util.Objects.requireNonNull(first.latest(ESA)).ask(),
                    java.util.Objects.requireNonNull(joiner.latest(ESA)).ask());
            assertEquals(List.of(SubscriptionEvent.StatusChanged.class, SubscriptionEvent.Update.class),
                    events.stream().map(Object::getClass).toList());
        }
    }

    /**
     * Bloomberg says which fields it refused once, when the subscription starts. A consumer that joins later is told
     * too, so it lists the same refusal as the first consumer.
     */
    @Test
    public void aConsumerJoiningIsToldOfTheFieldsBloombergRefused() throws Exception {
        FakeTerminal terminal = new FakeTerminal();
        try (BloombergSession session = terminal.connect()) {
            Subscription<NeedsAnUnknownField> first = session.subscribe(List.of(ESA), NeedsAnUnknownField.class,
                    SubscriptionOptions.defaults(), e -> {});
            terminal.pushRecordedStatus(terminal.correlationIdOf(ESA), "SubscriptionStarted");
            assertFalse(first.rejectedFields().isEmpty(), "the recording refuses NOT_A_FIELD");

            Subscription<NeedsAnUnknownField> joiner = session.subscribe(List.of(ESA), NeedsAnUnknownField.class,
                    SubscriptionOptions.defaults(), e -> {});

            assertEquals(first.rejectedFields(), joiner.rejectedFields());
        }
    }

    /**
     * A message dispatched while a consumer is joining waits for the join, so it reaches the newcomer after what the
     * newcomer is replayed: its snapshot ends with the newer value, not the older one replayed over it.
     */
    @Test
    public void aTickArrivingDuringAJoinReachesTheNewcomerAfterItsReplay() throws Exception {
        Hooked bbg = new Hooked();
        bbg.subscriptions.subscribe(List.of(ESA), List.of("LAST_PRICE"), SubscriptionOptions.defaults(), null, new Kept());
        CorrelationID id = bbg.idOf(ESA);
        bbg.subscriptions.dispatch(id, update("LAST_PRICE", 1.0));

        Thread[] dispatcher = new Thread[1];
        Kept joiner = new Kept() {
            @Override
            public void joined(String security, CorrelationID correlationId) {
                dispatcher[0] = start("dispatcher", () -> bbg.subscriptions.dispatch(id, update("LAST_PRICE", 2.0)));
                awaitParked(dispatcher[0], "the dispatch waits for the join");
            }
        };
        bbg.subscriptions.subscribe(List.of(ESA), List.of("LAST_PRICE"), SubscriptionOptions.defaults(), null, joiner);
        join(dispatcher[0]);

        assertEquals(List.of(1.0, 2.0), joiner.messages.stream().map(m -> m.fields().get("LAST_PRICE")).toList());
    }

    /**
     * The same for the streams: a consumer joining while they are stopped is told so, and a restart dispatched during
     * the join reaches it after, leaving it served rather than disconnected.
     */
    @Test
    public void streamsRestartedDuringAJoinReachTheNewcomerAfterItIsToldTheyStopped() throws Exception {
        Hooked bbg = new Hooked();
        bbg.subscriptions.subscribe(List.of(ESA), List.of("LAST_PRICE"), SubscriptionOptions.defaults(), null, new Kept());
        CorrelationID id = bbg.idOf(ESA);
        bbg.subscriptions.dispatch(id, SubscriptionMessage.streams(SubscriptionMessage.Streams.DEACTIVATED, Instant.now()));

        Thread[] dispatcher = new Thread[1];
        Kept joiner = new Kept() {
            @Override
            public void joined(String security, CorrelationID correlationId) {
                dispatcher[0] = start("dispatcher", () -> bbg.subscriptions.dispatch(id,
                        SubscriptionMessage.streams(SubscriptionMessage.Streams.ACTIVATED, Instant.now())));
                awaitParked(dispatcher[0], "the dispatch waits for the join");
            }
        };
        bbg.subscriptions.subscribe(List.of(ESA), List.of("LAST_PRICE"), SubscriptionOptions.defaults(), null, joiner);
        join(dispatcher[0]);

        assertEquals(List.of(SubscriptionMessage.Streams.DEACTIVATED, SubscriptionMessage.Streams.ACTIVATED),
                joiner.messages.stream().map(SubscriptionMessage::streams).toList());
    }

    /**
     * A resubscription swaps the subscription's streams: the first stop and start after it are not an outage and are
     * not passed on, whatever reason Bloomberg gives; a stop after that is.
     */
    @Test
    public void theStreamsAResubscriptionSwapsAreNotPassedOn() {
        Hooked bbg = new Hooked();
        Kept first = new Kept();
        bbg.subscriptions.subscribe(List.of(ESA), List.of("LAST_PRICE"), SubscriptionOptions.defaults(), null, first);
        bbg.subscriptions.subscribe(List.of(ESA), List.of("LAST_PRICE", "BID"), SubscriptionOptions.defaults(), null,
                new Kept());
        CorrelationID id = bbg.idOf(ESA);
        assertEquals(1, bbg.terminal.resubscribed().size());

        bbg.subscriptions.dispatch(id, SubscriptionMessage.started(List.of(), Instant.now()));
        first.messages.clear();
        bbg.subscriptions.dispatch(id, SubscriptionMessage.streams(SubscriptionMessage.Streams.DEACTIVATED, Instant.now()));
        bbg.subscriptions.dispatch(id, SubscriptionMessage.streams(SubscriptionMessage.Streams.ACTIVATED, Instant.now()));
        assertEquals(List.of(), first.messages);

        bbg.subscriptions.dispatch(id, SubscriptionMessage.streams(SubscriptionMessage.Streams.DEACTIVATED, Instant.now()));
        assertEquals(List.of(SubscriptionMessage.Streams.DEACTIVATED),
                first.messages.stream().map(SubscriptionMessage::streams).toList());
    }

    /**
     * Bloomberg announces a resubscription with a start before it swaps the streams. An outage that stops them before
     * that start is an outage, and is passed on.
     */
    @Test
    public void anOutageBeforeAResubscriptionHasStartedIsPassedOn() {
        Hooked bbg = new Hooked();
        Kept first = new Kept();
        bbg.subscriptions.subscribe(List.of(ESA), List.of("LAST_PRICE"), SubscriptionOptions.defaults(), null, first);
        bbg.subscriptions.subscribe(List.of(ESA), List.of("LAST_PRICE", "BID"), SubscriptionOptions.defaults(), null,
                new Kept());
        CorrelationID id = bbg.idOf(ESA);

        bbg.subscriptions.dispatch(id, SubscriptionMessage.streams(SubscriptionMessage.Streams.DEACTIVATED, Instant.now()));

        assertEquals(List.of(SubscriptionMessage.Streams.DEACTIVATED),
                first.messages.stream().map(SubscriptionMessage::streams).toList());
    }

    /**
     * A resubscription asked for while the connection is down is neither started nor swapped by Bloomberg once it is
     * back (seen on a terminal logged out and back in): it leaves nothing pending that would hide the next outage.
     */
    @Test
    public void aResubscriptionBloombergNeverStartedDoesNotHideTheNextOutage() {
        Hooked bbg = new Hooked();
        Kept first = new Kept();
        bbg.subscriptions.subscribe(List.of(ESA), List.of("LAST_PRICE"), SubscriptionOptions.defaults(), null, first);
        CorrelationID id = bbg.idOf(ESA);
        bbg.subscriptions.dispatch(id, SubscriptionMessage.streams(SubscriptionMessage.Streams.DEACTIVATED, Instant.now()));
        bbg.subscriptions.subscribe(List.of(ESA), List.of("LAST_PRICE", "BID"), SubscriptionOptions.defaults(), null,
                new Kept());
        bbg.subscriptions.dispatch(id, SubscriptionMessage.streams(SubscriptionMessage.Streams.ACTIVATED, Instant.now()));

        bbg.subscriptions.dispatch(id, SubscriptionMessage.streams(SubscriptionMessage.Streams.DEACTIVATED, Instant.now()));

        assertEquals(List.of(SubscriptionMessage.Streams.DEACTIVATED, SubscriptionMessage.Streams.ACTIVATED,
                        SubscriptionMessage.Streams.DEACTIVATED),
                first.messages.stream().map(SubscriptionMessage::streams).toList());
    }

    /**
     * A consumer that enlarges a subscription before Bloomberg has started it: Bloomberg starts the subscription and
     * activates its streams, then starts the resubscription and swaps the streams, as a terminal does. The activation
     * is passed on, the swap is not, and a stop after it is.
     */
    @Test
    public void aResubscriptionAskedBeforeTheStartSwapsUnseenAndTheNextStopIsSeen() {
        Hooked bbg = new Hooked();
        Kept first = new Kept();
        bbg.subscriptions.subscribe(List.of(ESA), List.of("LAST_PRICE"), SubscriptionOptions.defaults(), null, first);
        bbg.subscriptions.subscribe(List.of(ESA), List.of("LAST_PRICE", "BID"), SubscriptionOptions.defaults(), null,
                new Kept());
        CorrelationID id = bbg.idOf(ESA);

        bbg.subscriptions.dispatch(id, SubscriptionMessage.started(List.of(), Instant.now()));
        bbg.subscriptions.dispatch(id, SubscriptionMessage.streams(SubscriptionMessage.Streams.ACTIVATED, Instant.now()));
        bbg.subscriptions.dispatch(id, SubscriptionMessage.started(List.of(), Instant.now()));
        bbg.subscriptions.dispatch(id, SubscriptionMessage.streams(SubscriptionMessage.Streams.DEACTIVATED, Instant.now()));
        bbg.subscriptions.dispatch(id, SubscriptionMessage.streams(SubscriptionMessage.Streams.ACTIVATED, Instant.now()));
        bbg.subscriptions.dispatch(id, SubscriptionMessage.streams(SubscriptionMessage.Streams.DEACTIVATED, Instant.now()));

        assertEquals(List.of(SubscriptionMessage.Streams.ACTIVATED, SubscriptionMessage.Streams.DEACTIVATED),
                first.messages.stream().map(SubscriptionMessage::streams).filter(java.util.Objects::nonNull).toList());
    }

    /**
     * Two resubscriptions in a row are started and swapped one after the other, as a terminal does: neither swap is
     * passed on, and a stop after them is.
     */
    @Test
    public void twoResubscriptionsInARowSwapUnseenAndTheNextStopIsSeen() {
        Hooked bbg = new Hooked();
        Kept first = new Kept();
        bbg.subscriptions.subscribe(List.of(ESA), List.of("LAST_PRICE"), SubscriptionOptions.defaults(), null, first);
        CorrelationID id = bbg.idOf(ESA);
        bbg.subscriptions.dispatch(id, SubscriptionMessage.started(List.of(), Instant.now()));
        bbg.subscriptions.subscribe(List.of(ESA), List.of("LAST_PRICE", "BID"), SubscriptionOptions.defaults(), null,
                new Kept());
        bbg.subscriptions.subscribe(List.of(ESA), List.of("LAST_PRICE", "ASK"), SubscriptionOptions.defaults(), null,
                new Kept());
        assertEquals(2, bbg.terminal.resubscribed().size());

        for (int i = 0; i < 2; i++) {
            bbg.subscriptions.dispatch(id, SubscriptionMessage.started(List.of(), Instant.now()));
            bbg.subscriptions.dispatch(id, SubscriptionMessage.streams(SubscriptionMessage.Streams.DEACTIVATED, Instant.now()));
            bbg.subscriptions.dispatch(id, SubscriptionMessage.streams(SubscriptionMessage.Streams.ACTIVATED, Instant.now()));
        }
        bbg.subscriptions.dispatch(id, SubscriptionMessage.streams(SubscriptionMessage.Streams.DEACTIVATED, Instant.now()));

        assertEquals(List.of(SubscriptionMessage.Streams.DEACTIVATED),
                first.messages.stream().map(SubscriptionMessage::streams).filter(java.util.Objects::nonNull).toList());
    }

    /**
     * The connection going down between the stop and the start of a resubscription's swap ends the swap: the start
     * Bloomberg sends once the connection is back ends the outage, and a consumer joining afterwards starts live.
     */
    @Test
    public void anOutageDuringASwapEndsWhenTheStreamsStartAgain() throws Exception {
        Hooked bbg = new Hooked();
        Kept first = new Kept();
        bbg.subscriptions.subscribe(List.of(ESA), List.of("LAST_PRICE"), SubscriptionOptions.defaults(), null, first);
        CorrelationID id = bbg.idOf(ESA);
        bbg.subscriptions.dispatch(id, update("LAST_PRICE", 1.0));
        bbg.subscriptions.subscribe(List.of(ESA), List.of("LAST_PRICE", "BID"), SubscriptionOptions.defaults(), null,
                new Kept());
        bbg.subscriptions.dispatch(id, SubscriptionMessage.started(List.of(), Instant.now()));
        bbg.subscriptions.dispatch(id, SubscriptionMessage.streams(SubscriptionMessage.Streams.DEACTIVATED, Instant.now()));

        bbg.subscriptions.connectionDown(Instant.now());
        bbg.subscriptions.dispatch(id, SubscriptionMessage.streams(SubscriptionMessage.Streams.DEACTIVATED, Instant.now()));
        bbg.subscriptions.connectionUp();
        bbg.subscriptions.dispatch(id, SubscriptionMessage.streams(SubscriptionMessage.Streams.ACTIVATED, Instant.now()));
        bbg.subscriptions.dispatch(id, update("LAST_PRICE", 2.0));

        List<SubscriptionMessage.Streams> streams = first.messages.stream().map(SubscriptionMessage::streams)
                .filter(java.util.Objects::nonNull).toList();
        assertEquals(SubscriptionMessage.Streams.ACTIVATED, streams.get(streams.size() - 1), streams.toString());
        SubscriptionImpl<FieldData> joiner = bbg.fieldData(e -> {}, LAST_PRICE);
        joiner.start(List.of(ESA));
        joiner.awaitDelivery();
        assertInstanceOf(Status.Live.class, joiner.status(ESA));
    }

    /**
     * A consumer that joins a subscription and enlarges it with fields of which the subscription holds no value has
     * nothing to start from: it stays pending until the summary Bloomberg paints again for the resubscription, rather
     * than going live on an empty snapshot stamped before it subscribed.
     */
    @Test
    public void aConsumerEnlargingASubscriptionWithFieldsItHoldsNoValueOfWaitsForTheSummary() {
        Hooked bbg = new Hooked();
        bbg.subscriptions.subscribe(List.of(ESA), List.of("LAST_PRICE"), SubscriptionOptions.defaults(), null, new Kept());
        CorrelationID id = bbg.idOf(ESA);
        bbg.subscriptions.dispatch(id, update("LAST_PRICE", 1.0));
        List<SubscriptionEvent<FieldData>> events = new CopyOnWriteArrayList<>();
        SubscriptionImpl<FieldData> joiner = bbg.fieldData(events::add, BID);

        joiner.start(List.of(ESA));
        joiner.awaitDelivery();

        assertEquals(1, bbg.terminal.resubscribed().size());
        assertEquals(List.of(), events);
        assertInstanceOf(Status.Pending.class, joiner.status(ESA));
        assertNull(joiner.latest(ESA));

        bbg.subscriptions.dispatch(id, SubscriptionMessage.of(Map.of("LAST_PRICE", 1.0, "BID", 0.5), Instant.now()));
        joiner.awaitDelivery();
        assertEquals(0.5, java.util.Objects.requireNonNull(joiner.latest(ESA)).get(BID));
        assertEquals(List.of(SubscriptionEvent.StatusChanged.class, SubscriptionEvent.Update.class), kinds(events));
    }

    /**
     * A consumer that joins without enlarging the subscription gets no new summary, so the values held stand in for
     * it even when none is of a field the consumer declares: it is live at once, its fields reading null, as it would
     * be alone on a summary that lacked them.
     */
    @Test
    public void aConsumerJoiningWithoutEnlargingIsLiveAtOnceEvenOnValuesItDoesNotRead() {
        Hooked bbg = new Hooked();
        bbg.subscriptions.subscribe(List.of(ESA), List.of("LAST_PRICE", "BID"), SubscriptionOptions.defaults(), null,
                new Kept());
        bbg.subscriptions.dispatch(bbg.idOf(ESA), update("LAST_PRICE", 1.0));
        SubscriptionImpl<FieldData> joiner = bbg.fieldData(e -> {}, BID);

        joiner.start(List.of(ESA));
        joiner.awaitDelivery();

        assertEquals(0, bbg.terminal.resubscribed().size());
        assertInstanceOf(Status.Live.class, joiner.status(ESA));
        assertNull(java.util.Objects.requireNonNull(joiner.latest(ESA)).get(BID));
    }

    // ---- adding and removing ---------------------------------------------------------------------------------------

    /**
     * A remove whose list holds null is refused before anything is removed: every security stays subscribed.
     */
    @Test
    public void aRemoveOfAListHoldingNullRemovesNothing() {
        Hooked bbg = new Hooked();
        SubscriptionImpl<FieldData> sub = bbg.fieldData(e -> {}, LAST_PRICE);
        sub.start(List.of(ESA, SIE));

        assertThrows(NullPointerException.class, () -> sub.remove(java.util.Arrays.asList(ESA, null)));

        assertEquals(Set.of(ESA, SIE), sub.securities());
        assertEquals(List.of(), bbg.terminal.unsubscribed());
    }

    /**
     * A security removed and added back while a message of its Bloomberg subscription is being handed out gets that
     * message once, in the values it is given on joining, and not also from the hand-out that began before it was
     * added.
     */
    @Test
    public void aSecurityAddedBackDuringAHandOutGetsTheMessageOnce() throws Exception {
        Hooked bbg = new Hooked();
        List<SubscriptionEvent<FieldData>> events = new CopyOnWriteArrayList<>();
        SubscriptionImpl<FieldData> sub = bbg.fieldData(events::add, LAST_PRICE);
        Thread[] churn = new Thread[1];
        java.util.concurrent.atomic.AtomicBoolean armed = new java.util.concurrent.atomic.AtomicBoolean();
        Kept first = new Kept() {
            @Override
            public boolean onMessage(String security, SubscriptionMessage message) {
                if (armed.compareAndSet(true, false)) {
                    churn[0] = start("churn", () -> {
                        sub.remove(ESA);
                        sub.add(ESA);
                    });
                    awaitParked(churn[0], "the remove or the add waits for the hand-out");
                }
                return super.onMessage(security, message);
            }
        };
        bbg.subscriptions.subscribe(List.of(ESA), List.of("LAST_PRICE"), SubscriptionOptions.defaults(), null, first);
        sub.start(List.of(ESA));
        CorrelationID id = bbg.idOf(ESA);

        armed.set(true);
        bbg.subscriptions.dispatch(id, update("LAST_PRICE", 1.0));
        join(churn[0]);
        sub.awaitDelivery();

        assertEquals(List.of(SubscriptionEvent.Terminated.class, SubscriptionEvent.StatusChanged.class,
                SubscriptionEvent.Update.class), kinds(events));
        assertEquals(List.of(1.0), lastPrices(events));
    }

    /**
     * A security added to a live subscription is subscribed in Bloomberg and fed, beside the one already there.
     */
    @Test
    public void aSecurityAddedToALiveSubscriptionIsSubscribedAndFed() throws Exception {
        FakeTerminal terminal = new FakeTerminal();
        try (BloombergSession session = terminal.connect()) {
            Subscription<Quote> sub = session.subscribe(List.of(ESA), Quote.class, SubscriptionOptions.defaults(), e -> {});
            sub.add(SIE);
            terminal.pushRecorded(terminal.correlationIdOf(SIE), 0);
            ((DefaultSession) session).awaitDelivery();

            assertEquals(2, terminal.subscribed().size());
            assertEquals(Set.of(ESA, SIE), sub.securities());
            assertNotNull(sub.latest(SIE));
        }
    }

    /**
     * One thread removes a security while another adds it back: the add waits for the remove, so the security ends up
     * listed with a Bloomberg subscription of its own, not joined to the one being unsubscribed.
     */
    @Test
    public void aSecurityRemovedAndAddedBackOnTwoThreadsIsSubscribed() throws Exception {
        Hooked bbg = new Hooked();
        List<SubscriptionEvent<FieldData>> events = new CopyOnWriteArrayList<>();
        SubscriptionImpl<FieldData> sub = bbg.fieldData(events::add, LAST_PRICE);
        sub.start(List.of(ESA));
        CorrelationID first = bbg.idOf(ESA);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch open = new CountDownLatch(1);
        bbg.before.put("unsubscribe", gate(entered, open));

        Thread remover = start("remover", () -> sub.remove(ESA));
        await(entered, "the remove to reach blpapi's unsubscribe");
        Thread adder = start("adder", () -> sub.add(ESA));
        awaitParked(adder, "the add waits for the remove");
        open.countDown();
        join(remover);
        join(adder);

        CorrelationID second = bbg.lastIdOf(ESA);
        assertTrue(bbg.terminal.unsubscribed().contains(first));
        assertFalse(second.equals(first), "a subscription of its own");
        assertEquals(Set.of(ESA), sub.securities());
        bbg.subscriptions.dispatch(second, update("LAST_PRICE", 1.0));
        sub.awaitDelivery();
        List<SubscriptionEvent<FieldData>> ofEsa = of(events, ESA);
        assertEquals(2, ofEsa.size(), ofEsa.toString());
        assertInstanceOf(SubscriptionEvent.Terminated.class, ofEsa.get(0));
        assertInstanceOf(SubscriptionEvent.Update.class, ofEsa.get(1));
    }

    /**
     * One thread adds a security while another removes it: the remove waits for the add, so the security is not left
     * subscribed in Bloomberg with nowhere for its messages to go.
     */
    @Test
    public void aSecurityAddedAndRemovedOnTwoThreadsIsUnsubscribed() throws Exception {
        Hooked bbg = new Hooked();
        SubscriptionImpl<FieldData> sub = bbg.fieldData(e -> {}, LAST_PRICE);
        sub.start(List.of(ESA));
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch open = new CountDownLatch(1);
        bbg.before.put("subscribe", gate(entered, open));

        Thread adder = start("adder", () -> sub.add(SIE));
        await(entered, "the add to reach blpapi's subscribe");
        Thread remover = start("remover", () -> sub.remove(SIE));
        awaitParked(remover, "the remove waits for the add");
        open.countDown();
        join(adder);
        join(remover);

        assertEquals(Set.of(ESA), sub.securities());
        assertTrue(bbg.terminal.unsubscribed().contains(bbg.idOf(SIE)));
    }

    /**
     * Two threads add the same security and the summary arrives while the first is in Bloomberg: the second add waits
     * and finds it added, so the summary is kept rather than thrown away with a second slot.
     */
    @Test
    public void twoAddsOfOneSecurityKeepItsSummary() throws Exception {
        Hooked bbg = new Hooked();
        List<SubscriptionEvent<FieldData>> events = new CopyOnWriteArrayList<>();
        SubscriptionImpl<FieldData> sub = bbg.fieldData(events::add, LAST_PRICE, BID);
        sub.start(List.of(SIE));
        Thread[] second = new Thread[1];
        bbg.before.put("subscribe", list -> {
            bbg.subscriptions.dispatch(list.get(0).correlationID(),
                    SubscriptionMessage.of(Map.of("LAST_PRICE", 10.0, "BID", 9.5), Instant.now()));
            second[0] = start("second add", () -> sub.add(ESA));
            awaitParked(second[0], "the second add waits for the first");
        });
        sub.add(ESA);
        join(second[0]);
        sub.awaitDelivery();

        assertEquals(2, bbg.terminal.subscribed().size());
        assertNotNull(sub.latest(ESA));
        assertEquals(1, of(events, ESA).size());
    }

    /**
     * A failure Bloomberg sends while the add that started the subscription is still in blpapi's call fails the
     * security: it is not listed, and adding it again subscribes it again.
     */
    @Test
    public void aFailureArrivingDuringTheAddFailsTheSecurity() throws Exception {
        Hooked bbg = new Hooked();
        List<SubscriptionEvent<FieldData>> events = new CopyOnWriteArrayList<>();
        SubscriptionImpl<FieldData> sub = bbg.fieldData(events::add, LAST_PRICE);
        sub.start(List.of(ESA));
        bbg.before.put("subscribe", list -> bbg.subscriptions.dispatch(list.get(0).correlationID(), badSecurity()));
        sub.add(SIE);
        sub.awaitDelivery();

        assertEquals(Set.of(ESA), sub.securities());
        assertInstanceOf(Status.Failed.class, sub.status(SIE));
        assertInstanceOf(SubscriptionEvent.Failed.class, of(events, SIE).get(0));
        sub.add(SIE);
        assertEquals(3, bbg.terminal.subscribed().size(), "added again, subscribed again");
        assertEquals(Set.of(ESA, SIE), sub.securities());
    }

    /**
     * An add Bloomberg refuses leaves the security as it was: here failed, rather than waiting for data that will
     * never come.
     */
    @Test
    public void anAddBloombergRefusesLeavesTheSecurityAsItWas() throws Exception {
        Hooked bbg = new Hooked();
        SubscriptionImpl<FieldData> sub = bbg.fieldData(e -> {}, LAST_PRICE);
        sub.start(List.of(ESA, SIE));
        bbg.subscriptions.dispatch(bbg.idOf(SIE), badSecurity());
        assertInstanceOf(Status.Failed.class, sub.status(SIE));

        bbg.terminal.throwsOnce(FakeTerminal.Call.SUBSCRIBE, new IOException("connection lost"));
        assertThrows(BloombergException.class, () -> sub.add(SIE));

        assertInstanceOf(Status.Failed.class, sub.status(SIE));
        assertEquals(Set.of(ESA), sub.securities());
    }

    // ---- Bloomberg ending a shared subscription --------------------------------------------------------------------

    /**
     * A sink that holds the dispatcher, between two consumers, when Bloomberg ends the subscription, then leaves it as
     * a failed consumer does.
     */
    private static final class Pause implements Subscriptions.Sink {
        final Subscriptions subscriptions;
        final CountDownLatch reached = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        volatile @Nullable CorrelationID id;

        Pause(Subscriptions subscriptions) {
            this.subscriptions = subscriptions;
        }

        @Override
        public boolean onMessage(String security, SubscriptionMessage message) {
            if (!message.isError()) return true;
            reached.countDown();
            awaitQuietly(release);
            subscriptions.unsubscribe(this, List.of(java.util.Objects.requireNonNull(id)));
            return true;
        }
    }

    /**
     * Consumers a and b share ESA; Bloomberg fails it; while the dispatcher is handing the failure out, consumer c
     * subscribes ESA with fields already asked for. c gets a subscription of its own rather than joining the one
     * Bloomberg has ended.
     */
    @Test
    public void aConsumerSubscribingWhileAFailureIsHandedOutGetsASubscriptionOfItsOwn() throws Exception {
        Hooked bbg = new Hooked();
        SubscriptionImpl<FieldData> a = bbg.fieldData(e -> {}, LAST_PRICE);
        a.start(List.of(ESA));
        Pause pause = new Pause(bbg.subscriptions);
        pause.id = bbg.subscriptions.subscribe(List.of(ESA), List.of("LAST_PRICE"), SubscriptionOptions.defaults(), null, pause).get(ESA);
        SubscriptionImpl<FieldData> b = bbg.fieldData(e -> {}, LAST_PRICE);
        b.start(List.of(ESA));
        CorrelationID esa = bbg.idOf(ESA);

        Thread dispatcher = start("dispatcher", () -> bbg.subscriptions.dispatch(esa, badSecurity()));
        await(pause.reached, "the dispatcher to be between a and b");
        SubscriptionImpl<FieldData> c = bbg.fieldData(e -> {}, LAST_PRICE);
        c.start(List.of(ESA));
        pause.release.countDown();
        join(dispatcher);
        c.awaitDelivery();

        assertInstanceOf(Status.Failed.class, b.status(ESA));
        assertEquals(2, bbg.terminal.subscribed().size());
        assertEquals(Set.of(ESA), c.securities());
        CorrelationID own = bbg.lastIdOf(ESA);
        bbg.subscriptions.dispatch(own, update("LAST_PRICE", 1.0));
        c.awaitDelivery();
        assertInstanceOf(Status.Live.class, c.status(ESA));
    }

    /**
     * The same window, the consumer told of the failure retrying from its callback before the dispatcher has reached
     * the next consumer: the retry gets a subscription of its own.
     */
    @Test
    public void aRetryFromTheFailedCallbackGetsASubscriptionOfItsOwn() throws Exception {
        Hooked bbg = new Hooked();
        AtomicReference<@Nullable SubscriptionImpl<FieldData>> self = new AtomicReference<>();
        CountDownLatch retried = new CountDownLatch(1);
        SubscriptionImpl<FieldData> a = bbg.fieldData(e -> {
            if (e instanceof SubscriptionEvent.Failed<FieldData> && retried.getCount() > 0) {
                java.util.Objects.requireNonNull(self.get()).add(ESA);
                retried.countDown();
            }
        }, LAST_PRICE);
        self.set(a);
        a.start(List.of(ESA));
        Pause pause = new Pause(bbg.subscriptions);
        pause.id = bbg.subscriptions.subscribe(List.of(ESA), List.of("LAST_PRICE"), SubscriptionOptions.defaults(), null, pause).get(ESA);
        CorrelationID esa = bbg.idOf(ESA);

        Thread dispatcher = start("dispatcher", () -> bbg.subscriptions.dispatch(esa, badSecurity()));
        await(pause.reached, "the dispatcher to be held");
        await(retried, "a's consumer to retry");
        pause.release.countDown();
        join(dispatcher);

        assertEquals(2, bbg.terminal.subscribed().size());
        assertEquals(Set.of(ESA), a.securities());
        assertFalse(bbg.lastIdOf(ESA).equals(esa));
    }

    // ---- Bloomberg refusing a call ---------------------------------------------------------------------------------

    /**
     * A call that starts SIE and enlarges ESA: the subscribe succeeds, the resubscribe is refused. SIE, started in
     * Bloomberg, is unsubscribed.
     */
    @Test
    public void aRefusedResubscribeLeavesNoBloombergSubscriptionBehind() {
        Hooked bbg = new Hooked();
        bbg.fieldData(e -> {}, LAST_PRICE).start(List.of(ESA));
        bbg.terminal.throwsOnce(FakeTerminal.Call.RESUBSCRIBE, new NotFoundException("not a valid subscription"));
        SubscriptionImpl<FieldData> b = bbg.fieldData(e -> {}, LAST_PRICE, BID);
        assertThrows(BloombergException.class, () -> b.start(List.of(SIE, ESA)));

        assertTrue(bbg.terminal.unsubscribed().contains(bbg.idOf(SIE)));
        assertEquals(Set.of(), b.securities());
    }

    /**
     * After a refused resubscribe, the next consumer needing the field asks Bloomberg for it again.
     */
    @Test
    public void aRefusedResubscribeDoesNotKeepTheFieldsItAskedFor() {
        Hooked bbg = new Hooked();
        bbg.fieldData(e -> {}, LAST_PRICE).start(List.of(ESA));
        bbg.terminal.throwsOnce(FakeTerminal.Call.RESUBSCRIBE, new NotFoundException("not a valid subscription"));
        assertThrows(BloombergException.class, () -> bbg.fieldData(e -> {}, LAST_PRICE, BID).start(List.of(ESA)));

        bbg.fieldData(e -> {}, LAST_PRICE, BID).start(List.of(ESA));

        assertEquals(1, bbg.terminal.resubscribed().size());
    }

    /**
     * The same when the subscribe of the same call is refused first, before the resubscribe is tried.
     */
    @Test
    public void aRefusedSubscribeDoesNotKeepTheFieldsOfTheSameCall() {
        Hooked bbg = new Hooked();
        bbg.fieldData(e -> {}, LAST_PRICE).start(List.of(ESA));
        bbg.terminal.throwsOnce(FakeTerminal.Call.SUBSCRIBE, new IOException("connection lost"));
        assertThrows(BloombergException.class, () -> bbg.fieldData(e -> {}, LAST_PRICE, BID).start(List.of(SIE, ESA)));

        bbg.fieldData(e -> {}, LAST_PRICE, BID).start(List.of(ESA));

        assertEquals(1, bbg.terminal.resubscribed().size());
    }

    /**
     * A subscribe Bloomberg refuses leaves nothing for the session to hold: no subscription, no thread.
     */
    @Test
    public void aRefusedSubscribeLeavesNothingBehind() {
        FakeTerminal terminal = new FakeTerminal();
        try (BloombergSession session = terminal.connect()) {
            terminal.throwsOnce(FakeTerminal.Call.SUBSCRIBE, new IOException("connection lost"));
            assertThrows(BloombergException.class, () -> session.subscribe(List.of(ESA), Quote.class,
                    SubscriptionOptions.defaults(), e -> {}));
            assertEquals(0, ((DefaultSession) session).ownedCount());
        }
    }

    @Test
    public void aSubscribeOfAnInvalidSecurityLeavesNothingBehind() {
        FakeTerminal terminal = new FakeTerminal();
        try (BloombergSession session = terminal.connect()) {
            assertThrows(IllegalArgumentException.class, () -> session.subscribe(List.of(""), Quote.class,
                    SubscriptionOptions.defaults(), e -> {}));
            assertEquals(0, ((DefaultSession) session).ownedCount());
        }
    }

    // ---- closing while subscribing ---------------------------------------------------------------------------------

    /**
     * A subscription closed while one of its adds is in blpapi's subscribe: the close waits for the add, then ends
     * what it subscribed with the rest, so Bloomberg is left with nothing of the closed subscription.
     */
    @Test
    public void anAddRacingCloseLeavesNoBloombergSubscription() throws Exception {
        FakeTerminal terminal = new FakeTerminal();
        Map<String, Consumer<SubscriptionList>> before = new ConcurrentHashMap<>();
        try (BloombergSession session = terminal.connect(Connection.desktop().connectTimeout(Duration.ofSeconds(5)),
                t -> hooked(t, before))) {
            Subscription<FieldData> sub = session.subscribe(List.of(ESA), List.of(LAST_PRICE), SubscriptionOptions.defaults(), e -> {});
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch open = new CountDownLatch(1);
            before.put("subscribe", gate(entered, open));
            AtomicReference<@Nullable RuntimeException> failure = new AtomicReference<>();
            Thread adder = start("adder", () -> {
                try {
                    sub.add(SIE);
                } catch (RuntimeException e) {
                    failure.set(e);
                }
            });
            await(entered, "the add to reach blpapi's subscribe");
            Thread closer = start("closer", sub::close);
            awaitParked(closer, "the close waits for the add, or is done");
            open.countDown();
            join(closer);
            join(adder);

            assertNull(failure.get());
            assertInstanceOf(Status.NotSubscribed.class, sub.status(SIE));
            assertEquals(Set.of(), stillSubscribed(terminal));
            assertEquals(Set.of(), sub.securities());
        }
    }

    /**
     * A session closed while a subscribe is in blpapi's call: the close waits for the subscribe, then ends what it
     * subscribed, so nothing of it is left.
     */
    @Test
    public void aSessionClosedDuringASubscribeLeavesNoBloombergSubscription() throws Exception {
        FakeTerminal terminal = new FakeTerminal();
        Map<String, Consumer<SubscriptionList>> before = new ConcurrentHashMap<>();
        BloombergSession session = terminal.connect(Connection.desktop().connectTimeout(Duration.ofSeconds(5)),
                t -> hooked(t, before));
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch open = new CountDownLatch(1);
        before.put("subscribe", gate(entered, open));
        AtomicReference<@Nullable Object> result = new AtomicReference<>();
        Thread subscriber = start("subscriber", () -> {
            try {
                result.set(session.subscribe(List.of(SIE), List.of(LAST_PRICE), SubscriptionOptions.defaults(), e -> {}));
            } catch (RuntimeException e) {
                result.set(e);
            }
        });
        await(entered, "the subscribe to reach blpapi's subscribe");
        Thread closer = start("closer", session::close);
        awaitParked(closer, "the close is done or waits");
        open.countDown();
        join(subscriber);
        join(closer);

        Subscription<?> subscription = assertInstanceOf(Subscription.class, result.get());
        assertEquals(Set.of(), subscription.securities());
        assertEquals(Set.of(), stillSubscribed(terminal));
    }

    // ---- changing the throttle -------------------------------------------------------------------------------------

    private static final Duration SECOND = Duration.ofSeconds(1);

    private static SubscriptionMessage streams(SubscriptionMessage.Streams streams) {
        return SubscriptionMessage.streams(streams, Instant.now());
    }

    private static List<Object> lastPrices(List<SubscriptionEvent<FieldData>> events) {
        List<Object> prices = new ArrayList<>();
        for (SubscriptionEvent<FieldData> event : events) {
            if (event instanceof SubscriptionEvent.Update<FieldData> update) {
                prices.add(update.snapshot().get(LAST_PRICE));
            }
        }
        return prices;
    }

    private static List<Class<?>> kinds(List<SubscriptionEvent<FieldData>> events) {
        return events.stream().<Class<?>>map(Object::getClass).toList();
    }

    /**
     * A security alone in its Bloomberg subscription changes its interval in place: one resubscribe under the
     * correlation id Bloomberg knows, with the new interval, and nothing subscribed or unsubscribed.
     */
    @Test
    public void aThrottleChangedAloneResubscribesWithTheNewInterval() {
        Hooked bbg = new Hooked();
        SubscriptionImpl<FieldData> sub = bbg.fieldData(e -> {}, LAST_PRICE);
        sub.start(List.of(ESA));

        sub.throttle(SECOND);

        assertEquals(1, bbg.terminal.subscribed().size());
        assertEquals(List.of(), bbg.terminal.unsubscribed());
        assertEquals(1, bbg.terminal.resubscribed().size());
        com.bloomberglp.blpapi.Subscription resubscribed = bbg.terminal.resubscribed().get(0);
        assertEquals(bbg.idOf(ESA), resubscribed.correlationID());
        assertEquals("ESA Index?fields=LAST_PRICE&useGMT&interval=1.0", resubscribed.subscriptionString());
    }

    /**
     * The resubscription swaps the streams, which the consumer does not see: it stays live, and the summary Bloomberg
     * paints again arrives as an update that changed nothing. A stop after the swap is an outage again.
     */
    @Test
    public void aThrottleChangedAloneSwapsTheStreamsUnseen() {
        Hooked bbg = new Hooked();
        List<SubscriptionEvent<FieldData>> events = new CopyOnWriteArrayList<>();
        SubscriptionImpl<FieldData> sub = bbg.fieldData(events::add, LAST_PRICE);
        sub.start(List.of(ESA));
        CorrelationID id = bbg.idOf(ESA);
        bbg.subscriptions.dispatch(id, update("LAST_PRICE", 1.0));

        sub.throttle(SECOND);
        bbg.subscriptions.dispatch(id, SubscriptionMessage.started(List.of(), Instant.now()));
        bbg.subscriptions.dispatch(id, streams(SubscriptionMessage.Streams.DEACTIVATED));
        bbg.subscriptions.dispatch(id, streams(SubscriptionMessage.Streams.ACTIVATED));
        bbg.subscriptions.dispatch(id, update("LAST_PRICE", 1.0));
        sub.awaitDelivery();

        assertEquals(List.of(SubscriptionEvent.StatusChanged.class, SubscriptionEvent.Update.class,
                SubscriptionEvent.Update.class), kinds(events));
        assertEquals(Set.of(), ((SubscriptionEvent.Update<FieldData>) events.get(2)).changed());
        assertInstanceOf(Status.Live.class, sub.status(ESA));

        bbg.subscriptions.dispatch(id, streams(SubscriptionMessage.Streams.DEACTIVATED));
        sub.awaitDelivery();
        assertInstanceOf(Status.Disconnected.class, sub.status(ESA));
    }

    /**
     * A security that shares its Bloomberg subscription moves to one of its own with the new interval; the other
     * consumer keeps the old one. Each then receives its own subscription's messages only, and the one that moved
     * sees no end and no status change.
     */
    @Test
    public void aSharedSecurityMovesToABloombergSubscriptionWithTheNewInterval() {
        Hooked bbg = new Hooked();
        List<SubscriptionEvent<FieldData>> events = new CopyOnWriteArrayList<>();
        SubscriptionImpl<FieldData> moving = bbg.fieldData(events::add, LAST_PRICE);
        SubscriptionImpl<FieldData> staying = bbg.fieldData(e -> {}, LAST_PRICE);
        moving.start(List.of(ESA));
        staying.start(List.of(ESA));
        CorrelationID shared = bbg.idOf(ESA);
        bbg.subscriptions.dispatch(shared, update("LAST_PRICE", 1.0));

        moving.throttle(SECOND);

        assertEquals(2, bbg.terminal.subscribed().size());
        CorrelationID own = bbg.lastIdOf(ESA);
        assertEquals("ESA Index?fields=LAST_PRICE&useGMT&interval=1.0",
                bbg.terminal.subscribed().get(1).subscriptionString());
        assertEquals(List.of(), bbg.terminal.resubscribed());
        assertEquals(List.of(), bbg.terminal.unsubscribed());

        bbg.subscriptions.dispatch(shared, update("LAST_PRICE", 2.0));
        bbg.subscriptions.dispatch(own, update("LAST_PRICE", 3.0));
        moving.awaitDelivery();
        staying.awaitDelivery();
        assertEquals(List.of(1.0, 3.0), lastPrices(events));
        assertEquals(2.0, java.util.Objects.requireNonNull(staying.latest(ESA)).get(LAST_PRICE));
        assertEquals(List.of(SubscriptionEvent.StatusChanged.class, SubscriptionEvent.Update.class,
                SubscriptionEvent.Update.class), kinds(events));

        moving.close();
        assertEquals(List.of(own), bbg.terminal.unsubscribed(), "the subscription it moved to, not the shared one");
        assertEquals(1, of(events, ESA).stream().filter(e -> e instanceof SubscriptionEvent.Terminated<FieldData>).count());
    }

    /**
     * A security moves to the Bloomberg subscription that already has its new interval rather than opening another,
     * and starts from the values that subscription holds; the one it leaves, which served it alone, is unsubscribed.
     */
    @Test
    public void aMovedSecurityJoinsTheBloombergSubscriptionWithItsNewInterval() {
        Hooked bbg = new Hooked();
        List<SubscriptionEvent<FieldData>> events = new CopyOnWriteArrayList<>();
        SubscriptionImpl<FieldData> moving = bbg.fieldData(events::add, LAST_PRICE);
        SubscriptionImpl<FieldData> throttled = bbg.fieldData(SubscriptionOptions.defaults().throttle(SECOND), e -> {},
                LAST_PRICE);
        moving.start(List.of(ESA));
        throttled.start(List.of(ESA));
        CorrelationID mine = bbg.idOf(ESA);
        CorrelationID theirs = bbg.lastIdOf(ESA);
        bbg.subscriptions.dispatch(mine, update("LAST_PRICE", 1.0));
        bbg.subscriptions.dispatch(theirs, update("LAST_PRICE", 5.0));

        moving.throttle(SECOND);
        moving.awaitDelivery();

        assertEquals(2, bbg.terminal.subscribed().size());
        assertEquals(List.of(), bbg.terminal.resubscribed());
        assertEquals(List.of(mine), bbg.terminal.unsubscribed());
        assertEquals(List.of(1.0, 5.0), lastPrices(events));

        bbg.subscriptions.dispatch(mine, update("LAST_PRICE", 7.0));
        bbg.subscriptions.dispatch(theirs, update("LAST_PRICE", 6.0));
        moving.awaitDelivery();
        assertEquals(List.of(1.0, 5.0, 6.0), lastPrices(events));
    }

    /**
     * A security that moves to a Bloomberg subscription asking for fewer fields enlarges it, as a consumer joining it
     * would.
     */
    @Test
    public void aMovedSecurityEnlargesTheBloombergSubscriptionItJoins() {
        Hooked bbg = new Hooked();
        SubscriptionImpl<FieldData> moving = bbg.fieldData(e -> {}, LAST_PRICE, BID);
        SubscriptionImpl<FieldData> throttled = bbg.fieldData(SubscriptionOptions.defaults().throttle(SECOND), e -> {},
                LAST_PRICE);
        moving.start(List.of(ESA));
        throttled.start(List.of(ESA));
        CorrelationID theirs = bbg.lastIdOf(ESA);

        moving.throttle(SECOND);

        assertEquals(1, bbg.terminal.resubscribed().size());
        assertEquals(theirs, bbg.terminal.resubscribed().get(0).correlationID());
        assertEquals("ESA Index?fields=LAST_PRICE,BID&useGMT&interval=1.0",
                bbg.terminal.resubscribed().get(0).subscriptionString());
    }

    /**
     * A security that moves to a Bloomberg subscription whose streams are stopped takes that subscription's status:
     * live where it was, it reads disconnected once moved, and the consumer is told.
     */
    @Test
    public void aSecurityMovingToAStoppedBloombergSubscriptionReadsDisconnected() {
        Hooked bbg = new Hooked();
        List<SubscriptionEvent<FieldData>> events = new CopyOnWriteArrayList<>();
        SubscriptionImpl<FieldData> moving = bbg.fieldData(events::add, LAST_PRICE);
        SubscriptionImpl<FieldData> throttled = bbg.fieldData(SubscriptionOptions.defaults().throttle(SECOND), e -> {},
                LAST_PRICE);
        moving.start(List.of(ESA));
        throttled.start(List.of(ESA));
        CorrelationID mine = bbg.idOf(ESA);
        CorrelationID theirs = bbg.lastIdOf(ESA);
        bbg.subscriptions.dispatch(mine, update("LAST_PRICE", 1.0));
        bbg.subscriptions.dispatch(theirs, update("LAST_PRICE", 5.0));
        bbg.subscriptions.dispatch(theirs, streams(SubscriptionMessage.Streams.DEACTIVATED));
        moving.awaitDelivery();
        assertInstanceOf(Status.Live.class, moving.status(ESA));

        moving.throttle(SECOND);
        moving.awaitDelivery();

        assertInstanceOf(Status.Disconnected.class, moving.status(ESA));
        SubscriptionEvent<FieldData> last = events.get(events.size() - 1);
        assertInstanceOf(Status.Disconnected.class,
                assertInstanceOf(SubscriptionEvent.StatusChanged.class, last).status());
    }

    /**
     * A security that fails on its Bloomberg subscription while it moves to another for a throttle change, and is
     * then removed, leaves nothing subscribed: the subscription it was moving to is unsubscribed at its next message.
     */
    @Test
    public void aSecurityFailingWhileItMovesLeavesNoBloombergSubscriptionOnceRemoved() {
        Hooked bbg = new Hooked();
        SubscriptionImpl<FieldData> moving = bbg.fieldData(e -> {}, LAST_PRICE);
        moving.start(List.of(ESA));
        bbg.subscriptions.subscribe(List.of(ESA), List.of("LAST_PRICE"), SubscriptionOptions.defaults(), null, new Kept());
        CorrelationID shared = bbg.idOf(ESA);
        bbg.before.put("subscribe", list -> bbg.subscriptions.dispatch(shared, badSecurity()));

        moving.throttle(SECOND);
        CorrelationID target = bbg.lastIdOf(ESA);
        assertFalse(target.equals(shared), "the security moved to a Bloomberg subscription of its own");
        assertInstanceOf(Status.Failed.class, moving.status(ESA));
        moving.remove(ESA);
        bbg.subscriptions.dispatch(target, update("LAST_PRICE", 1.0));

        assertEquals(Set.of(), stillSubscribed(bbg.terminal));
    }

    @Test
    public void theThrottleTheSubscriptionHasAlreadyChangesNothing() {
        Hooked bbg = new Hooked();
        SubscriptionImpl<FieldData> sub = bbg.fieldData(e -> {}, LAST_PRICE);
        sub.start(List.of(ESA));

        sub.throttle(Duration.ZERO);

        assertEquals(1, bbg.terminal.subscribed().size());
        assertEquals(List.of(), bbg.terminal.resubscribed());
    }

    /**
     * A securities added after the change gets the new interval.
     */
    @Test
    public void aSecurityAddedAfterAThrottleChangeHasTheNewInterval() {
        Hooked bbg = new Hooked();
        SubscriptionImpl<FieldData> sub = bbg.fieldData(e -> {}, LAST_PRICE);
        sub.start(List.of(ESA));
        sub.throttle(SECOND);

        sub.add(SIE);

        assertEquals("SIE GY Equity?fields=LAST_PRICE&useGMT&interval=1.0",
                bbg.terminal.subscribed().get(1).subscriptionString());
    }

    /**
     * A resubscribe Bloomberg refuses leaves the throttle as it was, for the securities added later too, and expects
     * no swap of streams: a stop that follows is an outage.
     */
    @Test
    public void aRefusedResubscribeLeavesTheThrottleAsItWas() {
        Hooked bbg = new Hooked();
        SubscriptionImpl<FieldData> sub = bbg.fieldData(e -> {}, LAST_PRICE);
        sub.start(List.of(ESA));
        CorrelationID id = bbg.idOf(ESA);
        bbg.subscriptions.dispatch(id, update("LAST_PRICE", 1.0));
        bbg.terminal.throwsOnce(FakeTerminal.Call.RESUBSCRIBE, new NotFoundException("not a valid subscription"));

        assertThrows(BloombergException.class, () -> sub.throttle(SECOND));

        sub.add(SIE);
        assertEquals("SIE GY Equity?fields=LAST_PRICE&useGMT", bbg.terminal.subscribed().get(1).subscriptionString());
        bbg.subscriptions.dispatch(id, SubscriptionMessage.started(List.of(), Instant.now()));
        bbg.subscriptions.dispatch(id, streams(SubscriptionMessage.Streams.DEACTIVATED));
        sub.awaitDelivery();
        assertInstanceOf(Status.Disconnected.class, sub.status(ESA));
    }

    /**
     * A move whose subscribe Bloomberg refuses leaves the security on the Bloomberg subscription it shared.
     */
    @Test
    public void aRefusedMoveLeavesTheSecurityWhereItWas() {
        Hooked bbg = new Hooked();
        List<SubscriptionEvent<FieldData>> events = new CopyOnWriteArrayList<>();
        SubscriptionImpl<FieldData> moving = bbg.fieldData(events::add, LAST_PRICE);
        SubscriptionImpl<FieldData> staying = bbg.fieldData(e -> {}, LAST_PRICE);
        moving.start(List.of(ESA));
        staying.start(List.of(ESA));
        CorrelationID shared = bbg.idOf(ESA);
        bbg.terminal.throwsOnce(FakeTerminal.Call.SUBSCRIBE, new IOException("connection lost"));

        assertThrows(BloombergException.class, () -> moving.throttle(SECOND));

        assertEquals(1, bbg.terminal.subscribed().size());
        bbg.subscriptions.dispatch(shared, update("LAST_PRICE", 2.0));
        moving.awaitDelivery();
        assertEquals(List.of(2.0), lastPrices(events));
        assertEquals(Set.of(ESA), moving.securities());
    }

    @Test
    public void aThrottleOutOfRangeOrOnAClosedSubscriptionIsRefused() {
        Hooked bbg = new Hooked();
        SubscriptionImpl<FieldData> sub = bbg.fieldData(e -> {}, LAST_PRICE);
        sub.start(List.of(ESA));

        assertThrows(IllegalArgumentException.class, () -> sub.throttle(Duration.ofMillis(50)));
        sub.close();
        assertThrows(IllegalStateException.class, () -> sub.throttle(SECOND));
        assertEquals(List.of(), bbg.terminal.resubscribed());
    }

    // ---- waiting for another subscriber ----------------------------------------------------------------------------

    /**
     * A subscribe waiting while another thread is in blpapi's call can be interrupted: it throws, with the interrupt
     * flag set, instead of waiting on.
     */
    @Test
    public void aSubscribeWaitingForAnotherIsInterruptible() throws Exception {
        Hooked bbg = new Hooked();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch open = new CountDownLatch(1);
        bbg.before.put("subscribe", gate(entered, open));
        Thread holder = start("holder", () -> bbg.subscriptions.subscribe(List.of(ESA), List.of("LAST_PRICE"),
                SubscriptionOptions.defaults(), null, new Kept()));
        await(entered, "the holder to reach blpapi's subscribe");
        AtomicReference<@Nullable Object> outcome = new AtomicReference<>();
        Thread waiter = start("waiter", () -> {
            try {
                bbg.subscriptions.subscribe(List.of(SIE), List.of("LAST_PRICE"), SubscriptionOptions.defaults(), null,
                        new Kept());
                outcome.set("returned");
            } catch (BloombergException e) {
                outcome.set(Thread.currentThread().isInterrupted());
            }
        });
        awaitParked(waiter, "the waiter waits for the holder");
        waiter.interrupt();
        join(waiter);
        open.countDown();
        join(holder);

        assertEquals(true, outcome.get());
    }

    /**
     * As many virtual threads subscribing at once as there are carriers, all but one waiting for the one in blpapi's
     * call, leave carriers for other virtual threads.
     */
    @Test
    public void virtualThreadsWaitingToSubscribeLeaveCarriersFree() throws Exception {
        Hooked bbg = new Hooked();
        // A first subscribe on a virtual thread, so that no caller below is still loading a class when it waits.
        Thread.ofVirtual().start(() -> bbg.subscriptions.subscribe(List.of("FIRST US Equity"), List.of("LAST_PRICE"),
                SubscriptionOptions.defaults(), null, new Kept())).join();
        int carriers = Integer.getInteger("jdk.virtualThreadScheduler.parallelism",
                Runtime.getRuntime().availableProcessors());
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch open = new CountDownLatch(1);
        bbg.before.put("subscribe", gate(entered, open, 60));
        List<Thread> callers = new ArrayList<>();
        for (int i = 0; i < carriers; i++) {
            String security = "SEC" + i + " US Equity";
            callers.add(Thread.ofVirtual().start(() -> bbg.subscriptions.subscribe(List.of(security),
                    List.of("LAST_PRICE"), SubscriptionOptions.defaults(), null, new Kept())));
        }
        await(entered, "one caller to reach blpapi's subscribe", 60);
        try {
            awaitUntil(() -> callers.stream().filter(t -> t.getState() == Thread.State.WAITING
                    || t.getState() == Thread.State.TIMED_WAITING).count() >= carriers,
                    "every caller to wait", 60);
        } catch (AssertionError e) {
            throw new AssertionError(callers.stream().map(Thread::getState).toList().toString(), e);
        }
        CountDownLatch probe = new CountDownLatch(1);
        Thread.ofVirtual().start(probe::countDown);
        boolean ran = probe.await(60, TimeUnit.SECONDS);
        open.countDown();
        for (Thread caller : callers) join(caller, 60);

        assertTrue(ran, "a virtual thread could not run while " + carriers + " waited to subscribe");
    }

    // ---- what a slot tells its owner -------------------------------------------------------------------------------

    /**
     * An owner that keeps what its slots tell it as {@link SubscriptionImpl} queues it: news of a slot that is no
     * longer current is dropped, and a slot ends once, by its failure or its end. After each piece of news it is told
     * on the Bloomberg thread, it runs the test's hook, if any, once; told of a failure, it first runs the test's
     * {@link #beforeFailed} hook, if any, once, before it keeps anything of it.
     */
    private static final class Told implements Slots.Listener<FieldData> {
        final List<SubscriptionEvent<FieldData>> events = new CopyOnWriteArrayList<>();
        final Set<Slots<FieldData>.Slot> ended = ConcurrentHashMap.newKeySet();
        final AtomicReference<@Nullable Consumer<Slots<FieldData>.Slot>> hook = new AtomicReference<>();
        final AtomicReference<@Nullable Consumer<Slots<FieldData>.Slot>> beforeFailed = new AtomicReference<>();
        @Nullable Slots<FieldData> slots;

        private boolean current(Slots<FieldData>.Slot slot) {
            return java.util.Objects.requireNonNull(slots).isCurrent(slot) && !ended.contains(slot);
        }

        private static void hook(AtomicReference<@Nullable Consumer<Slots<FieldData>.Slot>> hook,
                                 Slots<FieldData>.Slot slot) {
            Consumer<Slots<FieldData>.Slot> once = hook.getAndSet(null);
            if (once != null) once.accept(slot);
        }

        private void hook(Slots<FieldData>.Slot slot) {
            hook(hook, slot);
        }

        @Override
        public void onUpdate(Slots<FieldData>.Slot slot, com.assylias.jbloomberg.api.Timed<FieldData> latest,
                             Set<Field<?>> changed) {
            if (!current(slot)) return;
            events.add(new SubscriptionEvent.Update<>(slot.security(), latest.received(), latest.value(), changed));
            hook(slot);
        }

        @Override
        public void onStatusChange(Slots<FieldData>.Slot slot, Status status) {
            if (!current(slot)) return;
            events.add(new SubscriptionEvent.StatusChanged<>(slot.security(), status));
            hook(slot);
        }

        @Override
        public void onFailed(Slots<FieldData>.Slot slot, com.assylias.jbloomberg.api.DataError error) {
            hook(beforeFailed, slot);
            if (!current(slot)) return;
            events.add(new SubscriptionEvent.StatusChanged<>(slot.security(), new Status.Failed(error)));
            events.add(new SubscriptionEvent.Failed<>(slot.security(), error));
            ended.add(slot);
            hook(slot);
        }

        @Override
        public void onDataLoss(Slots<FieldData>.Slot slot, long dropped) {
        }

        @Override
        public void onEnded(List<Slots<FieldData>.Slot> ending, Runnable detach) {
            detach.run();
            for (Slots<FieldData>.Slot slot : ending) {
                if (ended.add(slot)) events.add(new SubscriptionEvent.Terminated<>(slot.security(), false));
            }
        }
    }

    private static Slots<FieldData> slots(Hooked bbg, Told told) {
        Slots<FieldData> slots = new Slots<>(Snapshots.forFieldData(List.of(LAST_PRICE)), SubscriptionOptions.defaults(),
                bbg.subscriptions, null, told);
        told.slots = slots;
        return slots;
    }

    /**
     * A security reads live only once its snapshot can be read: a thread that sees it live finds the snapshot.
     */
    @Test
    public void aSecurityReadsLiveOnlyOnceItsSnapshotIsReadable() {
        Hooked bbg = new Hooked();
        Told told = new Told();
        Slots<FieldData> slots = slots(bbg, told);
        List<String> seen = new CopyOnWriteArrayList<>();
        told.hook.set(slot -> seen.add(slots.status(ESA).getClass().getSimpleName() + " " + slots.latest(ESA)));
        slots.add(List.of(ESA));

        bbg.subscriptions.dispatch(bbg.idOf(ESA), update("LAST_PRICE", 1.0));

        assertEquals(1, seen.size());
        assertFalse(seen.get(0).endsWith(" null"), seen.get(0));
    }

    /**
     * A security removed while its failure is being passed on ends once, by its failure: the consumer is told it
     * failed, never only that its status changed.
     */
    @Test
    public void aSecurityRemovedWhileItsFailureIsPassedOnEndsByItsFailure() throws Exception {
        Hooked bbg = new Hooked();
        Told told = new Told();
        Slots<FieldData> slots = slots(bbg, told);
        Thread[] remover = new Thread[1];
        told.hook.set(slot -> {
            remover[0] = start("remover", () -> slots.remove(List.of(ESA)));
            awaitParked(remover[0], "the remove is done or waits");
        });
        slots.add(List.of(ESA));

        bbg.subscriptions.dispatch(bbg.idOf(ESA), badSecurity());
        join(remover[0]);

        assertEquals(List.of(SubscriptionEvent.StatusChanged.class, SubscriptionEvent.Failed.class), kinds(told.events));
        assertEquals(Set.of(), slots.securities());
        assertEquals(new Status.NotSubscribed(), slots.status(ESA));
    }

    /**
     * A consumer that reads a security failed and adds it again at once, before the failure is passed on, gets its
     * failure all the same, and the security subscribed afresh: listed, fed and removable.
     */
    @Test
    public void aSecurityAddedAgainOnceItReadsFailedBeforeItsFailureIsPassedOnIsSubscribedAfresh() throws Exception {
        Hooked bbg = new Hooked();
        Told told = new Told();
        Slots<FieldData> slots = slots(bbg, told);
        AtomicReference<@Nullable Status> read = new AtomicReference<>();
        Thread[] adder = new Thread[1];
        told.beforeFailed.set(slot -> {
            adder[0] = start("adder", () -> {
                read.set(slots.status(ESA));
                slots.add(List.of(ESA));
            });
            awaitParked(adder[0], "the add is done or waits");
        });
        slots.add(List.of(ESA));
        CorrelationID first = bbg.idOf(ESA);

        bbg.subscriptions.dispatch(first, badSecurity());
        join(adder[0]);

        assertInstanceOf(Status.Failed.class, read.get());
        assertSubscribedAfresh(bbg, told, slots, first);
    }

    /**
     * A consumer that adds a security again as soon as it is told of its failure, before the failure has been passed
     * on to the end, gets the security subscribed afresh: listed, fed and removable.
     */
    @Test
    public void aSecurityAddedAgainOnceItsFailureIsToldIsSubscribedAfresh() throws Exception {
        Hooked bbg = new Hooked();
        Told told = new Told();
        Slots<FieldData> slots = slots(bbg, told);
        Thread[] adder = new Thread[1];
        told.hook.set(slot -> {
            adder[0] = start("adder", () -> slots.add(List.of(ESA)));
            awaitParked(adder[0], "the add is done or waits");
        });
        slots.add(List.of(ESA));
        CorrelationID first = bbg.idOf(ESA);

        bbg.subscriptions.dispatch(first, badSecurity());
        join(adder[0]);

        assertSubscribedAfresh(bbg, told, slots, first);
    }

    /**
     * The first subscription of ESA, under {@code first}, failed and was told; ESA is now watched by a Bloomberg
     * subscription of its own, which feeds it, and a remove unsubscribes it.
     */
    private static void assertSubscribedAfresh(Hooked bbg, Told told, Slots<FieldData> slots, CorrelationID first) {
        assertEquals(List.of(SubscriptionEvent.StatusChanged.class, SubscriptionEvent.Failed.class), kinds(told.events));
        assertEquals(Set.of(ESA), slots.securities(), "added again, watched");
        CorrelationID second = bbg.lastIdOf(ESA);
        assertFalse(second.equals(first), "a subscription of its own");
        bbg.subscriptions.dispatch(second, update("LAST_PRICE", 1.0));
        assertInstanceOf(Status.Live.class, slots.status(ESA));
        slots.remove(List.of(ESA));
        assertTrue(bbg.terminal.unsubscribed().contains(second), "removed, unsubscribed");
    }
}
