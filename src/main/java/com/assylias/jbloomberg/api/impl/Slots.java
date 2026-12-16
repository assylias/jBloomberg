package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.BloombergException;
import com.assylias.jbloomberg.api.DataError;
import com.assylias.jbloomberg.api.Field;
import com.assylias.jbloomberg.api.FieldError;
import com.assylias.jbloomberg.api.Status;
import com.assylias.jbloomberg.api.SubscriptionOptions;
import com.assylias.jbloomberg.api.Timed;
import com.bloomberglp.blpapi.CorrelationID;
import com.bloomberglp.blpapi.Identity;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;

/**
 * The state of a subscription: one slot per security holding its running snapshot, its status, its latest complete
 * record and the fields it reads as null, and the Bloomberg subscriptions behind them.
 * <p>
 * Messages are applied on the Bloomberg thread and published to readers by a single volatile store per security.
 *
 * @param <T> the record type
 */
final class Slots<T> implements Subscriptions.Sink {

    private static final Logger logger = LoggerFactory.getLogger(Slots.class);

    /**
     * What the owner does with a slot's news. Each call names the slot it comes from: a slot that is no longer
     * {@link #isCurrent current} has been removed, and its news comes too late to be passed on.
     */
    interface Listener<T> {
        void onUpdate(Slots<T>.Slot slot, Timed<T> latest, Set<Field<?>> changed);

        /**
         * The security's status changed, other than a live one's time of last update and other than to
         * {@link Status.Failed}, which {@link #onFailed} tells.
         */
        void onStatusChange(Slots<T>.Slot slot, Status status);

        /**
         * The security failed and will receive nothing more. Its status is now {@link Status.Failed} with that error:
         * the owner passes on the status change and the failure in one step, so that no end of the slot comes between
         * them.
         */
        void onFailed(Slots<T>.Slot slot, DataError error);

        /**
         * blpapi dropped that many messages of the security before they were read, or an unknown number when 0.
         */
        void onDataLoss(Slots<T>.Slot slot, long dropped);

        /**
         * The caller ends these slots: {@code detach} takes them out of this subscription, and the owner runs it
         * together with telling the consumer, so that no news of a slot can be passed on after its end. Called on the
         * caller's thread, never on the Bloomberg thread.
         */
        void onEnded(List<Slots<T>.Slot> ending, Runnable detach);
    }

    /**
     * The options of the securities watched and of those added. Written under {@link #membership}.
     */
    private volatile SubscriptionOptions options;
    private final Subscriptions subscriptions;
    private final @Nullable Identity identity;
    private final Snapshots<T> snapshots;
    private final Listener<T> listener;

    private final Map<String, CorrelationID> ids = new ConcurrentHashMap<>();
    private final Map<String, Slot> slots = new ConcurrentHashMap<>();

    /**
     * The position at which each security was added, written under {@link #membership}, read by anyone.
     */
    private final Map<String, Long> positions = new ConcurrentHashMap<>();
    private long added;

    /**
     * Held while securities are added or removed and while the subscription closes, so that two threads managing one
     * subscription each find it as the other left it. Never taken on the Bloomberg thread, and never by a thread that
     * holds the owner's queue lock.
     */
    private final ReentrantLock membership = new ReentrantLock();

    /**
     * Held while a security fails, from its status to its being forgotten, and while an add picks the securities not
     * watched yet, so that an add finds a failing security either still watched, its failure coming after the add, or
     * failed, told and forgotten. Taken on the Bloomberg thread: held for nothing longer, and while held, no lock is
     * taken but the owner's queue lock.
     */
    private final ReentrantLock failing = new ReentrantLock();
    private volatile boolean closed;

    Slots(Snapshots<T> snapshots, SubscriptionOptions options, Subscriptions subscriptions, @Nullable Identity identity,
          Listener<T> listener) {
        this.options = options;
        this.subscriptions = subscriptions;
        this.identity = identity;
        this.snapshots = snapshots;
        this.listener = listener;
    }

    String label() {
        return snapshots.label();
    }

    /**
     * Subscribes the securities not already watched. Watching one twice is a no-op, not an error. A security that has
     * failed is no longer watched and is subscribed afresh, even while its failure is being passed on: the add waits
     * until it has been. When Bloomberg refuses the call, nothing is added.
     */
    void add(Collection<String> securities) {
        if (closed) throw new IllegalStateException("Closed");
        Set<String> requested = new LinkedHashSet<>(Requests.securities(securities));
        try {
            membership.lockInterruptibly();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BloombergException("Interrupted while waiting to subscribe", e);
        }
        try {
            if (closed) throw new IllegalStateException("Closed");
            Set<String> toAdd = new LinkedHashSet<>(requested);
            // Not in the middle of a failure, which this waits for: a failing security stays in ids after it reads
            // failed and its consumer may have been told, so it would be skipped; and were it taken as not watched
            // then, its new slot could replace the failing one before the failure is passed on, which drops it.
            failing.lock();
            try {
                toAdd.removeAll(ids.keySet());
            } finally {
                failing.unlock();
            }
            if (toAdd.isEmpty()) return;
            Map<String, @Nullable Slot> previous = new LinkedHashMap<>();
            toAdd.forEach(security -> {
                positions.put(security, added++);
                previous.put(security, slots.put(security, new Slot(security)));
            });
            try {
                subscriptions.subscribe(toAdd, snapshots.fieldNames(), options, identity, this);
            } catch (RuntimeException e) {
                toAdd.forEach(positions::remove);
                previous.forEach((security, slot) -> {
                    if (slot == null) {
                        slots.remove(security);
                    } else {
                        slots.put(security, slot);
                    }
                });
                throw e;
            }
        } finally {
            membership.unlock();
        }
    }

