package com.assylias.jbloomberg.api.impl;

import com.bloomberglp.blpapi.CorrelationID;
import com.bloomberglp.blpapi.Event;
import com.bloomberglp.blpapi.EventQueue;
import com.bloomberglp.blpapi.Message;
import com.bloomberglp.blpapi.Name;
import com.bloomberglp.blpapi.Request;
import com.bloomberglp.blpapi.Service;
import com.bloomberglp.blpapi.Session;
import com.bloomberglp.blpapi.SessionOptions;
import com.bloomberglp.blpapi.VersionInfo;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Records what Bloomberg sends to a session in a state a test run cannot provoke, so that the recording the test
 * double replays is a real one rather than an invented one.
 * <p>
 * This is a program run by hand, not part of the suite: it is tagged {@code manual} and needs a machine
 * with the Bloomberg terminal installed. It talks to blpapi directly, with a plain {@link Session} on the default
 * localhost port, so that what it writes is what blpapi sent and not what the library made of it. It does not start
 * bbcomm.
 * <p>
 * Each method puts the machine in one state and writes the recordings of it. A recording is written as a pair, the
 * raw file under {@link Recordings#RECORDED_RAW} and the sanitised copy that is committed under
 * {@link Recordings#RECORDED_SOURCE}, and both paths are printed. That is where a run writes when it saw the state it
 * was started to record; a run that saw something else writes under {@code build} instead, since the committed
 * recordings are of the states these methods are named after and nothing else may replace them.
 * <p>
 * {@link #terminalNotLoggedIn()} needs the terminal application installed and running with the user logged out; a run
 * on a machine where it is not running writes under {@code build}. The procedure is:
 * <ol>
 *     <li>log out of the terminal and leave the application running;</li>
 *     <li>run
 *     <pre>{@code ./gradlew test -Pgroups=manual --tests "*RecordSessionEvents.terminalNotLoggedIn" -i}</pre></li>
 *     <li>wait for the run to end, which takes about a minute.</li>
 * </ol>
 * Every event is printed as it arrives, with its messages and their element trees, so that a run that fails later
 * still leaves the observation on the console.
 * <p>
 * {@link #terminalLoggedOutAndBack()} needs the terminal running and logged in, and a person to log out of it and
 * back in while the run is going on. It says what it is doing on the progress file named by the system property
 * {@code jbloomberg.record.progress}, {@value #DEFAULT_PROGRESS_FILE} by default, and on standard output, one line at
 * a time. The procedure is:
 * <ol>
 *     <li>run
 *     <pre>{@code ./gradlew test -Pgroups=manual -Pautorestart=true --tests "*RecordSessionEvents.terminalLoggedOutAndBack" -i}</pre></li>
 *     <li>watch the progress file and wait for the line {@code READY};</li>
 *     <li>log out of the terminal;</li>
 *     <li>wait for the line {@code LOGGED OUT SEEN}, which can take a couple of minutes: nothing arrives of itself,
 *     so the outage shows on the first probe that is not answered;</li>
 *     <li>log back in to the terminal;</li>
 *     <li>wait for the line {@code DONE}, which names the files that were written.</li>
 * </ol>
 * The run stops itself: a minute and a half after the connection was seen to be back, which is long enough for
 * blpapi to re-subscribe and for those status messages to be recorded; half a minute after Bloomberg ended the
 * session; or twenty minutes after it was ready for the outage, whichever comes first. Nothing has to be stopped by
 * hand, and a run nobody attends writes its files all the same, under {@code build} and with a note saying the outage
 * never came.
 * <p>
 * {@code -Pautorestart} chooses {@code SessionOptions.setAutoRestartOnDisconnection}, on unless it says otherwise,
 * and names the files it writes {@code -with-auto-restart} or {@code -without-auto-restart}. Both runs are worth
 * making: blpapi answers an outage differently with the option on and with it off, and the library leaves it on,
 * since with it off a terminal that logs out ends the session for good.
 */
@Tag("manual")
class RecordSessionEvents {

    /**
     * Where a run writes when it saw the state it was started to record, which is where the committed recordings are
     * made, and where it writes when it did not.
     */
    private static final OutageRecording.Roots COMMITTED =
            new OutageRecording.Roots(Recordings.RECORDED_RAW, Recordings.RECORDED_SOURCE);
    private static final OutageRecording.Roots BY_HAND =
            new OutageRecording.Roots(Recorder.RAW_BY_HAND, Recorder.RECORDED_BY_HAND);

    private static final String TERMINAL_APPLICATION = "wintrv.exe";
    private static final String REFERENCE_DATA_SERVICE = "//blp/refdata";
    private static final String REQUEST_SLOT = "request";
    private static final Duration LIMIT = Duration.ofSeconds(30);
    private static final Duration AFTER_STOP = Duration.ofSeconds(2);

    /**
     * Where the outage run says what it has done, and the file it uses when the property names none.
     */
    private static final String PROGRESS_PROPERTY = "jbloomberg.record.progress";
    static final String DEFAULT_PROGRESS_FILE = "build/session-events-progress.log";

    /**
     * Whether the session of the outage run reconnects by itself, and what it does when nothing says.
     */
    private static final String AUTO_RESTART_PROPERTY = "jbloomberg.record.autorestart";
    private static final boolean AUTO_RESTART_BY_DEFAULT = true;

    /**
     * How long the outage run waits for each of the things it waits for: a probe every half minute, fifteen seconds
     * for one to be answered, a minute and a half after the connection is seen to be back, half a minute after the
     * session ends, twenty minutes for an outage that may never come, and two seconds at the end for the session to
     * stop once the recordings are written.
     */
    private static final OutageRecording.Limits OUTAGE = new OutageRecording.Limits(Duration.ofSeconds(30),
            Duration.ofSeconds(15), Duration.ofSeconds(90), Duration.ofSeconds(30), Duration.ofMinutes(20),
            AFTER_STOP);

    private final List<Recording.Event> events = new ArrayList<>();
    private final CountDownLatch startResolved = new CountDownLatch(1);
    private volatile @Nullable CorrelationID requestId;
    private volatile boolean started;

    @Test
    @Timeout(value = 5, unit = TimeUnit.MINUTES)
    void terminalNotLoggedIn() throws Exception {
        Session session = new Session(new SessionOptions(), (event, source) -> record(event));
        try {
            start(session);
            if (started) {
                Service service = open(session, REFERENCE_DATA_SERVICE);
                if (service != null) ask(session, service);
            }
        } finally {
            stop(session);
        }
        write(Recorder.SESSION_TERMINAL_NOT_LOGGED_IN, "The Bloomberg terminal application was installed and running "
                + "on the machine and the user was logged out of it. bbcomm was not started by this program.");
        assertFalse(started, "the session started: the terminal was logged in, so no logged-out terminal was recorded");
    }

    /**
     * Records a terminal being logged out and logged back in under a session that has a subscription open and a
     * small request going out every half minute: what the session is told, what Bloomberg sends to the open
     * subscription, and what those requests are answered with meanwhile. Three recordings, one for each, all
     * {@code source: manual}.
     * <p>
     * The run drives the person at the terminal through the progress file and stops itself, so nothing here waits on
     * a key press. What it records and how it decides to stop is {@link OutageRecording}.
     */
    @Test
    @Timeout(value = 30, unit = TimeUnit.MINUTES)
    void terminalLoggedOutAndBack() throws Exception {
        Path file = Path.of(System.getProperty(PROGRESS_PROPERTY, DEFAULT_PROGRESS_FILE));
        boolean autoRestart = Boolean.parseBoolean(System.getProperty(AUTO_RESTART_PROPERTY,
                String.valueOf(AUTO_RESTART_BY_DEFAULT)));
        OutageRecording recording = new OutageRecording(COMMITTED, BY_HAND,
                OutageRecording.Progress.toFile(file), OUTAGE, autoRestart);
        SessionOptions options = new SessionOptions();
        options.setAutoRestartOnDisconnection(autoRestart);
        System.out.println("the progress of this run is appended to " + file.toAbsolutePath());
        System.out.println("autoRestartOnDisconnection is " + (autoRestart ? "on" : "off"));
        recording.run(new Session(options, recording.handler()), EventQueue::new);
        assertTrue(recording.recordedAnOutage(), "no outage was seen: was the terminal logged out while the run was going "
                + "on?");
    }

    private void start(Session session) throws Exception {
        System.out.println("starting a session on " + new SessionOptions().getServerHost() + ":"
                + new SessionOptions().getServerPort());
        Instant from = Instant.now();
        boolean accepted;
        try {
            accepted = session.start();
        } catch (Exception e) {
            System.out.println("start() threw after " + Duration.between(from, Instant.now()) + ": " + e);
            throw e;
        }
        System.out.println("start() answered " + accepted + " after " + Duration.between(from, Instant.now()));
        boolean resolved = startResolved.await(LIMIT.toMillis(), TimeUnit.MILLISECONDS);
        System.out.println("the session status was " + (resolved ? (started ? "SessionStarted" : "SessionStartupFailure")
                : "still unresolved") + " after " + Duration.between(from, Instant.now()));
    }

    private @Nullable Service open(Session session, String name) throws Exception {
        Instant from = Instant.now();
        boolean opened = session.openService(name);
        System.out.println("openService(" + name + ") answered " + opened + " after "
                + Duration.between(from, Instant.now()));
        return opened ? session.getService(name) : null;
    }

    private void ask(Session session, Service service) throws Exception {
        Request request = service.createRequest("ReferenceDataRequest");
        request.getElement(Name.getName("securities")).appendValue("IBM US Equity");
        request.getElement(Name.getName("fields")).appendValue("PX_LAST");
        EventQueue queue = new EventQueue();
        CorrelationID id = new CorrelationID();
        requestId = id;
        Instant from = Instant.now();
        session.sendRequest(request, queue, id);
        long deadline = System.nanoTime() + LIMIT.toNanos();
        while (true) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                System.out.println("nothing more on the request queue within " + LIMIT);
                return;
            }
            Event event = queue.nextEvent(Math.max(1, remaining / 1_000_000));
            if (event == null || event.eventType() == Event.EventType.TIMEOUT) {
                System.out.println("the request queue timed out after " + Duration.between(from, Instant.now()));
                return;
            }
            record(event);
            if (event.eventType() == Event.EventType.RESPONSE) {
                System.out.println("the request was answered after " + Duration.between(from, Instant.now()));
                return;
            }
        }
    }

    private void stop(Session session) throws InterruptedException {
        Instant from = Instant.now();
        try {
            session.stop();
        } catch (Exception e) {
            System.out.println("stop() threw: " + e);
        }
        System.out.println("stop() answered after " + Duration.between(from, Instant.now()));
        Thread.sleep(AFTER_STOP.toMillis());
    }

    @SuppressWarnings("deprecation")
    private synchronized void record(Event event) {
        System.out.println("[" + Instant.now() + "] " + event.eventType());
        List<Recording.Message> messages = new ArrayList<>();
        boolean sessionStatus = event.eventType() == Event.EventType.SESSION_STATUS;
        for (Message message : event) {
            String type = message.messageType().toString();
            System.out.println("  messageType " + type + ", correlationID " + message.correlationID());
            System.out.println("  " + message.asElement());
            try {
                messages.add(Recordings.of(message, this::slotOf));
            } catch (RuntimeException e) {
                System.out.println("  this message could not be converted: " + e);
            }
            if (sessionStatus && (type.equals("SessionStarted") || type.equals("SessionStartupFailure"))) {
                started = type.equals("SessionStarted");
                startResolved.countDown();
            }
        }
        events.add(new Recording.Event(event.eventType().toString(), messages));
    }

    private @Nullable String slotOf(CorrelationID id) {
        return id.equals(requestId) ? REQUEST_SLOT : null;
    }

    /**
     * Where the recording of a logged-out terminal goes: where the committed one is only when the session was refused
     * by a terminal application that was running, since a session refused on a machine with no terminal at all
     * recorded something else under the same name.
     */
    static OutageRecording.Roots rootsOfALoggedOutRun(boolean started, boolean terminalRunning) {
        return started || !terminalRunning ? BY_HAND : COMMITTED;
    }

    /**
     * Whether the Bloomberg terminal application is running on this machine, logged in or not.
     */
    static boolean terminalApplicationRunning() {
        // The terminal application runs as wintrv.exe: seen on the Desktop API machine, Windows, blpapi 3.26.10.1,
        // November 2026; re-checked by RecordSessionEventsTest.theTerminalApplicationIsSeenRunning
        return ProcessHandle.allProcesses()
                .map(process -> process.info().command().orElse(""))
                .anyMatch(command -> command.toLowerCase(Locale.ROOT).endsWith(TERMINAL_APPLICATION));
    }

    /**
     * Writes the pair where the run may: a session that never started is the state this program was run to record,
     * and one that started recorded a terminal somebody was logged in to, whatever the name of the recording says, so
     * it goes under {@code build} and the console says why.
     */
    private synchronized void write(String name, String note) {
        boolean terminalRunning = terminalApplicationRunning();
        OutageRecording.Roots roots = rootsOfALoggedOutRun(started, terminalRunning);
        if (started) {
            System.out.println("the session started, so this run recorded a terminal that was logged in rather than "
                    + "one that was logged out: it is written under build and is not a committed recording");
        } else if (!terminalRunning) {
            System.out.println("no terminal application is running on this machine, so this run recorded a machine "
                    + "without a terminal rather than a terminal that was logged out: it is written under build and "
                    + "is not a committed recording");
        }
        Recording raw = new Recording(Recording.Kind.SESSION, null, null, null, null, Instant.now().toString(),
                VersionInfo.versionIdentifier(), false, Recording.Source.MANUAL, note, List.copyOf(events));
        String key = Recordings.keyHex(Recordings.hash(name));
        Recording sanitised = Recorder.write(roots.raw(), roots.recorded(), raw, name, key);
        Path rawFile = Recordings.file(roots.raw(), raw, name, key);
        Path recordedFile = Recordings.file(roots.recorded(), sanitised, name, key);
        System.out.println("raw recording: " + rawFile.toAbsolutePath());
        System.out.println("sanitised recording: " + recordedFile.toAbsolutePath());
    }
}
