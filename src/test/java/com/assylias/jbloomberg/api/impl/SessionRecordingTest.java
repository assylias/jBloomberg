package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.BloombergSession;
import com.assylias.jbloomberg.api.Connection;
import com.assylias.jbloomberg.api.ConnectionException;
import com.assylias.jbloomberg.api.SessionChange;
import com.assylias.jbloomberg.api.SessionState;
import com.bloomberglp.blpapi.Event;
import com.bloomberglp.blpapi.Message;
import com.bloomberglp.blpapi.Name;
import com.bloomberglp.blpapi.Session;
import com.bloomberglp.blpapi.SessionOptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The session-level sequences a test run cannot invent: what Bloomberg says when a session starts, when it is started
 * against a port nothing listens on, and when a service that does not exist is opened.
 * <p>
 * The terminal tests here write the files the double replays at every connection, so they are the first thing to run
 * on a machine with a terminal after a clone; the unit tests check that a connection and a startup failure are read
 * from those files rather than built in code.
 */
@Tag("unit")
public class SessionRecordingTest {

    /**
     * A service uri Bloomberg has nothing behind.
     */
    private static final String UNKNOWN_SERVICE = "//blp/doesnotexist";

    /**
     * How long a session is given to say whether it started. A start against a closed port is refused within a
     * second, while a terminal that is running but logged out takes about fifty, which is the longest wait a session
     * recording has needed.
     */
    private static final Duration LIMIT = Duration.ofMinutes(2);

    /**
     * How long the events that follow a call are given to arrive, since they come on Bloomberg's own thread.
     */
    private static final Duration SETTLE = Duration.ofSeconds(2);

    /**
     * What a desktop connection tells the caller when Bloomberg refuses the start: where and what happened, the reason
     * Bloomberg gave, then what usually explains a refusal on a machine whose terminal is there. Both recorded
     * refusals, a terminal nobody is logged in to and a port nothing listens on, carry the same reason, so both say
     * this.
     */
    private static final String REASON =
            "Failed to finish connect. Connection refused: getsockopt (IO_ERROR, code -1).";
    private static final String REFUSED = "The Bloomberg session to localhost:8194 could not be started: " + REASON
            + " The Bloomberg terminal must be running and you must be logged in to it on this machine.";

    // ---- against the terminal --------------------------------------------------------------------------------------

    /**
     * The session status of a start, recorded from the session every recording run shares. Running this is how the
     * sequence the double delivers at every connection is refreshed.
     */
    @Test
    @Tag("requires-bloomberg")
    public void theSessionStatusOfAStartIsRecordedFromTheTerminal() throws Exception {
        Instant from = Instant.now();
        DesktopTerminal.SHARED.session();
        System.out.println("the shared session started in " + Duration.between(from, Instant.now()));
        Thread.sleep(SETTLE.toMillis());

        List<Recording.Event> events = eventsOfType(DesktopTerminal.SHARED.statusEvents(),
                Event.EventType.SESSION_STATUS);
        Recording recording = recorder().recordSession(Recorder.SESSION_STARTED, events);

        System.out.println("what a start says: " + messageTypes(recording));
        assertTrue(messageTypes(recording).contains("SessionStarted"), messageTypes(recording).toString());
        assertEquals(Recording.Source.AUTOMATIC, recording.source());
    }

    /**
     * The session status of a start against a port nothing listens on. The port is one the operating system has just
     * handed out and given back, so nothing is disturbed by connecting to it. It needs no terminal, so a default run
     * records the failure sequence of the real blpapi too.
     */
    @Test
    public void theSessionStatusOfAStartAgainstAClosedPortIsRecorded() throws Exception {
        SessionOptions options = new SessionOptions();
        options.setServerHost("localhost");
        options.setServerPort(closedPort());
        List<Recording.Event> events = new CopyOnWriteArrayList<>();
        CountDownLatch resolved = new CountDownLatch(1);
        Session session = new Session(options, (event, source) -> {
            if (event.eventType() != Event.EventType.SESSION_STATUS) return;
            events.add(Recordings.of(event, id -> "session"));
            resolved.countDown();
        });

        Instant from = Instant.now();
        boolean started = session.start();
        System.out.println("start() on port " + options.getServerPort() + " answered " + started + " after "
                + Duration.between(from, Instant.now()));
        assertFalse(started, "nothing listens on that port");
        assertTrue(resolved.await(LIMIT.toMillis(), TimeUnit.MILLISECONDS), "no session status arrived");
        Thread.sleep(SETTLE.toMillis());
        session.stop();

        Recording recording = recorder().recordSession(Recorder.SESSION_STARTUP_FAILURE, List.copyOf(events));
        System.out.println("what a closed port says: " + messageTypes(recording));
        assertTrue(messageTypes(recording).contains("SessionStartupFailure"), messageTypes(recording).toString());
    }

