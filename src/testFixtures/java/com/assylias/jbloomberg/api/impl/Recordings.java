package com.assylias.jbloomberg.api.impl;

import com.bloomberglp.blpapi.CorrelationID;
import com.bloomberglp.blpapi.Datetime;
import com.bloomberglp.blpapi.Element;
import com.bloomberglp.blpapi.Event;
import com.bloomberglp.blpapi.InvalidConversionException;
import com.bloomberglp.blpapi.Message;
import com.bloomberglp.blpapi.Name;
import com.bloomberglp.blpapi.NotFoundException;
import com.bloomberglp.blpapi.Operation;
import com.bloomberglp.blpapi.Schema;
import com.bloomberglp.blpapi.SchemaElementDefinition;
import com.bloomberglp.blpapi.Service;
import com.bloomberglp.blpapi.test.MessageFormatter;
import com.bloomberglp.blpapi.test.MessageProperties;
import com.bloomberglp.blpapi.test.TestUtil;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.util.DefaultIndenter;
import com.fasterxml.jackson.core.util.DefaultPrettyPrinter;
import com.fasterxml.jackson.core.util.Separators;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystem;
import java.nio.file.FileSystemAlreadyExistsException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Reads and writes {@link Recording}s: from a blpapi tree, real or recorded, into the model; from the model into
 * events, messages and elements built by blpapi's {@code TestUtil}; to and from JSON; and the folder and
 * file a recording lives in.
 * <p>
 * Every scalar is read through the accessor for its datatype, never through {@code toString()}, and a datatype the
 * format does not handle fails the conversion rather than being skipped. Doubles and floats survive bit for bit,
 * negative zero included; NaN and the infinities are written as the strings {@code "NaN"}, {@code "Infinity"} and
 * {@code "-Infinity"}. A {@code Datetime} is stored as its parts and the flags saying which parts it has, so a time
 * stays a time and a date typed as a time keeps its date. The correlation slot is symbolic: whoever records names
 * the slot for each correlation id, whoever replays resolves each slot to a correlation id of the current run.
 * Files are pretty-printed with keys in a fixed order and {@code \n} line endings on every platform, so the same
 * tree gives the same bytes wherever it is written. Reading a recording is all a consumer of the test fixtures does;
 * writing one belongs to the recording side and lives there.
 */
final class Recordings {

    /**
     * Where a recording run writes the sanitised copies, which is where they are committed from.
     */
    static final Path RECORDED_SOURCE = Path.of("src", "testFixtures", "resources", "com", "assylias", "jbloomberg",
            "api", "impl", "recorded");

    /**
     * Where sanitised recordings live, under {@code <operation or kind>/}: the fixtures' resource folder of a checkout,
     * which is where a recording run writes them, and the {@code recorded} folder of this package on the classpath when
     * there is no checkout, which is all a consumer of the test fixtures has. Both sit under the package path, so a
     * folder of the same name in a consumer's project or on its classpath is never taken for them.
     */
    static final Path RECORDED = recordedRoot();

    /**
     * Where the raw copies with real values live, with the same names. Not committed.
     */
    static final Path RECORDED_RAW = Path.of("src", "test", "resources", "recorded-raw");

    /**
     * The folder the recordings sit in on the classpath, under the path of this package.
     */
    private static final String RECORDED_ON_THE_CLASSPATH = "/com/assylias/jbloomberg/api/impl/recorded";

    private static final int MAX_DESCRIPTION_LENGTH = 60;
    private static final int KEY_LENGTH = 12;
    private static final Set<String> NON_FINITE = Set.of("NaN", "Infinity", "-Infinity");
    private static final Map<String, Schema.Datatype> DATATYPES = byName(List.of(Schema.Datatype.BOOL,
            Schema.Datatype.BYTEARRAY, Schema.Datatype.CHAR, Schema.Datatype.DATE, Schema.Datatype.DATETIME,
            Schema.Datatype.ENUMERATION, Schema.Datatype.FLOAT32, Schema.Datatype.FLOAT64, Schema.Datatype.INT32,
            Schema.Datatype.INT64, Schema.Datatype.STRING, Schema.Datatype.TIME, Schema.Datatype.SEQUENCE,
            Schema.Datatype.CHOICE));
    private static final Map<String, Event.EventType> EVENT_TYPES = byName(List.of(Event.EventType.ADMIN,
            Event.EventType.SESSION_STATUS, Event.EventType.SUBSCRIPTION_STATUS, Event.EventType.REQUEST_STATUS,
            Event.EventType.SERVICE_STATUS, Event.EventType.RESPONSE, Event.EventType.PARTIAL_RESPONSE,
            Event.EventType.SUBSCRIPTION_DATA, Event.EventType.TIMEOUT, Event.EventType.AUTHORIZATION_STATUS,
            Event.EventType.RESOLUTION_STATUS, Event.EventType.TOPIC_STATUS, Event.EventType.REQUEST,
            Event.EventType.TOKEN_STATUS));