    /**
     * Gives every security watched, and those added from now on, a new throttle. When Bloomberg refuses the call,
     * nothing changes.
     */
    void throttle(Duration interval) {
        SubscriptionOptions changed = options.throttle(interval);
        if (closed) throw new IllegalStateException("Closed");
        try {
            membership.lockInterruptibly();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BloombergException("Interrupted while waiting to change the throttle", e);
        }
        try {
            if (closed) throw new IllegalStateException("Closed");
            if (changed.equals(options)) return;
            Map<String, CorrelationID> watched = new LinkedHashMap<>(ids);
            if (!watched.isEmpty()) {
                subscriptions.rethrottle(watched, snapshots.fieldNames(), changed, identity, this);
            }
            options = changed;
        } finally {
            membership.unlock();
        }
    }

    /**
     * Records the correlation id of a security, unless the security has failed while it moved to another Bloomberg
     * subscription: it is no longer watched, and leaves that one at its first message.
     */
    @Override
    public void joined(String security, CorrelationID id) {
        Slot slot = slots.get(security);
        if (slot != null && slot.status instanceof Status.Failed) return;
        ids.put(security, id);
    }

    /**
     * Stops watching the securities. The owner is told of each one still watched, so that its consumer sees it end; a
     * security that has failed has had its end already.
     *
     * @throws NullPointerException if the collection or one of its securities is null, before anything is removed
     */
    void remove(Collection<String> securities) {
        List<String> removing = new ArrayList<>(securities.size());
        for (String security : securities) {
            removing.add(Objects.requireNonNull(security, "The list of securities must not contain null strings"));
        }
        membership.lock();
        try {
            Map<String, CorrelationID> removed = drain(removing);
            listener.onEnded(slotsOf(removed.keySet()), () -> removing.forEach(slots::remove));
            subscriptions.unsubscribe(this, removed.values());
        } finally {
            membership.unlock();
        }
    }

    /**
     * Takes the securities out of the watched ones, each by one caller only.
     */
    private Map<String, CorrelationID> drain(Collection<String> securities) {
        Map<String, CorrelationID> drained = new LinkedHashMap<>();
        for (String security : securities) {
            CorrelationID id = ids.remove(security);
            if (id != null) {
                drained.put(security, id);
                positions.remove(security);
            }
        }
        return drained;
    }

    private List<Slot> slotsOf(Collection<String> securities) {
        List<Slot> found = new ArrayList<>();
        for (String security : securities) {
            Slot slot = slots.get(security);
            if (slot != null) found.add(slot);
        }
        return found;
    }

    /**
     * Whether the slot is still its security's slot in this subscription: false once the security has been removed,
     * added again, or the subscription closed.
     */
    boolean isCurrent(Slot slot) {
        return slots.get(slot.security) == slot;
    }

    Set<String> securities() {
        List<String> listed = new ArrayList<>(ids.keySet());
        listed.sort(Comparator.comparingLong(security -> positions.getOrDefault(security, Long.MAX_VALUE)));
        return Collections.unmodifiableSet(new LinkedHashSet<>(listed));
    }

    Status status(String security) {
        Slot slot = slots.get(security);
        return slot == null ? new Status.NotSubscribed() : slot.status;
    }

    List<FieldError> rejectedFields() {
        List<FieldError> all = new ArrayList<>();
        for (Slot slot : slots.values()) all.addAll(slot.rejected.values());
        return List.copyOf(all);
    }

    @Nullable Timed<T> latest(String security) {
        Slot slot = slots.get(security);
        return slot == null ? null : slot.latest.get();
    }

    /**
     * Applies one message to the security's slot.
     *
     * @return false when the security has failed or is no longer watched, so that this consumer leaves its Bloomberg
     * subscription
     */
    @Override
    public boolean onMessage(String security, SubscriptionMessage message) {
        Slot slot = slots.get(security);
        if (slot == null || closed) return false;
        if (slot.status instanceof Status.Failed) return false;
        Long dropped = message.dropped();
        if (dropped != null) {
            listener.onDataLoss(slot, dropped);
            return true;
        }
        SubscriptionMessage.Streams streams = message.streams();
        if (streams != null) {
            if (streams == SubscriptionMessage.Streams.DEACTIVATED) {
                disconnect(slot, message.received());
            } else {
                reconnect(slot);
            }
            return true;
        }
        if (message.isError()) {
            fail(slot, message.errorFor(security));
            return false;
        }
        if (message.started() || message.isRejection()) {
            refuse(slot, message.rejections());
            return true;
        }
        Snapshots.Merged<T> merged = slot.state.apply(message.fields(), message.beforeSummary());
        DataError failure = merged.failure();
        if (failure != null) {
            fail(slot, failure);
            return false;
        }
        for (FieldError error : merged.unconvertible()) slot.rejected.putIfAbsent(error.field(), error);
        // A message that carried nothing this record declares, after the security's first, one meant for another
        // consumer of the same subscription, says nothing about this security: a live one stays live, a
        // disconnected one disconnected.
        T snapshot = merged.snapshot();
        if (snapshot == null) return true;
        slot.beforeTheOutage = null;
        Timed<T> timed = new Timed<>(security, message.received(), snapshot);
        slot.latest.set(timed);
        changeStatus(slot, new Status.Live(message.received()));
        listener.onUpdate(slot, timed, merged.changed());
        return true;
    }

