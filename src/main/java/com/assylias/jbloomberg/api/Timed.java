package com.assylias.jbloomberg.api;

import java.time.Instant;

/**
 * A real-time value with the time it arrived.
 * <p>
 * Bloomberg's own time of the event is a field like any other: declare {@code TRADE_UPDATE_STAMP_RT},
 * {@code EVENT_TIME} or another time field in the record or field list to receive it (see
 * {@link SubscriptionEvent.Update}).
 *
 * @param <T>      the type of the value
 * @param security the security the value belongs to
 * @param received when this process received the message
 * @param value    the snapshot: the record or {@link FieldData} of the subscription
 */
public record Timed<T>(String security, Instant received, T value) {
}