    private static final String MARKET_DATA_EVENTS = "MarketDataEvents";

    /**
     * The service a response defined by its own messages is said to come from, since the library does not ask.
     */
    private static final String RESPONSES = "//blp/recorded";

    /**
     * The message an element built on its own sits in when it is not a sequence.
     */
    private static final String STANDALONE = "Standalone";

    private static final Map<String, Optional<SchemaElementDefinition>> ADMIN_DEFINITIONS = new ConcurrentHashMap<>();
    private static final Map<String, Optional<SchemaElementDefinition>> AUTHORISATION_DEFINITIONS =
            new ConcurrentHashMap<>();

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;
    private static final ObjectMapper MAPPER = JsonMapper.builder()
            .defaultPropertyInclusion(JsonInclude.Value.empty().withValueInclusion(JsonInclude.Include.NON_NULL))
            .build();
    private static final ObjectWriter WRITER = MAPPER.writer(prettyPrinter());

    private Recordings() {
    }

    // ---- where the recordings are ---------------------------------------------------------------------------------

    private static Path recordedRoot() {
        return Files.isDirectory(RECORDED_SOURCE) ? RECORDED_SOURCE : classpath();
    }

    /**
     * The {@code recorded} folder of this package on the classpath, inside the test fixtures artefact or in the folder
     * its resources were built into. The file system of an artefact is opened once and stays open, since the recordings
     * are read throughout a run.
     */
    static Path classpath() {
        URL url = Recordings.class.getResource(RECORDED_ON_THE_CLASSPATH);
        if (url == null) {
            throw new IllegalStateException("No recorded responses on the classpath: the test fixtures of jBloomberg "
                    + "carry them under " + RECORDED_ON_THE_CLASSPATH);
        }
        URI uri;
        try {
            uri = url.toURI();
        } catch (URISyntaxException e) {
            throw new IllegalStateException("Cannot read the recordings at " + url, e);
        }
        if (!"jar".equals(uri.getScheme())) return Path.of(uri);
        return fileSystem(uri).getPath(RECORDED_ON_THE_CLASSPATH);
    }

    private static FileSystem fileSystem(URI uri) {
        try {
            return FileSystems.newFileSystem(uri, Map.of());
        } catch (FileSystemAlreadyExistsException e) {
            return FileSystems.getFileSystem(uri);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot open the artefact holding the recordings, " + uri, e);
        }
    }

    // ---- from blpapi to the model ---------------------------------------------------------------------------------

    /**
     * @param slotOf names the slot of a correlation id; a null answer fails the conversion
     */
    static Recording.Event of(Event event, Function<CorrelationID, @Nullable String> slotOf) {
        List<Recording.Message> messages = new ArrayList<>();
        for (Message message : event) messages.add(of(message, slotOf));
        return new Recording.Event(event.eventType().toString(), messages);
    }

    /**
     * @param slotOf names the slot of a correlation id; a null answer fails the conversion
     */
    @SuppressWarnings("deprecation")
    static Recording.Message of(Message message, Function<CorrelationID, @Nullable String> slotOf) {
        CorrelationID id = message.correlationID();
        String slot = id == null ? null : slotOf.apply(id);
        if (id != null && slot == null) {
            throw new IllegalArgumentException("No correlation slot for " + id + " on message "
                    + message.messageType());
        }
        String topic = message.topicName();
        return new Recording.Message(message.messageType().toString(), topic == null || topic.isEmpty() ? null : topic,
                slot, of(message.asElement()));
    }

    static Recording.Element of(Element element) {
        String name = element.name().toString();
        Schema.Datatype datatype = element.datatype();
        if (element.isArray()) {
            List<Recording.Element> values = new ArrayList<>();
            for (int i = 0; i < element.numValues(); i++) {
                values.add(complex(datatype)
                        ? of(element.getValueAsElement(i))
                        : new Recording.Element(name, datatype.toString(), false, false, scalar(element, i), null,
                                null));
            }
            return new Recording.Element(name, datatype.toString(), true, element.isNull(), null, null, values);
        }
        if (complex(datatype)) {
            List<Recording.Element> children = new ArrayList<>();
            for (int i = 0; i < element.numElements(); i++) children.add(of(element.getElement(i)));
            return new Recording.Element(name, datatype.toString(), false, element.isNull(), null, children, null);
        }
        boolean isNull = element.isNull();
        return new Recording.Element(name, datatype.toString(), false, isNull, isNull ? null : scalar(element, 0),
                null, null);
    }

