package com.assylias.jbloomberg.api;

import java.time.Instant;
import java.util.Set;

/**
 * An event that a {@link Subscription} delivers to its consumer, on the subscription's own thread.
 * <p>
 * Cases may be added in any 4.x release: a {@code switch} over an event should have a {@code default} branch.
 *
 * @param <T> the type of the snapshot: the subscription's record, or {@link FieldData}
 */
public sealed interface SubscriptionEvent<T> {

    /**
     * Returns the security the event concerns.
     *
     * @return the security, as it was subscribed
     */
    String security();

    /**
     * A market data message, merged into the security's current snapshot.
     * <p>
     * A subscription asks Bloomberg for the fields of its record or field list and for no other, so Bloomberg's time of
     * the event is a field to declare like any other: {@code TRADE_UPDATE_STAMP_RT}, {@code BID_UPDATE_STAMP_RT} or
     * {@code ASK_UPDATE_STAMP_RT} for the date and time of the last trade, bid or ask, read as an {@code Instant};
     * {@code EVENT_TIME} or {@code TIME}, which come as a time of day in UTC, or as a date when the last event was on
     * another day (a {@code Temporal} component takes either).
     * <p>
     * Every field asked for draws the messages of the events that change it. The bid and ask stamps make a
     * subscription to {@code LAST_PRICE} receive every quote as well as the trades, which doubled the messages of a
     * busy currency pair on a terminal. And on one session, Bloomberg sends every subscription of a security the
     * messages that any of them asks for: a subscription receives the quotes when another subscription of the session
     * to the same security asks for a quote field or a stamp. The library delivers to each subscription only the
     * updates its own fields and its {@link Conflation} call for.
     *
     * @param <T>      the type of the snapshot
     * @param security the security, as it was subscribed
     * @param received when this process received the message
     * @param snapshot the snapshot of all the fields received so far for the security; a field no message has carried
     *                 yet reads null
     * @param changed  the fields whose value changed in this message, or in the messages of the security that the
     *                 consumer never received since its previous update: those merged into this one under
     *                 {@link Conflation#LATEST}, or dropped by a full buffer (see {@link Overflow}). Empty when
     *                 Bloomberg repeats values the snapshot already holds. Bloomberg does so when it sends the initial
     *                 summary again because another subscription to the same security asked for more fields
     */
    record Update<T>(String security, Instant received, T snapshot, Set<Field<?>> changed) implements SubscriptionEvent<T> {
    }

    /**
     * The security's {@link Subscription#status(String) status} changed: it became live, lost its connection or got it
     * back, or failed. A {@link Status.Live} security's {@code lastUpdate} moving on is not a change.
     * <p>
     * This event is never merged or dropped, and comes in order with the other events of the security. It is not sent
     * for the {@link Status.Pending} a security starts in, nor for {@link Status.NotSubscribed}: the caller adds and
     * removes securities, and knows.
     *
     * @param <T>      the type of the snapshot
     * @param security the security, as it was subscribed
     * @param status   the new status
     */
    record StatusChanged<T>(String security, Status status) implements SubscriptionEvent<T> {}

    /**
     * The security will receive nothing more, for the reason that {@link Status.Failed} gives. For example: an unknown
     * ticker, a missing entitlement, a subscription limit exceeded, or values the record's constructor refused.
     * <p>
     * It follows the {@link StatusChanged} to that status. {@link Subscription#securities()} stops listing the security
     * once the failure has been handled, which can be a moment after this event is delivered: a call from the
     * consumer handling it may still find the security listed. Adding it again subscribes it afresh, from the consumer
     * handling this event too.
     *
     * @param <T>      the type of the snapshot
     * @param security the security, as it was subscribed
     * @param error    why the security failed
     */
    record Failed<T>(String security, DataError error) implements SubscriptionEvent<T> {}

    /**
     * One or more messages of the security never reached the consumer. The subscription goes on.
     * <p>
     * There are two causes:
     * <ul>
     *   <li>The library drops updates when the consumer falls behind. Under {@link Conflation#NONE} and
     *       {@link Conflation#CHANGED_ONLY}, it drops the oldest waiting update of a security whose buffer is full.
     *       Under {@link Conflation#LATEST}, a newer update replaces the waiting one. This event then comes just before
     *       the next update of the security, whose {@link Update#changed()} includes the fields that the dropped
     *       updates changed.</li>
     *   <li>Bloomberg's API library (blpapi) drops messages before the library can read them, when the session's event
     *       thread falls behind. {@code dropped} is then the count blpapi gave, or 0 when it gave none.</li>
     * </ul>
     *
     * @param <T>      the type of the snapshot
     * @param security the security, as it was subscribed
     * @param dropped  how many messages or updates were dropped, or 0 when blpapi gave no count
     */
    record Overflow<T>(String security, long dropped) implements SubscriptionEvent<T> {}

    /**
     * The subscription of the security has ended. It is the last event of the security, and no
     * {@link StatusChanged} comes before it.
     *
     * @param <T>       the type of the snapshot
     * @param security  the security, as it was subscribed
     * @param bySession {@code false} when the caller removed the security or closed the subscription; {@code true}
     *                  when the session itself was closed or ended
     */
    record Terminated<T>(String security, boolean bySession) implements SubscriptionEvent<T> {}
}
