package com.assylias.jbloomberg.api;

/**
 * What the library does with the updates of a security while the consumer of a {@link Subscription} is behind: keep
 * them all, skip those that change nothing, or keep only the latest. Set it with
 * {@link SubscriptionOptions#conflation(Conflation)}.
 * <p>
 * Only {@link SubscriptionEvent.Update updates} are ever dropped or merged. Status changes, failures, overflows and
 * ends are always delivered, and never count against {@link SubscriptionOptions#bufferSize()}.
 * <p>
 * Events are delivered in Bloomberg's order, across securities too, with one exception. A security whose updates were
 * dropped or merged keeps its place in the queue: its later updates move up into that place rather than going to the
 * end.
 */
public enum Conflation {
    /**
     * Delivers every message, in order (the default).
     * <p>
     * Each security has its own buffer of {@link SubscriptionOptions#bufferSize()} waiting updates, so a busy security
     * never takes room from another. When the buffer is full, the security's oldest waiting update is dropped. A
     * {@link SubscriptionEvent.Overflow} counting the drops comes just before the security's next update.
     */
    NONE,
    /**
     * Delivers as {@link #NONE} does, buffer included, but skips messages in which no subscribed field changed value.
     * <p>
     * Two consecutive trades at the same price are delivered as two updates only if a component of the record differs
     * between them, such as the trade size, or a time stamp field the record declares.
     */
    CHANGED_ONLY,
    /**
     * Keeps one waiting update per security when the consumer falls behind. Use it where only the current value
     * matters, such as a pricing screen or a periodic risk calculation.
     * <p>
     * A newer update replaces the waiting one, in its place in the queue, unless another kind of event of the security
     * came after it. A {@link SubscriptionEvent.Overflow} counting the replaced updates comes just before the update
     * that replaced them. That update's {@link SubscriptionEvent.Update#changed()} includes the fields they changed.
     * {@link SubscriptionOptions#bufferSize()} does not apply.
     */
    LATEST
}