    /**
     * What opening a service Bloomberg does not have produces, on the session every recording run shares: whether
     * {@code openService} answers false, throws, or leaves a service status behind is exactly what is recorded.
     */
    @Test
    @Tag("requires-bloomberg")
    public void theStatusOfAServiceThatDoesNotExistIsRecordedFromTheTerminal() throws Exception {
        Session session = DesktopTerminal.SHARED.session();
        Thread.sleep(SETTLE.toMillis());
        int seen = DesktopTerminal.SHARED.statusEvents().size();
        Instant from = Instant.now();
        try {
            boolean opened = session.openService(UNKNOWN_SERVICE);
            System.out.println("openService(" + UNKNOWN_SERVICE + ") answered " + opened + " after "
                    + Duration.between(from, Instant.now()));
            assertFalse(opened, "a service that does not exist was opened");
        } catch (RuntimeException | IOException e) {
            System.out.println("openService(" + UNKNOWN_SERVICE + ") threw after "
                    + Duration.between(from, Instant.now()) + ": " + e);
        }
        Thread.sleep(SETTLE.toMillis());

        List<Recording.Event> events = DesktopTerminal.SHARED.statusEvents()
                .subList(seen, DesktopTerminal.SHARED.statusEvents().size());
        Recording recording = recorder().recordSession(Recorder.SERVICE_NOT_OPENED, events);
        System.out.println("what an unknown service says: " + messageTypes(recording));
    }

    /**
     * What stopping a started session delivers, which the doubles deliver when the library stops theirs: the
     * connection goes down, then the session terminates with an empty reason, both before {@code stop()} returns.
     */
    @Test
    @Tag("requires-bloomberg")
    public void stoppingAStartedSessionTakesItsConnectionDownThenEndsItWithNoReason() throws Exception {
        List<String> afterStart = new CopyOnWriteArrayList<>();
        List<Integer> reasonSizes = new CopyOnWriteArrayList<>();
        CountDownLatch started = new CountDownLatch(1);
        Session session = new Session(new SessionOptions(), (event, source) -> {
            if (event.eventType() != Event.EventType.SESSION_STATUS) return;
            for (Message message : event) {
                String type = message.messageType().toString();
                if (started.getCount() == 0) afterStart.add(type);
                if ("SessionStarted".equals(type)) started.countDown();
                if ("SessionTerminated".equals(type)) {
                    reasonSizes.add(message.asElement().getElement(Name.getName("reason")).numElements());
                }
            }
        });
        session.startAsync();
        assertTrue(started.await(LIMIT.toMillis(), TimeUnit.MILLISECONDS), "the session did not start");

        session.stop();

        System.out.println("what stop() delivers: " + afterStart);
        assertEquals(List.of("SessionConnectionDown", "SessionTerminated"), afterStart);
        assertEquals(List.of(0), reasonSizes, "the reason is empty");
    }

    // ---- replay ------------------------------------------------------------------------------------------------------

    /**
     * A connection delivers the recorded start, so the states a consumer sees are the ones a real session emitted.
     */
    @Test
    public void aConnectionDeliversTheRecordedStart() {
        Recording recording = read(Recorder.SESSION_STARTED);
        assertEquals(Recording.Source.AUTOMATIC, recording.source());
        List<SessionState> recorded = statesOf(recording);
        assertTrue(recorded.contains(SessionState.STARTED), messageTypes(recording).toString());

        List<SessionState> states = new CopyOnWriteArrayList<>();
        try (BloombergSession session = new FakeTerminal()
                .connect(Connection.desktop().onStateChange(change -> states.add(change.state())))) {
            assertEquals(SessionState.STARTED, session.state());
        }

        List<SessionState> expected = new ArrayList<>(List.of(SessionState.STARTING));
        expected.addAll(recorded);
        expected.addAll(List.of(SessionState.CONNECTION_DOWN, SessionState.TERMINATED));
        assertEquals(expected, states, "STARTING, the recorded states, then what stopping the session delivers");
    }

