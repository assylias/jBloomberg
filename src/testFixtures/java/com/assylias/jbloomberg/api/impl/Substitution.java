package com.assylias.jbloomberg.api.impl;

import com.bloomberglp.blpapi.Datetime;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.jspecify.annotations.Nullable;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * The values a test chooses on a recorded response.
 * <p>
 * A test may replace a value, remove an element or duplicate a row or a security block; it may not add an element the
 * recording does not have, and it may not put a value of one kind where Bloomberg sent another. A substitution that
 * names something absent fails saying what the recording holds at that level, which is itself the answer to an
 * assumption the test was making. Every edit reads as an address and, for a set, a value: the response kind decides
 * what the address means.
 * <ul>
 *     <li>Reference data: a security and a field. The field is looked for in the security's {@code fieldData} and
 *     then among the security block's own elements, which is how the {@code security} name itself is renamed. The
 *     rows of a bulk field are addressed by index under the field.</li>
 *     <li>Historical data: a security, a date and a field. The date names the {@code fieldData} row.</li>
 *     <li>Bars and ticks: a row index and a field.</li>
 *     <li>Field information: a field, by id or mnemonic, and an element of its {@code fieldInfo}, or of the entry
 *     itself.</li>
 *     <li>A real-time message: a field name, since a subscription message carries its fields at the top level. A row
 *     has no meaning here, and neither has a duplicate.</li>
 * </ul>
 * A security or a field named twice in one recording resolves to the first occurrence. Duplicating a security block
 * makes copies that follow the original and carry the same {@code security} name, so a test that wants a second
 * security duplicates the block and then sets a new name on it, which renames the first of the two and leaves the
 * copy under the old name.
 * <p>
 * The type rules: a {@code Double} replaces a FLOAT64, an {@code Integer} or a {@code Long} an INT32 or an INT64, a
 * {@code String} a STRING or an ENUMERATION, a {@code Boolean} a BOOL, and a {@code LocalDate} or a
 * {@link Datetime} a DATE or a DATETIME. A string into an ENUMERATION need not be a constant Bloomberg ever sends:
 * that is how a test builds a value the library has never seen.
 * <p>
 * {@link #apply} is a function from one recording to another: the recording it is given is left as it was, since the
 * same file answers every test that replays it.
 */
final class Substitution {

    private static final String SECURITY_DATA = "securityData";
    private static final String FIELD_DATA = "fieldData";
    private static final String FIELD_INFO = "fieldInfo";
    private static final String SECURITY = "security";
    private static final String DATE = "date";
    private static final String ID = "id";
    private static final String MNEMONIC = "mnemonic";
    private static final String BAR_DATA = "barData";
    private static final String BAR_TICK_DATA = "barTickData";
    private static final String TICK_DATA = "tickData";

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;
    private static final Map<Class<?>, Set<String>> DATATYPES_BY_TYPE = Map.of(
            Double.class, Set.of("FLOAT64"),
            Integer.class, Set.of("INT32", "INT64"),
            Long.class, Set.of("INT32", "INT64"),
            String.class, Set.of("STRING", "ENUMERATION"),
            Boolean.class, Set.of("BOOL"),
            LocalDate.class, Set.of("DATE", "DATETIME"),
            Datetime.class, Set.of("DATE", "DATETIME"));

    /**
     * The recording a substitution that only notes the fields it addresses stands on: it holds nothing, since nothing
     * is read from it.
     */
    private static final Recording NOTHING = new Recording(Recording.Kind.SUBSCRIPTION, null, null, null, null, "", "",
            true, Recording.Source.AUTOMATIC, null, List.of());

    private final Recording recording;

    /**
     * Whether this substitution notes the fields its edits address instead of making them.
     */
    private final boolean namesOnly;
    private boolean reshaped;

    private final Set<String> addressed = new LinkedHashSet<>();
    private final List<Recording.Event> events = new ArrayList<>();
    private final List<Recording.Element> roots = new ArrayList<>();

    private Substitution(Recording recording, boolean namesOnly) {
        this.recording = recording;
        this.namesOnly = namesOnly;
        for (Recording.Event event : recording.events()) {
            List<Recording.Message> messages = new ArrayList<>();
            for (Recording.Message message : event.messages()) {
                Recording.Element root = copy(message.element());
                roots.add(root);
                messages.add(new Recording.Message(message.messageType(), message.topic(),
                        message.correlationSlot(), root));
            }
            events.add(new Recording.Event(event.type(), messages));
        }
    }

    /**
     * The recording the edits make of this one. The recording given is not touched.
     */
    static Recording apply(Recording recording, Consumer<Substitution> edits) {
        Substitution substitution = new Substitution(recording, false);
        edits.accept(substitution);
        return substitution.result();
    }

    /**
     * The fields a real-time substitution addresses, without making any of its edits.
     * <p>
     * A subscription recording holds every message Bloomberg sent, and the first of them is the summary it paints when
     * a subscription starts, which carries the fields the instrument had a value for at that moment rather than every
     * field asked for. So the message the edits are made on is the first that carries all of them, and that cannot be
     * chosen until the names are known.
     */
    static Set<String> fieldsAddressed(Consumer<Substitution> edits) {
        Substitution names = new Substitution(NOTHING, true);
        edits.accept(names);
        return Set.copyOf(names.addressed);
    }

    /**
     * Whether the edits leave out or repeat a whole security block, or a whole field of a field-information response:
     * a shape no recording shows.
     */
    static boolean reshapes(Recording recording, Consumer<Substitution> edits) {
        Substitution substitution = new Substitution(recording, false);
        edits.accept(substitution);
        return substitution.reshaped;
    }

    private Recording result() {
        return new Recording(recording.kind(), recording.operation(), recording.service(), recording.subscription(),
                recording.key(), recording.recordedAt(), recording.blpapiVersion(), recording.sanitised(),
                recording.source(), recording.note(), List.copyOf(events));
    }

    // ---- reference data and field information ---------------------------------------------------------------------

    /**
     * The value of a field of a security, or of an element of a field's information.
     */
    Substitution set(String security, String field, Object value) {
        Position position = fieldPosition(security, field);
        position.set(value, field + " of " + security);
        return this;
    }

    /**
     * A whole security block, a whole field of a field-information response, or one field of a real-time message.
     */
    Substitution remove(String name) {
        if (isRealTime()) {
            addressed.add(name);
            if (!namesOnly) realTimeFieldPosition(name).remove();
            return this;
        }
        entryPosition(name).remove();
        reshaped = true;
        return this;
    }

    /**
     * One field of a security, or one element of a field's information.
     */
    Substitution remove(String security, String field) {
        fieldPosition(security, field).remove();
        return this;
    }

    /**
     * Copies of a security block, or of a field of a field-information response, following the original.
     */
    Substitution duplicate(String security, int copies) {
        entryPosition(security).duplicate(copies);
        reshaped = true;
        return this;
    }

    // ---- the rows of a bulk field ---------------------------------------------------------------------------------

    /**
     * The value of an element of one row of a bulk field.
     */
    Substitution set(String security, String field, int row, String element, Object value) {
        Recording.Element bulkRow = bulkRowPosition(security, field, row).element();
        Position position = childPosition(bulkRow, element, () -> "No " + element + " in row " + row + " of " + field
                + " of " + security + " in the recording; it has: " + names(children(bulkRow)));
        position.set(value, element + " in row " + row + " of " + field + " of " + security);
        return this;
    }

    /**
     * One row of a bulk field.
     */
    Substitution remove(String security, String field, int row) {
        bulkRowPosition(security, field, row).remove();
        return this;
    }

    /**
     * Copies of one row of a bulk field, following the original.
     */
    Substitution duplicate(String security, String field, int row, int copies) {
        bulkRowPosition(security, field, row).duplicate(copies);
        return this;
    }

    // ---- historical data ------------------------------------------------------------------------------------------

    /**
     * The value of a field on one date of a security.
     */
    Substitution set(String security, LocalDate date, String field, Object value) {
        Recording.Element row = historicalRowPosition(security, date).element();
        Position position = childPosition(row, field, () -> "No field " + field + " for " + security + " on " + date
                + " in the recording; it has: " + names(children(row)));
        position.set(value, field + " of " + security + " on " + date);
        return this;
    }

    /**
     * One historical row of a security.
     */
    Substitution remove(String security, LocalDate date) {
        historicalRowPosition(security, date).remove();
        return this;
    }

    /**
     * One field on one date of a security.
     */
    Substitution remove(String security, LocalDate date, String field) {
        Recording.Element row = historicalRowPosition(security, date).element();
        childPosition(row, field, () -> "No field " + field + " for " + security + " on " + date
                + " in the recording; it has: " + names(children(row))).remove();
        return this;
    }

    /**
     * Copies of one historical row of a security, following the original.
     */
    Substitution duplicate(String security, LocalDate date, int copies) {
        historicalRowPosition(security, date).duplicate(copies);
        return this;
    }

    // ---- bars and ticks -------------------------------------------------------------------------------------------

    /**
     * The value of a field of one bar or tick row.
     */
    Substitution set(int row, String field, Object value) {
        Recording.Element element = rowPosition(row).element();
        Position position = childPosition(element, field, () -> "No " + field + " in row " + row
                + " of the recording; it has: " + names(children(element)));
        position.set(value, field + " in row " + row);
        return this;
    }

    /**
     * One bar or tick row.
     */
    Substitution remove(int row) {
        rowPosition(row).remove();
        return this;
    }

    /**
     * One field of one bar or tick row.
     */
    Substitution remove(int row, String field) {
        Recording.Element element = rowPosition(row).element();
        childPosition(element, field, () -> "No " + field + " in row " + row + " of the recording; it has: "
                + names(children(element))).remove();
        return this;
    }

    /**
     * Copies of one bar or tick row, following the original.
     */
    Substitution duplicate(int row, int copies) {
        rowPosition(row).duplicate(copies);
        return this;
    }

    // ---- real-time ------------------------------------------------------------------------------------------------

    /**
     * The value of a field of a real-time message.
     */
    Substitution set(String field, Object value) {
        if (!isRealTime()) {
            throw fail("Cannot set " + field + ": a field is addressed by name alone only in a real-time message");
        }
        addressed.add(field);
        if (!namesOnly) realTimeFieldPosition(field).set(value, field);
        return this;
    }

    private boolean isRealTime() {
        return recording.kind() == Recording.Kind.SUBSCRIPTION;
    }

    /**
     * A field of a real-time message, which carries its fields at the top level.
     */
    private Position realTimeFieldPosition(String field) {
        for (Recording.Element root : roots) {
            int index = indexOf(children(root), field);
            if (index >= 0) return new Position(children(root), index);
        }
        throw fail("No field " + field + " in the message; it carries: "
                + names(roots.isEmpty() ? List.of() : children(roots.get(0))));
    }

    // ---- addressing -----------------------------------------------------------------------------------------------

    /**
     * A security block of a reference or historical response, or an entry of a field-information response.
     */
    private Position entryPosition(String name) {
        return isFieldInfo() ? fieldInfoPosition(name) : securityPosition(name);
    }

    private Position fieldPosition(String security, String field) {
        return isFieldInfo() ? infoElementPosition(security, field) : referenceFieldPosition(security, field);
    }

    /**
     * A field-information response has no {@code securityData}: its fields hang from {@code fieldData} at the top.
     */
    private boolean isFieldInfo() {
        for (Recording.Element root : roots) {
            if (child(root, SECURITY_DATA) != null) return false;
            if (child(root, FIELD_DATA) != null) return true;
        }
        return false;
    }

    private Position securityPosition(String security) {
        for (Position position : securityPositions()) {
            if (security.equals(text(position.element(), SECURITY))) return position;
        }
        throw fail("No security " + security + " in the recording; it has: "
                + securityPositions().stream().map(p -> String.valueOf(text(p.element(), SECURITY)))
                        .collect(Collectors.joining(", ")));
    }

    /**
     * Every security block, in the order the messages carry them. A reference response holds them in an array, a
     * historical response one per message.
     */
    private List<Position> securityPositions() {
        List<Position> positions = new ArrayList<>();
        for (Recording.Element root : roots) {
            List<Recording.Element> children = children(root);
            for (int i = 0; i < children.size(); i++) {
                Recording.Element child = children.get(i);
                if (!SECURITY_DATA.equals(child.name())) continue;
                if (child.array()) {
                    List<Recording.Element> blocks = values(child);
                    for (int j = 0; j < blocks.size(); j++) positions.add(new Position(blocks, j));
                } else {
                    positions.add(new Position(children, i));
                }
            }
        }
        return positions;
    }

    private Position referenceFieldPosition(String security, String field) {
        Recording.Element block = securityPosition(security).element();
        Recording.Element fieldData = child(block, FIELD_DATA);
        if (fieldData != null && !fieldData.array()) {
            int index = indexOf(children(fieldData), field);
            if (index >= 0) return new Position(children(fieldData), index);
        }
        int index = indexOf(children(block), field);
        if (index >= 0) return new Position(children(block), index);
        throw fail("No field " + field + " for " + security + " in the recording; it has: "
                + names(fieldData == null ? List.of() : children(fieldData)) + "; the security block itself has: "
                + names(children(block)));
    }

    private Position bulkRowPosition(String security, String field, int row) {
        Position position = referenceFieldPosition(security, field);
        Recording.Element bulk = position.element();
        if (!bulk.array()) {
            throw fail("Cannot address a row of " + field + " of " + security + ": it is not a bulk field");
        }
        List<Recording.Element> rows = values(bulk);
        if (row < 0 || row >= rows.size()) {
            throw fail("No row " + row + " in " + field + " of " + security + " in the recording; it has "
                    + rows.size() + " rows");
        }
        return new Position(rows, row);
    }

    private Position historicalRowPosition(String security, LocalDate date) {
        List<Position> rows = historicalRowPositions(security);
        for (Position position : rows) {
            if (date.equals(dateOf(position.element()))) return position;
        }
        throw fail("No date " + date + " for " + security + " in the recording; it has: "
                + rows.stream().map(p -> String.valueOf(dateOf(p.element()))).collect(Collectors.joining(", ")));
    }

    /**
     * The {@code fieldData} rows of a security, over every message that carries a block for it.
     */
    private List<Position> historicalRowPositions(String security) {
        List<Position> positions = new ArrayList<>();
        for (Position block : securityPositions()) {
            if (!security.equals(text(block.element(), SECURITY))) continue;
            Recording.Element fieldData = child(block.element(), FIELD_DATA);
            if (fieldData == null || !fieldData.array()) continue;
            List<Recording.Element> rows = values(fieldData);
            for (int i = 0; i < rows.size(); i++) positions.add(new Position(rows, i));
        }
        if (positions.isEmpty()) {
            throw fail("No historical rows for " + security + " in the recording; it has the securities: "
                    + securityPositions().stream().map(p -> String.valueOf(text(p.element(), SECURITY)))
                            .collect(Collectors.joining(", ")));
        }
        return positions;
    }

    private static @Nullable LocalDate dateOf(Recording.Element row) {
        Recording.Element date = child(row, DATE);
        if (date == null || date.value() == null) return null;
        JsonNode value = date.value();
        if (value.isTextual()) return Values.parseDate(value.textValue());
        JsonNode year = value.get("year");
        JsonNode month = value.get("month");
        JsonNode day = value.get("day");
        if (year == null || month == null || day == null) return null;
        return LocalDate.of(year.intValue(), month.intValue(), day.intValue());
    }

    private Position rowPosition(int row) {
        List<Position> rows = rowPositions();
        if (row < 0 || row >= rows.size()) {
            throw fail("No row " + row + " in the recording; it has " + rows.size() + " rows");
        }
        return rows.get(row);
    }

    /**
     * The bar or tick rows, over every message that carries them.
     */
    private List<Position> rowPositions() {
        List<Position> positions = new ArrayList<>();
        for (Recording.Element root : roots) {
            Recording.Element rows = rowsOf(root);
            if (rows == null) continue;
            List<Recording.Element> values = values(rows);
            for (int i = 0; i < values.size(); i++) positions.add(new Position(values, i));
        }
        if (positions.isEmpty()) throw fail("This recording has no bar or tick rows");
        return positions;
    }

    private static Recording.@Nullable Element rowsOf(Recording.Element root) {
        Recording.Element barData = child(root, BAR_DATA);
        if (barData != null) return child(barData, BAR_TICK_DATA);
        Recording.Element tickData = child(root, TICK_DATA);
        return tickData == null ? null : child(tickData, TICK_DATA);
    }

    private Position fieldInfoPosition(String field) {
        for (Position position : fieldInfoPositions()) {
            if (answersTo(position.element(), field)) return position;
        }
        throw fail("No field " + field + " in the recording; it has: " + fieldInfoPositions().stream()
                .map(p -> String.valueOf(fieldNameOf(p.element()))).collect(Collectors.joining(", ")));
    }

    private List<Position> fieldInfoPositions() {
        List<Position> positions = new ArrayList<>();
        for (Recording.Element root : roots) {
            Recording.Element fieldData = child(root, FIELD_DATA);
            if (fieldData == null || !fieldData.array()) continue;
            List<Recording.Element> entries = values(fieldData);
            for (int i = 0; i < entries.size(); i++) positions.add(new Position(entries, i));
        }
        return positions;
    }

    /**
     * A field-information entry answers to its id and to its mnemonic.
     */
    private static boolean answersTo(Recording.Element entry, String field) {
        if (field.equals(text(entry, ID))) return true;
        Recording.Element info = child(entry, FIELD_INFO);
        return info != null && field.equals(text(info, MNEMONIC));
    }

    private static @Nullable String fieldNameOf(Recording.Element entry) {
        String id = text(entry, ID);
        if (id != null) return id;
        Recording.Element info = child(entry, FIELD_INFO);
        return info == null ? null : text(info, MNEMONIC);
    }

    private Position infoElementPosition(String field, String element) {
        Recording.Element entry = fieldInfoPosition(field).element();
        Recording.Element info = child(entry, FIELD_INFO);
        if (info != null) {
            int index = indexOf(children(info), element);
            if (index >= 0) return new Position(children(info), index);
        }
        int index = indexOf(children(entry), element);
        if (index >= 0) return new Position(children(entry), index);
        throw fail("No " + element + " of field " + field + " in the recording; it has: "
                + names(info == null ? List.of() : children(info)) + "; the field entry itself has: "
                + names(children(entry)));
    }

    private static Position childPosition(Recording.Element parent, String name, Supplier<String> absent) {
        int index = indexOf(children(parent), name);
        if (index < 0) throw fail(absent.get());
        return new Position(children(parent), index);
    }

    /**
     * Where an element sits: the list that holds it and its place in that list, so that it can be replaced, removed
     * or copied.
     */
    private record Position(List<Recording.Element> list, int index) {

        Recording.Element element() {
            return list.get(index);
        }

        void set(Object value, String where) {
            list.set(index, valued(element(), value, where));
        }

        void remove() {
            list.remove(index);
        }

        void duplicate(int copies) {
            if (copies < 1) throw fail("A duplicate makes at least one copy, not " + copies);
            Recording.Element original = element();
            for (int i = 0; i < copies; i++) list.add(index + 1 + i, copy(original));
        }
    }

    // ---- values ---------------------------------------------------------------------------------------------------

    private static Recording.Element valued(Recording.Element target, Object value, String where) {
        Set<String> allowed = DATATYPES_BY_TYPE.getOrDefault(value.getClass(), Set.of());
        if (target.array() || !allowed.contains(target.datatype())) {
            throw fail("Cannot set " + where + ": " + article(value.getClass().getSimpleName()) + " cannot replace "
                    + article(target.array() ? "array of " + target.datatype() : target.datatype()));
        }
        return new Recording.Element(target.name(), target.datatype(), false, false, node(value),
                null, null);
    }

    private static JsonNode node(Object value) {
        if (value instanceof Double d) {
            return d.isNaN() || d.isInfinite() ? NODES.textNode(String.valueOf(d)) : NODES.numberNode(d);
        }
        if (value instanceof Integer i) return NODES.numberNode(i);
        if (value instanceof Long l) return NODES.numberNode(l);
        if (value instanceof Boolean b) return NODES.booleanNode(b);
        if (value instanceof Datetime datetime) return Recordings.datetime(datetime);
        if (value instanceof LocalDate date) {
            Datetime datetime = new Datetime();
            datetime.setYear(date.getYear());
            datetime.setMonth(date.getMonthValue());
            datetime.setDayOfMonth(date.getDayOfMonth());
            return Recordings.datetime(datetime);
        }
        return NODES.textNode(String.valueOf(value));
    }

    private static String article(String word) {
        return ("AEIOU".indexOf(word.charAt(0)) >= 0 ? "an " : "a ") + word;
    }

    // ---- the tree -------------------------------------------------------------------------------------------------

    /**
     * The same tree with every list of its own, so that edits reach nothing the recording shares with another test.
     */
    private static Recording.Element copy(Recording.Element element) {
        return new Recording.Element(element.name(), element.datatype(), element.array(), element.isNull(),
                element.value(), copyAll(element.children()), copyAll(element.values()));
    }

    private static @Nullable List<Recording.Element> copyAll(@Nullable List<Recording.Element> elements) {
        if (elements == null) return null;
        List<Recording.Element> copies = new ArrayList<>(elements.size());
        for (Recording.Element element : elements) copies.add(copy(element));
        return copies;
    }

    private static List<Recording.Element> children(Recording.Element element) {
        List<Recording.Element> children = element.children();
        return children == null ? List.of() : children;
    }

    private static List<Recording.Element> values(Recording.Element element) {
        List<Recording.Element> values = element.values();
        return values == null ? List.of() : values;
    }

    private static Recording.@Nullable Element child(Recording.Element element, String name) {
        for (Recording.Element child : children(element)) {
            if (name.equals(child.name())) return child;
        }
        return null;
    }

    private static @Nullable String text(Recording.Element element, String name) {
        Recording.Element child = child(element, name);
        JsonNode value = child == null ? null : child.value();
        return value == null ? null : value.asText();
    }

    private static int indexOf(List<Recording.Element> elements, String name) {
        for (int i = 0; i < elements.size(); i++) {
            if (name.equals(elements.get(i).name())) return i;
        }
        return -1;
    }

    private static String names(List<Recording.Element> elements) {
        return elements.stream().map(Recording.Element::name).collect(Collectors.joining(", "));
    }

    private static AssertionError fail(String message) {
        return new AssertionError(message);
    }
}
