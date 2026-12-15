package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.BloombergException;
import com.assylias.jbloomberg.api.Field;
import com.assylias.jbloomberg.api.SubscriptionOptions;
import com.bloomberglp.blpapi.CorrelationID;
import com.bloomberglp.blpapi.Identity;
import com.bloomberglp.blpapi.Session;
import com.bloomberglp.blpapi.SubscriptionList;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The session's subscriptions: one Bloomberg subscription per security, shared by every consumer that watches it, and
 * the blpapi calls that start, enlarge and stop them.
 * <p>
 * A subscription carries the union of its subscribers' fields. A consumer whose fields are all asked for already joins
 * without a word to Bloomberg; one that needs more causes a single {@code resubscribe} of that subscription under the
 * same correlation id, since Bloomberg sends a tick only when it changes a field the subscription asked for. The last
 * consumer to leave unsubscribes it. The union never shrinks while the subscription lives: a field asked for by a
 * consumer that has left keeps coming, and is dropped by the consumers that do not declare it.
 * <p>
 * Bloomberg paints the initial summary once, for the first consumer. So that a consumer joining later starts from the
 * same values as one alone would, each subscription keeps the last value it received of every field it asks for, the
 * fields Bloomberg refused and whether its streams are stopped, and replays them to the newcomer. The newcomer is added
 * and replayed to under the subscription's own lock, which the dispatch of every message also takes, so a message is
 * either in the replay or delivered after it, never both nor lost. No blpapi call is made under that lock.
 * <p>
 * A subscription Bloomberg ends is retired at once: a consumer that comes after it gets a subscription of its own, and
 * one that had already chosen it is told of the end.
 * <p>
 * Every message is handed to each subscriber's slots in turn, so each keeps its own snapshot, status, conflation and
 * buffer, and none of them can hold up another: what a slow consumer does with a message happens on its own thread.
 * <p>
 * Locks are taken in one order: a subscription's slots, then {@link #lock}, then a subscription's own lock, then the
 * lock a consumer's security fails under, then a consumer's queue. The dispatch takes only the last three, and
 * {@link #lock} only when nobody holds it: it takes a consumer whose security has failed off the subscription itself,
 * and a subscription it leaves without consumers is retired by whichever thread holds {@link #lock} next, so that the
 * dispatch never waits for a blpapi call made under it. Nothing waits for {@link #lock} while holding a subscription's
 * own lock.
 */
final class Subscriptions {

    private static final Logger logger = LoggerFactory.getLogger(Subscriptions.class);

    /**
     * Receives the messages of one security.
     */
    interface Sink {
        /**
         * Receives one message of a security.
         *
         * @return false when the sink no longer wants the security, which has failed for it or which it no longer
         * watches: it is taken off the subscription, and the subscription unsubscribed when nobody else watches it
         */
        boolean onMessage(String security, SubscriptionMessage message);

        /**
         * Told the correlation id of a security this sink is joining, before it receives anything for it.
         */
        default void joined(String security, CorrelationID id) {
        }
    }

    /**
     * What makes two consumers share one subscription: the same security, the same option string and the same
     * identity. A different throttle is a different option string, since the throttle changes what Bloomberg sends and
     * no thinning on this side would reproduce it; a different identity is a different entitlement, and Bloomberg is
     * told which identity a subscription belongs to when it starts.
     */
    private record Key(String security, List<String> options, @Nullable Identity identity) {}

    /**
     * One Bloomberg subscription: the correlation id it is known by, the fields Bloomberg was asked for, its
     * subscribers and what it has received that a newcomer needs.
     */
    private static final class Shared {

        /**
         * What it is shared by. Written under {@link Subscriptions#lock}, when a throttle change resubscribes it with
         * other options; its security and identity never change.
         */
        private volatile Key key;
        private final CorrelationID correlationId = new CorrelationID();

        /**
         * The fields Bloomberg was asked for by a call it accepted. Guarded by {@link Subscriptions#lock}.
         */
        private List<String> fields;

        /**
         * The fields whose last value is kept, by their normalised name: widened before a call that asks for more, so
         * that the summary Bloomberg paints after it is kept too.
         */
        private volatile Set<String> kept;

        /**
         * The subscribers, or null once the last one has left and the subscription is retired.
         */
        private final AtomicReference<@Nullable List<Sink>> subscribers = new AtomicReference<>(List.of());

        /**
         * Consumers that have chosen this subscription and not joined it yet: it is not retired while there are any.
         */
        private final AtomicInteger joining = new AtomicInteger();

        /**
         * Resubscriptions Bloomberg has not started yet.
         */
        private final AtomicInteger swaps = new AtomicInteger();

        private final ReentrantLock lock = new ReentrantLock();

        // Guarded by lock.
        private final Map<String, Object> values = new LinkedHashMap<>();
        private final Map<String, SubscriptionMessage.Rejection> rejections = new LinkedHashMap<>();
        private @Nullable Instant lastReceived;
        private @Nullable Instant deactivatedSince;
        private boolean swapExpected;
        private boolean swapping;

        /**
         * The message by which Bloomberg ended this subscription, or null while it serves it. Written under lock.
         */
        private volatile @Nullable SubscriptionMessage failure;

        private Shared(Key key, Collection<String> fields) {
            this.key = key;
            this.fields = List.copyOf(new LinkedHashSet<>(fields));
            this.kept = kept(this.fields);
        }

        private com.bloomberglp.blpapi.Subscription asSubscription(Collection<String> fields) {
            return asSubscription(key, fields);
        }

        private com.bloomberglp.blpapi.Subscription asSubscription(Key key, Collection<String> fields) {
            return new com.bloomberglp.blpapi.Subscription(key.security(), List.copyOf(fields), key.options(),
                    correlationId);
        }

        /**
         * Takes in one message.
         *
         * @return false for the two messages of a swap of streams, which are not passed on
         */
        private boolean receive(SubscriptionMessage message) {
            SubscriptionMessage.Streams streams = message.streams();
            if (message.started()) {
                // Resubscribed, a subscription is started again, its streams are stopped and started once each, and
                // the summary is painted again: the pair says a stream was swapped, not that the subscription stopped
                // being served. So the first stop after the start of a resubscription, and the start after it, are
                // the swap, whatever reason Bloomberg words them with; a stop before that start is an outage. Seen
                // with the Desktop API, blpapi 3.26.10.1, November 2026;
                // SubscriptionBehaviourTest.aResubscriptionStopsAndStartsTheStreamsOnceThenPaintsTheSummaryAgain
                // checks it again. A resubscription asked for while the connection is down is neither started nor
                // swapped once it is back, so a count of resubscriptions alone would take the next outage for a swap:
                // seen with the Desktop API, blpapi 3.26.10.1, November 2026, a terminal logged out and back in;
                // OutageBehaviourTest.subscribingAndResubscribingDuringALogout checks it again. A resubscription asked
                // for before the subscription has started is started and swapped on its own, after the subscription is
                // started and its streams activated; two resubscriptions in a row are started and swapped one after
                // the other, never interleaved. Seen with the Desktop API, blpapi 3.26.10.1, December 2026;
                // QuickResubscriptionFactsTest checks it again.
                if (swaps.getAndUpdate(n -> Math.max(0, n - 1)) > 0) swapExpected = true;
            } else if (streams == SubscriptionMessage.Streams.DEACTIVATED) {
                if (swapExpected) {
                    swapExpected = false;
                    swapping = true;
                    return false;
                }
                if (deactivatedSince == null) deactivatedSince = message.received();
                return true;
            }
            if (streams == SubscriptionMessage.Streams.ACTIVATED) {
                if (swapping) {
                    swapping = false;
                    return false;
                }
                deactivatedSince = null;
                return true;
            }
            if (message.isError()) {
                failure = message;
            } else if (message.started() || message.isRejection()) {
                for (SubscriptionMessage.Rejection rejection : message.rejections()) {
                    rejections.putIfAbsent(rejection.fieldId(), rejection);
                }
            } else if (message.dropped() == null) {
                Set<String> keep = kept;
                message.fields().forEach((name, value) -> {
                    if (keep.contains(Field.normalise(name))) values.put(name, value);
                });
                lastReceived = message.received();
            }
            return true;
        }

        /**
         * What a newcomer is told: the fields Bloomberg refused, the last value of each field, and that the streams
         * are stopped when they are.
         *
         * @param beforeSummary whether the newcomer's fields made this subscription ask Bloomberg for more, so that
         *                      Bloomberg paints its summary again
         */
        private List<SubscriptionMessage> replay(boolean beforeSummary) {
            List<SubscriptionMessage> replay = new ArrayList<>(3);
            Instant received = lastReceived;
            if (!rejections.isEmpty()) {
                replay.add(SubscriptionMessage.rejected(List.copyOf(rejections.values()),
                        received == null ? Instant.now() : received));
            }
            if (received != null && !values.isEmpty()) {
                replay.add(SubscriptionMessage.held(new LinkedHashMap<>(values), received, beforeSummary));
            }
            Instant since = deactivatedSince;
            if (since != null) replay.add(SubscriptionMessage.streams(SubscriptionMessage.Streams.DEACTIVATED, since));
            return replay;
        }
    }

    private final Session session;

    /**
     * Held while the subscriptions are looked up and Bloomberg is asked to start or enlarge them, so that what a
     * subscription asks for is what Bloomberg was told; and while consumers leave. Interruptible where a consumer
     * waits for it, and never held by a thread that holds a subscription's own lock.
     */
    private final ReentrantLock lock = new ReentrantLock();
    private final Map<Key, Shared> subscriptions = new ConcurrentHashMap<>();
    private final Map<CorrelationID, Shared> byCorrelationId = new ConcurrentHashMap<>();

    /**
     * Subscriptions the dispatch has left without consumers, to retire under {@link #lock} unless one joins them first.
     */
    private final Set<Shared> emptied = ConcurrentHashMap.newKeySet();

    /**
     * When the session's connection went down, or null while it is up.
     */
    private volatile @Nullable Instant down;

    Subscriptions(Session session) {
        this.session = session;
    }

    /**
     * The identity the subscription under that correlation id was made as, or null for the session's own or an
     * unknown subscription.
     */
    @Nullable Identity identityOf(CorrelationID correlationId) {
        Shared subscription = byCorrelationId.get(correlationId);
        return subscription == null ? null : subscription.key.identity();
    }

    /**
     * Routes one message to every consumer watching that security. A message whose correlation id is unknown, a late
     * one for a subscription that has just been closed, is dropped.
     * <p>
     * Called on Bloomberg's dispatcher thread. The session never installs an {@code EventDispatcher}, so blpapi uses
     * its default, which is one thread: that is what lets a security's running snapshot
     * ({@link Snapshots.State}) be updated without a lock of its own. Giving the session a multi-threaded dispatcher
     * would break that, so it is not an option {@link com.assylias.jbloomberg.api.Connection} offers.
     */
    void dispatch(CorrelationID correlationId, SubscriptionMessage message) {
        Shared subscription = byCorrelationId.get(correlationId);
        if (subscription == null) {
            logger.trace("No subscription for correlation id {}", correlationId);
            return;
        }
        boolean ended;
        boolean nobodyLeft = false;
        subscription.lock.lock();
        try {
            if (subscription.failure != null) return;
            if (!subscription.receive(message)) return;
            ended = subscription.failure != null;
            List<Sink> subscribers = subscription.subscribers.get();
            if (subscribers != null) {
                List<Sink> leaving = new ArrayList<>();
                for (Sink sink : subscribers) {
                    if (!hand(sink, subscription.key.security(), message)) leaving.add(sink);
                }
                if (!leaving.isEmpty()) nobodyLeft = drop(subscription, leaving);
            }
        } finally {
            subscription.lock.unlock();
        }
        if (ended) {
            retire(subscription);
            return;
        }
        if (nobodyLeft) {
            emptied.add(subscription);
            settle();
        }
    }

    /**
     * Takes consumers off a subscription without retiring it, which only a holder of {@link #lock} may do.
     *
     * @return true when nobody is left on it
     */
    private static boolean drop(Shared subscription, List<Sink> leaving) {
        List<Sink> rest = subscription.subscribers.updateAndGet(subscribers -> {
            if (subscribers == null) return null;
            List<Sink> all = new ArrayList<>(subscribers);
            all.removeAll(leaving);
            return List.copyOf(all);
        });
        return rest != null && rest.isEmpty();
    }

    /**
     * Retires the subscriptions the dispatch has left without consumers, unless one has joined them since, and
     * unsubscribes them. Does nothing while another thread holds {@link #lock}, which does it once it lets go: so is
     * called after every release of {@link #lock}.
     */
    // emptied is a concurrent set, which tolerates removal while it is iterated
    @SuppressWarnings("ModifyCollectionInEnhancedForLoop")
    private void settle() {
        while (!emptied.isEmpty() && !lock.isHeldByCurrentThread() && lock.tryLock()) {
            List<Shared> retired = new ArrayList<>();
            try {
                for (Shared subscription : emptied) {
                    emptied.remove(subscription);
                    List<Sink> subscribers = subscription.subscribers.get();
                    if (subscribers == null || !subscribers.isEmpty() || subscription.joining.get() > 0) continue;
                    if (!subscription.subscribers.compareAndSet(subscribers, null)) continue;
                    subscriptions.remove(subscription.key, subscription);
                    byCorrelationId.remove(subscription.correlationId, subscription);
                    if (subscription.failure == null) retired.add(subscription);
                }
            } finally {
                lock.unlock();
            }
            unsubscribe(retired);
        }
    }

    /**
     * Hands a message to one consumer. A consumer turns what it cannot take into news for itself; should it throw
     * anyway, the others still get the message.
     *
     * @return false when the consumer leaves the subscription
     */
    private static boolean hand(Sink sink, String security, SubscriptionMessage message) {
        try {
            return sink.onMessage(security, message);
        } catch (RuntimeException e) {
            logger.error("Could not hand {} of {} to a consumer", message, security, e);
            return true;
        }
    }

    /**
     * The session's connection went down: no subscription is served until Bloomberg says it is again, each with its
     * own {@code SubscriptionStreamsActivated}. Every consumer is told now, and a consumer that joins or starts a
     * subscription during the outage starts disconnected, as one subscribed before it is. A swap of streams under way
     * ends with the connection: the next start of the streams ends the outage.
     */
    void connectionDown(Instant since) {
        down = since;
        SubscriptionMessage stopped = SubscriptionMessage.streams(SubscriptionMessage.Streams.DEACTIVATED, since);
        for (Shared subscription : byCorrelationId.values()) {
            subscription.lock.lock();
            try {
                subscription.swapExpected = false;
                subscription.swapping = false;
                if (subscription.failure != null || subscription.deactivatedSince != null) continue;
                subscription.deactivatedSince = since;
                List<Sink> subscribers = subscription.subscribers.get();
                if (subscribers != null) {
                    for (Sink sink : subscribers) hand(sink, subscription.key.security(), stopped);
                }
            } finally {
                subscription.lock.unlock();
            }
        }
    }

    /**
     * The session's connection is back. Nothing is given back here: a subscription is served again when Bloomberg
     * says so of it.
     */
    void connectionUp() {
        // Bloomberg reactivates each subscription's streams on its own, after the connection: a second and a half
        // after SessionConnectionUp, followed by a new initial summary, and a subscription asked for while the
        // connection was down is started then. Seen with the Desktop API, blpapi 3.26.10.1, November 2026, a terminal
        // logged out and back in; OutageBehaviourTest.withAutoRestart checks it again.
        down = null;
    }

    /**
     * Forgets a subscription Bloomberg has ended, so that the next consumer of that security starts a new one.
     */
    private void retire(Shared subscription) {
        subscriptions.remove(subscription.key, subscription);
        byCorrelationId.remove(subscription.correlationId, subscription);
        unsubscribe(List.of(subscription));
    }

    /**
     * Subscribes the securities for one consumer, joining the subscription each security already has when there is
     * one. Bloomberg is asked for the union of every subscriber's fields. Either every security is subscribed or, when
     * Bloomberg refuses the call, none is and nothing is left behind.
     *
     * @return the correlation id of each security
     */
    Map<String, CorrelationID> subscribe(Collection<String> securities, List<String> fields,
                                         SubscriptionOptions options, @Nullable Identity identity, Sink sink) {
        List<String> subscriptionOptions = options(options);
        Map<String, Shared> chosen = new LinkedHashMap<>();
        Set<Shared> repainted = new LinkedHashSet<>();
        try {
            lock.lockInterruptibly();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BloombergException("Interrupted while waiting to subscribe", e);
        }
        try {
            List<Shared> started = new ArrayList<>();
            Map<Shared, List<String>> enlarged = new LinkedHashMap<>();
            for (String security : securities) {
                Key key = new Key(security, subscriptionOptions, identity);
                Shared subscription = subscriptions.get(key);
                if (subscription == null || subscription.failure != null) {
                    subscription = new Shared(key, fields);
                    subscription.deactivatedSince = down;
                    started.add(subscription);
                } else {
                    Set<String> wider = new LinkedHashSet<>(subscription.fields);
                    if (wider.addAll(fields)) enlarged.put(subscription, List.copyOf(wider));
                }
                chosen.put(security, subscription);
            }
            for (Shared subscription : chosen.values()) subscription.joining.incrementAndGet();
            for (Shared subscription : started) {
                subscriptions.put(subscription.key, subscription);
                byCorrelationId.put(subscription.correlationId, subscription);
            }
            enlarged.forEach((subscription, wider) -> {
                subscription.kept = kept(wider);
                subscription.swaps.incrementAndGet();
            });
            boolean startedInBloomberg = false;
            try {
                if (!started.isEmpty()) {
                    SubscriptionList list = new SubscriptionList();
                    for (Shared subscription : started) list.add(subscription.asSubscription(subscription.fields));
                    session.subscribe(list, identity);
                }
                startedInBloomberg = true;
                if (!enlarged.isEmpty()) {
                    // One call for every subscription that grew, under the correlation id Bloomberg already knows it by.
                    SubscriptionList list = new SubscriptionList();
                    enlarged.forEach((subscription, wider) -> list.add(subscription.asSubscription(wider)));
                    session.resubscribe(list);
                }
            } catch (IOException | RuntimeException e) {
                for (Shared subscription : chosen.values()) subscription.joining.decrementAndGet();
                for (Shared subscription : started) {
                    subscriptions.remove(subscription.key, subscription);
                    byCorrelationId.remove(subscription.correlationId, subscription);
                }
                if (startedInBloomberg) unsubscribe(started);
                enlarged.keySet().forEach(subscription -> {
                    subscription.kept = kept(subscription.fields);
                    subscription.swaps.getAndUpdate(n -> Math.max(0, n - 1));
                });
                throw new BloombergException("Could not complete the subscription request", e);
            }
            enlarged.forEach((subscription, wider) -> subscription.fields = wider);
            repainted.addAll(enlarged.keySet());
        } finally {
            lock.unlock();
            settle();
        }
        Map<String, CorrelationID> ids = new LinkedHashMap<>();
        List<CorrelationID> left = new ArrayList<>();
        chosen.forEach((security, subscription) -> {
            if (!join(subscription, security, sink, repainted.contains(subscription))) {
                left.add(subscription.correlationId);
            }
            ids.put(security, subscription.correlationId);
        });
        unsubscribe(sink, left);
        return ids;
    }

    /**
     * Adds a consumer to a subscription it has chosen and tells it what the subscription holds, or that Bloomberg has
     * ended it in the meantime.
     *
     * @param repainted whether the consumer's fields made the subscription ask Bloomberg for more, so that Bloomberg
     *                  paints its summary again
     * @return false when what it was told failed the security for it, so that it leaves again
     */
    private static boolean join(Shared subscription, String security, Sink sink, boolean repainted) {
        boolean stays = true;
        subscription.lock.lock();
        try {
            sink.joined(security, subscription.correlationId);
            SubscriptionMessage failure = subscription.failure;
            if (failure != null) {
                hand(sink, security, failure);
                return true;
            }
            subscription.subscribers.updateAndGet(subscribers -> {
                List<Sink> all = new ArrayList<>(java.util.Objects.requireNonNull(subscribers, "retired while joined"));
                if (!all.contains(sink)) all.add(sink);
                return List.copyOf(all);
            });
            for (SubscriptionMessage message : subscription.replay(repainted)) {
                if (stays) stays = hand(sink, security, message);
            }
        } finally {
            subscription.joining.decrementAndGet();
            subscription.lock.unlock();
        }
        return stays;
    }

    /**
     * Gives one consumer's securities new options, the throttle being the only one that changes. A subscription the
     * consumer has to itself is resubscribed with them under its correlation id, unless one with those options exists
     * already. Otherwise the consumer moves, security by security, to the subscription with the new options, joining
     * it, enlarging it or starting it, and leaves its own, which is unsubscribed when nobody else watches it. Either
     * every security changes or, when Bloomberg refuses a call, none does and nothing is left behind.
     * <p>
     * A consumer that moves is taken off its old subscription under that subscription's own lock, so that no message
     * of it reaches the consumer after; it then joins the new one as a newcomer does, given what that one holds, so
     * that no message of the new one is lost either.
     *
     * @param current the consumer's securities and the correlation id of each
     */
    void rethrottle(Map<String, CorrelationID> current, List<String> fields, SubscriptionOptions options,
                    @Nullable Identity identity, Sink sink) {
        List<String> subscriptionOptions = options(options);
        Map<String, Shared> chosen = new LinkedHashMap<>();
        List<Shared> retired = new ArrayList<>();
        Set<Shared> repainted = new LinkedHashSet<>();
        try {
            lock.lockInterruptibly();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BloombergException("Interrupted while waiting to change the throttle", e);
        }
        try {
            Map<String, Shared> leaving = new LinkedHashMap<>();
            Map<Shared, Key> rekeyed = new LinkedHashMap<>();
            List<Shared> started = new ArrayList<>();
            Map<Shared, List<String>> enlarged = new LinkedHashMap<>();
            current.forEach((security, id) -> {
                Shared old = byCorrelationId.get(id);
                if (old == null || old.failure != null) return;
                List<Sink> subscribers = old.subscribers.get();
                if (subscribers == null || !subscribers.contains(sink)) return;
                Key key = new Key(security, subscriptionOptions, identity);
                if (key.equals(old.key)) return;
                Shared target = subscriptions.get(key);
                if (target != null && target.failure != null) target = null;
                if (target == null && subscribers.size() == 1 && old.joining.get() == 0) {
                    rekeyed.put(old, key);
                    return;
                }
                if (target == null) {
                    target = new Shared(key, fields);
                    target.deactivatedSince = down;
                    started.add(target);
                } else {
                    Set<String> wider = new LinkedHashSet<>(target.fields);
                    if (wider.addAll(fields)) enlarged.put(target, List.copyOf(wider));
                }
                leaving.put(security, old);
                chosen.put(security, target);
            });
            for (Shared subscription : chosen.values()) subscription.joining.incrementAndGet();
            for (Shared subscription : started) {
                subscriptions.put(subscription.key, subscription);
                byCorrelationId.put(subscription.correlationId, subscription);
            }
            enlarged.forEach((subscription, wider) -> {
                subscription.kept = kept(wider);
                subscription.swaps.incrementAndGet();
            });
            // Resubscribed with another interval, a subscription is started again, its streams are swapped and its
            // summary painted again, as when it is resubscribed with more fields. Seen with the Desktop API, blpapi
            // 3.26.10.1, November 2026;
            // ThrottleChangeFactsTest.aResubscriptionWithAnotherIntervalSwapsTheStreamsRepaintsAndChangesTheRate checks
            // it again.
            rekeyed.keySet().forEach(subscription -> subscription.swaps.incrementAndGet());
            boolean startedInBloomberg = false;
            try {
                if (!started.isEmpty()) {
                    SubscriptionList list = new SubscriptionList();
                    for (Shared subscription : started) list.add(subscription.asSubscription(subscription.fields));
                    session.subscribe(list, identity);
                }
                startedInBloomberg = true;
                if (!enlarged.isEmpty() || !rekeyed.isEmpty()) {
                    SubscriptionList list = new SubscriptionList();
                    enlarged.forEach((subscription, wider) -> list.add(subscription.asSubscription(wider)));
                    rekeyed.forEach((subscription, key) -> list.add(subscription.asSubscription(key,
                            subscription.fields)));
                    session.resubscribe(list);
                }
            } catch (IOException | RuntimeException e) {
                for (Shared subscription : chosen.values()) subscription.joining.decrementAndGet();
                for (Shared subscription : started) {
                    subscriptions.remove(subscription.key, subscription);
                    byCorrelationId.remove(subscription.correlationId, subscription);
                }
                if (startedInBloomberg) unsubscribe(started);
                enlarged.keySet().forEach(subscription -> {
                    subscription.kept = kept(subscription.fields);
                    subscription.swaps.getAndUpdate(n -> Math.max(0, n - 1));
                });
                rekeyed.keySet().forEach(subscription -> subscription.swaps.getAndUpdate(n -> Math.max(0, n - 1)));
                chosen.clear();
                throw new BloombergException("Could not change the throttle", e);
            }
            enlarged.forEach((subscription, wider) -> subscription.fields = wider);
            repainted.addAll(enlarged.keySet());
            rekeyed.forEach((subscription, key) -> {
                subscriptions.remove(subscription.key, subscription);
                subscription.key = key;
                subscriptions.put(key, subscription);
            });
            leaving.values().forEach(old -> {
                Shared emptied = leave(sink, old);
                if (emptied != null) retired.add(emptied);
            });
        } finally {
            lock.unlock();
            settle();
        }
        unsubscribe(retired);
        List<CorrelationID> left = new ArrayList<>();
        chosen.forEach((security, subscription) -> {
            if (!join(subscription, security, sink, repainted.contains(subscription))) {
                left.add(subscription.correlationId);
            }
        });
        unsubscribe(sink, left);
    }

    private static Set<String> kept(Collection<String> fields) {
        Set<String> kept = new LinkedHashSet<>();
        for (String field : fields) kept.add(Field.normalise(field));
        return Set.copyOf(kept);
    }

    /**
     * Drops one consumer from the given subscriptions, and unsubscribes those it was the last consumer of. Idempotent:
     * an id this consumer does not hold any more is ignored.
     */
    void unsubscribe(Sink sink, Collection<CorrelationID> ids) {
        if (ids.isEmpty()) return;
        List<Shared> retired = new ArrayList<>();
        // Not interruptible: a consumer that is leaving must leave, or Bloomberg keeps a subscription nobody reads.
        lock.lock();
        try {
            for (CorrelationID id : ids) {
                Shared subscription = leave(sink, id);
                if (subscription != null) retired.add(subscription);
            }
        } finally {
            lock.unlock();
        }
        settle();
        unsubscribe(retired);
    }

    private void unsubscribe(List<Shared> retired) {
        if (retired.isEmpty()) return;
        SubscriptionList list = new SubscriptionList();
        // The topic has to be a valid subscription string, so the security goes back in even though the correlation
        // id is what Bloomberg matches on.
        for (Shared subscription : retired) {
            list.add(new com.bloomberglp.blpapi.Subscription(subscription.key.security(), subscription.correlationId));
        }
        try {
            session.unsubscribe(list);
        } catch (IOException | RuntimeException e) {
            // The session may already be stopping, in which case Bloomberg has dropped the subscriptions anyway.
            logger.debug("Could not unsubscribe {}", list, e);
        }
    }

    /**
     * Takes one consumer off a subscription. Called under {@link #lock}; takes the subscription's own lock, so that no
     * message being handed out reaches the consumer once it has left.
     *
     * @return the subscription when that consumer was its last one and nobody is joining it, so that Bloomberg is
     * told, or null while others are still watching it or Bloomberg has already ended it
     */
    private @Nullable Shared leave(Sink sink, CorrelationID id) {
        Shared subscription = byCorrelationId.get(id);
        return subscription == null ? null : leave(sink, subscription);
    }

    private @Nullable Shared leave(Sink sink, Shared subscription) {
        subscription.lock.lock();
        try {
            return takeOff(sink, subscription);
        } finally {
            subscription.lock.unlock();
        }
    }

    private @Nullable Shared takeOff(Sink sink, Shared subscription) {
        CorrelationID id = subscription.correlationId;
        while (true) {
            List<Sink> subscribers = subscription.subscribers.get();
            if (subscribers == null || !subscribers.contains(sink)) return null;
            List<Sink> rest = new ArrayList<>(subscribers);
            rest.remove(sink);
            if (rest.isEmpty() && subscription.joining.get() == 0) {
                if (!subscription.subscribers.compareAndSet(subscribers, null)) continue;
                subscriptions.remove(subscription.key, subscription);
                byCorrelationId.remove(id, subscription);
                return subscription.failure == null ? subscription : null;
            }
            if (subscription.subscribers.compareAndSet(subscribers, List.copyOf(rest))) return null;
        }
    }

    /**
     * {@code useGMT} is always set: without it Bloomberg stamps messages in the terminal's local time, which makes
     * every event time ambiguous twice a year. A throttle becomes Bloomberg's own {@code interval} option, so the
     * terminal does the conflating rather than this process. The options of the consumer's own follow, as
     * {@code name} for {@code true} and {@code name=value} otherwise.
     */
    static List<String> options(SubscriptionOptions options) {
        // The market data service takes an option it does not know, or a value it cannot read, without a word: it
        // starts the subscription, lists no exception for it and sends the same messages as without it. So the
        // options of the consumer's own are sent as they are and checked by nobody. Seen with the Desktop API,
        // blpapi 3.26.10.1, November 2026;
        // SubscriptionBehaviourTest.anUnknownOrInvalidOptionIsAcceptedSilentlyAndAValidOneActs checks it again.
        List<String> rendered = new ArrayList<>();
        rendered.add("useGMT");
        Duration throttle = options.throttle();
        if (!throttle.isZero()) rendered.add("interval=" + throttle.toMillis() / 1000d);
        options.elements().forEach((name, value) -> rendered.add(rendered(name, value)));
        return List.copyOf(rendered);
    }

    private static String rendered(String option, Object value) {
        if (Boolean.TRUE.equals(value)) return option;
        if (value instanceof Double || value instanceof Float) {
            return option + "=" + BigDecimal.valueOf(((Number) value).doubleValue()).toPlainString();
        }
        if (value instanceof BigDecimal d) return option + "=" + d.toPlainString();
        return option + "=" + value;
    }
}
