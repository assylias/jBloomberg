package com.assylias.jbloomberg.api.impl;

import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Reads a {@link Recording} from its JSON, strictly. The text must be one JSON object with the keys of a recording and
 * no others, each key once, each value of the type the format gives it. JSON's {@code null} is refused, since a field
 * that does not apply is absent from the file. An integer must fit a {@code long}. Any other JSON is read: escapes
 * such as {@code \}{@code u00e9}, exponents, insignificant white space.
 * <p>
 * This reader is what lets the test fixtures read their recordings without a JSON library. A failure says what is
 * wrong and where: the line and column for malformed JSON, the path of the field for a recording of the wrong shape.
 */
final class RecordingReader {

    private static final String HEX_DIGITS = "0123456789abcdef";

    private final String json;
    private int position;

    private RecordingReader(String json) {
        this.json = json;
    }

    /**
     * @throws IllegalArgumentException when the text is not a recording
     */
    static Recording read(String json) {
        RecordingReader reader = new RecordingReader(json);
        reader.skipWhiteSpace();
        Object root = reader.value();
        reader.skipWhiteSpace();
        if (reader.position < json.length()) throw reader.malformed("text after the end of the recording");
        return recording(object(root, "the recording"));
    }

    // ---- the recording ----------------------------------------------------------------------------------------------

    private static Recording recording(Fields fields) {
        fields.only("kind", "operation", "service", "subscription", "key", "recordedAt", "blpapiVersion", "sanitised",
                "source", "note", "events");
        return fields.build(() -> new Recording(
                fields.lowerCase("kind", Recording.Kind.values()),
                fields.optionalText("operation"),
                fields.optionalText("service"),
                fields.optionalText("subscription"),
                fields.optional("key", RecordingReader::key),
                fields.text("recordedAt"),
                fields.text("blpapiVersion"),
                fields.bool("sanitised"),
                fields.lowerCase("source", Recording.Source.values()),
                fields.optionalText("note"),
                fields.list("events", RecordingReader::event)));
    }

    private static Recording.Key key(Fields fields) {
        fields.only("text", "hash");
        return fields.build(() -> new Recording.Key(fields.text("text"), fields.text("hash")));
    }

    private static Recording.Event event(Fields fields) {
        fields.only("type", "messages");
        return fields.build(() -> new Recording.Event(fields.text("type"),
                fields.list("messages", RecordingReader::message)));
    }

    private static Recording.Message message(Fields fields) {
        fields.only("messageType", "topic", "correlationSlot", "element");
        return fields.build(() -> new Recording.Message(fields.text("messageType"), fields.optionalText("topic"),
                fields.optionalText("correlationSlot"), fields.required("element", RecordingReader::element)));
    }

    private static Recording.Element element(Fields fields) {
        fields.only("name", "datatype", "array", "null", "value", "children", "values");
        return fields.build(() -> new Recording.Element(fields.text("name"), fields.text("datatype"),
                fields.bool("array"), fields.bool("null"), fields.optionalValue("value"),
                fields.optionalList("children", RecordingReader::element),
                fields.optionalList("values", RecordingReader::element)));
    }

    private static Recording.Datetime datetime(Fields fields) {
        fields.only("year", "month", "day", "hour", "minute", "second", "nanosecond", "picosecond", "offsetMinutes",
                "parts");
        return fields.build(() -> new Recording.Datetime(fields.optionalInt("year"), fields.optionalInt("month"),
                fields.optionalInt("day"), fields.optionalInt("hour"), fields.optionalInt("minute"),
                fields.optionalInt("second"), fields.optionalInt("nanosecond"), fields.optionalLong("picosecond"),
                fields.optionalInt("offsetMinutes"), fields.parts("parts")));
    }

    private static Fields object(Object value, String where) {
        if (!(value instanceof Map<?, ?> map)) throw wrongType(where, "an object", value);
        @SuppressWarnings("unchecked")
        Map<String, Object> fields = (Map<String, Object>) map;
        return new Fields(fields, where);
    }

