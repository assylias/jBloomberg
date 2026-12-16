package com.assylias.jbloomberg.api.impl;

import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.regex.Pattern;

import static java.util.Objects.requireNonNull;

/**
 * One exchange with Bloomberg as it is saved to a file: a header saying what was asked and when, then the events
 * received, each with its messages and their element trees. This is the shape of the JSON; {@link Recordings}
 * converts to and from the blpapi types, and {@link RecordingReader} reads the JSON.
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

    /**
     * What was exchanged, written in lower case in the file.
     */
    enum Kind {
        REQUEST, SUBSCRIPTION, SESSION
    }

    /**
     * Where a recording comes from: a test run against a terminal, or a person provoking an event a test run cannot.
     * Written in lower case in the file.
     */
    enum Source {
        AUTOMATIC, MANUAL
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
     * CHAR, and an object for a DATE, TIME or DATETIME, see {@link Value}. NaN and the infinities are the strings
     * {@code "NaN"}, {@code "Infinity"} and {@code "-Infinity"}, since JSON has no number for them. Whether the
     * element is null is the key {@code null} in the file.
     */
    record Element(String name, String datatype, boolean array, boolean isNull, @Nullable Value value,
                   @Nullable List<Element> children, @Nullable List<Element> values) {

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
     * The value of a scalar element as the file holds it: a string, a boolean, a number, or a {@link Datetime}, which
     * is an object. The {@code toString} of a string, a boolean or a number is its JSON.
     */
    sealed interface Value permits Text, Bool, Numeral, Datetime {
    }

    /**
     * A JSON string: the value of a STRING, an ENUMERATION or a CHAR, or a floating-point value JSON has no number
     * for.
     */
    record Text(String text) implements Value {

        Text {
            requireNonNull(text, "text");
        }

        @Override
        public String toString() {
            return quoted(text);
        }

        /**
         * The text as a JSON string: a quote and a backslash are escaped, the control characters below a space too,
         * as {@code \n} and the other short escapes where JSON has one and as {@code \}{@code u00XX} otherwise; the
         * other characters are written as they are.
         */
        static String quoted(String text) {
            StringBuilder json = new StringBuilder(text.length() + 2).append('"');
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                switch (c) {
                    case '"', '\\' -> json.append('\\').append(c);
                    case '\b' -> json.append("\\b");
                    case '\f' -> json.append("\\f");
                    case '\n' -> json.append("\\n");
                    case '\r' -> json.append("\\r");
                    case '\t' -> json.append("\\t");
                    default -> {
                        if (c < 0x20) json.append("\\u00").append(HEX.charAt(c >> 4)).append(HEX.charAt(c & 0xF));
                        else json.append(c);
                    }
                }
            }
            return json.append('"').toString();
        }

        private static final String HEX = "0123456789ABCDEF";
    }

    /**
     * A JSON boolean, the value of a BOOL.
     */
    record Bool(boolean value) implements Value {

        @Override
        public String toString() {
            return String.valueOf(value);
        }
    }

    /**
     * A JSON number as it is written, so that it is written back the same: an integer is written as Java writes a
     * {@code long}, a FLOAT32 as Java writes a {@code float} and a FLOAT64 as Java writes a {@code double}. Two
     * numerals are equal when they are written the same. An integer must fit a {@code long}.
     *
     * @param literal the number, in JSON's syntax
     */
    record Numeral(String literal) implements Value {

        private static final Pattern SYNTAX = Pattern.compile("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?");

        Numeral {
            requireNonNull(literal, "literal");
            if (!SYNTAX.matcher(literal).matches()) throw new IllegalArgumentException("not a JSON number: " + literal);
            if (integral(literal)) {
                try {
                    Long.parseLong(literal);
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException("an integer beyond a long: " + literal, e);
                }
            }
        }

        static Numeral of(long value) {
            return new Numeral(Long.toString(value));
        }

        /**
         * @throws IllegalArgumentException when the value is NaN or infinite, which JSON has no number for
         */
        static Numeral of(double value) {
            if (!Double.isFinite(value)) throw new IllegalArgumentException("JSON has no number for " + value);
            return new Numeral(Double.toString(value));
        }

        /**
         * @throws IllegalArgumentException when the value is NaN or infinite, which JSON has no number for
         */
        static Numeral of(float value) {
            if (!Float.isFinite(value)) throw new IllegalArgumentException("JSON has no number for " + value);
            return new Numeral(Float.toString(value));
        }

        /**
         * Whether it is written as an integer: with no fraction and no exponent.
         */
        boolean integral() {
            return integral(literal);
        }

        /**
         * @throws IllegalStateException when it is not {@link #integral()}
         */
        long longValue() {
            if (!integral()) throw new IllegalStateException("Not an integer: " + literal);
            return Long.parseLong(literal);
        }

        double doubleValue() {
            return Double.parseDouble(literal);
        }

        @Override
        public String toString() {
            return literal;
        }

        private static boolean integral(String literal) {
            return literal.indexOf('.') < 0 && literal.indexOf('e') < 0 && literal.indexOf('E') < 0;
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
                    @Nullable Long picosecond, @Nullable Integer offsetMinutes, List<Part> parts) implements Value {

        Datetime {
            requireNonNull(parts, "parts");
        }

        enum Part {
            YEAR, MONTH, DAY_OF_MONTH, HOUR, MINUTE, SECOND, MILLISECOND, MICROSECOND, NANOSECOND, PICOSECOND,
            TIME_ZONE_OFFSET
        }
    }
}
