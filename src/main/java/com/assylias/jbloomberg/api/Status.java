package com.assylias.jbloomberg.api;

import java.time.Instant;

/**
 * The status of one security in a {@link Subscription}, as {@link Subscription#status(String)} returns it.
 * <p>
 * Cases may be added in any 4.x release: a {@code switch} over a status should have a {@code default} branch.
 */
public sealed interface Status {

    /**
     * The security is subscribed, and Bloomberg has sent no message for it yet.
     * <p>
     * Its first message, the initial summary, makes it {@link Live} with a first snapshot, whatever fields that message
     * lacks. Before the market opens, for example, an equity's initial summary may carry no bid or ask; they then read
     * null until Bloomberg publishes them.
     */
    record Pending() implements Status {}

    /**
     * The security is receiving updates.
     *
     * @param lastUpdate when the most recent message arrived
     */
    record Live(Instant lastUpdate) implements Status {}

    /**
     * Bloomberg has stopped serving the security. Either the session lost its connection, or Bloomberg moved the
     * subscription to other servers (a failover).
     * <p>
     * The last snapshot received stays readable through {@link Subscription#latest(String)}. When Bloomberg serves the
     * subscription again, a security that has received no new message since returns to its status before the outage,
     * with its previous {@code lastUpdate}.
     * <p>
     * One outage can go unseen. Another subscription of the session to the same security may ask for a field not asked
     * for yet; Bloomberg then moves the security's subscription to the longer list of fields. An outage that starts
     * while this happens may be reported late, or not at all.
     *
     * @param since when Bloomberg reported the outage
     */
    record Disconnected(Instant since) implements Status {}

    /**
     * The security will receive nothing more. Either Bloomberg rejected or ended its subscription, or the record's
     * constructor refused the values Bloomberg sent; the error says which, and why.
     * <p>
     * A field that Bloomberg refused, or sent a value for that the record cannot hold, does not fail the security: it
     * reads null and is listed by {@link Subscription#rejectedFields()}. The security's last snapshot, if it had one,
     * stays readable and is stale.
     *
     * @param error why the security failed
     */
    record Failed(DataError error) implements Status {}

    /**
     * The security is not in the subscription: it was never added, it was removed, or the subscription is closed.
     */
    record NotSubscribed() implements Status {}
}