    private static IllegalArgumentException wrongType(String where, String expected, Object value) {
        String found = value instanceof Map<?, ?> ? "an object"
                : value instanceof List<?> ? "an array"
                : value.toString();
        return new IllegalArgumentException(where + ": expected " + expected + ", found " + found);
    }

    /**
     * The fields of a JSON object, each read as the type the format gives it. {@code where} is the path of the object
     * from the root of the recording, which a failure names.
     */
    private static final class Fields {
        private final Map<String, Object> fields;
        private final String where;

        private Fields(Map<String, Object> fields, String where) {
            this.fields = fields;
            this.where = where;
        }

        /**
         * @throws IllegalArgumentException when the object has a key not among these
         */
        void only(String... keys) {
            Set<String> unknown = new TreeSet<>(fields.keySet());
            List.of(keys).forEach(unknown::remove);
            if (!unknown.isEmpty()) {
                throw new IllegalArgumentException(where + ": unknown field" + (unknown.size() > 1 ? "s " : " ")
                        + String.join(", ", unknown));
            }
        }

        /**
         * What the constructor builds, a refusal of the constructor said to come from this object. A failure of a
         * nested object already names its own path.
         */
        <T> T build(Supplier<T> constructor) {
            try {
                return constructor.get();
            } catch (IllegalArgumentException e) {
                String message = String.valueOf(e.getMessage());
                if (message.startsWith(where)) throw e;
                throw new IllegalArgumentException(where + ": " + message, e);
            }
        }

        private String where(String key) {
            return where + "." + key;
        }

        private Object present(String key) {
            Object value = fields.get(key);
            if (value == null) throw new IllegalArgumentException(where + ": no " + key);
            return value;
        }

        String text(String key) {
            Object value = present(key);
            if (!(value instanceof Recording.Text text)) throw wrongType(where(key), "a string", value);
            return text.text();
        }

        @Nullable String optionalText(String key) {
            return fields.containsKey(key) ? text(key) : null;
        }

        boolean bool(String key) {
            Object value = present(key);
            if (!(value instanceof Recording.Bool bool)) throw wrongType(where(key), "a boolean", value);
            return bool.value();
        }

        /**
         * The constant whose name is the text in lower case, as {@code "request"} is {@code REQUEST}.
         */
        <E extends Enum<E>> E lowerCase(String key, E[] constants) {
            String text = text(key);
            for (E constant : constants) {
                if (constant.name().toLowerCase(Locale.ROOT).equals(text)) return constant;
            }
            throw new IllegalArgumentException(where(key) + ": unknown value \"" + text + "\"");
        }

        List<Recording.Datetime.Part> parts(String key) {
            Object value = present(key);
            if (!(value instanceof List<?> items)) throw wrongType(where(key), "an array", value);
            List<Recording.Datetime.Part> parts = new ArrayList<>(items.size());
            for (int i = 0; i < items.size(); i++) {
                String at = where(key) + "[" + i + "]";
                Object item = items.get(i);
                if (!(item instanceof Recording.Text text)) throw wrongType(at, "a string", item);
                parts.add(part(text.text(), at));
            }
            return parts;
        }

        private static Recording.Datetime.Part part(String name, String where) {
            for (Recording.Datetime.Part part : Recording.Datetime.Part.values()) {
                if (part.name().equals(name)) return part;
            }
            throw new IllegalArgumentException(where + ": unknown value \"" + name + "\"");
        }

        @Nullable Integer optionalInt(String key) {
            Long value = optionalLong(key);
            if (value == null) return null;
            if (value != value.intValue()) throw new IllegalArgumentException(where(key) + ": beyond an int, " + value);
            return value.intValue();
        }