    /**
     * Whether the datatype is one that holds named children: a sequence, or the choice a response body is.
     */
    private static boolean complex(Schema.Datatype datatype) {
        return datatype == Schema.Datatype.SEQUENCE || datatype == Schema.Datatype.CHOICE;
    }

    private static JsonNode scalar(Element element, int index) {
        Schema.Datatype datatype = element.datatype();
        if (datatype == Schema.Datatype.BOOL) return NODES.booleanNode(element.getValueAsBool(index));
        if (datatype == Schema.Datatype.CHAR) return NODES.textNode(String.valueOf(element.getValueAsChar(index)));
        if (datatype == Schema.Datatype.INT32) return NODES.numberNode(element.getValueAsInt32(index));
        if (datatype == Schema.Datatype.INT64) return NODES.numberNode(element.getValueAsInt64(index));
        if (datatype == Schema.Datatype.FLOAT32) return NODES.numberNode(element.getValueAsFloat32(index));
        if (datatype == Schema.Datatype.FLOAT64) return NODES.numberNode(element.getValueAsFloat64(index));
        if (datatype == Schema.Datatype.STRING || datatype == Schema.Datatype.ENUMERATION) {
            return NODES.textNode(element.getValueAsString(index));
        }
        if (datatype == Schema.Datatype.DATE || datatype == Schema.Datatype.TIME
                || datatype == Schema.Datatype.DATETIME) {
            return MAPPER.valueToTree(of(element.getValueAsDatetime(index)));
        }
        throw new IllegalArgumentException("Cannot record " + element.name() + ": the recording format does not handle "
                + datatype);
    }

    /**
     * The JSON a {@code Datetime} is stored as, so that a value a test substitutes is written as a recorded one is.
     */
    static JsonNode datetime(Datetime value) {
        return MAPPER.valueToTree(of(value));
    }

    private static Recording.Datetime of(Datetime value) {
        return new Recording.Datetime(
                partIf(value, Datetime.YEAR, value.year()),
                partIf(value, Datetime.MONTH, value.month()),
                partIf(value, Datetime.DAY_OF_MONTH, value.dayOfMonth()),
                partIf(value, Datetime.HOUR, value.hour()),
                partIf(value, Datetime.MINUTE, value.minute()),
                partIf(value, Datetime.SECOND, value.second()),
                value.hasParts(Datetime.PICOSECOND) ? null : partIf(value, Datetime.MILLISECOND, value.nanosecond()),
                value.hasParts(Datetime.PICOSECOND) ? value.picosecond() : null,
                partIf(value, Datetime.TIME_ZONE_OFFSET, value.timezoneOffsetMinutes()),
                partsOf(value));
    }

    private static @Nullable Integer partIf(Datetime value, int flag, int part) {
        return value.hasParts(flag) ? part : null;
    }

    /**
     * The flags in a fixed order. blpapi's fraction flags include one another, MICROSECOND implying MILLISECOND and
     * so on, so only the finest one is listed and setting it back restores the others.
     */
    private static List<Recording.Datetime.Part> partsOf(Datetime value) {
        List<Recording.Datetime.Part> parts = new ArrayList<>();
        if (value.hasParts(Datetime.YEAR)) parts.add(Recording.Datetime.Part.YEAR);
        if (value.hasParts(Datetime.MONTH)) parts.add(Recording.Datetime.Part.MONTH);
        if (value.hasParts(Datetime.DAY_OF_MONTH)) parts.add(Recording.Datetime.Part.DAY_OF_MONTH);
        if (value.hasParts(Datetime.HOUR)) parts.add(Recording.Datetime.Part.HOUR);
        if (value.hasParts(Datetime.MINUTE)) parts.add(Recording.Datetime.Part.MINUTE);
        if (value.hasParts(Datetime.SECOND)) parts.add(Recording.Datetime.Part.SECOND);
        if (value.hasParts(Datetime.PICOSECOND)) parts.add(Recording.Datetime.Part.PICOSECOND);
        else if (value.hasParts(Datetime.NANOSECOND)) parts.add(Recording.Datetime.Part.NANOSECOND);
        else if (value.hasParts(Datetime.MICROSECOND)) parts.add(Recording.Datetime.Part.MICROSECOND);
        else if (value.hasParts(Datetime.MILLISECOND)) parts.add(Recording.Datetime.Part.MILLISECOND);
        if (value.hasParts(Datetime.TIME_ZONE_OFFSET)) parts.add(Recording.Datetime.Part.TIME_ZONE_OFFSET);
        return parts;
    }

