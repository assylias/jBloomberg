package com.assylias.jbloomberg.api;

import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Set;

/**
 * A live subscription to market data for a set of securities, as {@link BloombergSession#subscribe} returns it.
 * <p>
 * Events reach the consumer one message at a time, on a thread that belongs to this subscription: a slow or failing
 * consumer never affects another subscription. The events of a security arrive in the order Bloomberg sent them, and
 * so do the events of different securities. The one exception is a security whose updates were dropped or merged while
 * the consumer was behind: it keeps its place in the queue (see {@link Conflation}).
 * <p>
 * Every way a security stops updating reaches the consumer as an event, and a caller polling
 * {@link #status(String)} as a status:
 * <ul>
 *   <li>a {@link SubscriptionEvent.Failed} when Bloomberg ends the security's subscription, or the record's
 *       constructor refuses its values;</li>
 *   <li>a {@link SubscriptionEvent.Terminated} when the caller removes the security or closes the subscription, or
 *       the session ends;</li>
 *   <li>a {@link SubscriptionEvent.StatusChanged} when the connection goes and comes back.</li>
 * </ul>
 * A failure the library cannot attribute to a security is logged at {@code ERROR} under the
 * {@code com.assylias.jbloomberg} loggers.
 * <p>
 * An exception the consumer throws, checked or not, is logged at {@code ERROR}, and the next event is delivered. An
 * interrupt the consumer leaves on its thread is cleared. An {@link Error} the consumer throws is logged too, but it
 * closes the subscription, with no further event, and goes on to the uncaught-exception handler of the subscription's
 * thread.
 * <p>
 * Every method may be called from any thread, the consumer's included. Calls that add and remove securities of one
 * subscription take effect one at a time.
 * <p>
 * Methods may be added to this interface in any 4.x release.
 *
 * @param <T> the type of the snapshot: the subscription's record, or {@link FieldData}
 */
public interface Subscription<T> extends AutoCloseable {

    /**
     * Returns the securities subscribed: those added and not removed, without those that have
     * {@link Status.Failed failed}. A security that fails leaves the set once its failure has been handled, which can
     * be a moment after its status reads {@code Failed} and after its {@link SubscriptionEvent.Failed} reaches the
     * consumer.
     *
     * @return the securities, in the order they were added; a security removed and added again comes last
     */
    Set<String> securities();

    /**
     * Returns the status of a security in this subscription.
     *
     * @param security the security, as it was subscribed
     * @return the security's status; {@link Status.NotSubscribed} for a security not in this subscription (never
     *         added, removed, or the subscription closed)
     */
    Status status(String security);

    /**
     * Returns the latest snapshot of a security.
     * <p>
     * To poll a subscription without handling events, pass a consumer that does nothing ({@code e -> {}}) to
     * {@link BloombergSession#subscribe}.
     *
     * @param security the security, as it was subscribed
     * @return the latest snapshot of the security, a field no message has carried yet reading null. Null only while
     *         {@link #status(String)} is {@link Status.Pending}, before the security's first message, or
     *         {@link Status.NotSubscribed}. After {@link Status.Disconnected} or {@link Status.Failed}, the last
     *         snapshot stays readable and is stale
     */
    @Nullable T latest(String security);

    /**
     * Returns the latest snapshot of a security, with the time at which this process received it.
     * <p>
     * Bloomberg's own time of the event is a field like any other: the record or field list must declare it (see
     * {@link Timed}).
     *
     * @param security the security, as it was subscribed
     * @return the latest snapshot with its arrival time, or null when {@link #latest(String)} is null
     */
    @Nullable Timed<T> latestTimed(String security);

    /**
     * Returns the fields that Bloomberg refused, or sent a value for that the record component cannot hold, for the
     * securities subscribed.
     * <p>
     * Such a component reads null, and the other fields keep updating. A field that Bloomberg has simply not sent yet
     * is not listed: it reads null too, until it comes. A field is listed once per security. It is no longer listed
     * once the security is removed or fails.
     * <p>
     * A time field may arrive as a date while the component is a {@code LocalTime}, or as a time of day while the
     * component is a {@code LocalDate}. Such a value has no value of the component's shape: the field is listed with
     * the category {@code MISSING_VALUE}. A {@code Temporal} component receives either shape.
     *
     * @return the rejected fields, one error per field and security
     */
    List<FieldError> rejectedFields();

