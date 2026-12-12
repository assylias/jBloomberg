package com.assylias.jbloomberg.api.impl;

import com.bloomberglp.blpapi.Schema;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns a raw {@link Recording} into one that carries Bloomberg's shapes and none of its data, so that it can be
 * committed.
 * <p>
 * The data of an exchange sits in known containers: a node named {@code fieldData} in either of its forms, the
 * sequence of a reference response and the array of rows of a historical response; a {@code barTickData} or
 * {@code tickData} node when it is the array of rows of an intraday response, so not the {@code tickData} sequence
 * that is the body of a tick response as {@code barData} is of a bar response; and the whole element of a
 * real-time {@code MarketDataEvents} message, whose fields sit at the top level. An error block inside a container,
 * the {@code fieldError} of a field response for instance, is not data and is left out of it.
 * <p>
 * Inside a container every numeric scalar, the values of a scalar array and the columns of a bulk field's rows
 * included, is replaced by a synthetic value that depends on the value it replaces and not on where it sits: across
 * the whole recording the same value gets the same synthetic value and different values different ones, so two
 * securities with different series keep different series and an update that changes a field still changes it. The
 * synthetic values are handed out in order of first appearance, integers of either width as 100, 101, 102... and
 * doubles and floats as 1.1, 2.1, 3.1..., which have no exact binary form, so that reading a float as a double shows
 * as it would on Bloomberg's values. A negative value gets the negative of its synthetic value, a value keeps its
 * datatype, and a zero, NaN and the infinities stay as they are, since their presence is shape.
 * <p>
 * Everything else is kept, with the exceptions below: a number outside a container, such as an error code or a
 * sequence number, since tests assert on those; and a date, time, string, boolean, character or enumeration wherever
 * it sits, condition and exchange codes and the strikes in the names of listed options among them. The header says
 * {@code sanitised: true}, and a recording already sanitised is returned as it is.
 * <p>
 * The entitlement ids of a {@code UserEntitlementsResponse}, which are the data a user subscribes to, are cut to the
 * first {@value #ENTITLEMENTS_KEPT} and replaced by 1, 2, 3, so that the answer keeps its shape and none of them.
 * <p>
 * Some strings are replaced, wherever they sit:
 * <ul>
 *     <li>an exchange's trade id, the value of an element whose name says it is one ({@code EVT_TRADE_IDENTIFIER_RT},
 *     {@code tradeId}...), by a number of the same length, the same for the same id throughout the recording;</li>
 *     <li>the publisher a real-time message names in {@code RT_API_MACHINE}, by {@code HOST};</li>
 *     <li>the {@code source} of an error or a status when it names one of Bloomberg's servers, which always carry a
 *     number ({@code bbdbl1}, {@code 19534:rsfrdsvc1}, {@code apiflds@apigsp-rr-485}), by {@code SERVICE}; the names
 *     blpapi gives its own parts, such as {@code SubscriptionManager}, carry none and are kept;</li>
 *     <li>the node an error message names, {@code [nid:3589]}, by {@code [nid:NODE]};</li>
 *     <li>the id by which Bloomberg knows a Server API host, two numbers that a session names as its
 *     {@code serverId} ({@code 12345-678901}) and an error message as {@code asid 12345 asidSerial 678901}, by
 *     {@code SERVER}, and the number of a {@code service ID} an error message names, by {@code SERVICE}; the
 *     {@code serverId} of a desktop session names the local bbcomm and follows the rule
 *     below;</li>
 *     <li>the name of the machine that recorded, as {@link InetAddress#getLocalHost()} or the {@code COMPUTERNAME}
 *     variable gives it, by {@code MACHINE}, whatever the case: in the name blpapi gives the local bbcomm,
 *     {@code bbcomm-<machine>-<serial>}, always (the serial of the terminal goes, by {@code SERIAL}), and elsewhere
 *     where it stands as a word of its own and is at least
 *     {@value #SHORTEST_MACHINE_NAME} characters long, so that a machine called {@code ibm} leaves
 *     {@code IBM US Equity} alone.</li>
 * </ul>
 * {@link #scrubbed} applies those string rules and the entitlement rule alone, to check that a committed recording
 * carries none of what they replace.
 */
final class Sanitiser {

    private static final String FIELD_DATA = "fieldData";
    private static final Set<String> ROW_ARRAYS = Set.of("barTickData", "tickData");
    private static final Set<String> ERROR_BLOCKS = Set.of("fieldError", "errorInfo", "securityError",
            "responseError");
    private static final String REAL_TIME_MESSAGE = "MarketDataEvents";
    private static final String INT32 = Schema.Datatype.INT32.toString();
    private static final String INT64 = Schema.Datatype.INT64.toString();
    private static final String FLOAT32 = Schema.Datatype.FLOAT32.toString();
    private static final String FLOAT64 = Schema.Datatype.FLOAT64.toString();
    private static final String STRING = Schema.Datatype.STRING.toString();
    private static final Set<String> NON_FINITE = Set.of("NaN", "Infinity", "-Infinity");
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    private static final Pattern TRADE_ID = Pattern.compile("(?i).*trade_?(original_)?id(entifier)?.*");
    private static final String PUBLISHER = "RT_API_MACHINE";
    private static final String HOST = "HOST";
    private static final String SOURCE = "source";
    private static final String SERVICE = "SERVICE";
    private static final Pattern SERVER = Pattern.compile(".*[0-9@].*");
    private static final Pattern NODE = Pattern.compile("\\[nid:[0-9]+]");
    private static final String NODE_REPLACEMENT = "[nid:NODE]";
    private static final Pattern BBCOMM = Pattern.compile("(?i)bbcomm-(.+)-([0-9]+|SERIAL)");
    private static final String SERVER_ID = "serverId";
    private static final Pattern SERVER_ID_PARTS = Pattern.compile("\\b(asid|asidSerial) [0-9]+\\b");
    private static final String SERVER_ID_REPLACEMENT = "SERVER";
    private static final Pattern SERVICE_ID = Pattern.compile("\\bservice ID [0-9]+\\b");
    private static final String SERVICE_ID_REPLACEMENT = "service ID SERVICE";
    private static final String ENTITLEMENTS = "UserEntitlementsResponse";
    private static final String ENTITLEMENT_IDS = "eids";

    /**
     * What the name of this machine is written as in a committed recording.
     */
    private static final String MACHINE = "MACHINE";
    private static final String SERIAL = "SERIAL";

    /**
     * How long a machine name has to be to be replaced outside the name of bbcomm.
     */
    static final int SHORTEST_MACHINE_NAME = 4;

    /**
     * How many of a user's entitlement ids a sanitised recording keeps.
     */
    static final int ENTITLEMENTS_KEPT = 3;

    /**
     * The names this machine goes by.
     */
    private static final List<String> MACHINE_NAMES = machineNames();

    private Sanitiser() {
    }

    private static List<String> machineNames() {
        Set<String> names = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        String variable = System.getenv("COMPUTERNAME");
        if (variable != null && !variable.isBlank()) names.add(variable.trim());
        try {
            names.add(InetAddress.getLocalHost().getHostName());
        } catch (UnknownHostException e) {
            // this machine has no name to hide
        }
        return List.copyOf(names);
    }

    static Recording sanitise(Recording recording) {
        return sanitise(recording, MACHINE_NAMES);
    }

    /**
     * @param machineNames the names of the machine that recorded
     */
    static Recording sanitise(Recording recording, List<String> machineNames) {
        if (recording.sanitised()) return recording;
        return new Recording(recording.kind(), recording.operation(), recording.service(), recording.subscription(),
                recording.key(), recording.recordedAt(), recording.blpapiVersion(), true, recording.source(),
                recording.note(), new Rules(machineNames, true).events(recording.events()));
    }

    /**
     * The recording with the string rules and the entitlement rule applied and nothing else, whatever its header says:
     * equal to the recording when it holds no trade id, no host, service or Server API host id of Bloomberg's, no name
     * of this machine, and no entitlement id but the stand-ins.
     */
    static Recording scrubbed(Recording recording) {
        return new Recording(recording.kind(), recording.operation(), recording.service(), recording.subscription(),
                recording.key(), recording.recordedAt(), recording.blpapiVersion(), recording.sanitised(),
                recording.source(), recording.note(), new Rules(MACHINE_NAMES, false).events(recording.events()));
    }

    private static boolean container(Recording.Element node) {
        return node.name().equals(FIELD_DATA) || (node.array() && ROW_ARRAYS.contains(node.name()));
    }

    /**
     * The rules applied to one recording, with the synthetic values it has handed out so far.
     */
    private static final class Rules {

        private final List<Pattern> machineNames;
        private final boolean numbers;
        private final Map<Long, Long> integers = new HashMap<>();
        private final Map<Double, Double> floatingPoints = new HashMap<>();
        private final Map<String, String> tradeIds = new HashMap<>();

        /**
         * @param numbers whether the numbers inside a container are replaced, or the strings alone
         */
        Rules(List<String> machineNames, boolean numbers) {
            this.machineNames = machineNames.stream()
                    .filter(name -> name.length() >= SHORTEST_MACHINE_NAME)
                    .sorted(Comparator.comparingInt(String::length).reversed())
                    .map(name -> Pattern.compile("(?<![A-Za-z0-9])" + Pattern.quote(name) + "(?![A-Za-z0-9])",
                            Pattern.CASE_INSENSITIVE))
                    .toList();
            this.numbers = numbers;
        }

        List<Recording.Event> events(List<Recording.Event> events) {
            List<Recording.Event> replaced = new ArrayList<>(events.size());
            for (Recording.Event event : events) {
                List<Recording.Message> messages = new ArrayList<>();
                for (Recording.Message message : event.messages()) {
                    boolean container = REAL_TIME_MESSAGE.equals(message.messageType());
                    Recording.Element element = ENTITLEMENTS.equals(message.messageType())
                            ? entitlements(message.element())
                            : message.element();
                    messages.add(new Recording.Message(message.messageType(), message.topic(),
                            message.correlationSlot(), element(element, container)));
                }
                replaced.add(new Recording.Event(event.type(), messages));
            }
            return replaced;
        }

        private Recording.Element element(Recording.Element node, boolean insideContainer) {
            boolean inside = !ERROR_BLOCKS.contains(node.name()) && (insideContainer || container(node));
            List<Recording.Element> children = node.children();
            List<Recording.Element> values = node.values();
            JsonNode value = node.value();
            if (children != null) {
                return new Recording.Element(node.name(), node.datatype(), node.array(), node.isNull(), null,
                        elements(children, inside), null);
            }
            if (values != null) {
                return new Recording.Element(node.name(), node.datatype(), node.array(), node.isNull(), null, null,
                        elements(values, inside));
            }
            if (value == null) return node;
            JsonNode replaced = value.isTextual() ? text(node.name(), node.datatype(), value) : value;
            if (inside && numbers) replaced = number(node, replaced);
            return replaced.equals(value) ? node : new Recording.Element(node.name(), node.datatype(), node.array(),
                    node.isNull(), replaced, null, null);
        }

        /**
         * The entitlements response with its first ids alone, each replaced by its position, from 1.
         */
        private static Recording.Element entitlements(Recording.Element response) {
            List<Recording.Element> children = response.children();
            if (children == null) return response;
            List<Recording.Element> replaced = new ArrayList<>(children.size());
            for (Recording.Element child : children) {
                List<Recording.Element> ids = child.values();
                if (!child.name().equals(ENTITLEMENT_IDS) || ids == null) {
                    replaced.add(child);
                    continue;
                }
                List<Recording.Element> standIns = new ArrayList<>();
                for (int i = 0; i < Math.min(ENTITLEMENTS_KEPT, ids.size()); i++) {
                    Recording.Element id = ids.get(i);
                    standIns.add(new Recording.Element(id.name(), id.datatype(), id.array(), id.isNull(),
                            NODES.numberNode(i + 1), null, null));
                }
                replaced.add(new Recording.Element(child.name(), child.datatype(), child.array(), child.isNull(), null,
                        null, standIns));
            }
            return new Recording.Element(response.name(), response.datatype(), response.array(), response.isNull(),
                    null, replaced, null);
        }

        private List<Recording.Element> elements(List<Recording.Element> nodes, boolean inside) {
            List<Recording.Element> replaced = new ArrayList<>(nodes.size());
            for (Recording.Element node : nodes) replaced.add(element(node, inside));
            return replaced;
        }

        private JsonNode text(String name, String datatype, JsonNode value) {
            String text = value.textValue();
            if (datatype.equals(STRING) && TRADE_ID.matcher(name).matches()) return NODES.textNode(tradeId(text));
            if (name.equals(PUBLISHER)) return NODES.textNode(HOST);
            if (name.equals(SOURCE) && SERVER.matcher(text).matches()) return NODES.textNode(SERVICE);
            if (name.equals(SERVER_ID) && !BBCOMM.matcher(text).matches()) {
                return NODES.textNode(SERVER_ID_REPLACEMENT);
            }
            String replaced = NODE.matcher(text).replaceAll(Matcher.quoteReplacement(NODE_REPLACEMENT));
            replaced = SERVER_ID_PARTS.matcher(replaced).replaceAll("$1 " + SERVER_ID_REPLACEMENT);
            replaced = SERVICE_ID.matcher(replaced).replaceAll(SERVICE_ID_REPLACEMENT);
            Matcher bbcomm = BBCOMM.matcher(replaced);
            if (bbcomm.matches()) replaced = "bbcomm-" + MACHINE + "-" + SERIAL;
            for (Pattern machine : machineNames) replaced = machine.matcher(replaced).replaceAll(MACHINE);
            return replaced.equals(text) ? value : NODES.textNode(replaced);
        }

        /**
         * The number an id is replaced by: the same for the same id, as long as the id unless it takes more digits.
         */
        private String tradeId(String id) {
            String known = tradeIds.get(id);
            if (known != null) return known;
            String number = Integer.toString(tradeIds.size() + 1);
            String replacement = "0".repeat(Math.max(0, id.length() - number.length())) + number;
            tradeIds.put(id, replacement);
            return replacement;
        }

        private JsonNode number(Recording.Element node, JsonNode value) {
            String datatype = node.datatype();
            boolean integer = datatype.equals(INT32) || datatype.equals(INT64);
            boolean floatingPoint = datatype.equals(FLOAT32) || datatype.equals(FLOAT64);
            if (!integer && !floatingPoint) return value;
            if (value.isNumber() && (value.doubleValue() == 0.0 || !Double.isFinite(value.doubleValue()))) {
                return value;
            }
            if (floatingPoint && value.isTextual() && NON_FINITE.contains(value.textValue())) return value;
            if (!value.isNumber()) {
                throw new IllegalArgumentException("Cannot sanitise " + node.name() + ": " + datatype + " with value "
                        + value);
            }
            if (integer) {
                long real = value.longValue();
                long synthetic = Long.signum(real) * syntheticInteger(real);
                return datatype.equals(INT32) ? NODES.numberNode((int) synthetic) : NODES.numberNode(synthetic);
            }
            double real = value.doubleValue();
            double synthetic = Math.signum(real) * syntheticFloatingPoint(real);
            return datatype.equals(FLOAT32) ? NODES.numberNode((float) synthetic) : NODES.numberNode(synthetic);
        }

        private long syntheticInteger(long real) {
            Long known = integers.get(real);
            if (known != null) return known;
            long synthetic = 100L + integers.size();
            integers.put(real, synthetic);
            return synthetic;
        }

        private double syntheticFloatingPoint(double real) {
            Double known = floatingPoints.get(real);
            if (known != null) return known;
            double synthetic = Double.parseDouble((floatingPoints.size() + 1) + ".1");
            floatingPoints.put(real, synthetic);
            return synthetic;
        }
    }
}