    // ---- from the model to what the library reads -----------------------------------------------------------------

    /**
     * The events of a recording as blpapi's {@code TestUtil} builds them. A status message is built from blpapi's
     * own definition of it, a {@code MarketDataEvents} message from the extract of {@code //blp/mktdata}, and the
     * responses from a {@link ResponseSchema} derived from every response of the recording.
     *
     * @param correlationIdOf resolves a slot to a correlation id of this run; a null answer fails the conversion
     */
    static List<Event> events(Recording recording, Function<String, @Nullable CorrelationID> correlationIdOf) {
        Responses responses = new Responses(serviceOf(recording), recording.events());
        List<Event> events = new ArrayList<>();
        for (Recording.Event event : recording.events()) events.add(event(event, responses, correlationIdOf));
        return events;
    }

    /**
     * One event as blpapi's {@code TestUtil} builds it, its responses defined by its own messages: a scripted answer,
     * or an event taken out of a recording.
     *
     * @param correlationIdOf resolves a slot to a correlation id of this run; a null answer fails the conversion
     */
    static Event event(Recording.Event event, Function<String, @Nullable CorrelationID> correlationIdOf) {
        return event(event, new Responses(RESPONSES, List.of(event)), correlationIdOf);
    }

    /**
     * An event of the given type carrying the given messages, built anew since a message blpapi built belongs to its
     * own event: each message is read back into the model and built again with its correlation id, its responses
     * defined by the messages together.
     */
    static Event event(Event.EventType type, List<? extends Message> messages) {
        Map<String, CorrelationID> ids = new HashMap<>();
        return event(model(type, messages, ids), ids::get);
    }

    /**
     * The model of an event of the given messages; each correlation id is given a slot, recorded in {@code ids}.
     */
    static Recording.Event model(Event.EventType type, List<? extends Message> messages,
                                 Map<String, CorrelationID> ids) {
        Map<CorrelationID, String> slots = new HashMap<>();
        List<Recording.Message> models = new ArrayList<>();
        for (Message message : messages) {
            models.add(of(message, id -> slots.computeIfAbsent(id, unseen -> {
                String slot = "message" + slots.size();
                ids.put(slot, unseen);
                return slot;
            })));
        }
        return new Recording.Event(type.toString(), models);
    }

    private static Event event(Recording.Event event, Responses responses,
                               Function<String, @Nullable CorrelationID> correlationIdOf) {
        Event.EventType type = EVENT_TYPES.get(event.type());
        if (type == null) throw new IllegalArgumentException("Unknown event type " + event.type());
        Event built = TestUtil.createEvent(type);
        for (Recording.Message message : event.messages()) {
            String slot = message.correlationSlot();
            CorrelationID id = slot == null ? null : correlationIdOf.apply(slot);
            if (slot != null && id == null) {
                throw new IllegalArgumentException("No correlation id for slot " + slot + " on message "
                        + message.messageType());
            }
            if (!message.element().name().equals(message.messageType())) {
                throw new IllegalArgumentException("Message type " + message.messageType() + " does not match its "
                        + "element " + message.element().name());
            }
            MessageProperties properties = new MessageProperties();
            if (id != null) properties.setCorrelationId(id);
            MessageFormatter formatter = TestUtil.appendMessage(built, responses.definition(message.messageType()),
                    properties);
            try {
                fill(formatter, message.element());
            } catch (RuntimeException e) {
                throw new IllegalArgumentException("Cannot build " + message.messageType() + ": " + e.getMessage(), e);
            }
        }
        return built;
    }

    /**
     * One message on its own, its definition chosen as {@link #events} chooses it.
     *
     * @param correlationIdOf resolves a slot to a correlation id of this run; a null answer fails the conversion
     */
    static Message message(Recording.Message message, Function<String, @Nullable CorrelationID> correlationIdOf) {
        return event(new Recording.Event(Event.EventType.RESPONSE.toString(), List.of(message)), correlationIdOf)
                .iterator().next();
    }

