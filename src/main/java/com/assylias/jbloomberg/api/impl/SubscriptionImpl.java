package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.Conflation;
import com.assylias.jbloomberg.api.DataError;
import com.assylias.jbloomberg.api.Field;
import com.assylias.jbloomberg.api.FieldError;
import com.assylias.jbloomberg.api.Status;
import com.assylias.jbloomberg.api.Subscription;
import com.assylias.jbloomberg.api.SubscriptionEvent;
import com.assylias.jbloomberg.api.SubscriptionOptions;
import com.assylias.jbloomberg.api.Timed;
import com.bloomberglp.blpapi.Identity;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * A push subscription: one thread of its own, one event at a time, in order for each security.
 * <p>
 * Between the Bloomberg thread and the consumer's, each security has a lane of its own, where {@link Conflation} is
 * decided and {@link SubscriptionOptions#bufferSize()} counted; one queue says in which order the lanes are served,
 * one entry per event. A lane that drops or merges an update keeps its entries: its later events move up into them, so
 * that a busy security keeps its place rather than going back to the end of the queue. Only updates are ever dropped
 * or merged; any other event is news about the security that nothing later repeats.
 * <p>
 * A consumer that blocks or throws affects nothing but itself: the thread is its own, and an exception is logged and
 * the next event delivered. An error closes the subscription and ends its thread.
 */
final class SubscriptionImpl<T> implements Subscription<T>, Slots.Listener<T> {

    private static final Logger logger = LoggerFactory.getLogger(SubscriptionImpl.class);

    /**
     * How long closing waits for the consumer to be told the end, for one subscription or for all those of a session.
     */
    static final Duration CLOSE_TIMEOUT = Duration.ofSeconds(1);

    /**
     * How long a double's wait for delivery gives the consumer before it fails.
     */
    private static final Duration DELIVERY_TIMEOUT = Duration.ofSeconds(10);

    private final SubscriptionOptions options;
    private final Consumer<SubscriptionEvent<T>> consumer;
    private final Slots<T> slots;
    private final Consumer<AutoCloseable> onClosed;

    /**
     * Guards the lanes and the queue. Never held while the consumer runs, nor while blpapi is called.
     */
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition changed = lock.newCondition();

    /**
     * The lane of each security's current slot.
     */
    private final Map<String, Lane> lanes = new HashMap<>();

    /**
     * The lanes in the order their events are delivered, one entry per queued event.
     */
    private final ArrayDeque<Lane> queue = new ArrayDeque<>();
    private final Thread worker;

    /**
     * How many events the worker has taken off the queue and not yet handed to the consumer, guarded by {@link #lock}.
     */
    private int delivering;
    private boolean closed;

    /**
     * The events of one slot not yet delivered, and what was dropped or merged since its last update was delivered.
     */
    private final class Lane {
        private final Slots<T>.Slot slot;
        private final ArrayDeque<SubscriptionEvent<T>> events = new ArrayDeque<>();
        private int updates;
        private long dropped;
        private Set<Field<?>> carried = Set.of();

        /**
         * How many updates each waiting update replaced under {@link Conflation#LATEST}, counted before it alone.
         */
        private final IdentityHashMap<SubscriptionEvent.Update<T>, Long> replaced = new IdentityHashMap<>();
        private boolean ended;

        private Lane(Slots<T>.Slot slot) {
            this.slot = slot;
        }

        private void clear() {
            events.clear();
            updates = 0;
            dropped = 0;
            carried = Set.of();
            replaced.clear();
        }

        /**
         * Drops the oldest queued update, whose changes and count go to the next update delivered.
         */
        private void dropOldestUpdate() {
            for (Iterator<SubscriptionEvent<T>> it = events.iterator(); it.hasNext(); ) {
                if (it.next() instanceof SubscriptionEvent.Update<T> oldest) {
                    it.remove();
                    updates--;
                    dropped++;
                    carried = union(carried, oldest.changed());
                    return;
                }
            }
        }
    }

    SubscriptionImpl(Snapshots<T> snapshots, SubscriptionOptions options, Consumer<SubscriptionEvent<T>> consumer,
                     Subscriptions subscriptions, @Nullable Identity identity, int number,
                     Consumer<AutoCloseable> onClosed) {
        this.options = options;
        this.consumer = consumer;
        this.onClosed = onClosed;
        this.slots = new Slots<>(snapshots, options, subscriptions, identity, this);
        this.worker = Thread.ofVirtual()
                .name("jbloomberg-subscription-" + number)
                .unstarted(this::deliver);
    }

    /**
     * Starts delivering and subscribes the securities. When they cannot be subscribed, the subscription is closed
     * before the failure is thrown, so that nothing of it is left running.
     */
    void start(Collection<String> securities) {
        worker.start();
        try {
            slots.add(securities);
        } catch (RuntimeException e) {
            close(false);
            throw e;
        }
    }

    @Override
    public Set<String> securities() {
        return slots.securities();
    }

    @Override
    public Status status(String security) {
        return slots.status(security);
    }

    @Override
    public @Nullable T latest(String security) {
        Timed<T> timed = slots.latest(security);
        return timed == null ? null : timed.value();
    }

    @Override
    public @Nullable Timed<T> latestTimed(String security) {
        return slots.latest(security);
    }

    @Override
    public List<FieldError> rejectedFields() {
        return slots.rejectedFields();
    }

    @Override
    public void add(String... securities) {
        add(List.of(securities));
    }

    @Override
    public void add(Collection<String> securities) {
        slots.add(securities);
    }

    @Override
    public void remove(String... securities) {
        remove(List.of(securities));
    }

    @Override
    public void remove(Collection<String> securities) {
        slots.remove(securities);
    }

    @Override
    public void throttle(Duration interval) {
        slots.throttle(interval);
    }

    @Override
    public void onUpdate(Slots<T>.Slot slot, Timed<T> latest, Set<Field<?>> changed) {
        if (options.conflation() == Conflation.CHANGED_ONLY && changed.isEmpty()) return;
        enqueue(slot, new SubscriptionEvent.Update<>(slot.security(), latest.received(), latest.value(),
                changed));
    }

    @Override
    public void onFailed(Slots<T>.Slot slot, DataError error) {
        lock.lock();
        try {
            enqueue(slot, new SubscriptionEvent.StatusChanged<>(slot.security(), new Status.Failed(error)));
            enqueue(slot, new SubscriptionEvent.Failed<>(slot.security(), error));
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void onStatusChange(Slots<T>.Slot slot, Status status) {
        enqueue(slot, new SubscriptionEvent.StatusChanged<>(slot.security(), status));
    }

    @Override
    public void onDataLoss(Slots<T>.Slot slot, long dropped) {
        enqueue(slot, new SubscriptionEvent.Overflow<>(slot.security(), dropped));
    }

    @Override
    public void onEnded(List<Slots<T>.Slot> ending, Runnable detach) {
        lock.lock();
        try {
            detach.run();
            for (Slots<T>.Slot slot : ending) terminate(slot, false);
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Queues the slot's {@link SubscriptionEvent.Terminated} unless it has had its end already. Called under
     * {@link #lock}, once the slot is detached: nothing of it is queued after this.
     */
    private void terminate(Slots<T>.Slot slot, boolean bySession) {
        Lane lane = lanes.get(slot.security());
        if (lane == null || lane.slot != slot) lane = new Lane(slot);
        lanes.remove(slot.security(), lane);
        if (lane.ended) return;
        lane.ended = true;
        lane.events.add(new SubscriptionEvent.Terminated<>(slot.security(), bySession));
        queue.add(lane);
    }

    private void enqueue(Slots<T>.Slot slot, SubscriptionEvent<T> event) {
        lock.lock();
        try {
            if (closed || !slots.isCurrent(slot)) return;
            Lane lane = lanes.get(slot.security());
            if (lane == null || lane.slot != slot) {
                lane = new Lane(slot);
                lanes.put(slot.security(), lane);
            }
            if (lane.ended) return;
            if (event instanceof SubscriptionEvent.Update<T> update) {
                if (options.conflation() == Conflation.LATEST) {
                    if (lane.events.peekLast() instanceof SubscriptionEvent.Update<T> pending) {
                        lane.events.pollLast();
                        SubscriptionEvent.Update<T> merged = new SubscriptionEvent.Update<>(update.security(),
                                update.received(), update.snapshot(),
                                union(pending.changed(), update.changed()));
                        lane.events.addLast(merged);
                        Long before = lane.replaced.remove(pending);
                        lane.replaced.put(merged, (before == null ? 0 : before) + 1);
                        return;
                    }
                } else if (lane.updates >= options.bufferSize()) {
                    lane.dropOldestUpdate();
                    lane.events.addLast(update);
                    lane.updates++;
                    return;
                }
                lane.updates++;
            } else if (event instanceof SubscriptionEvent.Failed<T>) {
                lane.ended = true;
            }
            lane.events.addLast(event);
            queue.add(lane);
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    private static Set<Field<?>> union(Set<Field<?>> a, Set<Field<?>> b) {
        if (a.isEmpty()) return b;
        if (b.isEmpty() || a.containsAll(b)) return a;
        Set<Field<?>> union = new LinkedHashSet<>(a);
        union.addAll(b);
        return Set.copyOf(union);
    }

    private void deliver() {
        while (true) {
            SubscriptionEvent<T> event;
            long overflow = 0;
            lock.lock();
            try {
                while (queue.isEmpty() && !closed) {
                    try {
                        changed.await();
                    } catch (InterruptedException e) {
                        // Only a consumer that left its own thread interrupted gets here; the flag is now clear.
                    }
                }
                if (queue.isEmpty()) return;
                Lane lane = queue.remove();
                event = lane.events.remove();
                if (event instanceof SubscriptionEvent.Update<T> update) {
                    lane.updates--;
                    Long replaced = lane.replaced.remove(update);
                    overflow = lane.dropped + (replaced == null ? 0 : replaced);
                    if (!lane.carried.isEmpty()) {
                        event = new SubscriptionEvent.Update<>(update.security(), update.received(),
                                update.snapshot(), union(lane.carried, update.changed()));
                    }
                    lane.dropped = 0;
                    lane.carried = Set.of();
                }
                delivering++;
            } finally {
                lock.unlock();
            }
            try {
                if (overflow > 0) accept(new SubscriptionEvent.Overflow<>(event.security(), overflow));
                accept(event);
            } finally {
                lock.lock();
                try {
                    delivering--;
                    changed.signalAll();
                } finally {
                    lock.unlock();
                }
            }
        }
    }

    /**
     * Blocks until the consumer has been told everything queued for it so far. A double that delivers a message and
     * then lets its caller assert on what the consumer received waits here; the events go to the consumer on this
     * subscription's own thread, so without it the caller would be reading a list that is still being written.
     *
     * @throws IllegalStateException if the consumer has not been told everything within ten seconds
     */
    void awaitDelivery() {
        awaitDelivery(DELIVERY_TIMEOUT);
    }

    void awaitDelivery(Duration timeout) {
        if (Thread.currentThread() == worker) return;
        long remaining = timeout.toNanos();
        lock.lock();
        try {
            while ((!queue.isEmpty() || delivering > 0) && worker.isAlive()) {
                if (remaining <= 0) {
                    throw new IllegalStateException("The consumer of " + this + " has not been told everything "
                            + "within " + timeout.toMillis() + " ms");
                }
                try {
                    remaining = changed.awaitNanos(remaining);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Gives the consumer an event. An exception is the consumer's failure on that event: it is logged and the next
     * event follows. An error is not: the subscription is closed and the error thrown on, ending this thread.
     */
    private void accept(SubscriptionEvent<T> event) {
        try {
            consumer.accept(event);
        } catch (Error e) {
            logger.error("The consumer of subscription {} threw an error on {}: the subscription is closed",
                    slots.label(), event, e);
            try {
                shut(false);
            } catch (RuntimeException | Error closing) {
                e.addSuppressed(closing);
            }
            throw e;
        } catch (Throwable e) {
            logger.error("The consumer of subscription {} threw on {}", slots.label(), event, e);
        }
        if (Thread.interrupted()) {
            logger.debug("The consumer of subscription {} left its thread interrupted on {}", slots.label(), event);
        }
    }

    /**
     * Unsubscribes everything, discards the updates not delivered yet and lets the consumer see one
     * {@link SubscriptionEvent.Terminated} per security.
     * <p>
     * Blocks until the consumer has been told, or for one second, whichever comes first. Closing from inside the
     * consumer's own callback ("stop after this one") does not wait, since the thread it would wait for is the one
     * calling. A call made while another is closing it waits in the same way.
     */
    @Override
    public void close() {
        close(false);
    }

    void close(boolean bySession) {
        shut(bySession);
        awaitClosed(System.nanoTime() + CLOSE_TIMEOUT.toNanos());
    }

    /**
     * Unsubscribes everything and queues the ends, without waiting for the consumer.
     */
    void shut(boolean bySession) {
        boolean[] first = new boolean[1];
        slots.close((ending, detach) -> {
            lock.lock();
            try {
                detach.run();
                if (closed) return;
                closed = true;
                first[0] = true;
                discardUpdates();
                for (Slots<T>.Slot slot : ending) terminate(slot, bySession);
                lanes.clear();
                changed.signalAll();
            } finally {
                lock.unlock();
            }
        });
        if (first[0]) onClosed.accept(this);
    }

    /**
     * Takes every update out of the queue, keeping the other events in their order. Called under {@link #lock}.
     */
    private void discardUpdates() {
        IdentityHashMap<Lane, Iterator<SubscriptionEvent<T>>> cursors = new IdentityHashMap<>();
        List<Lane> keptLanes = new ArrayList<>();
        List<SubscriptionEvent<T>> keptEvents = new ArrayList<>();
        for (Lane lane : queue) {
            SubscriptionEvent<T> event = cursors.computeIfAbsent(lane, l -> List.copyOf(l.events).iterator()).next();
            if (event instanceof SubscriptionEvent.Update<T>) continue;
            keptLanes.add(lane);
            keptEvents.add(event);
        }
        cursors.keySet().forEach(Lane::clear);
        queue.clear();
        for (int i = 0; i < keptLanes.size(); i++) {
            keptLanes.get(i).events.add(keptEvents.get(i));
            queue.add(keptLanes.get(i));
        }
    }

    /**
     * Waits until the consumer has been told the end, or until the deadline, a {@link System#nanoTime()} value.
     */
    void awaitClosed(long deadline) {
        if (Thread.currentThread() == worker) return;
        try {
            long remaining = deadline - System.nanoTime();
            if (remaining > 0) worker.join(Duration.ofNanos(remaining));
            if (worker.isAlive()) {
                logger.warn("The consumer of {} is still busy {} ms after closing", this, CLOSE_TIMEOUT.toMillis());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public String toString() {
        return "Subscription<" + slots.label() + ">" + securities();
    }
}
