package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.BloombergSession;
import com.assylias.jbloomberg.api.Fields;
import com.bloomberglp.blpapi.CorrelationID;
import com.bloomberglp.blpapi.Element;
import com.bloomberglp.blpapi.Event;
import com.bloomberglp.blpapi.EventQueue;
import com.bloomberglp.blpapi.Request;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The double answering a request from the file its key names: the response reaches the request's own queue addressed
 * to the correlation id of that call, a request with no recording says how to record it, and an invented answer still
 * wins over a file.
 * <p>
 * The recording used here is the one {@link RecordingTest} makes from a terminal, so what is replayed is a real
 * answer with Bloomberg's numbers taken out of it.
 */
@Tag("unit")
public class ReplayTest {

    private static final String SECURITY = "IBM US Equity";

    @Test
    public void aRequestIsAnsweredFromItsRecording() {
        FakeTerminal terminal = new FakeTerminal();

        try (BloombergSession session = terminal.connect()) {
            assertEquals(1.1, session.get(SECURITY, Fields.PX_LAST));
        }

        Request request = terminal.sent().get(0);
        Path file = Recordings.RECORDED.resolve("ReferenceDataRequest")
                .resolve(Recordings.fileName(RequestKey.shortDescription(request),
                        Recordings.keyHex(RequestKey.key(request))));
        Recording recording = Recordings.read(file);
        assertEquals(Recording.Source.AUTOMATIC, recording.source(), "the file the request found");
        assertTrue(recording.sanitised());
    }

    @Test
    public void aRecordedResponseIsAddressedToTheCorrelationIdOfTheCallItAnswers() throws Exception {
        FakeTerminal terminal = new FakeTerminal();

        try (BloombergSession session = terminal.connect()) {
            session.get(SECURITY, Fields.PX_LAST);
        }

        assertEquals(1, terminal.sends().size());
        CorrelationID correlationId = terminal.sends().get(0).correlationId();
        List<Event> answered = terminal.answered();
        assertEquals(1, answered.size());
        assertEquals(Event.EventType.RESPONSE, answered.get(0).eventType());
        assertEquals(correlationId, answered.get(0).iterator().next().correlationID());
    }

    @Test
    public void anInventedAnswerIsUsedRatherThanTheRecording() {
        Element response = Invented.seq("ReferenceDataResponse")
                .with(Invented.arr("securityData").add(Invented.securityData(SECURITY)
                        .with(Invented.seq("fieldData").with(Invented.number("PX_LAST", 2.5)))))
                .build();
        FakeTerminal terminal = new FakeTerminal().answersInvented(RequestName.REFERENCE_DATA, response);

        try (BloombergSession session = terminal.connect()) {
            assertEquals(2.5, session.get(SECURITY, Fields.PX_LAST));
        }
    }

    /**
     * The mode is pinned: in a recording run this request would be sent to the terminal and recorded, which is what
     * the message asks for, so there would be nothing missing to report.
     */
    @Test
    public void aRequestWithNoRecordingNamesTheCommandThatRecordsIt() {
        FakeTerminal terminal = new FakeTerminal(RecordingMode.REPLAY);

        try (BloombergSession session = terminal.connect()) {
            AssertionError e = assertThrows(AssertionError.class,
                    () -> session.get(List.of(SECURITY, "XXX"), List.of(Fields.PX_LAST)));
            assertEquals("No recorded response for ReferenceDataRequest IBM US Equity, XXX / PX_LAST. "
                    + "Run ./gradlew test -Precord=missing on a machine with a Bloomberg terminal.", e.getMessage());
        }
    }

    @Test
    public void theRecordingModeComesFromTheBuildProperty() {
        assertEquals(RecordingMode.REPLAY, RecordingMode.of(null));
        assertEquals(RecordingMode.REPLAY, RecordingMode.of(""));
        assertEquals(RecordingMode.MISSING, RecordingMode.of("missing"));
        assertEquals(RecordingMode.ALL, RecordingMode.of("all"));
        assertEquals(RecordingMode.of(System.getProperty(RecordingMode.PROPERTY)), new FakeTerminal().mode());

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> RecordingMode.of("sometimes"));
        assertTrue(e.getMessage().contains("missing") && e.getMessage().contains("all"), e.getMessage());
    }
}