    /**
     * An element on its own, built by blpapi as the root of a message whose definition is learnt from the element
     * itself. A scalar or an array is built as the only child of such a message.
     */
    static Element element(Recording.Element node) {
        boolean root = !node.array() && complex(datatype(node));
        Recording.Element message = root
                ? node
                : new Recording.Element(STANDALONE, Schema.Datatype.SEQUENCE.toString(), false, false, null,
                        List.of(node), null);
        Recording.Message model = new Recording.Message(message.name(), null, null, message);
        Event event = TestUtil.createEvent(Event.EventType.RESPONSE);
        MessageFormatter formatter = TestUtil.appendMessage(event,
                ResponseSchema.of(RESPONSES, List.of(model)).definition(message.name()));
        fill(formatter, message);
        Element built = event.iterator().next().asElement();
        return root ? built : built.getElement(Name.getName(node.name()));
    }

    /**
     * Where each message of an event gets its definition: blpapi's own for a status message, the extract of
     * {@code //blp/mktdata} for subscription data, and a response definition learnt from the events, derived on first
     * need.
     */
    private static final class Responses {
        private final String service;
        private final List<Recording.Event> events;
        private @Nullable ResponseSchema derived;

        private Responses(String service, List<Recording.Event> events) {
            this.service = service;
            this.events = events;
        }

        SchemaElementDefinition definition(String messageType) {
            SchemaElementDefinition admin = adminDefinition(messageType);
            if (admin != null) return admin;
            if (MARKET_DATA_EVENTS.equals(messageType)) {
                return Schemas.service(ServiceUri.MARKET_DATA.uri()).getEventDefinition(Name.getName(messageType));
            }
            SchemaElementDefinition authorisation = authorisationDefinition(messageType);
            if (authorisation != null) return authorisation;
            ResponseSchema schema = derived;
            if (schema == null) {
                List<Recording.Message> responses = new ArrayList<>();
                for (Recording.Event event : events) {
                    for (Recording.Message message : event.messages()) {
                        if (adminDefinition(message.messageType()) == null
                                && authorisationDefinition(message.messageType()) == null
                                && !MARKET_DATA_EVENTS.equals(message.messageType())) {
                            responses.add(message);
                        }
                    }
                }
                schema = ResponseSchema.of(service, responses);
                derived = schema;
            }
            return schema.definition(messageType);
        }
    }

    /**
     * blpapi's own definition of a status message, such as {@code SessionStarted} or {@code SubscriptionFailure}, or
     * null when the message type is not one of them.
     */
    static @Nullable SchemaElementDefinition adminDefinition(String messageType) {
        return ADMIN_DEFINITIONS.computeIfAbsent(messageType, type -> {
            try {
                return Optional.of(TestUtil.getAdminMessageDefinition(Name.getName(type)));
            } catch (NotFoundException e) {
                return Optional.empty();
            }
        }).orElse(null);
    }

    /**
     * The definition of an answer or an event of {@code //blp/apiauth}, such as {@code AuthorizationSuccess} or
     * {@code AuthorizationRevoked}, from its extract,
     * or null when the message type is not one of them. A desktop terminal authorises nobody: only the Server API
     * recordings hold one.
     */
    static @Nullable SchemaElementDefinition authorisationDefinition(String messageType) {
        return AUTHORISATION_DEFINITIONS.computeIfAbsent(messageType, type -> {
            Service service = Schemas.service(ServiceUri.AUTHORIZATION.uri());
            for (int i = 0; i < service.numOperations(); i++) {
                Operation operation = service.getOperation(i);
                for (int j = 0; j < operation.numResponseDefinitions(); j++) {
                    SchemaElementDefinition response = operation.responseDefinition(j);
                    if (response.name().toString().equals(type)) return Optional.of(response);
                }
            }
            for (int i = 0; i < service.numEventDefinitions(); i++) {
                SchemaElementDefinition event = service.getEventDefinition(i);
                if (event.name().toString().equals(type)) return Optional.of(event);
            }
            return Optional.empty();
        }).orElse(null);
    }

    /**
     * A message built from the given definition, which refuses an element it does not declare.
     *
     * @throws IllegalArgumentException when the definition refuses the message
     */
    static Message checkedAgainst(Recording.Message message, SchemaElementDefinition definition) {
        Event event = TestUtil.createEvent(Event.EventType.RESPONSE);
        try {
            fill(TestUtil.appendMessage(event, definition), message.element());
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Cannot build " + message.messageType() + ": " + e.getMessage(), e);
        }
        return event.iterator().next();
    }

