package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.Field;
import com.assylias.jbloomberg.api.FieldError;
import com.assylias.jbloomberg.api.SecurityError;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * One Bloomberg subscription message, kept whole.
 * <p>
 * 3.x split a message into one event per field and delivered those on a pool of ten threads with no ordering
 * guarantee, so a mid price computed from a bid and an ask could be built from two different messages. Here a message
 * stays one object from the event handler to the consumer.
 *
 * @param received      when this process took the message off the wire
 * @param fields        the message's fields, in the order Bloomberg sent them; empty for any other message. A field
 *                      whose element could not be read holds an {@link Unreadable}
 * @param failure       why Bloomberg dropped or refused the subscription, or null for any other message
 * @param rejections    the fields Bloomberg refused when the subscription started; empty otherwise
 * @param streams       what became of the streams serving the subscription, or null when the message is about
 *                      anything else
 * @param started       whether this is Bloomberg's {@code SubscriptionStarted}, which starts a subscription and each
 *                      resubscription of it
 * @param dropped       how many messages blpapi says it dropped for the subscription, or null when the message is
 *                      about anything else
 * @param beforeSummary whether these are the values a subscription holds, given to a consumer whose fields made it
 *                      ask Bloomberg for more, ahead of the summary Bloomberg paints again for it
 */
record SubscriptionMessage(Instant received, Map<String, Object> fields, @Nullable Failure failure,
                           List<Rejection> rejections, @Nullable Streams streams, boolean started,
                           @Nullable Long dropped, boolean beforeSummary) {

    /**
     * What Bloomberg said about the streams that serve a subscription: they stopped serving it, or they are serving
     * it again. It sends the pair around a failover, and around a connection that goes down and comes back.
     */
    enum Streams { DEACTIVATED, ACTIVATED }

    /**
     * A field whose element the library could not read, in place of its value, so that a consumer that declares the
     * field is told rather than left waiting for a value that has come.
     */
    record Unreadable(String reason) {}

    /**
     * A subscription that failed, before it is attached to a security. The security is not read from the message:
     * {@code Message.topicName()} is deprecated and, more to the point, the correlation id already says which
     * security the message belongs to.
     *
     * @param messageType Bloomberg's name for what happened: {@code SubscriptionFailure},
     *                    {@code SubscriptionTerminated}...
     */
    record Failure(String messageType, ErrorInfo info) {

        SecurityError forSecurity(String security) {
            return new SecurityError(security, info.category(), info.subcategory(), info.code(),
                    messageType + ": " + info.message());
        }
    }

    /**
     * One field Bloomberg refused at subscription start.
     */
    record Rejection(String fieldId, ErrorInfo info) {

        FieldError forSecurity(String security, Field<?> field) {
            return info.forField(security, field);
        }
    }

    static SubscriptionMessage of(Map<String, Object> fields, Instant received) {
        return new SubscriptionMessage(received, fields, null, List.of(), null, false, null, false);
    }

    /**
     * The values a subscription holds, given to a consumer that joins it.
     *
     * @param beforeSummary whether the consumer's fields made the subscription ask Bloomberg for more, so that
     *                      Bloomberg paints its summary again
     */
    static SubscriptionMessage held(Map<String, Object> fields, Instant received, boolean beforeSummary) {
        return new SubscriptionMessage(received, fields, null, List.of(), null, false, null, beforeSummary);
    }

    static SubscriptionMessage error(String messageType, ErrorInfo info, Instant received) {
        return new SubscriptionMessage(received, Map.of(), new Failure(messageType, info), List.of(), null, false,
                null, false);
    }

    /**
     * Bloomberg's {@code SubscriptionStarted}, with the fields it refused.
     */
    static SubscriptionMessage started(List<Rejection> rejections, Instant received) {
        return new SubscriptionMessage(received, Map.of(), null, List.copyOf(rejections), null, true, null, false);
    }

    /**
     * The fields Bloomberg refused, told again to a consumer that joins a subscription after it started.
     */
    static SubscriptionMessage rejected(List<Rejection> rejections, Instant received) {
        return new SubscriptionMessage(received, Map.of(), null, List.copyOf(rejections), null, false, null, false);
    }

    static SubscriptionMessage streams(Streams streams, Instant received) {
        return new SubscriptionMessage(received, Map.of(), null, List.of(), streams, false, null, false);
    }

    static SubscriptionMessage dataLoss(long dropped, Instant received) {
        return new SubscriptionMessage(received, Map.of(), null, List.of(), null, false, dropped, false);
    }

    boolean isError() {
        return failure != null;
    }

    boolean isRejection() {
        return !rejections.isEmpty();
    }

    SecurityError errorFor(String security) {
        return Objects.requireNonNull(failure, "not an error").forSecurity(security);
    }
}
