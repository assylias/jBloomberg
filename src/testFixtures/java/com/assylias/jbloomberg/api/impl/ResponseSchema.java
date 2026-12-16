package com.assylias.jbloomberg.api.impl;

import com.bloomberglp.blpapi.Name;
import com.bloomberglp.blpapi.Schema;
import com.bloomberglp.blpapi.SchemaElementDefinition;
import com.bloomberglp.blpapi.Service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The definition of the response messages of one recording, derived from the messages it holds.
 * <p>
 * Bloomberg's {@code //blp/refdata} publishes no definition of its responses, so the definition blpapi builds a
 * response from is learnt from the recording itself: each message type, each element under it with the datatype it
 * was recorded with, whether it was an array, and the values an enumeration took. One recording gets one definition
 * of its own because blpapi writes every array a definition declares into every message it builds, empty when the
 * message has none: a definition shared by several recordings would add the arrays of one to the messages of the
 * others. For the same reason a scripted answer gets one of its own, learnt from what the test scripted.
 * <p>
 * An element whose datatype differs from one message to the next cannot be described, and fails the derivation.
 */
final class ResponseSchema {

    private final Map<String, Shape> shapes = new LinkedHashMap<>();
    private final Set<String> messageTypes = new LinkedHashSet<>();
    private final Service service;

    private ResponseSchema(String serviceName, Collection<Recording.Message> messages) {
        for (Recording.Message message : messages) {
            messageTypes.add(message.messageType());
            learn(typeOf(message.messageType()), message.element());
        }
        SchemaXml xml = new SchemaXml(serviceName, null);
        for (String messageType : messageTypes) xml.event(messageType, typeOf(messageType));
        for (Map.Entry<String, Shape> shape : shapes.entrySet()) write(xml, shape.getKey(), shape.getValue());
        this.service = xml.service();
    }

    /**
     * The definition of the given messages, which are those of a response a recording holds or a test scripts.
     *
     * @param serviceName the service that answers with them, e.g. {@code //blp/refdata}
     */
    static ResponseSchema of(String serviceName, Collection<Recording.Message> messages) {
        return new ResponseSchema(serviceName, messages);
    }

    /**
     * The definition of a message type this schema was derived from.
     *
     * @throws IllegalArgumentException when none of the messages was of that type
     */
    SchemaElementDefinition definition(String messageType) {
        if (!messageTypes.contains(messageType)) {
            throw new IllegalArgumentException("No message of type " + messageType + " was seen");
        }
        return service.getEventDefinition(Name.getName(messageType));
    }

    // ---- learning -------------------------------------------------------------------------------------------------

    private static final class Shape {
        private final Schema.Datatype datatype;
        private final Map<String, Child> children = new LinkedHashMap<>();

        private Shape(Schema.Datatype datatype) {
            this.datatype = datatype;
        }
    }

    private static final class Child {
        private final String datatype;
        private boolean array;
        private final Set<String> enumerators = new LinkedHashSet<>();

        private Child(String datatype) {
            this.datatype = datatype;
        }
    }

    private static String typeOf(String messageType) {
        return messageType + "Type";
    }

    private void learn(String typeName, Recording.Element node) {
        Schema.Datatype datatype = Schema.Datatype.CHOICE.toString().equals(node.datatype())
                ? Schema.Datatype.CHOICE
                : Schema.Datatype.SEQUENCE;
        Shape shape = shapes.computeIfAbsent(typeName, name -> new Shape(datatype));
        if (node.children() == null) return;
        for (Recording.Element child : node.children()) {
            Recordings.datatype(child);
            Child seen = shape.children.computeIfAbsent(child.name(), name -> new Child(child.datatype()));
            if (!seen.datatype.equals(child.datatype())) {
                throw new IllegalArgumentException(typeName + "." + child.name() + " is recorded both as "
                        + seen.datatype + " and as " + child.datatype());
            }
            seen.array |= child.array();
            String nested = typeName + "_" + child.name();
            if (complex(child.datatype())) {
                shapes.computeIfAbsent(nested, name -> new Shape(Recordings.datatype(child.datatype())));
            }
            List<Recording.Element> items = child.array()
                    ? (child.values() == null ? List.of() : child.values())
                    : List.of(child);
            for (Recording.Element item : items) {
                if (complex(child.datatype())) {
                    if (!item.isNull()) learn(nested, item);
                } else if (Schema.Datatype.ENUMERATION.toString().equals(child.datatype())
                        && item.value() instanceof Recording.Text enumerator) {
                    seen.enumerators.add(enumerator.text());
                }
            }
        }
    }

    private void write(SchemaXml xml, String typeName, Shape shape) {
        List<SchemaXml.Element> elements = new ArrayList<>();
        for (Map.Entry<String, Child> entry : shape.children.entrySet()) {
            String name = entry.getKey();
            Child child = entry.getValue();
            String type;
            if (complex(child.datatype)) {
                type = typeName + "_" + name;
            } else if (Schema.Datatype.ENUMERATION.toString().equals(child.datatype)) {
                type = typeName + "_" + name + "_Enumeration";
                xml.type(new SchemaXml.Type(SchemaXml.Type.Kind.ENUMERATION, type, List.of(),
                        List.copyOf(child.enumerators)));
            } else {
                type = SchemaXml.primitive(Recordings.datatype(child.datatype));
            }
            elements.add(new SchemaXml.Element(name, type, 0, child.array ? SchemaXml.UNBOUNDED : 1));
        }
        xml.type(new SchemaXml.Type(shape.datatype == Schema.Datatype.CHOICE
                ? SchemaXml.Type.Kind.CHOICE
                : SchemaXml.Type.Kind.SEQUENCE, typeName, elements, List.of()));
    }

    private static boolean complex(String datatype) {
        return Schema.Datatype.SEQUENCE.toString().equals(datatype) || Schema.Datatype.CHOICE.toString().equals(datatype);
    }
}