    private static String serviceOf(Recording recording) {
        String service = recording.service();
        return service == null ? RESPONSES : service;
    }

    private static void fill(MessageFormatter formatter, Recording.Element node) {
        if (node.children() == null) return;
        for (Recording.Element child : node.children()) {
            Name name = Name.getName(child.name());
            if (child.isNull()) {
                setNull(formatter, name, child);
            } else if (child.array()) {
                formatter.pushElement(name);
                for (Recording.Element item : present(child.values(), "values", child)) {
                    if (complex(datatype(item))) {
                        formatter.appendElement();
                        fill(formatter, item);
                        formatter.popElement();
                    } else {
                        append(formatter, item);
                    }
                }
                formatter.popElement();
            } else if (complex(datatype(child))) {
                formatter.pushElement(name);
                fill(formatter, child);
                formatter.popElement();
            } else {
                set(formatter, name, child);
            }
        }
    }

    /**
     * A null element. blpapi sets a scalar to null but refuses to for an array and for some sequences, such as the
     * parts of a {@code ServiceDown}; such an element is left out.
     */
    private static void setNull(MessageFormatter formatter, Name name, Recording.Element node) {
        try {
            formatter.setElementNull(name);
        } catch (InvalidConversionException e) {
            if (!node.array() && !complex(datatype(node))) throw e;
        }
    }

    private static void set(MessageFormatter formatter, Name name, Recording.Element node) {
        Object value = scalar(node);
        switch (value) {
            case Boolean b -> formatter.setElement(name, b);
            case Character c -> formatter.setElement(name, c);
            case Integer i -> formatter.setElement(name, i);
            case Long l -> formatter.setElement(name, l);
            case Float f -> formatter.setElement(name, f);
            case Double d -> formatter.setElement(name, d);
            case String s -> formatter.setElement(name, s);
            case Name n -> formatter.setElement(name, n);
            case Datetime d -> formatter.setElement(name, d);
            default -> throw new IllegalArgumentException("Cannot replay " + node.name() + ": " + value);
        }
    }

    private static void append(MessageFormatter formatter, Recording.Element node) {
        Object value = scalar(node);
        switch (value) {
            case Boolean b -> formatter.appendValue(b);
            case Character c -> formatter.appendValue(c);
            case Integer i -> formatter.appendValue(i);
            case Long l -> formatter.appendValue(l);
            case Float f -> formatter.appendValue(f);
            case Double d -> formatter.appendValue(d);
            case String s -> formatter.appendValue(s);
            case Name n -> formatter.appendValue(n);
            case Datetime d -> formatter.appendValue(d);
            default -> throw new IllegalArgumentException("Cannot replay " + node.name() + ": " + value);
        }
    }

    /**
     * The value of a scalar node as the type blpapi sets it from: an enumeration is a {@link Name}.
     */
    private static Object scalar(Recording.Element node) {
        String name = node.name();
        Schema.Datatype datatype = datatype(node);
        JsonNode value = present(node.value(), "value", node);
        if (datatype == Schema.Datatype.BOOL && value.isBoolean()) return value.booleanValue();
        if (datatype == Schema.Datatype.CHAR && value.isTextual() && value.textValue().length() == 1) {
            return value.textValue().charAt(0);
        }
        if (datatype == Schema.Datatype.INT32 && value.isIntegralNumber() && value.canConvertToInt()) {
            return value.intValue();
        }
        if (datatype == Schema.Datatype.INT64 && value.isIntegralNumber() && value.canConvertToLong()) {
            return value.longValue();
        }
        if (datatype == Schema.Datatype.FLOAT32 && isFloatingPoint(value)) return (float) doubleOf(value);
        if (datatype == Schema.Datatype.FLOAT64 && isFloatingPoint(value)) return doubleOf(value);
        if (datatype == Schema.Datatype.STRING && value.isTextual()) return value.textValue();
        if (datatype == Schema.Datatype.ENUMERATION && value.isTextual()) return Name.getName(value.textValue());
        if ((datatype == Schema.Datatype.DATE || datatype == Schema.Datatype.TIME
                || datatype == Schema.Datatype.DATETIME) && value.isObject()) {
            return datetime(name, value);
        }
        throw new IllegalArgumentException("Cannot replay " + name + ": " + datatype + " with value " + value);
    }

    static Schema.Datatype datatype(Recording.Element node) {
        Schema.Datatype datatype = DATATYPES.get(node.datatype());
        if (datatype == null) {
            throw new IllegalArgumentException("Unknown datatype " + node.datatype() + " on " + node.name());
        }
        return datatype;
    }

