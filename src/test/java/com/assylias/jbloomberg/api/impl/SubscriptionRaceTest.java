package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.Field;
import com.assylias.jbloomberg.api.FieldData;
import com.assylias.jbloomberg.api.SubscriptionEvent;
import com.assylias.jbloomberg.api.SubscriptionOptions;
import com.bloomberglp.blpapi.CorrelationID;
import com.bloomberglp.blpapi.SubscriptionList;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Races between the Bloomberg thread handing a subscription its messages and a caller removing securities or closing
 * it. The blpapi session is scripted: its {@code unsubscribe} blocks while the test says, which stands for a slow
 * blpapi call. To force an interleaving rather than wait for it, a test holds the subscription's queue lock for a
 * moment, as its own thread does for every event it takes, so that the caller and the Bloomberg thread both queue on
 * it.
 */
@Tag("unit")
@Timeout(value = 60, unit = TimeUnit.SECONDS)
@Unrecorded("The scripted session blocks inside blpapi calls on purpose, which no recording shows")
public class SubscriptionRaceTest {

    private static final String ESA = "ESA Index";
    private static final String IBM = "IBM US Equity";
    private static final String VOD = "VOD LN Equity";
    private static final Field<Double> LAST_PRICE = Field.of("LAST_PRICE", Double.class);
    private static final AtomicInteger NUMBER = new AtomicInteger(1000);

    private static final class Scripted {
        final List<com.bloomberglp.blpapi.Subscription> subscribed = new CopyOnWriteArrayList<>();
        final List<CorrelationID> unsubscribed = new CopyOnWriteArrayList<>();
        final Semaphore subscribeEntered = new Semaphore(0);
        volatile CountDownLatch subscribeGate = new CountDownLatch(0);
        final Semaphore unsubscribeEntered = new Semaphore(0);
        volatile CountDownLatch unsubscribeGate = new CountDownLatch(0);
        final RecordedSession session = new RecordedSession(terminal());

        private RecordedSession.Terminal terminal() {
            return (RecordedSession.Terminal) Proxy.newProxyInstance(RecordedSession.Terminal.class.getClassLoader(),
                    new Class<?>[] {RecordedSession.Terminal.class}, (proxy, method, args) -> switch (method.getName()) {
                        case "subscribe" -> {
                            for (com.bloomberglp.blpapi.Subscription s : (SubscriptionList) args[0]) subscribed.add(s);
                            subscribeEntered.release();
                            pass(subscribeGate);
                            yield null;
                        }
                        case "resubscribe" -> null;
                        case "unsubscribe" -> {
                            for (com.bloomberglp.blpapi.Subscription s : (SubscriptionList) args[0]) {
                                unsubscribed.add(s.correlationID());
                            }
                            unsubscribeEntered.release();
                            pass(unsubscribeGate);
                            yield null;
                        }
                        case "toString" -> "Scripted";
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == args[0];
                        default -> throw new UnsupportedOperationException(method.getName());
                    });
        }

        CorrelationID idOf(String security) {
            for (com.bloomberglp.blpapi.Subscription s : subscribed) {
                if (s.subscriptionString().startsWith(security)) return s.correlationID();
            }
            throw new AssertionError("Not subscribed: " + security + " in " + subscribed);
        }
    }

    private static void pass(CountDownLatch gate) {
        boolean interrupted = false;
        while (true) {
            try {
                gate.await();
                break;
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    private static SubscriptionImpl<FieldData> subscription(Subscriptions subscriptions,
                                                            Consumer<SubscriptionEvent<FieldData>> consumer) {
        return new SubscriptionImpl<>(Snapshots.forFieldData(List.of(LAST_PRICE)), SubscriptionOptions.defaults(),
                consumer, subscriptions, null, NUMBER.incrementAndGet(), closed -> {});
    }

    private static SubscriptionMessage update(double price) {
        return SubscriptionMessage.of(Map.of("LAST_PRICE", price), Instant.now());
    }

    private static Object field(Object target, String name) {
        try {
            java.lang.reflect.Field f = target.getClass().getDeclaredField(name);
            f.setAccessible(true);
            return f.get(target);
        } catch (ReflectiveOperationException e) {
            throw new LinkageError(e.getMessage(), e);
        }
    }

    private static void awaitUntil(BooleanSupplier condition, String what) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) throw new AssertionError("Timed out waiting for: " + what);
            Thread.onSpinWait();
        }
    }

