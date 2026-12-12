package com.assylias.jbloomberg.api.impl;

import com.bloomberglp.blpapi.Operation;
import com.bloomberglp.blpapi.SchemaElementDefinition;
import com.bloomberglp.blpapi.SchemaTypeDefinition;
import com.bloomberglp.blpapi.Service;
import com.bloomberglp.blpapi.Session;
import com.bloomberglp.blpapi.SessionOptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * Writes the extracts of Bloomberg's service definitions the test doubles build their requests and subscription
 * messages from, under {@link Schemas#EXTRACTS_SOURCE}. Run it on a terminal when a test needs an element the extracts
 * do not have, or when blpapi changes: {@code ./gradlew test -Pgroups=requires-bloomberg --tests '*SchemaExportTest'}.
 * <p>
 * It opens the services and sends no request. Only what the tests use is written: the request types of the operations
 * the library sends, the responses of the authorisation service and its revocation (no recording holds them), and of
 * {@code MarketDataEvents} only the fields the recordings carry plus those the tests push without a recording. The
 * responses of the other services are not exported: each recording brings its own, derived from what it holds.
 */
@Tag("requires-bloomberg")
class SchemaExportTest {

    /**
     * Subscription fields that tests push although no recording carries them.
     */
    private static final Set<String> FIELDS_PUSHED_WITHOUT_A_RECORDING = Set.of();

    @Test
    void writesTheExtracts() throws Exception {
        Session session = new Session(new SessionOptions());
        if (!session.start()) throw new AssertionError("No terminal: the session did not start");
        try {
            write(session, ServiceUri.REFERENCE_DATA.uri(), List.of(RequestName.REFERENCE_DATA,
                    RequestName.HISTORICAL_DATA, RequestName.INTRADAY_BAR, RequestName.INTRADAY_TICK), false,
                    Map.of());
            write(session, ServiceUri.FIELD_INFORMATION.uri(), List.of(RequestName.FIELD_INFO,
                    RequestName.FIELD_SEARCH), false, Map.of());
            write(session, "//blp/instruments", List.of("instrumentListRequest"), false, Map.of());
            write(session, ServiceUri.AUTHORIZATION.uri(), List.of("AuthorizationRequest",
                    RequestName.USER_ENTITLEMENTS.toString()), true,
                    Map.of("AuthorizationRevoked", Optional.empty()));
            write(session, ServiceUri.MARKET_DATA.uri(), List.of(), false,
                    Map.of("MarketDataEvents", Optional.of(subscriptionFields())));
        } finally {
            session.stop();
        }
    }

    private static void write(Session session, String uri, List<?> operations, boolean withResponses,
                              Map<String, Optional<Set<String>>> events) throws IOException, InterruptedException {
        if (!session.openService(uri)) throw new AssertionError("The terminal did not open " + uri);
        Service service = session.getService(uri);
        SchemaXml extract = new SchemaXml(uri, service.authorizationServiceName());
        List<SchemaXml.Element> responses = new ArrayList<>();
        for (Object name : operations) {
            Operation operation = service.getOperation(name.toString());
            SchemaElementDefinition request = operation.requestDefinition();
            String requestType = type(extract, request.typeDefinition(), null);
            List<String> answers = new ArrayList<>();
            if (withResponses) {
                for (int i = 0; i < operation.numResponseDefinitions(); i++) {
                    SchemaElementDefinition response = operation.responseDefinition(i);
                    answers.add(response.name().toString());
                    SchemaXml.Element choice = new SchemaXml.Element(response.name().toString(),
                            type(extract, response.typeDefinition(), null), 1, 1);
                    if (!responses.contains(choice)) responses.add(choice);
                }
            }
            extract.operation(operation.name().toString(), requestType, answers);
        }
        if (!responses.isEmpty()) {
            extract.type(new SchemaXml.Type(SchemaXml.Type.Kind.CHOICE, SchemaXml.RESPONSE_CHOICE, responses,
                    List.of()));
        }
        for (Map.Entry<String, Optional<Set<String>>> event : events.entrySet()) {
            SchemaElementDefinition definition = service.getEventDefinition(event.getKey());
            extract.event(event.getKey(), type(extract, definition.typeDefinition(), event.getValue().orElse(null)));
        }
        Path file = Schemas.EXTRACTS_SOURCE.resolve(Schemas.fileName(uri));
        Files.createDirectories(file.getParent());
        Files.writeString(file, extract.toXml(), StandardCharsets.US_ASCII);
        SchemaXml.deserialise(extract.toXml(), uri);
    }

    /**
     * Adds a type and the types of its elements to the extract, and gives the name an element refers to it by.
     *
     * @param only the elements to keep, or null to keep them all
     */
    private static String type(SchemaXml extract, SchemaTypeDefinition type, Set<String> only) {
        if (!type.isComplexType() && !type.isEnumerationType()) return SchemaXml.primitive(type.datatype());
        String name = type.name().toString();
        if (extract.hasType(name)) return name;
        if (type.isEnumerationType()) {
            List<String> enumerators = new ArrayList<>();
            for (int i = 0; i < type.enumeration().numConstants(); i++) {
                enumerators.add(type.enumeration().constantAt(i).name().toString());
            }
            extract.type(new SchemaXml.Type(SchemaXml.Type.Kind.ENUMERATION, name, List.of(), enumerators));
            return name;
        }
        List<SchemaXml.Element> elements = new ArrayList<>();
        Set<String> missing = only == null ? new TreeSet<>() : new TreeSet<>(only);
        for (int i = 0; i < type.numElementDefinitions(); i++) {
            SchemaElementDefinition element = type.getElementDefinition(i);
            String elementName = element.name().toString();
            if (only != null && !only.contains(elementName)) continue;
            missing.remove(elementName);
            long max = element.maxValues();
            elements.add(new SchemaXml.Element(elementName, type(extract, element.typeDefinition(), null),
                    element.minValues(),
                    max == SchemaElementDefinition.UNBOUNDED ? SchemaXml.UNBOUNDED : (int) max));
        }
        if (!missing.isEmpty()) throw new AssertionError(name + " has no element " + missing);
        extract.type(new SchemaXml.Type(type.datatype() == com.bloomberglp.blpapi.Schema.Datatype.CHOICE
                ? SchemaXml.Type.Kind.CHOICE : SchemaXml.Type.Kind.SEQUENCE, name, elements, List.of()));
        return name;
    }

    /**
     * The fields of every {@code MarketDataEvents} message the recordings hold, and those the tests push without one.
     */
    private static Set<String> subscriptionFields() {
        Set<String> fields = new TreeSet<>(FIELDS_PUSHED_WITHOUT_A_RECORDING);
        try (Stream<Path> files = Files.walk(Recordings.RECORDED_SOURCE)) {
            for (Path file : files.filter(f -> f.toString().endsWith(".json")).toList()) {
                for (Recording.Event event : Recordings.read(file).events()) {
                    for (Recording.Message message : event.messages()) {
                        if (!message.messageType().equals("MarketDataEvents")) continue;
                        List<Recording.Element> children = message.element().children();
                        if (children != null) children.forEach(child -> fields.add(child.name()));
                    }
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return fields;
    }
}