    /**
     * The datatype blpapi names so, e.g. {@code FLOAT64}.
     */
    static Schema.Datatype datatype(String name) {
        Schema.Datatype datatype = DATATYPES.get(name);
        if (datatype == null) throw new IllegalArgumentException("Unknown datatype " + name);
        return datatype;
    }

    private static <T> T present(@Nullable T field, String what, Recording.Element node) {
        if (field == null) throw new IllegalArgumentException("Cannot replay " + node.name() + ": no " + what);
        return field;
    }

    private static boolean isFloatingPoint(JsonNode value) {
        return value.isNumber() || (value.isTextual() && NON_FINITE.contains(value.textValue()));
    }

    private static double doubleOf(JsonNode value) {
        return value.isNumber() ? value.doubleValue() : Double.parseDouble(value.textValue());
    }

    private static Datetime datetime(String name, JsonNode value) {
        Recording.Datetime model;
        try {
            model = MAPPER.treeToValue(value, Recording.Datetime.class);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Cannot replay " + name + ": " + e.getMessage(), e);
        }
        Datetime datetime = new Datetime();
        for (Recording.Datetime.Part part : model.parts()) {
            switch (part) {
                case YEAR -> datetime.setYear(required(model.year(), name, part));
                case MONTH -> datetime.setMonth(required(model.month(), name, part));
                case DAY_OF_MONTH -> datetime.setDayOfMonth(required(model.day(), name, part));
                case HOUR -> datetime.setHour(required(model.hour(), name, part));
                case MINUTE -> datetime.setMinute(required(model.minute(), name, part));
                case SECOND -> datetime.setSecond(required(model.second(), name, part));
                case MILLISECOND -> datetime.setMillisecond(fraction(model.nanosecond(), 1_000_000, name, part));
                case MICROSECOND -> datetime.setMicrosecond(fraction(model.nanosecond(), 1_000, name, part));
                case NANOSECOND -> datetime.setNanosecond(fraction(model.nanosecond(), 1, name, part));
                case PICOSECOND -> datetime.setPicosecond(picoseconds(model.picosecond(), name, part));
                case TIME_ZONE_OFFSET -> datetime.setTimezoneOffsetMinutes(required(model.offsetMinutes(), name, part));
            }
        }
        return datetime;
    }

    private static int required(@Nullable Integer value, String name, Recording.Datetime.Part part) {
        if (value == null) {
            throw new IllegalArgumentException("Cannot replay " + name + ": " + part + " is listed among its parts but "
                    + "has no value");
        }
        return value;
    }

    private static long picoseconds(@Nullable Long picosecond, String name, Recording.Datetime.Part part) {
        if (picosecond == null) {
            throw new IllegalArgumentException("Cannot replay " + name + ": " + part + " is listed among its parts but "
                    + "has no value");
        }
        return picosecond;
    }

    private static int fraction(@Nullable Integer nanosecond, int nanosecondsPerUnit, String name,
                                Recording.Datetime.Part part) {
        int nanoseconds = required(nanosecond, name, part);
        if (nanoseconds % nanosecondsPerUnit != 0) {
            throw new IllegalArgumentException("Cannot replay " + name + ": " + nanoseconds + " nanoseconds is not a "
                    + "whole number at " + part + " precision");
        }
        return nanoseconds / nanosecondsPerUnit;
    }

    // ---- JSON -----------------------------------------------------------------------------------------------------

    static String toJson(Recording recording) {
        try {
            return WRITER.writeValueAsString(recording) + "\n";
        } catch (JsonProcessingException e) {
            throw new UncheckedIOException(e);
        }
    }

    static Recording fromJson(String json) {
        try {
            return MAPPER.readValue(json, Recording.class);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Not a recording: " + e.getMessage(), e);
        }
    }

    static Recording read(Path file) {
        String json;
        try {
            json = Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read " + file, e);
        }
        try {
            return fromJson(json);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(file + ": " + e.getMessage(), e);
        }
    }

    private static DefaultPrettyPrinter prettyPrinter() {
        DefaultIndenter indenter = new DefaultIndenter("  ", "\n");
        Separators separators = Separators.createDefaultInstance()
                .withObjectFieldValueSpacing(Separators.Spacing.AFTER)
                .withObjectEmptySeparator("")
                .withArrayEmptySeparator("");
        return new DefaultPrettyPrinter(separators).withObjectIndenter(indenter).withArrayIndenter(indenter);
    }

