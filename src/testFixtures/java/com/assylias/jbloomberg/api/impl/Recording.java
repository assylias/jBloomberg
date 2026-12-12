package com.assylias.jbloomberg.api.impl;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import org.jspecify.annotations.Nullable;

import java.util.List;

import static java.util.Objects.requireNonNull;

/**
 * One exchange with Bloomberg as it is saved to a file: a header saying what was asked and when, then the events
 * received, each with its messages and their element trees. This is the shape of the JSON; {@link Recordings}
 * converts to and from the blpapi types.
 * <p>
 * The header names the kind of exchange (a request, a subscription or a session-level sequence), the operation and
 * service of a request or the subscription string of a subscription, the key the request is looked up by once one
 * is computed, when it was recorded and with which blpapi, whether the values have been sanitised, whether it was
 * recorded by a test run or by hand, and for a manual recording a note saying how it was provoked. Fields that do
 * not apply are absent from the file.
 *
 * @param kind          what was exchanged
 * @param operation     the request's operation, e.g. {@code ReferenceDataRequest}; absent for the other kinds
 * @param service       the request's service, e.g. {@code //blp/refdata}; absent for the other kinds
 * @param subscription  the subscription string; absent for the other kinds
 * @param key           the canonical request text and its hash; absent until a key is computed
 * @param recordedAt    when it was recorded, as ISO-8601 text
 * @param blpapiVersion the blpapi that recorded it
 * @param sanitised     whether the market data values have been replaced
 * @param source        whether a test run or a person produced it
 * @param note          for a manual recording, how it was provoked
 * @param events        the events in the order received
 */
record Recording(Kind kind, @Nullable String operation, @Nullable String service, @Nullable String subscription,
                 @Nullable Key key, String recordedAt, String blpapiVersion, boolean sanitised, Source source,
                 @Nullable String note, List<Event> events) {

    Recording {
        requireNonNull(kind, "kind");
        requireNonNull(recordedAt, "recordedAt");
        requireNonNull(blpapiVersion, "blpapiVersion");
        requireNonNull(source, "source");
        requireNonNull(events, "events");
    }

    enum Kind {
        @JsonProperty("request") REQUEST,
        @JsonProperty("subscription") SUBSCRIPTION,
        @JsonProperty("session") SESSION
    }

    /**
     * Where a recording comes from: a test run against a terminal, or a person provoking an event a test run cannot.
     */
    enum Source {
        @JsonProperty("automatic") AUTOMATIC,
        @JsonProperty("manual") MANUAL
    }

    /**
     * What a request is looked up by: its canonical text and the hash of that text.
     */
    record Key(String text, String hash) {

        Key {
            requireNonNull(text, "text");
            requireNonNull(hash, "hash");
        }
    }

    /**
     * An event: its type, as blpapi names it ({@code RESPONSE}, {@code SUBSCRIPTION_DATA}...), and its messages in
     * order.
     */
    record Event(String type, List<Message> messages) {

        Event {
            requireNonNull(type, "type");
            requireNonNull(messages, "messages");
        }
    }

    /**
     * A message: its type, its topic name if it has one, the slot naming what it answers, and its element tree.
     * <p>
     * The correlation slot is a name such as {@code request} or {@code subscription:ESA Index} rather than a
     * correlation id, since correlation ids differ from one run to the next: the recorder names the slot for each
     * correlation id, and the replayer resolves the slot to the correlation id of the current run. A message that
     * answers nothing, such as a session status, has no slot.
     */
    record Message(String messageType, @Nullable String topic, @Nullable String correlationSlot, Element element) {

        Message {
            requireNonNull(messageType, "messageType");
            requireNonNull(element, "element");
        }
    }

    /**
     * An element node: its name, its datatype as blpapi names it, whether it is an array and whether it is null, then
     * one of a scalar {@code value}, the {@code children} of a sequence, or the {@code values} of an array, each an
     * element node named like the array. A null scalar has none of the three.
     * <p>
     * A scalar value is a JSON boolean, number or string as its datatype implies, a one-character string for a
     * CHAR, and an object for a DATE, TIME or DATETIME, see {@link Datetime}. NaN and the infinities are the strings
     * {@code "NaN"}, {@code "Infinity"} and {@code "-Infinity"}, since JSON has no number for them.
     */
    record Element(String name, String datatype, boolean array, @JsonProperty("null") boolean isNull,
                   @Nullable JsonNode value, @Nullable List<Element> children, @Nullable List<Element> values) {

        Element {
            requireNonNull(name, "name");
            requireNonNull(datatype, "datatype");
            int forms = (value == null ? 0 : 1) + (children == null ? 0 : 1) + (values == null ? 0 : 1);
            if (forms > 1) {
                throw new IllegalArgumentException(name + " must have one of value, children or values, not several");
            }
        }
    }

    /**
     * A {@code Datetime} as its parts and the flags saying which parts it has, because Bloomberg sends dates typed
     * as times and the library reads the parts rather than the declared datatype.
     * <p>
     * {@code parts} is the authority: a value is read only for a part that is listed, and the listed fraction, one
     * of MILLISECOND, MICROSECOND, NANOSECOND and PICOSECOND, says both the precision the value came with and which
     * field carries it. A fraction down to the nanosecond is in {@code nanosecond}; the real-time time stamps
     * Bloomberg sends on a subscription go finer than that, and those are in {@code picosecond}.
     */
    record Datetime(@Nullable Integer year, @Nullable Integer month, @Nullable Integer day, @Nullable Integer hour,
                    @Nullable Integer minute, @Nullable Integer second, @Nullable Integer nanosecond,
                    @Nullable Long picosecond, @Nullable Integer offsetMinutes, List<Part> parts) {

        Datetime {
            requireNonNull(parts, "parts");
        }

        enum Part {
            YEAR, MONTH, DAY_OF_MONTH, HOUR, MINUTE, SECOND, MILLISECOND, MICROSECOND, NANOSECOND, PICOSECOND,
            TIME_ZONE_OFFSET
        }
    }
}
