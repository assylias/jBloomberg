package com.assylias.jbloomberg.api.impl;

import com.bloomberglp.blpapi.Schema;
import com.bloomberglp.blpapi.Service;
import com.bloomberglp.blpapi.test.TestUtil;
import org.jspecify.annotations.Nullable;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static java.util.Objects.requireNonNull;

/**
 * The definition of a Bloomberg service written as the XML that blpapi's {@code TestUtil.deserializeService} reads.
 * <p>
 * The format is the one of Bloomberg's own published examples: the schemas of the unit test examples shipped with
 * Bloomberg's Python SDK ({@code examples/unittests}, formerly {@code examples/mock-test-examples}, e.g.
 * {@code snippets/test_refdata.py} and {@code market-data-notifier/tests/test_eventprocessor.py}), and the output of
 * {@code TestUtil::serializeService}, documented in Bloomberg's C++ API reference for
 * {@code BloombergLP::blpapi::test::TestUtil}. A {@code ServiceDefinition} holds one {@code service}, with its
 * {@code operation}s (a {@code request} type and the {@code responseSelection}s of a {@code response} choice) and its
 * {@code event}s, then a {@code schema} of {@code sequenceType}, {@code choiceType} and {@code enumerationType}
 * definitions; an {@code element} names its {@code type} and its {@code minOccurs} and {@code maxOccurs}, and an
 * {@code enumerator} its {@code value}. Only what blpapi needs to build and check requests and messages is written:
 * no descriptions, caching hints or ids.
 */
final class SchemaXml {

    /**
     * {@code maxOccurs} of an array.
     */
    static final int UNBOUNDED = -1;

    /**
     * The name of the choice that holds the responses of every operation, as in Bloomberg's examples.
     */
    static final String RESPONSE_CHOICE = "Response";

    /**
     * An element of a type: its name, the name of its type (a primitive such as {@code Float64}, or a type of the
     * schema), and how many times it may occur.
     */
    record Element(String name, String type, int minOccurs, int maxOccurs) {

        Element {
            requireNonNull(name, "name");
            requireNonNull(type, "type");
        }
    }

    /**
     * A type of the schema: a sequence or a choice of elements, or an enumeration of string constants.
     */
    record Type(Kind kind, String name, List<Element> elements, List<String> enumerators) {

        enum Kind {
            SEQUENCE("sequenceType"), CHOICE("choiceType"), ENUMERATION("enumerationType");

            private final String tag;

            Kind(String tag) {
                this.tag = tag;
            }
        }

        Type {
            requireNonNull(kind, "kind");
            requireNonNull(name, "name");
            elements = List.copyOf(elements);
            enumerators = List.copyOf(enumerators);
        }
    }

    /**
     * The name a schema gives a primitive datatype, as Bloomberg's schemas spell it.
     */
    static String primitive(Schema.Datatype datatype) {
        String name = PRIMITIVES.get(datatype);
        if (name == null) throw new IllegalArgumentException(datatype + " is not a primitive datatype");
        return name;
    }

    private static final Map<Schema.Datatype, String> PRIMITIVES = Map.ofEntries(
            Map.entry(Schema.Datatype.BOOL, "Boolean"), Map.entry(Schema.Datatype.CHAR, "Char"),
            Map.entry(Schema.Datatype.INT32, "Int32"), Map.entry(Schema.Datatype.INT64, "Int64"),
            Map.entry(Schema.Datatype.FLOAT32, "Float32"), Map.entry(Schema.Datatype.FLOAT64, "Float64"),
            Map.entry(Schema.Datatype.STRING, "String"), Map.entry(Schema.Datatype.DATE, "Date"),
            Map.entry(Schema.Datatype.TIME, "Time"), Map.entry(Schema.Datatype.DATETIME, "Datetime"),
            Map.entry(Schema.Datatype.BYTEARRAY, "Bytearray"));

    private record Operation(String name, String requestType, List<String> responses) {}

    private record EventDefinition(String name, String type) {}

    private final String service;
    private final @Nullable String authorizationService;
    private final List<Operation> operations = new ArrayList<>();
    private final List<EventDefinition> events = new ArrayList<>();
    private final Map<String, Type> types = new LinkedHashMap<>();

    /**
     * @param service              the service's name, e.g. {@code //blp/refdata}
     * @param authorizationService the service that authorises its users, or null when it names none
     */
    SchemaXml(String service, @Nullable String authorizationService) {
        this.service = requireNonNull(service, "service");
        this.authorizationService = authorizationService;
    }