        @Nullable Long optionalLong(String key) {
            if (!fields.containsKey(key)) return null;
            Object value = present(key);
            if (!(value instanceof Recording.Numeral numeral) || !numeral.integral()) {
                throw wrongType(where(key), "an integer", value);
            }
            return numeral.longValue();
        }

        /**
         * A scalar value: a string, a boolean, a number, or a datetime, which is an object.
         */
        Recording.@Nullable Value optionalValue(String key) {
            if (!fields.containsKey(key)) return null;
            Object value = present(key);
            if (value instanceof Recording.Value scalar) return scalar;
            if (value instanceof Map<?, ?>) return datetime(object(value, where(key)));
            throw wrongType(where(key), "a string, a boolean, a number or an object", value);
        }

        <T> T required(String key, Function<Fields, T> reader) {
            return reader.apply(object(present(key), where(key)));
        }

        <T> @Nullable T optional(String key, Function<Fields, T> reader) {
            return fields.containsKey(key) ? required(key, reader) : null;
        }

        <T> List<T> list(String key, Function<Fields, T> reader) {
            Object value = present(key);
            if (!(value instanceof List<?> items)) throw wrongType(where(key), "an array", value);
            List<T> list = new ArrayList<>(items.size());
            for (int i = 0; i < items.size(); i++) {
                list.add(reader.apply(object(items.get(i), where(key) + "[" + i + "]")));
            }
            return list;
        }

        <T> @Nullable List<T> optionalList(String key, Function<Fields, T> reader) {
            return fields.containsKey(key) ? list(key, reader) : null;
        }
    }

    // ---- JSON -------------------------------------------------------------------------------------------------------

    /**
     * The value at the current position: a {@code Map} for an object, in the order of its keys, a {@code List} for an
     * array, a {@link Recording.Text}, a {@link Recording.Bool} or a {@link Recording.Numeral} otherwise.
     */
    private Object value() {
        if (position >= json.length()) throw malformed("the text ends where a value is expected");
        char c = json.charAt(position);
        return switch (c) {
            case '{' -> object();
            case '[' -> array();
            case '"' -> new Recording.Text(string());
            case 't' -> literal("true", new Recording.Bool(true));
            case 'f' -> literal("false", new Recording.Bool(false));
            case 'n' -> throw json.startsWith("null", position)
                    ? refused("null, which a recording does not use: a field that does not apply is absent")
                    : malformed("unexpected character 'n'");
            default -> {
                if (c == '-' || (c >= '0' && c <= '9')) yield number();
                throw malformed("unexpected character '" + c + "'");
            }
        };
    }

    private Map<String, Object> object() {
        Map<String, Object> fields = new LinkedHashMap<>();
        position++;
        skipWhiteSpace();
        if (peek() == '}') {
            position++;
            return fields;
        }
        while (true) {
            skipWhiteSpace();
            if (peek() != '"') throw malformed("expected a key in quotes");
            int keyAt = position;
            String key = string();
            skipWhiteSpace();
            expect(':');
            skipWhiteSpace();
            if (fields.put(key, value()) != null) {
                position = keyAt;
                throw malformed("the key \"" + key + "\" appears twice");
            }
            skipWhiteSpace();
            if (peek() == ',') {
                position++;
            } else {
                expect('}');
                return fields;
            }
        }
    }

    private List<Object> array() {
        List<Object> items = new ArrayList<>();
        position++;
        skipWhiteSpace();
        if (peek() == ']') {
            position++;
            return items;
        }
        while (true) {
            skipWhiteSpace();
            items.add(value());
            skipWhiteSpace();
            if (peek() == ',') {
                position++;
            } else {
                expect(']');
                return items;
            }
        }
    }

