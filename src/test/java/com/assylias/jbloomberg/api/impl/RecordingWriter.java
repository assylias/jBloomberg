package com.assylias.jbloomberg.api.impl;

import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * Writes a {@link Recording} as the JSON {@link RecordingReader} reads: keys in a fixed order, a field that does not
 * apply left out, two spaces of indent, every value of an array on a line of its own, an empty array or object as
 * {@code []} or {@code {}}, {@code \n} line endings on every platform and one at the end. The same recording gives the
 * same bytes wherever it is written, so a recording written again differs only where its content does.
 * <p>
 * The format is the one Jackson's pretty printer wrote, which the committed recordings were written with: every one
 * of them reads and writes back to the same bytes.
 */
final class RecordingWriter {

    private static final String INDENT = "  ";

    private final StringBuilder json = new StringBuilder();
    private int depth;

    private RecordingWriter() {
    }

    static String toJson(Recording recording) {
        RecordingWriter writer = new RecordingWriter();
        writer.recording(recording);
        return writer.json.append('\n').toString();
    }

    private void recording(Recording recording) {
        object(fields -> {
            fields.text("kind", recording.kind().name().toLowerCase(Locale.ROOT));
            fields.text("operation", recording.operation());
            fields.text("service", recording.service());
            fields.text("subscription", recording.subscription());
            Recording.Key key = recording.key();
            if (key != null) {
                fields.object("key", inner -> {
                    inner.text("text", key.text());
                    inner.text("hash", key.hash());
                });
            }
            fields.text("recordedAt", recording.recordedAt());
            fields.text("blpapiVersion", recording.blpapiVersion());
            fields.raw("sanitised", String.valueOf(recording.sanitised()));
            fields.text("source", recording.source().name().toLowerCase(Locale.ROOT));
            fields.text("note", recording.note());
            fields.array("events", recording.events(), this::event);
        });
    }

    private void event(Recording.Event event) {
        object(fields -> {
            fields.text("type", event.type());
            fields.array("messages", event.messages(), this::message);
        });
    }

    private void message(Recording.Message message) {
        object(fields -> {
            fields.text("messageType", message.messageType());
            fields.text("topic", message.topic());
            fields.text("correlationSlot", message.correlationSlot());
            fields.field("element", () -> element(message.element()));
        });
    }

    private void element(Recording.Element element) {
        object(fields -> {
            fields.text("name", element.name());
            fields.text("datatype", element.datatype());
            fields.raw("array", String.valueOf(element.array()));
            fields.raw("null", String.valueOf(element.isNull()));
            Recording.Value value = element.value();
            if (value instanceof Recording.Datetime datetime) fields.field("value", () -> datetime(datetime));
            else if (value != null) fields.raw("value", value.toString());
            List<Recording.Element> children = element.children();
            if (children != null) fields.array("children", children, this::element);
            List<Recording.Element> values = element.values();
            if (values != null) fields.array("values", values, this::element);
        });
    }

    private void datetime(Recording.Datetime datetime) {
        object(fields -> {
            fields.number("year", datetime.year());
            fields.number("month", datetime.month());
            fields.number("day", datetime.day());
            fields.number("hour", datetime.hour());
            fields.number("minute", datetime.minute());
            fields.number("second", datetime.second());
            fields.number("nanosecond", datetime.nanosecond());
            fields.number("picosecond", datetime.picosecond());
            fields.number("offsetMinutes", datetime.offsetMinutes());
            fields.array("parts", datetime.parts(), part -> json.append(Recording.Text.quoted(part.name())));
        });
    }

    // ---- layout -----------------------------------------------------------------------------------------------------

    /**
     * The fields of the object being written, each written as it is added, a field that does not apply left out.
     */
    private final class Fields {
        private boolean first = true;

        void text(String key, @Nullable String value) {
            if (value != null) raw(key, Recording.Text.quoted(value));
        }

        void number(String key, @Nullable Number value) {
            if (value != null) raw(key, value.toString());
        }

        void raw(String key, String value) {
            field(key, () -> json.append(value));
        }

        void object(String key, Consumer<Fields> fields) {
            field(key, () -> RecordingWriter.this.object(fields));
        }

        <T> void array(String key, List<T> items, Consumer<T> item) {
            field(key, () -> RecordingWriter.this.array(items, item));
        }

        void field(String key, Runnable value) {
            if (!first) json.append(',');
            first = false;
            newLine();
            json.append(Recording.Text.quoted(key)).append(": ");
            value.run();
        }
    }

    private void object(Consumer<Fields> fields) {
        json.append('{');
        depth++;
        Fields written = new Fields();
        fields.accept(written);
        depth--;
        if (!written.first) newLine();
        json.append('}');
    }

    private <T> void array(List<T> items, Consumer<T> item) {
        json.append('[');
        if (items.isEmpty()) {
            json.append(']');
            return;
        }
        depth++;
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) json.append(',');
            newLine();
            item.accept(items.get(i));
        }
        depth--;
        newLine();
        json.append(']');
    }

    private void newLine() {
        json.append('\n');
        for (int i = 0; i < depth; i++) json.append(INDENT);
    }
}
