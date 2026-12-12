package com.assylias.jbloomberg.api.impl;

import com.bloomberglp.blpapi.Datetime;
import com.bloomberglp.blpapi.Element;
import com.bloomberglp.blpapi.Name;
import com.bloomberglp.blpapi.Operation;
import com.bloomberglp.blpapi.Request;
import com.bloomberglp.blpapi.Schema;
import com.bloomberglp.blpapi.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * What identifies a request the library built, so that the recording of its answer can be found: the key, and what
 * the request asks about.
 * <p>
 * The request is a real one, created by blpapi from the extract of its service, so it holds the elements the
 * service's definition gives it, in the definition's order, whatever order the library wrote them in. The key is the
 * SHA-256 of the {@link #canonicalText(Request, boolean) canonical text}, so two requests that differ in any element
 * differ in key, and so do two requests sent to different services or as different identities. The text spells out
 * every scalar rather than printing values through {@code toString()}, so the same request gives the same key on any
 * platform. Overrides are sorted by their {@code fieldId}, since the order in which a caller gave them says nothing
 * about what is asked of Bloomberg.
 */
final class RequestKey {

    private static final String SERVICE = "service";
    private static final String IDENTITY = "identity";
    private static final String SESSION = "session";
    private static final String USER = "user";
    private static final String OVERRIDES = "overrides";
    private static final Name FIELD_ID = Name.getName("fieldId");

    private RequestKey() {
    }

    /**
     * The operation of the request, e.g. {@code ReferenceDataRequest}.
     */
    static String operation(Request request) {
        return request.operation().name().toString();
    }

    /**
     * The canonical text of a request sent as the session itself, with no identity of its own, which is what a
     * desktop terminal answers.
     */
    static String canonicalText(Request request) {
        return canonicalText(request, false);
    }

    /**
     * The request as one line for the operation, a line naming the service it was created from, a line saying whether
     * it was sent as the session itself or as a user's identity, then one line per scalar, each the path to the scalar
     * and its value. The service and identity lines read {@code name: value} and an element line {@code path = value},
     * so neither can be taken for the other.
     *
     * @param asUser whether the request was sent as an identity of its own rather than as the session
     */
    static String canonicalText(Request request, boolean asUser) {
        Element body = request.asElement();
        StringBuilder out = new StringBuilder(body.name().toString()).append('\n')
                .append(SERVICE).append(": ").append(service(request)).append('\n')
                .append(IDENTITY).append(": ").append(asUser ? USER : SESSION).append('\n');
        for (int i = 0; i < body.numElements(); i++) {
            Element child = body.getElement(i);
            render(child, child.name().toString(), out);
        }
        return out.toString();
    }

    /**
     * The SHA-256 of the canonical text of a request sent as the session, in lower-case hex. A recording is named after
     * its first twelve characters.
     */
    static String key(Request request) {
        return key(request, false);
    }

    /**
     * The SHA-256 of the canonical text in lower-case hex.
     *
     * @param asUser whether the request was sent as an identity of its own rather than as the session
     */
    static String key(Request request, boolean asUser) {
        return Recordings.hash(canonicalText(request, asUser));
    }

    /**
     * The service the request was created from: the shipped extract whose operation it is.
     *
     * @throws IllegalArgumentException when the request was not created from a shipped extract
     */
    static String service(Request request) {
        Operation operation = request.operation();
        for (String uri : Schemas.SHIPPED) {
            Service service = Schemas.service(uri);
            for (int i = 0; i < service.numOperations(); i++) {
                if (service.getOperation(i) == operation) return uri;
            }
        }
        throw new IllegalArgumentException("A request key names the service of the request, and " + operation.name()
                + " was not created from the extract of a service shipped with the test fixtures");
    }

    /**
     * What the request is about, for the people who read file names: its first two securities and its first two
     * fields, the securities joined with {@code +}, the fields with {@code +}, and the two with {@code -}. A request
     * that names no security falls back to the field ids or the text it searches for, and a request that names
     * neither to the operation.
     */
    static String shortDescription(Request request) {
        Element body = request.asElement();
        List<String> subjects = values(body, "securities", 2);
        if (subjects.isEmpty()) subjects = values(body, "security", 2);
        if (subjects.isEmpty()) subjects = values(body, "id", 2);
        if (subjects.isEmpty()) subjects = values(body, "searchSpec", 2);
        if (subjects.isEmpty()) subjects = values(body, "query", 2);
        if (subjects.isEmpty()) return body.name().toString();
        List<String> fields = values(body, "fields", 2);
        return String.join("+", subjects) + (fields.isEmpty() ? "" : "-" + String.join("+", fields));
    }

    /**
     * The securities the request asks about, in the order they were written, empty when it names none.
     */
    static List<String> securities(Request request) {
        Element body = request.asElement();
        List<String> securities = values(body, "securities", Integer.MAX_VALUE);
        return securities.isEmpty() ? values(body, "security", Integer.MAX_VALUE) : securities;
    }

    /**
     * The fields the request asks for, in the order they were written, empty when it names none.
     */
    static List<String> fields(Request request) {
        return values(request.asElement(), "fields", Integer.MAX_VALUE);
    }

    /**
     * The first values of an element, whether it holds one value or several, empty when there is no such element.
     */
    private static List<String> values(Element body, String name, int limit) {
        Name elementName = Name.getName(name);
        if (!body.hasElement(elementName)) return List.of();
        Element element = body.getElement(elementName);
        List<String> values = new ArrayList<>();
        for (int i = 0; i < Math.min(limit, element.numValues()); i++) values.add(element.getValueAsString(i));
        return values;
    }

    private static void render(Element element, String path, StringBuilder out) {
        if (element.isArray() && element.datatype() == Schema.Datatype.SEQUENCE) {
            List<Element> entries = new ArrayList<>();
            for (int i = 0; i < element.numValues(); i++) entries.add(element.getValueAsElement(i));
            if (element.name().toString().equals(OVERRIDES)) {
                entries.sort(Comparator.comparing(RequestKey::fieldIdOf));
            }
            for (int i = 0; i < entries.size(); i++) render(entries.get(i), path + "[" + i + "]", out);
        } else if (element.isArray()) {
            for (int i = 0; i < element.numValues(); i++) {
                out.append(path).append('[').append(i).append("] = ").append(text(element, i)).append('\n');
            }
        } else if (element.datatype() == Schema.Datatype.SEQUENCE) {
            for (int i = 0; i < element.numElements(); i++) {
                Element child = element.getElement(i);
                render(child, path + "." + child.name(), out);
            }
        } else {
            out.append(path).append(" = ").append(element.isNull() ? "" : text(element, 0)).append('\n');
        }
    }

    private static String fieldIdOf(Element override) {
        return override.hasElement(FIELD_ID) ? override.getElementAsString(FIELD_ID) : "";
    }

    /**
     * A scalar spelt out so that it reads the same everywhere: a number in Java's own decimal form, a date time as its
     * parts.
     */
    private static String text(Element element, int index) {
        Schema.Datatype datatype = element.datatype();
        if (datatype == Schema.Datatype.BOOL) return Boolean.toString(element.getValueAsBool(index));
        if (datatype == Schema.Datatype.CHAR) return String.valueOf(element.getValueAsChar(index));
        if (datatype == Schema.Datatype.INT32) return Integer.toString(element.getValueAsInt32(index));
        if (datatype == Schema.Datatype.INT64) return Long.toString(element.getValueAsInt64(index));
        if (datatype == Schema.Datatype.FLOAT32) return Float.toString(element.getValueAsFloat32(index));
        if (datatype == Schema.Datatype.FLOAT64) return Double.toString(element.getValueAsFloat64(index));
        if (datatype == Schema.Datatype.STRING || datatype == Schema.Datatype.ENUMERATION) {
            return element.getValueAsString(index);
        }
        if (datatype == Schema.Datatype.DATE || datatype == Schema.Datatype.TIME
                || datatype == Schema.Datatype.DATETIME) {
            return text(element.getValueAsDatetime(index));
        }
        throw new IllegalArgumentException("A request key cannot be made from " + element.name() + ": it has no text "
                + "for " + datatype);
    }

    private static String text(Datetime value) {
        StringBuilder out = new StringBuilder();
        boolean hasDate = value.hasParts(Datetime.DATE);
        boolean hasTime = value.hasParts(Datetime.TIME);
        if (hasDate) {
            out.append(String.format(Locale.ROOT, "%04d-%02d-%02d", value.year(), value.month(), value.dayOfMonth()));
        }
        if (hasDate && hasTime) out.append('T');
        if (hasTime) {
            out.append(String.format(Locale.ROOT, "%02d:%02d:%02d", value.hour(), value.minute(), value.second()));
            if (value.hasParts(Datetime.MILLISECOND)) {
                out.append(String.format(Locale.ROOT, ".%09d", value.nanosecond()));
            }
        }
        if (value.hasParts(Datetime.TIME_ZONE_OFFSET)) {
            int minutes = value.timezoneOffsetMinutes();
            out.append(minutes < 0 ? '-' : '+')
                    .append(String.format(Locale.ROOT, "%02d:%02d", Math.abs(minutes) / 60, Math.abs(minutes) % 60));
        }
        if (out.isEmpty()) throw new IllegalArgumentException("A request key cannot be made from a date time with no "
                + "parts");
        return out.toString();
    }
}