    private String string() {
        position++;
        StringBuilder text = new StringBuilder();
        while (true) {
            if (position >= json.length()) throw malformed("the text ends inside a string");
            char c = json.charAt(position);
            if (c == '"') {
                position++;
                return text.toString();
            }
            if (c < 0x20) throw malformed("a control character inside a string, which JSON escapes");
            if (c != '\\') {
                text.append(c);
                position++;
                continue;
            }
            if (position + 1 >= json.length()) throw malformed("the text ends inside a string");
            char escaped = json.charAt(position + 1);
            switch (escaped) {
                case '"', '\\', '/' -> text.append(escaped);
                case 'b' -> text.append('\b');
                case 'f' -> text.append('\f');
                case 'n' -> text.append('\n');
                case 'r' -> text.append('\r');
                case 't' -> text.append('\t');
                case 'u' -> {
                    if (position + 6 > json.length()) throw malformed("the text ends inside an escape");
                    int code = 0;
                    for (int i = position + 2; i < position + 6; i++) {
                        int digit = HEX_DIGITS.indexOf(Character.toLowerCase(json.charAt(i)));
                        if (digit < 0) throw malformed("an escape with a character that is not hexadecimal");
                        code = code * 16 + digit;
                    }
                    text.append((char) code);
                    position += 4;
                }
                default -> throw malformed("an unknown escape \\" + escaped);
            }
            position += 2;
        }
    }

    /**
     * A number as JSON writes it: an optional minus, an integer part with no leading zero, an optional fraction, an
     * optional exponent. {@link Recording.Numeral} refuses an integer beyond a {@code long}.
     */
    private Recording.Numeral number() {
        int start = position;
        if (peek() == '-') position++;
        if (peek() == '0') {
            position++;
        } else if (!digits()) {
            throw malformed("a number with no digit");
        }
        if (peek() == '.') {
            position++;
            if (!digits()) throw malformed("a number with no digit after its point");
        }
        if (peek() == 'e' || peek() == 'E') {
            position++;
            if (peek() == '+' || peek() == '-') position++;
            if (!digits()) throw malformed("a number with no digit in its exponent");
        }
        String literal = json.substring(start, position);
        try {
            return new Recording.Numeral(literal);
        } catch (IllegalArgumentException e) {
            position = start;
            throw malformed(e.getMessage());
        }
    }

    private boolean digits() {
        int start = position;
        while (position < json.length() && json.charAt(position) >= '0' && json.charAt(position) <= '9') position++;
        return position > start;
    }

    private Object literal(String word, Object value) {
        if (!json.startsWith(word, position)) throw malformed("unexpected character '" + json.charAt(position) + "'");
        position += word.length();
        return value;
    }

    private void expect(char c) {
        if (peek() != c) {
            throw malformed(position >= json.length() ? "the text ends where '" + c + "' is expected"
                    : "expected '" + c + "', found '" + json.charAt(position) + "'");
        }
        position++;
    }

    /**
     * The character at the current position, or the character 0 at the end of the text, which no test here expects.
     */
    private char peek() {
        return position < json.length() ? json.charAt(position) : 0;
    }

    private void skipWhiteSpace() {
        while (position < json.length()) {
            char c = json.charAt(position);
            if (c != ' ' && c != '\n' && c != '\r' && c != '\t') return;
            position++;
        }
    }

    /**
     * JSON that is not well formed, at the current position.
     */
    private IllegalArgumentException malformed(@Nullable String what) {
        return refused("malformed JSON", what);
    }

    /**
     * Well-formed JSON that the format does not allow, at the current position.
     */
    private IllegalArgumentException refused(String what) {
        return refused("JSON a recording does not allow", what);
    }

    /**
     * A failure at the current position, as a line and a column counted from 1.
     */
    private IllegalArgumentException refused(String kind, @Nullable String what) {
        int line = 1;
        int lineStart = 0;
        for (int i = 0; i < Math.min(position, json.length()); i++) {
            if (json.charAt(i) == '\n') {
                line++;
                lineStart = i + 1;
            }
        }
        return new IllegalArgumentException(kind + " at line " + line + ", column " + (position - lineStart + 1)
                + ": " + what);
    }
}