    private static void join(Thread thread) {
        try {
            thread.join(10_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static Thread thread(String name, Runnable task) {
        return Thread.ofPlatform().name(name).daemon().start(task);
    }

    /**
     * The Bloomberg thread is handing over a message, its status change then its update, when {@code close()} begins:
     * whatever it queues once the close has queued the {@code Terminated} is dropped, not delivered after the end.
     */
    @Test
    public void nothingReachesTheConsumerAfterItsTerminated() {
        Scripted bbg = new Scripted();
        Subscriptions subscriptions = new Subscriptions(bbg.session);
        List<SubscriptionEvent<FieldData>> events = new CopyOnWriteArrayList<>();
        AtomicReference<Thread> dispatcherRef = new AtomicReference<>();
        SubscriptionImpl<FieldData> sub = subscription(subscriptions, event -> {
            events.add(event);
            if (event instanceof SubscriptionEvent.Terminated<?>) join(dispatcherRef.get());
        });
        sub.start(List.of(ESA));
        CorrelationID id = bbg.idOf(ESA);
        ReentrantLock lock = (ReentrantLock) field(sub, "lock");
        Thread worker = (Thread) field(sub, "worker");
        awaitUntil(() -> worker.getState() == Thread.State.WAITING, "the subscription's thread waits for events");

        Thread closer;
        Thread dispatcher;
        lock.lock();
        try {
            dispatcher = thread("dispatcher", () -> subscriptions.dispatch(id, update(4246.5)));
            dispatcherRef.set(dispatcher);
            awaitUntil(() -> lock.hasQueuedThread(dispatcher), "the Bloomberg thread waits for the lock");
            closer = thread("closer", sub::close);
            awaitUntil(() -> lock.hasQueuedThread(closer), "close() waits for the lock");
        } finally {
            lock.unlock();
        }
        join(closer);
        join(dispatcher);
        join(worker);

        assertTrue(events.get(events.size() - 1) instanceof SubscriptionEvent.Terminated<?>, events.toString());
    }

    /**
     * The same for a security removed while the Bloomberg thread hands over its update.
     */
    @Test
    public void nothingReachesTheConsumerAfterARemovedSecurityEnded() {
        Scripted bbg = new Scripted();
        Subscriptions subscriptions = new Subscriptions(bbg.session);
        List<SubscriptionEvent<FieldData>> events = new CopyOnWriteArrayList<>();
        AtomicReference<Thread> dispatcherRef = new AtomicReference<>();
        SubscriptionImpl<FieldData> sub = subscription(subscriptions, event -> {
            events.add(event);
            if (event instanceof SubscriptionEvent.Terminated<?>) join(dispatcherRef.get());
        });
        sub.start(List.of(ESA));
        CorrelationID id = bbg.idOf(ESA);
        ReentrantLock lock = (ReentrantLock) field(sub, "lock");
        Thread worker = (Thread) field(sub, "worker");
        awaitUntil(() -> worker.getState() == Thread.State.WAITING, "the subscription's thread waits for events");

        Thread remover;
        Thread dispatcher;
        lock.lock();
        try {
            remover = thread("remover", () -> sub.remove(ESA));
            awaitUntil(() -> lock.hasQueuedThread(remover), "remove() waits for the lock");
            dispatcher = thread("dispatcher", () -> subscriptions.dispatch(id, update(4246.5)));
            dispatcherRef.set(dispatcher);
            awaitUntil(() -> lock.hasQueuedThread(dispatcher), "the Bloomberg thread waits for the lock");
        } finally {
            lock.unlock();
        }
        join(remover);
        join(dispatcher);
        sub.awaitDelivery();

        assertEquals(new SubscriptionEvent.Terminated<FieldData>(ESA, false), events.get(events.size() - 1),
                events.toString());
        sub.close();
    }

    /**
     * Closing a subscription while blpapi takes its time to unsubscribe holds up no other subscription: the Bloomberg
     * thread, which serves them all, never waits for that call.
     */
    @Test
    public void closingOneSubscriptionDoesNotHoldUpAnother() throws Exception {
        Scripted bbg = new Scripted();
        Subscriptions subscriptions = new Subscriptions(bbg.session);
        SubscriptionImpl<FieldData> closing = subscription(subscriptions, event -> {});
        CountDownLatch otherGotIts = new CountDownLatch(1);
        SubscriptionImpl<FieldData> other = subscription(subscriptions, event -> {
            if (event instanceof SubscriptionEvent.Update<?>) otherGotIts.countDown();
        });
        closing.start(List.of(ESA));
        other.start(List.of(IBM));
        CorrelationID closingId = bbg.idOf(ESA);
        CorrelationID otherId = bbg.idOf(IBM);
        ReentrantLock lock = (ReentrantLock) field(closing, "lock");
        Thread worker = (Thread) field(closing, "worker");
        awaitUntil(() -> worker.getState() == Thread.State.WAITING, "the subscription's thread waits for events");
        bbg.unsubscribeGate = new CountDownLatch(1);

        Thread closer;
        Thread dispatcher;
        lock.lock();
        try {
            dispatcher = thread("dispatcher", () -> {
                subscriptions.dispatch(closingId, update(4246.5));
                subscriptions.dispatch(otherId, update(250.1));
            });
            awaitUntil(() -> lock.hasQueuedThread(dispatcher), "the Bloomberg thread waits for the lock");
            closer = thread("closer", closing::close);
            awaitUntil(() -> lock.hasQueuedThread(closer), "close() waits for the lock");
        } finally {
            lock.unlock();
        }
        assertTrue(bbg.unsubscribeEntered.tryAcquire(10, TimeUnit.SECONDS), "close() reached blpapi's unsubscribe");
        boolean delivered = otherGotIts.await(2, TimeUnit.SECONDS);
        Thread.State dispatcherState = dispatcher.getState();
        bbg.unsubscribeGate.countDown();
        join(closer);
        join(dispatcher);
        other.close();

        assertTrue(delivered, "the other subscription's update waited for blpapi's unsubscribe of the closing one; "
                + "the Bloomberg thread was " + dispatcherState);
    }

    /**
     * A security failing on the Bloomberg thread is let go of there, without waiting for another thread that is in a
     * slow blpapi unsubscribe, so the subscriptions it serves next are not held up.
     */
    @Test
    public void aFailureOnTheBloombergThreadDoesNotWaitForAnotherThreadsUnsubscribe() throws Exception {
        Scripted bbg = new Scripted();
        Subscriptions subscriptions = new Subscriptions(bbg.session);
        SubscriptionImpl<FieldData> closing = subscription(subscriptions, event -> {});
        SubscriptionImpl<FieldData> failing = subscription(subscriptions, event -> {});
        CountDownLatch thirdGotIts = new CountDownLatch(1);
        SubscriptionImpl<FieldData> third = subscription(subscriptions, event -> {
            if (event instanceof SubscriptionEvent.Update<?>) thirdGotIts.countDown();
        });
        closing.start(List.of(ESA));
        failing.start(List.of(IBM));
        third.start(List.of(VOD));
        CorrelationID failingId = bbg.idOf(IBM);
        CorrelationID thirdId = bbg.idOf(VOD);
        bbg.unsubscribeGate = new CountDownLatch(1);

        Thread closer = thread("closer", closing::close);
        assertTrue(bbg.unsubscribeEntered.tryAcquire(10, TimeUnit.SECONDS), "close() reached blpapi's unsubscribe");
        CountDownLatch closersGate = bbg.unsubscribeGate;
        bbg.unsubscribeGate = new CountDownLatch(0);
        Thread dispatcher = thread("dispatcher", () -> {
            subscriptions.dispatch(failingId, SubscriptionMessage.error("SubscriptionFailure",
                    new ErrorInfo("BAD_SEC", "INVALID_SECURITY", 2, "Unknown/Invalid security"), Instant.now()));
            subscriptions.dispatch(thirdId, update(105.2));
        });
        boolean delivered = thirdGotIts.await(2, TimeUnit.SECONDS);
        Thread.State dispatcherState = dispatcher.getState();
        closersGate.countDown();
        join(closer);
        join(dispatcher);
        failing.close();
        third.close();

        assertTrue(delivered, "the Bloomberg thread waited; it was " + dispatcherState);
    }

    /**
     * A consumer letting go of a security on the Bloomberg thread does not wait for another thread that is in a slow
     * blpapi subscribe, so the subscriptions it serves next are not held up; Bloomberg is told to unsubscribe the
     * security once that call has returned.
     */
    @Test
    public void aFailureOnTheBloombergThreadDoesNotWaitForAnotherThreadsSubscribe() throws Exception {
        Scripted bbg = new Scripted();
        Subscriptions subscriptions = new Subscriptions(bbg.session);
        List<String> fields = List.of("LAST_PRICE");
        Subscriptions.Sink failing = (security, message) -> false;
        CountDownLatch otherGotIts = new CountDownLatch(1);
        Subscriptions.Sink other = (security, message) -> {
            otherGotIts.countDown();
            return true;
        };
        subscriptions.subscribe(List.of(IBM), fields, SubscriptionOptions.defaults(), null, failing);
        subscriptions.subscribe(List.of(VOD), fields, SubscriptionOptions.defaults(), null, other);
        CorrelationID failingId = bbg.idOf(IBM);
        CorrelationID otherId = bbg.idOf(VOD);
        bbg.subscribeEntered.drainPermits();
        bbg.subscribeGate = new CountDownLatch(1);

        Thread subscriber = thread("subscriber", () -> subscriptions.subscribe(List.of(ESA), fields,
                SubscriptionOptions.defaults(), null, (security, message) -> true));
        assertTrue(bbg.subscribeEntered.tryAcquire(10, TimeUnit.SECONDS), "the subscriber reached blpapi's subscribe");
        Thread dispatcher = thread("dispatcher", () -> {
            subscriptions.dispatch(failingId, update(250.1));
            subscriptions.dispatch(otherId, update(105.2));
        });
        boolean delivered = otherGotIts.await(2, TimeUnit.SECONDS);
        Thread.State dispatcherState = dispatcher.getState();
        bbg.subscribeGate.countDown();
        join(subscriber);
        join(dispatcher);

        assertTrue(delivered, "the Bloomberg thread waited; it was " + dispatcherState);
        assertEquals(List.of(failingId), bbg.unsubscribed);
    }

    /**
     * A consumer that lets go of a security on the Bloomberg thread, the only one on its subscription, and subscribes it
     * again before the subscription has been retired, joins it again and keeps it.
     */
    @Test
    public void aConsumerThatSubscribesAgainBeforeItsSubscriptionIsRetiredKeepsIt() {
        Scripted bbg = new Scripted();
        Subscriptions subscriptions = new Subscriptions(bbg.session);
        List<String> fields = List.of("LAST_PRICE");
        List<Object> prices = new CopyOnWriteArrayList<>();
        AtomicInteger failures = new AtomicInteger(1);
        Subscriptions.Sink consumer = (security, message) -> {
            if (failures.getAndDecrement() > 0) return false;
            prices.add(message.fields().get("LAST_PRICE"));
            return true;
        };
        Subscriptions.Sink bystander = (security, message) -> true;
        subscriptions.subscribe(List.of(IBM), fields, SubscriptionOptions.defaults(), null, consumer);
        subscriptions.subscribe(List.of(VOD), fields, SubscriptionOptions.defaults(), null, bystander);
        CorrelationID id = bbg.idOf(IBM);
        ReentrantLock lock = (ReentrantLock) field(subscriptions, "lock");

        lock.lock();
        try {
            subscriptions.dispatch(id, update(250.1));
            assertEquals(id, subscriptions.subscribe(List.of(IBM), fields, SubscriptionOptions.defaults(), null,
                    consumer).get(IBM));
        } finally {
            lock.unlock();
        }
        subscriptions.unsubscribe(bystander, List.of(bbg.idOf(VOD)));
        subscriptions.dispatch(id, update(250.2));

        assertEquals(List.of(250.1, 250.2), prices);
        assertEquals(List.of(bbg.idOf(VOD)), bbg.unsubscribed);
    }
}
