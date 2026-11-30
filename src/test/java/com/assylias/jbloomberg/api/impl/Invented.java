package com.assylias.jbloomberg.api.impl;

import com.bloomberglp.blpapi.CorrelationID;
import com.bloomberglp.blpapi.Datetime;
import com.bloomberglp.blpapi.Element;
import com.bloomberglp.blpapi.Event;
import com.bloomberglp.blpapi.Message;
import com.bloomberglp.blpapi.Schema;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.jspecify.annotations.Nullable;

import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * A Bloomberg response built in code rather than replayed from a recording.
 * <p>
 * The tree is built by blpapi's {@code TestUtil}, as a recording is. A message delivered in an {@link #event event} is
 * checked against what Bloomberg is known to send: a status message against blpapi's own definition of it, a
 * {@code MarketDataEvents} message against the extract of {@code //blp/mktdata}, an authorisation answer against the
 * extract of {@code //blp/apiauth}, and any other response against the shapes the recordings hold, so that a name, a
 * datatype or a nesting no recording has is refused. A tree that passes can still recombine recorded elements in a
 * way Bloomberg never sends, which is why every test that builds one has to say why no recording answers it: the
 * builders below read the call stack and fail unless the calling test method or one of the classes around it carries
 * {@link Unrecorded}.
 * <p>
 * Two callers are let through without a label. {@link FakeTerminal} builds the events it delivers, and a few of its
 * messages — a timeout, an empty response, a session state a terminal that stays up never sends — are of its own
 * making; the entry points a test reaches those through check the calling test themselves, through
 * {@link #checkTheTestSaysWhy()}. And the tests of the double's own machinery build trees because a tree is their
 * subject rather than a statement about what Bloomberg sends; they are named in {@link #MACHINERY}.
 */
final class Invented {

    /**
     * The tests that build trees to check the machinery that carries them, each for a reason of its own:
     * <ul>
     *   <li>{@code RecordingTest}: what the recorder writes is checked against the response a stand-in terminal
     *       answered, which has to be built for the stand-in to answer it.</li>
     *   <li>{@code RecordingsTest}: the file format is checked by writing a tree with one node of every datatype and
     *       reading it back.</li>
     *   <li>{@code ReplayTest}: how the double chooses between a recording and an answer a test gives it.</li>
     *   <li>{@code SanitiserTest}: the sanitiser is checked on trees whose every number and date is known here, so
     *       that what it replaced can be told from what it left alone.</li>
     *   <li>{@code SubscriptionRecordingTest}: the messages a stand-in terminal pushes on a subscription, so that
     *       what the recorder writes for one can be checked.</li>
     *   <li>{@code SubstitutionTest}: every edit the substitution API allows, and every one it refuses, on shapes
     *       chosen to cover them.</li>
     *   <li>{@code ValuesTest}: single elements as stand-ins for the ones the converter reads, which the plan allows
     *       since no response is involved.</li>
     * </ul>
     */
    private static final Set<String> MACHINERY = Set.of("RecordingTest", "RecordingsTest", "ReplayTest",
            "SanitiserTest", "SubscriptionRecordingTest", "SubstitutionTest", "ValuesTest");

    /**
     * The slot of a correlation id while an invented event is built.
     */
    private static final String SLOT = "invented";

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    private Invented() {
    }

    /**
     * A sequence: an element with named children, e.g. a {@code securityData} block.
     */
    static Seq seq(String name) {
        checkTheCallerMayBuildOne();
        return new Seq(name);
    }

    /**
     * An array: an element with indexed values, e.g. a {@code fieldExceptions} list.
     */
    static Arr arr(String name) {
        checkTheCallerMayBuildOne();
        return new Arr(name);
    }

    static Element string(String name, String value) {
        return scalar(name, Schema.Datatype.STRING, NODES.textNode(value));
    }

    /**
     * An enumeration, e.g. a tick's {@code type}.
     */
    static Element enumeration(String name, String value) {
        return scalar(name, Schema.Datatype.ENUMERATION, NODES.textNode(value));
    }

    static Element number(String name, double value) {
        return scalar(name, Schema.Datatype.FLOAT64, NODES.numberNode(value));
    }

    static Element integer(String name, int value) {
        return scalar(name, Schema.Datatype.INT32, NODES.numberNode(value));
    }

    static Element bool(String name, boolean value) {
        return scalar(name, Schema.Datatype.BOOL, NODES.booleanNode(value));
    }

    static Element date(String name, Datetime value) {
        return scalar(name, Schema.Datatype.DATE, Recordings.datetime(value));
    }

    static Element datetime(String name, Datetime value) {
        return scalar(name, Schema.Datatype.DATETIME, Recordings.datetime(value));
    }

    private static Element scalar(String name, Schema.Datatype datatype, JsonNode value) {
        checkTheCallerMayBuildOne();
        return Recordings.element(new Recording.Element(name, datatype.toString(), false, false, value, null, null));
    }

    /**
     * A message that answers no request or subscription, such as a session status.
     */
    static Message message(Element element) {
        checkTheCallerMayBuildOne();
        return Recordings.message(new Recording.Message(element.name().toString(), null,
                null, Recordings.of(element)), slot -> null);
    }

    /**
     * A message that answers the request or subscription with the given correlation id.
     */
    static Message message(Element element, CorrelationID correlationId) {
        checkTheCallerMayBuildOne();
        return Recordings.message(new Recording.Message(element.name().toString(), null,
                SLOT, Recordings.of(element)), slot -> correlationId);
    }

    /**
     * An event of the given messages, each checked against what Bloomberg is known to send unless the caller is one
     * of the {@link #MACHINERY} tests, whose trees are their subject.
     */
    static Event event(Event.EventType type, Message... messages) {
        checkTheCallerMayBuildOne();
        Map<String, CorrelationID> ids = new HashMap<>();
        Recording.Event event = Recordings.model(type, List.of(messages), ids);
        if (!calledByMachinery()) KnownShapes.check(event);
        return Recordings.event(event, ids::get);
    }

    /**
     * The common shape of a reference or historical response: {@code securityData} with a security and its data.
     */
    static Seq securityData(String security) {
        return seq("securityData").with(string("security", security));
    }

    /**
     * An {@code errorInfo}-shaped element.
     */
    static Seq errorInfo(String name, String category, String subcategory, int code, String message) {
        return seq(name)
                .with(string("category", category))
                .with(string("subcategory", subcategory))
                .with(integer("code", code))
                .with(string("message", message));
    }

    private static boolean calledByMachinery() {
        return StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE).walk(frames -> frames
                .anyMatch(frame -> MACHINERY.contains(outermost(frame.getDeclaringClass()).getSimpleName())));
    }

    // ---- the label ----------------------------------------------------------------------------------------------

    /**
     * Fails unless the test that reached {@link FakeTerminal} says why no recording answers it. This is what a method
     * of the double whose answer is of the double's own making calls, so that the label is enforced on the test rather
     * than on the double.
     */
    static void checkTheTestSaysWhy() {
        check(true);
    }

    /**
     * The test that reached {@link FakeTerminal} without saying why no recording answers it, or null when it says
     * why: for a method of the double that cannot tell yet whether the test needs the label, and checks later.
     */
    static @Nullable String testWithoutTheLabel() {
        return StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE)
                .walk(frames -> callerWithoutTheLabel(frames, true));
    }

    private static void checkTheCallerMayBuildOne() {
        check(false);
    }

    /**
     * Fails naming the test that has to carry the label and does not.
     *
     * @param throughTheDouble whether a frame of {@link FakeTerminal} is passed over to reach the test behind it, or
     *                         allows the call, which is what it does when the double is building what it delivers
     */
    private static void check(boolean throughTheDouble) {
        String caller = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE)
                .walk(frames -> callerWithoutTheLabel(frames, throughTheDouble));
        if (caller == null) return;
        throw new AssertionError(caller + " builds a Bloomberg response in code, which no recording says Bloomberg "
                + "would send. Answer it from a recording, or, if a terminal cannot produce it, annotate the test "
                + "@Unrecorded with the reason.");
    }

    /**
     * The name of the test that has to carry the label and does not, or null when the call is allowed. The walk stops
     * at the first frame that allows it, and at the test method when none does, so a labelled test costs a handful of
     * frames and the double costs one.
     */
    private static @Nullable String callerWithoutTheLabel(Stream<StackWalker.StackFrame> frames,
                                                          boolean throughTheDouble) {
        String caller = null;
        for (Iterator<StackWalker.StackFrame> i = frames.iterator(); i.hasNext(); ) {
            StackWalker.StackFrame frame = i.next();
            Class<?> type = frame.getDeclaringClass();
            if (outermost(type) == Invented.class) continue;
            if (type == FakeTerminal.class) {
                if (!throughTheDouble) return null;
                continue;
            }
            if (labelled(type, frame.getMethodName())) return null;
            if (MACHINERY.contains(outermost(type).getSimpleName())) return null;
            boolean test = runsAsATest(type, frame.getMethodName());
            if (test || (caller == null && outermost(type).getSimpleName().endsWith("Test")
                    && !frame.getMethodName().startsWith("lambda$"))) {
                caller = type.getName().substring(type.getName().lastIndexOf('.') + 1).replace('$', '.')
                        + "." + frame.getMethodName();
            }
            if (test) break;
        }
        return caller == null ? "A caller that is not a test" : caller;
    }

    /**
     * Whether the label is on the method of that name, or on the class that declares it or any class around it.
     */
    private static boolean labelled(Class<?> type, String methodName) {
        for (Method method : type.getDeclaredMethods()) {
            if (method.getName().equals(methodName) && method.isAnnotationPresent(Unrecorded.class)) return true;
        }
        for (Class<?> around = type; around != null; around = around.getEnclosingClass()) {
            if (around.isAnnotationPresent(Unrecorded.class)) return true;
        }
        return false;
    }

    /**
     * Whether JUnit runs the method of that name as a test, which is where the label belongs and which the failure
     * names. A frame that is not one is a helper the test called, or a synthetic method with no name of its own.
     */
    private static boolean runsAsATest(Class<?> type, String methodName) {
        for (Method method : type.getDeclaredMethods()) {
            if (!method.getName().equals(methodName)) continue;
            for (Annotation annotation : method.getAnnotations()) {
                Class<?> kind = annotation.annotationType();
                if (kind.getName().startsWith("org.junit") && kind.getSimpleName().endsWith("Test")) return true;
            }
        }
        return false;
    }

    private static Class<?> outermost(Class<?> type) {
        Class<?> outer = type;
        while (outer.getEnclosingClass() != null) outer = outer.getEnclosingClass();
        return outer;
    }

    /**
     * A builder for an element with named children. Each {@link #build()} makes a new element over the children
     * added so far.
     */
    static final class Seq {
        private final String name;
        private final Map<String, Recording.Element> children = new LinkedHashMap<>();

        private Seq(String name) {
            this.name = name;
        }

        /**
         * Adds a child, replacing any child of the same name.
         */
        Seq with(Element child) {
            children.put(child.name().toString(), Recordings.of(child));
            return this;
        }

        /**
         * Adds a child under the name it already has, spelled out for the reader of the test.
         */
        Seq with(String childName, Element child) {
            if (!childName.equals(child.name().toString())) {
                throw new IllegalArgumentException("Cannot add " + child.name() + " to " + name + " as " + childName
                        + ": a child keeps its own name");
            }
            return with(child);
        }

        Seq with(Seq child) {
            children.put(child.name, child.node());
            return this;
        }

        Seq with(Arr child) {
            children.put(child.name, child.node());
            return this;
        }

        Element build() {
            return Recordings.element(node());
        }

        private Recording.Element node() {
            return new Recording.Element(name, Schema.Datatype.SEQUENCE.toString(), false, false, null,
                    List.copyOf(children.values()), null);
        }
    }

    /**
     * A builder for an element with indexed values. The values decide the array's datatype: sequences for the rows
     * of a bulk field, integers for an entitlement list. An array with no values is an array of sequences.
     */
    static final class Arr {
        private final String name;
        private final List<Recording.Element> values = new ArrayList<>();

        private Arr(String name) {
            this.name = name;
        }

        Arr add(Element value) {
            values.add(Recordings.of(value));
            return this;
        }

        Arr add(Seq value) {
            values.add(value.node());
            return this;
        }

        Element build() {
            return Recordings.element(node());
        }

        private Recording.Element node() {
            String datatype = values.isEmpty() ? Schema.Datatype.SEQUENCE.toString() : values.get(0).datatype();
            List<Recording.Element> named = new ArrayList<>();
            for (Recording.Element value : values) {
                named.add(new Recording.Element(name, value.datatype(), false, value.isNull(), value.value(),
                        value.children(), value.values()));
            }
            return new Recording.Element(name, datatype, true, false, null, null, named);
        }
    }
}