    // ---- folders and files ----------------------------------------------------------------------------------------

    /**
     * The file of a recording under the given root: {@code <operation>/} for a request, {@code <kind>/} for the
     * other kinds, then {@link #fileName}.
     */
    static Path file(Path root, Recording recording, String shortDescription, String keyHex) {
        return root.resolve(folderOf(recording)).resolve(fileName(shortDescription, keyHex));
    }

    /**
     * {@code <short description>-<12 hex characters of the key>.json}. The description is for people and is made
     * file-safe here: anything but letters, digits, {@code +}, {@code _} and {@code -} becomes {@code _}, and it is
     * cut to sixty characters. The hex is what a recording is looked up by.
     */
    static String fileName(String shortDescription, String keyHex) {
        if (shortDescription.isEmpty()) throw new IllegalArgumentException("A recording needs a short description");
        if (!keyHex.matches("[0-9a-f]{12}")) {
            throw new IllegalArgumentException("A recording is named after twelve lower-case hex characters of its "
                    + "key, not " + keyHex);
        }
        String safe = shortDescription.replaceAll("[^A-Za-z0-9+_-]", "_");
        if (safe.length() > MAX_DESCRIPTION_LENGTH) safe = safe.substring(0, MAX_DESCRIPTION_LENGTH);
        return safe + "-" + keyHex + ".json";
    }

    /**
     * The folder recordings of a kind other than a request live in, under the given root.
     */
    static Path folder(Path root, Recording.Kind kind) {
        if (kind == Recording.Kind.REQUEST) {
            throw new IllegalArgumentException("A request recording lives under its operation, not under " + kind);
        }
        return root.resolve(kind.name().toLowerCase(Locale.ROOT));
    }

    /**
     * The one file of that folder whose name ends in the key, or null when nothing has been recorded under it. Every
     * file found is noted in {@link #FOUND}.
     *
     * @throws IllegalStateException when two files of the folder end in the key, since either could answer
     */
    static @Nullable Path find(Path folder, String keyHex) {
        if (!Files.isDirectory(folder)) return null;
        try (DirectoryStream<Path> files = Files.newDirectoryStream(folder, "*-" + keyHex + ".json")) {
            Iterator<Path> found = files.iterator();
            if (!found.hasNext()) return null;
            Path file = found.next();
            if (found.hasNext()) {
                throw new IllegalStateException("Two recordings in " + folder + " end in the key " + keyHex + ": "
                        + file.getFileName() + " and " + found.next().getFileName());
            }
            FOUND.add(file.toUri());
            return file;
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot look for a recording in " + folder, e);
        }
    }

    /**
     * Every recording {@link #find} has found in this process, so that a run can tell which committed recordings no
     * test looks up.
     */
    static final Set<URI> FOUND = ConcurrentHashMap.newKeySet();

    /**
     * The fields the library asked for alongside every subscription's own when the subscriptions were recorded, after
     * them: the subscription strings the recordings are keyed by hold them.
     */
    static final List<String> RECORDED_TIME_FIELDS = List.of("TRADE_UPDATE_STAMP_RT", "BID_UPDATE_STAMP_RT",
            "ASK_UPDATE_STAMP_RT", "EVENT_TIME", "TIME");

    /**
     * The fields of a subscription as they were asked for when the subscriptions were recorded: these, then the
     * {@link #RECORDED_TIME_FIELDS} not among them.
     */
    static List<String> withRecordedTimeFields(List<String> fields) {
        List<String> all = new ArrayList<>(fields);
        for (String field : RECORDED_TIME_FIELDS) {
            if (!all.contains(field)) all.add(field);
        }
        return List.copyOf(all);
    }

    /**
     * The SHA-256 of a text in lower-case hex. This is what a recording is keyed by: the canonical text of a request,
     * the subscription string of a subscription, or the name of a session sequence, which answers nothing and so has
     * no text of its own.
     */
    static String hash(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * The twelve characters of a key a recording is named after.
     */
    static String keyHex(String hash) {
        return hash.substring(0, KEY_LENGTH);
    }

    private static String folderOf(Recording recording) {
        if (recording.kind() != Recording.Kind.REQUEST) return recording.kind().name().toLowerCase(Locale.ROOT);
        String operation = recording.operation();
        if (operation == null) throw new IllegalArgumentException("A request recording must name its operation");
        return operation;
    }

    private static <T> Map<String, T> byName(List<T> constants) {
        return constants.stream().collect(Collectors.toMap(Object::toString, constant -> constant));
    }
}
