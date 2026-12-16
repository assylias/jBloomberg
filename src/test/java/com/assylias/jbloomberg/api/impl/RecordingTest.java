package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.BloombergSession;
import com.assylias.jbloomberg.api.Fields;
import com.bloomberglp.blpapi.CorrelationID;
import com.bloomberglp.blpapi.Element;
import com.bloomberglp.blpapi.Event;
import com.bloomberglp.blpapi.EventQueue;
import com.bloomberglp.blpapi.Request;
import com.bloomberglp.blpapi.Service;
import com.bloomberglp.blpapi.Session;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The double asking a terminal what the recordings do not answer: the request goes out once, the raw file and the
 * sanitised one are written, and what the test is given is the sanitised recording, exactly as replay would give it.
 * <p>
 * The first two tests put a stand-in where the terminal is, so that the mechanism is checked wherever the suite runs.
 * The last one is the terminal's own: it records one reference request for real, and is the reason the recording of
 * {@code IBM US Equity} and {@code PX_LAST} in {@link Recordings#RECORDED_SOURCE} is a real one.
 */
@Tag("unit")
public class RecordingTest {

    private static final String SECURITY = "IBM US Equity";
    private static final String OPERATION = "ReferenceDataRequest";
    private static final String KEY = """
            ReferenceDataRequest
            service: //blp/refdata
            identity: session
            securities[0] = IBM US Equity
            fields[0] = PX_LAST
            """;
    private static final double LIVE_PRICE = 150.5;

    @TempDir
    Path folder;

    // ---- with a stand-in where the terminal is ---------------------------------------------------------------------

    @Test
    public void aRequestWithNoRecording_isAskedOfTheTerminalOnce_written_andItsSanitisedAnswerDelivered() {
        StandIn bloomberg = new StandIn(referenceResponse());
        FakeTerminal terminal = recordingWith(RecordingMode.MISSING, bloomberg);

        try (BloombergSession session = terminal.connect()) {
            assertEquals(1.1, session.get(SECURITY, Fields.PX_LAST), "what the test reads is the sanitised answer");
        }

        assertEquals(1, bloomberg.sent.size());
        assertEquals(1, terminal.answered().size());
        assertEquals(Event.EventType.RESPONSE, terminal.answered().get(0).eventType());

        Recording raw = Recordings.read(folder.resolve("recorded-raw").resolve(fileOf(terminal)));
        Recording committed = Recordings.read(folder.resolve("recorded").resolve(fileOf(terminal)));
        assertEquals(Recording.Kind.REQUEST, committed.kind());
        assertEquals(OPERATION, committed.operation());
        assertEquals("//blp/refdata", committed.service());
        assertEquals(KEY, committed.key().text());
        assertEquals(RequestKey.key(terminal.sent().get(0)), committed.key().hash());
        assertEquals(Recording.Source.AUTOMATIC, committed.source());
        assertNull(committed.note());
        assertFalse(raw.sanitised());
        assertTrue(committed.sanitised());
        assertEquals(LIVE_PRICE, priceOf(raw), "the raw file keeps what Bloomberg answered");
        assertEquals(1.1, priceOf(committed), "the file that is committed carries none of Bloomberg's numbers");
    }

    @Test
    public void missing_asksOnlyForWhatHasNoFile_whileAll_asksAgain() {
        StandIn bloomberg = new StandIn(referenceResponse());

        try (BloombergSession session = recordingWith(RecordingMode.MISSING, bloomberg).connect()) {
            session.get(SECURITY, Fields.PX_LAST);
        }
        assertEquals(1, bloomberg.sent.size());

        try (BloombergSession session = recordingWith(RecordingMode.MISSING, bloomberg).connect()) {
            assertEquals(1.1, session.get(SECURITY, Fields.PX_LAST));
        }
        assertEquals(1, bloomberg.sent.size(), "the file of the first run answered the second");

        try (BloombergSession session = recordingWith(RecordingMode.ALL, bloomberg).connect()) {
            assertEquals(1.1, session.get(SECURITY, Fields.PX_LAST));
        }
        assertEquals(2, bloomberg.sent.size(), "all records every request again");
    }

    /**
     * The rule the committed recordings rest on: a test that records in a mode it chose itself, in a run that was not
     * started with {@code -Precord}, writes under {@code build} rather than into the folders that are committed. Only
     * a run that asked to record may write those.
     */
    @Test
    public void aTestThatRecordsInAModeOfItsOwn_writesUnderBuild_whenTheRunDidNotAskToRecord() {
        assumeTrue(RecordingMode.current() == RecordingMode.REPLAY, "this run was started to record");
        StandIn bloomberg = new StandIn(referenceResponse());
        FakeTerminal terminal = new FakeTerminal(RecordingMode.ALL, Recorder.writingWhereTheRunMay(bloomberg));

        try (BloombergSession session = terminal.connect()) {
            session.get(SECURITY, Fields.PX_LAST);
        }

        assertEquals(Recorder.RECORDED_BY_TESTS, terminal.recordedRoot());
        assertEquals(Recorder.RECORDED_BY_TESTS, new FakeTerminal(RecordingMode.ALL).recordedRoot(),
                "the double builds its own recorder by the same rule");
        Path file = fileOf(terminal);
        assertTrue(Files.exists(Recorder.RECORDED_BY_TESTS.resolve(file)), file + " under build");
        assertTrue(Files.exists(Recorder.RAW_BY_TESTS.resolve(file)), file + " under build, the raw copy");
    }

    // ---- against the terminal --------------------------------------------------------------------------------------

    /**
     * Records one reference request for real and replays it. The key is the same however often this is run, so the
     * file this writes is the file the other tests replay: running it is how that recording is refreshed.
     */
    @Test
    @Tag("requires-bloomberg")
    public void aReferenceRequestIsRecordedFromTheTerminal_andReplaysWithBloombergsNumbersRemoved() throws Exception {
        FakeTerminal terminal = new FakeTerminal(RecordingMode.ALL);
        Instant from = Instant.now();
        double recorded;
        try (BloombergSession session = terminal.connect()) {
            recorded = session.get(SECURITY, Fields.PX_LAST);
        }
        System.out.println("the terminal answered " + SECURITY + " " + Fields.PX_LAST + " in "
                + Duration.between(from, Instant.now()));

        Path file = fileOf(terminal);
        assertTrue(Files.exists(terminal.rawRoot().resolve(file)), file + " under the raw root");
        assertTrue(Files.exists(terminal.recordedRoot().resolve(file)), file + " under the recorded root");
        Recording live = Recordings.read(terminal.rawRoot().resolve(file));
        Recording committed = Recordings.read(terminal.recordedRoot().resolve(file));
        System.out.println("what was recorded: " + RecordingWriter.toJson(committed));
        assertEquals(KEY, committed.key().text());
        assertEquals(Recording.Source.AUTOMATIC, committed.source());
        assertEquals("//blp/refdata", committed.service());
        assertFalse(live.sanitised());
        assertTrue(committed.sanitised());

        double replayed;
        FakeTerminal replay = new FakeTerminal(RecordingMode.REPLAY,
                new Recorder(DesktopTerminal.SHARED, terminal.rawRoot(), terminal.recordedRoot()));
        try (BloombergSession session = replay.connect()) {
            replayed = session.get(SECURITY, Fields.PX_LAST);
        }

        assertEquals(recorded, replayed, "a recording run delivers what replay delivers");
        assertEquals(priceOf(committed), replayed);
        assertNotEquals(priceOf(live), replayed, "the price the terminal gave is not in the file that is committed");
        assertSameExceptItsNumbers(live, committed);
    }

    // ---- helpers ---------------------------------------------------------------------------------------------------

    private FakeTerminal recordingWith(RecordingMode mode, StandIn bloomberg) {
        return new FakeTerminal(mode,
                new Recorder(bloomberg, folder.resolve("recorded-raw"), folder.resolve("recorded")));
    }

    /**
     * Where the recording of the request that was sent lives, under either root.
     */
    private static Path fileOf(FakeTerminal terminal) {
        Request request = terminal.sent().get(0);
        return Path.of(OPERATION, Recordings.fileName(RequestKey.shortDescription(request),
                Recordings.keyHex(RequestKey.key(request))));
    }

    private static Element referenceResponse() {
        return Invented.seq("ReferenceDataResponse")
                .with(Invented.arr("securityData").add(Invented.securityData(SECURITY)
                        .with(Invented.seq("fieldData").with(Invented.number("PX_LAST", LIVE_PRICE)))))
                .build();
    }

    /**
     * The price the recording holds, wherever in it the field sits.
     */
    private static double priceOf(Recording recording) {
        for (Recording.Event event : recording.events()) {
            for (Recording.Message message : event.messages()) {
                Recording.Element price = find(message.element(), "PX_LAST");
                if (price != null && price.value() != null) return ((Recording.Numeral) price.value()).doubleValue();
            }
        }
        throw new AssertionError("No PX_LAST in " + RecordingWriter.toJson(recording));
    }

    private static Recording.@Nullable Element find(Recording.Element node, String name) {
        if (node.name().equals(name) && node.value() != null) return node;
        for (Recording.Element child : children(node)) {
            Recording.Element found = find(child, name);
            if (found != null) return found;
        }
        return null;
    }

    private static List<Recording.Element> children(Recording.Element node) {
        if (node.children() != null) return node.children();
        return node.values() == null ? List.of() : node.values();
    }

    /**
     * Every read of the sanitised recording answers as the live one does, except the numbers Bloomberg sent, which
     * are gone: same events, same messages, same tree, same names and datatypes, same text, dates and flags.
     */
    private static void assertSameExceptItsNumbers(Recording live, Recording committed) {
        assertEquals(live.events().size(), committed.events().size(), "events");
        for (int i = 0; i < live.events().size(); i++) {
            Recording.Event event = live.events().get(i);
            Recording.Event same = committed.events().get(i);
            assertEquals(event.type(), same.type());
            assertEquals(event.messages().size(), same.messages().size(), event.type() + " messages");
            for (int j = 0; j < event.messages().size(); j++) {
                Recording.Message message = event.messages().get(j);
                Recording.Message sameMessage = same.messages().get(j);
                assertEquals(message.messageType(), sameMessage.messageType());
                assertEquals(message.topic(), sameMessage.topic());
                assertEquals(message.correlationSlot(), sameMessage.correlationSlot());
                assertSameExceptItsNumbers(message.element(), sameMessage.element(), message.messageType());
            }
        }
    }

    private static void assertSameExceptItsNumbers(Recording.Element live, Recording.Element committed, String path) {
        String where = path + "." + live.name();
        assertEquals(live.name(), committed.name(), where);
        assertEquals(live.datatype(), committed.datatype(), where);
        assertEquals(live.array(), committed.array(), where);
        assertEquals(live.isNull(), committed.isNull(), where);
        List<Recording.Element> nodes = children(live);
        List<Recording.Element> same = children(committed);
        assertEquals(nodes.size(), same.size(), where);
        for (int i = 0; i < nodes.size(); i++) assertSameExceptItsNumbers(nodes.get(i), same.get(i), where);
        Recording.Value value = live.value();
        if (value == null || value instanceof Recording.Numeral) return;
        assertEquals(value, committed.value(), where);
    }

    /**
     * A terminal that answers one response to whatever it is sent, so that what the recorder does is checked without
     * Bloomberg. The answer is addressed to the correlation id the recorder chose, as a real one would be.
     */
    private static final class StandIn implements Recorder.Terminal {

        private final Session session = mock(Session.class);
        private final Service service = mock(Service.class);
        private final EventQueue queue = mock(EventQueue.class);
        private final Request request = mock(Request.class, RETURNS_DEEP_STUBS);
        private final List<Request> sent = new CopyOnWriteArrayList<>();
        private volatile @Nullable CorrelationID correlationId;

        StandIn(Element response) {
            try {
                when(service.createRequest(anyString())).thenReturn(request);
                when(session.sendRequest(any(Request.class), any(EventQueue.class), any(CorrelationID.class)))
                        .thenAnswer(invocation -> {
                            sent.add(invocation.getArgument(0));
                            correlationId = invocation.getArgument(2);
                            return correlationId;
                        });
                when(queue.nextEvent(anyLong())).thenAnswer(invocation ->
                        Invented.event(Event.EventType.RESPONSE, Invented.message(response, correlationId)));
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        }

        @Override
        public Session session() {
            return session;
        }

        @Override
        public Service service(String uri) {
            return service;
        }

        @Override
        public EventQueue queue() {
            return queue;
        }

        @Override
        public void collect(CorrelationID correlationId, Recorder.Collector collector) {
            throw new UnsupportedOperationException("This stand-in answers requests, not subscriptions");
        }

        @Override
        public void forget(CorrelationID correlationId) {
            throw new UnsupportedOperationException("This stand-in answers requests, not subscriptions");
        }
    }
}