    /**
     * Takes in the fields Bloomberg refused. A field this record does not declare was asked for by another consumer of
     * the same subscription: a refusal of it is not this one's to see. A declared one reads null, and the other fields
     * keep updating.
     */
    private void refuse(Slot slot, List<SubscriptionMessage.Rejection> rejections) {
        for (SubscriptionMessage.Rejection rejection : rejections) {
            if (rejection.fieldId().isEmpty()) {
                logger.warn("{}: Bloomberg refused a field of {} without naming it: {}", label(), slot.security,
                        rejection.info());
                continue;
            }
            for (Field<?> field : snapshots.fieldsNamed(rejection.fieldId())) {
                slot.rejected.putIfAbsent(field, rejection.forSecurity(slot.security, field));
            }
        }
    }

    /**
     * Ends a security for this consumer, once: what it read as null is forgotten, the consumer is told, and only then
     * is it no longer watched, so that a remove in between still finds it and the security ends by its failure. All of
     * it under {@link #failing}, so that an add in between waits for the end and then subscribes the security afresh.
     */
    private void fail(Slot slot, DataError error) {
        if (slot.status instanceof Status.Failed) return;
        failing.lock();
        try {
            slot.rejected.clear();
            slot.status = new Status.Failed(error);
            listener.onFailed(slot, error);
            ids.remove(slot.security);
        } finally {
            failing.unlock();
        }
    }

    /**
     * Sets a security's status and tells the owner when it changed, other than a live security's time of last update
     * moving on.
     */
    private void changeStatus(Slot slot, Status status) {
        Status previous = slot.status;
        slot.status = status;
        if (previous.equals(status) || (previous instanceof Status.Live && status instanceof Status.Live)) return;
        listener.onStatusChange(slot, status);
    }

    /**
     * Marks a security as disconnected, remembering the status it had so that Bloomberg serving it again can give it
     * back; the last snapshot stays readable.
     */
    private void disconnect(Slot slot, Instant since) {
        Status status = slot.status;
        if (status instanceof Status.Failed || status instanceof Status.Disconnected) return;
        slot.beforeTheOutage = status;
        changeStatus(slot, new Status.Disconnected(since));
    }

    /**
     * Gives a security that has heard nothing since the outage the status it had before it, with the time of the
     * snapshot it was carrying then, so that a consumer reading an illiquid security sees how old its data is rather
     * than an outage that is over. A security that has had a message since is left as that message left it.
     */
    private void reconnect(Slot slot) {
        Status beforeTheOutage = slot.beforeTheOutage;
        if (beforeTheOutage == null || !(slot.status instanceof Status.Disconnected)) return;
        slot.beforeTheOutage = null;
        changeStatus(slot, beforeTheOutage);
    }

    /**
     * Unsubscribes everything and forgets every security, which reads as not subscribed from then on. An add under
     * way finishes first, so what it added ends with the rest; an add after this throws.
     *
     * @param end told the slots still watched and how to detach every slot, as {@link Listener#onEnded} is; told
     *            none when the subscription was closed already
     */
    void close(BiConsumer<List<Slot>, Runnable> end) {
        membership.lock();
        try {
            closed = true;
            Map<String, CorrelationID> all = drain(List.copyOf(ids.keySet()));
            end.accept(slotsOf(all.keySet()), slots::clear);
            subscriptions.unsubscribe(this, all.values());
        } finally {
            membership.unlock();
        }
    }

    /**
     * One security's slot: its running state, written only from the Bloomberg thread, and the last snapshot,
     * published to readers by a single volatile store.
     */
    final class Slot {
        private final String security;
        private final Snapshots<T>.State state;
        private final AtomicReference<@Nullable Timed<T>> latest = new AtomicReference<>();
        private volatile Status status;

        /**
         * The fields of nullable components Bloomberg refused or sent a value for that they cannot hold, each once.
         */
        private final Map<Field<?>, FieldError> rejected = new ConcurrentHashMap<>();

        /**
         * The status this security had when the connection went down, given back when it comes back up.
         */
        private volatile @Nullable Status beforeTheOutage;

        private Slot(String security) {
            this.security = security;
            this.state = snapshots.newState(security);
            this.status = new Status.Pending();
        }

        String security() {
            return security;
        }
    }
}