    /**
     * Adds securities to the subscription, with the same fields and options. They start receiving events.
     * <p>
     * A security already subscribed is left as it is. A security that has {@link Status.Failed failed} or was removed
     * is subscribed afresh: nothing of its earlier subscription reaches the consumer after its {@code Failed} or
     * {@code Terminated} event. An empty list adds nothing.
     *
     * @param securities the securities to add, as Bloomberg names them
     * @throws IllegalStateException    if the subscription is closed
     * @throws IllegalArgumentException if the list holds an empty string
     * @throws BloombergException       if Bloomberg refuses the call, or the calling thread is interrupted while
     *                                  waiting for another call on the session's subscriptions; then none of the
     *                                  securities is added
     */
    void add(String... securities);

    /**
     * Adds securities to the subscription, as {@link #add(String...)} does.
     *
     * @param securities the securities to add, as Bloomberg names them
     * @see #add(String...)
     */
    void add(Collection<String> securities);

    /**
     * Removes securities from the subscription.
     * <p>
     * Each security still subscribed ends with a {@link SubscriptionEvent.Terminated Terminated(security, false)},
     * delivered after the events already queued for it; nothing of it follows. No
     * {@link SubscriptionEvent.StatusChanged} is sent. A security that has already had its last event, because it is
     * not in the subscription or has failed, is only forgotten. Every security removed is {@link Status.NotSubscribed}
     * afterwards.
     *
     * @param securities the securities to remove, as they were subscribed
     * @throws NullPointerException if one of the securities is null; then none is removed
     */
    void remove(String... securities);

    /**
     * Removes securities from the subscription, as {@link #remove(String...)} does.
     *
     * @param securities the securities to remove, as they were subscribed
     * @see #remove(String...)
     */
    void remove(Collection<String> securities);

    /**
     * Changes the throttle of the subscription, as {@link SubscriptionOptions#throttle(Duration)} sets it: for every
     * security subscribed, and for those added from then on.
     * <p>
     * Every security stays subscribed and keeps its snapshot: the change sends no {@link SubscriptionEvent.Terminated}
     * and no {@link SubscriptionEvent.Failed}, and no event of the security is lost or delivered twice. A security
     * changed in place keeps its status. One that moves to another Bloomberg subscription, as described below, takes
     * that one's status, with a {@link SubscriptionEvent.StatusChanged} when it differs: it reads
     * {@link Status.Disconnected} when that one's streams are stopped. The consumer is then
     * given the current value of the security's fields again, as an {@link SubscriptionEvent.Update} whose
     * {@link SubscriptionEvent.Update#changed() changed} fields are those that moved in the meantime, and the updates
     * that follow come at the new interval.
     * <p>
     * The library shares one Bloomberg subscription of a security between the subscriptions of the session with the
     * same options. A security whose Bloomberg subscription serves this subscription alone, while none has the new
     * options, is changed in place: Bloomberg is asked to resubscribe it with the new interval, and paints its summary
     * again. Otherwise the security moves to the Bloomberg subscription with its new options, joining an existing one,
     * from whose values it then starts, or starting one; the other subscriptions keep theirs.
     * <p>
     * Setting the throttle the subscription already has does nothing.
     *
     * @param interval the shortest time between two updates of a security: from 0.1 s to 86,400 s, or
     *                 {@link Duration#ZERO} for no throttle
     * @throws IllegalArgumentException if the interval is neither zero nor between 0.1 s and 86,400 s
     * @throws IllegalStateException    if the subscription is closed
     * @throws BloombergException       if Bloomberg refuses the call, or the calling thread is interrupted while
     *                                  waiting for another call on the session's subscriptions; then every security
     *                                  keeps the throttle it had
     */
    void throttle(Duration interval);

    /**
     * Unsubscribes from every security.
     * <p>
     * The updates not yet delivered are discarded. The other events already queued (status changes, failures,
     * overflows) are still delivered. Then each security still subscribed gets a
     * {@link SubscriptionEvent.Terminated Terminated(security, false)}, and nothing follows.
     * <p>
     * This method returns once the consumer has been told, or after one second, whichever comes first. Called from the
     * consumer's own callback, it returns at once, and the rest is delivered once the callback returns. An add or
     * remove under way on another thread completes first. Closing again has no effect. Every security is
     * {@link Status.NotSubscribed} afterwards.
     */
    @Override
    void close();
}