    /**
     * An operation, its request type and the elements of the {@link #RESPONSE_CHOICE response choice} it answers
     * with, empty when the service publishes none.
     */
    SchemaXml operation(String name, String requestType, List<String> responses) {
        operations.add(new Operation(name, requestType, List.copyOf(responses)));
        return this;
    }

    /**
     * An event a subscription delivers, e.g. {@code MarketDataEvents}, and the type of its messages.
     */
    SchemaXml event(String name, String type) {
        events.add(new EventDefinition(name, type));
        return this;
    }

    /**
     * Adds a type. A type added twice must be the same both times.
     */
    SchemaXml type(Type type) {
        Type known = types.putIfAbsent(type.name(), type);
        if (known != null && !known.equals(type)) {
            throw new IllegalArgumentException("Two different types are named " + type.name() + " in " + service
                    + ": " + known + " and " + type);
        }
        return this;
    }

    boolean hasType(String name) {
        return types.containsKey(name);
    }

    String toXml() {
        StringBuilder xml = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\" ?>\n");
        xml.append("<ServiceDefinition name=\"").append(escape(service.replaceFirst("^//", "").replace('/', '.')))
                .append("\" version=\"1.0.0.0\">\n");
        xml.append("    <service name=\"").append(escape(service)).append("\" version=\"1.0.0.0\"");
        if (authorizationService != null) {
            xml.append(" authorizationService=\"").append(escape(authorizationService)).append('"');
        }
        xml.append(">\n");
        for (int i = 0; i < operations.size(); i++) {
            Operation operation = operations.get(i);
            xml.append("        <operation name=\"").append(escape(operation.name())).append("\" serviceId=\"")
                    .append(i + 1).append("\">\n");
            xml.append("            <request>").append(escape(operation.requestType())).append("</request>\n");
            if (!operation.responses().isEmpty()) {
                xml.append("            <response>").append(RESPONSE_CHOICE).append("</response>\n");
                for (String response : operation.responses()) {
                    xml.append("            <responseSelection>").append(escape(response))
                            .append("</responseSelection>\n");
                }
            }
            xml.append("        </operation>\n");
        }
        for (int i = 0; i < events.size(); i++) {
            EventDefinition event = events.get(i);
            xml.append("        <event name=\"").append(escape(event.name())).append("\" eventType=\"")
                    .append(escape(event.type())).append("\">\n")
                    .append("            <eventId>").append(i).append("</eventId>\n")
                    .append("        </event>\n");
        }
        xml.append("    </service>\n    <schema>\n");
        for (Type type : types.values()) {
            xml.append("        <").append(type.kind().tag).append(" name=\"").append(escape(type.name())).append('"');
            if (type.kind() == Type.Kind.ENUMERATION) xml.append(" type=\"String\"");
            xml.append(">\n");
            for (Element element : type.elements()) {
                xml.append("            <element name=\"").append(escape(element.name())).append("\" type=\"")
                        .append(escape(element.type())).append("\" minOccurs=\"").append(element.minOccurs())
                        .append("\" maxOccurs=\"")
                        .append(element.maxOccurs() == UNBOUNDED ? "unbounded" : element.maxOccurs())
                        .append("\"/>\n");
            }
            for (String enumerator : type.enumerators()) {
                xml.append("            <enumerator name=\"").append(escape(enumerator)).append("\">\n")
                        .append("                <value>\n")
                        .append("                    <String>").append(escape(enumerator)).append("</String>\n")
                        .append("                </value>\n")
                        .append("            </enumerator>\n");
            }
            xml.append("        </").append(type.kind().tag).append(">\n");
        }
        return xml.append("    </schema>\n</ServiceDefinition>\n").toString();
    }

    /**
     * The service blpapi builds from the XML.
     */
    Service service() {
        return deserialise(toXml(), service);
    }

    static Service deserialise(String xml, String what) {
        try {
            return TestUtil.deserializeService(new ByteArrayInputStream(xml.getBytes(StandardCharsets.US_ASCII)));
        } catch (RuntimeException e) {
            throw new IllegalStateException("blpapi cannot read the definition of " + what + ": " + e.getMessage(), e);
        }
    }

    private static String escape(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) > 127) {
                throw new IllegalArgumentException("A service definition is ASCII only, which " + text + " is not");
            }
        }
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }
}