    /**
     * A start the double refuses delivers the recorded failure, so what a consumer is told comes from a session
     * Bloomberg really refused: Bloomberg's own description, category and code, and, the connection being a desktop
     * one, what explains a connection failure on a machine whose terminal is there. The recording is of a terminal
     * that was running with the user logged out.
     */
    @Test
    public void aRefusedStartSaysWhatBloombergSaid() {
        Recording recording = read(Recorder.SESSION_TERMINAL_NOT_LOGGED_IN);
        assertEquals(Recording.Source.MANUAL, recording.source());
        assertTrue(messageTypes(recording).contains("SessionStartupFailure"), messageTypes(recording).toString());

        List<SessionChange> changes = new CopyOnWriteArrayList<>();
        ConnectionException e = assertThrows(ConnectionException.class, () -> new FakeTerminal()
                .startupFails(Recorder.SESSION_TERMINAL_NOT_LOGGED_IN)
                .connect(Connection.desktop().onStateChange(changes::add)));

        assertEquals(REFUSED, e.getMessage());

        SessionChange terminated = changes.get(changes.size() - 1);
        assertEquals(SessionState.TERMINATED, terminated.state());
        SessionChange.Reason reason = terminated.reason();
        assertNotNull(reason, "the listener was told why, not only that the session had ended");
        assertEquals("Failed to finish connect. Connection refused: getsockopt", reason.description());
        assertEquals(-1, reason.code());
    }

    /**
     * A start against a port nothing listens on is refused for the same reason, and says the same thing.
     */
    @Test
    public void aClosedPortIsRefusedForTheSameReason() {
        Recording recording = read(Recorder.SESSION_STARTUP_FAILURE);
        assertTrue(messageTypes(recording).contains("SessionStartupFailure"), messageTypes(recording).toString());

        ConnectionException e = assertThrows(ConnectionException.class,
                () -> new FakeTerminal().startupFails().connect());

        assertEquals(REFUSED, e.getMessage());
    }

    /**
     * The advice about the terminal belongs to a connection that is to the terminal on this machine: a server
     * connection that fails the same way is told the reason and nothing else.
     */
    @Test
    public void aServerConnectionIsToldTheReasonWithoutTheAdviceAboutTheTerminal() {
        ConnectionException e = assertThrows(ConnectionException.class, () -> new FakeTerminal()
                .startupFails(Recorder.SESSION_TERMINAL_NOT_LOGGED_IN)
                .connect(Connection.server("bpipe", 8194)));

        assertEquals("The Bloomberg session to bpipe:8194 could not be started: " + REASON, e.getMessage());
    }

    // ---- helpers -----------------------------------------------------------------------------------------------------

    /**
     * A recorder writing into the committed folders when the run was started with {@code -Precord}, and under
     * {@code build} when it was not: a run that only asked for the terminal group refreshes nothing that is
     * committed.
     */
    private static Recorder recorder() {
        return Recorder.writingWhereTheRunMay(DesktopTerminal.SHARED);
    }

    private static Recording read(String name) {
        Path folder = Recordings.folder(Recordings.RECORDED, Recording.Kind.SESSION);
        Path file = Recordings.find(folder, Recordings.keyHex(Recordings.hash(name)));
        if (file == null) throw new AssertionError("No session recording named " + name + " under " + folder);
        return Recordings.read(file);
    }

    private static List<Recording.Event> eventsOfType(List<Recording.Event> events, Event.EventType type) {
        return events.stream().filter(event -> event.type().equals(type.toString())).toList();
    }

    private static List<String> messageTypes(Recording recording) {
        List<String> types = new ArrayList<>();
        for (Recording.Event event : recording.events()) {
            for (Recording.Message message : event.messages()) types.add(message.messageType());
        }
        return types;
    }

    /**
     * The states the library takes from a recorded sequence, in order; a message it makes nothing of is skipped, as
     * the handler skips it.
     */
    private static List<SessionState> statesOf(Recording recording) {
        List<SessionState> states = new ArrayList<>();
        for (String type : messageTypes(recording)) {
            switch (type) {
                case "SessionStarted" -> states.add(SessionState.STARTED);
                case "SessionConnectionUp" -> states.add(SessionState.CONNECTION_UP);
                case "SessionConnectionDown" -> states.add(SessionState.CONNECTION_DOWN);
                case "SessionStartupFailure", "SessionTerminated" -> states.add(SessionState.TERMINATED);
                default -> { }
            }
        }
        return states;
    }

    /**
     * A port on this machine nothing listens on: one the operating system has just handed out and taken back.
     */
    private static int closedPort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
