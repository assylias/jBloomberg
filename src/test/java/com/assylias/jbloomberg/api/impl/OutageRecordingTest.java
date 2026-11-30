package com.assylias.jbloomberg.api.impl;

import com.bloomberglp.blpapi.CorrelationID;
import com.bloomberglp.blpapi.Event;
import com.bloomberglp.blpapi.EventQueue;
import com.bloomberglp.blpapi.Request;
import com.bloomberglp.blpapi.Service;
import com.bloomberglp.blpapi.Session;
import com.bloomberglp.blpapi.Subscription;
import com.bloomberglp.blpapi.SubscriptionList;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The mechanism of an outage run, without a terminal: which collector a message reaches, how much of a live
 * subscription is kept, what the probes say about the connection, what stops a run, and the three files it leaves
 * behind.
 * <p>
 * Bloomberg is a Mockito stand-in here and every message pushed through it is one Bloomberg really sent, taken from
 * the committed recordings: the session status of a start, the data and status messages of the recorded {@code ESA
 * Index} subscription, and the recorded answer to the very request a probe sends. What the tests decide is delivery
 * alone, which message arrives on which event and in which order, since that is what an outage changes.
 * <p>
 * Two names no recording carries yet are the exception, and are the reason the run these tests are about exists:
 * a terminal that stays logged in sends neither {@code SessionConnectionDown} nor {@code SessionTerminated}. A
 * scripted sequence that needs one takes a recorded session status message and puts that name on it, which is all
 * the mechanism reads of it; when the outage recording has been made, those names will be in the files.
 */
@Tag("unit")
public class OutageRecordingTest {

    /**
     * Short enough for a test: a probe every fiftieth of a second, given as long again to be answered, a tenth of a
     * second after the connection is seen to be back or the session ends, and two seconds for an outage the test is
     * about to script.
     */
    private static final OutageRecording.Limits LIMITS = new OutageRecording.Limits(Duration.ofMillis(50),
            Duration.ofMillis(50), Duration.ofMillis(100), Duration.ofMillis(100), Duration.ofSeconds(2),
            Duration.ofMillis(20));

    /**
     * The same, for the run in which nothing at all happens, and with probes far enough apart that none goes out
     * unasked while the test watches.
     */
    private static final OutageRecording.Limits NO_PATIENCE = new OutageRecording.Limits(Duration.ofSeconds(10),
            Duration.ofMillis(50), Duration.ofMillis(100), Duration.ofMillis(100), Duration.ofMillis(200),
            Duration.ofMillis(20));

    /**
     * The session the run is given here says its connection restarts by itself, which is what names the files.
     */
    private static final boolean AUTO_RESTART = true;

    private static final String CONNECTION_DOWN = "SessionConnectionDown";
    private static final String CONNECTION_UP = "SessionConnectionUp";
    private static final String SESSION_TERMINATED = "SessionTerminated";
    private static final String SESSION_STARTED = "SessionStarted";
    private static final String MARKET_DATA_EVENTS = "MarketDataEvents";
    private static final String SUBSCRIPTION_TERMINATED = "SubscriptionTerminated";

    /**
     * The canonical text of the request a probe sends, which is what its recording is looked up by.
     */
    private static final String PROBE_KEY =
            """
            ReferenceDataRequest
            service: //blp/refdata
            identity: session
            securities[0] = IBM US Equity
            fields[0] = PX_LAST
            """;

    @TempDir
    Path root;

    // ---- what is subscribed to ------------------------------------------------------------------------------------

    /**
     * The run subscribes with the string the library builds for the same fields and options, so that the file it
     * writes is the recording of that subscription and a test can replay it under the library's own name.
     */
    @Test
    public void theSubscriptionIsTheOneTheLibraryWouldMake() throws Exception {
        Run run = new Run(LIMITS);

        run.begin();

        assertEquals("ESA Index?fields=LAST_PRICE,ASK,ASK_SIZE,TRADE_UPDATE_STAMP_RT,BID_UPDATE_STAMP_RT,"
                + "ASK_UPDATE_STAMP_RT,EVENT_TIME,TIME&useGMT", run.subscriptionString());
        assertEquals(run.subscriptionString(), OutageRecording.subscriptionString());
        run.end(OutageRecording.Stopped.TIME_LIMIT);
    }

    // ---- routing --------------------------------------------------------------------------------------------------

    /**
     * A message goes to the collector of its correlation id and to no other: the subscription keeps what was
     * addressed to it, and everything else, a session status and a message for a correlation id this run knows
     * nothing about, is what the session was told.
     */
    @Test
    public void aMessageGoesToTheCollectorOfItsCorrelationId() throws Exception {
        Run run = new Run(NO_PATIENCE);
        run.begin();

        run.give(subscriptionData(run.subscriptionId(), 0));
        run.give(subscriptionData(new CorrelationID(), 1));
        run.give(sessionStatus(SESSION_STARTED));
        run.end(OutageRecording.Stopped.TIME_LIMIT);

        assertEquals(List.of(MARKET_DATA_EVENTS), messageTypes(run.read(OutageRecording.SUBSCRIPTION_NAME)));
        assertEquals(List.of(MARKET_DATA_EVENTS, SESSION_STARTED), messageTypes(run.read(OutageRecording.SESSION_NAME)));
    }

    // ---- the window of data messages that is kept -----------------------------------------------------------------

    /**
     * Of the data messages before the outage was seen only the last three are kept, and every one from then on is;
     * the status messages are all kept whatever else happens, and the note says how many were counted and left out.
     */
    @Test
    public void onlyTheLastDataMessagesBeforeTheOutageAreKept() throws Exception {
        Run run = new Run(NO_PATIENCE);
        run.begin();
        CorrelationID id = run.subscriptionId();

        for (int i = 0; i < 5; i++) run.give(subscriptionData(id, i));
        run.give(subscriptionStatus(id, "SubscriptionStarted"));
        run.give(sessionStatus(CONNECTION_DOWN));
        for (int i = 0; i < 2; i++) run.give(subscriptionData(id, i));
        run.end(OutageRecording.Stopped.TIME_LIMIT);

        Recording subscription = run.read(OutageRecording.SUBSCRIPTION_NAME);
        assertEquals(List.of(MARKET_DATA_EVENTS, MARKET_DATA_EVENTS, MARKET_DATA_EVENTS, "SubscriptionStarted",
                MARKET_DATA_EVENTS, MARKET_DATA_EVENTS), messageTypes(subscription));
        String note = subscription.note();
        assertNotNull(note);
        assertTrue(note.contains("5 messages arrived before the outage was seen and the file has 3 of them"), note);
        assertTrue(note.contains("1 message arrived between the outage and the connection coming back and the file "
                + "has all of them"), note);
        assertTrue(note.contains("1 message arrived after that and the file has 1 of them"), note);
    }

    /**
     * Of the data messages after the connection came back only the first ten are kept: ninety seconds of a liquid
     * future is a couple of hundred of them, all saying the same thing, and the file is for what the stream did on
     * either side of the outage.
     */
    @Test
    public void onlyTheFirstDataMessagesAfterTheReturnAreKept() throws Exception {
        Run run = new Run(NO_PATIENCE);
        run.begin();
        CorrelationID id = run.subscriptionId();

        run.give(sessionStatus(CONNECTION_DOWN));
        run.give(sessionStatus(CONNECTION_UP));
        for (int i = 0; i < 14; i++) run.give(subscriptionData(id, i));
        run.end(OutageRecording.Stopped.RECONNECTED);

        Recording subscription = run.read(OutageRecording.SUBSCRIPTION_NAME);
        assertEquals(10, messageTypes(subscription).size());
        String note = subscription.note();
        assertNotNull(note);
        assertTrue(note.contains("14 messages arrived after that and the file has 10 of them"), note);
    }

    /**
     * The rule on its own, over an event list and the two moments, which is how a recording already written is
     * capped from its raw file without asking Bloomberg anything again.
     */
    @Test
    public void theCapKeepsEveryStatusMessageAndTheThreeStretchesOfData() {
        List<Recording.Event> events = new ArrayList<>();
        for (int i = 0; i < 5; i++) events.add(dataEvent(i));
        events.add(statusEvent("SubscriptionStarted"));
        for (int i = 0; i < 2; i++) events.add(dataEvent(i));
        events.add(statusEvent(SUBSCRIPTION_TERMINATED));
        for (int i = 0; i < 14; i++) events.add(dataEvent(i));

        List<Recording.Event> kept = OutageRecording.capped(events, 5, 8);

        assertEquals(List.of("SUBSCRIPTION_DATA", "SUBSCRIPTION_DATA", "SUBSCRIPTION_DATA", "SUBSCRIPTION_STATUS",
                        "SUBSCRIPTION_DATA", "SUBSCRIPTION_DATA", "SUBSCRIPTION_STATUS", "SUBSCRIPTION_DATA",
                        "SUBSCRIPTION_DATA", "SUBSCRIPTION_DATA", "SUBSCRIPTION_DATA", "SUBSCRIPTION_DATA",
                        "SUBSCRIPTION_DATA", "SUBSCRIPTION_DATA", "SUBSCRIPTION_DATA", "SUBSCRIPTION_DATA",
                        "SUBSCRIPTION_DATA"),
                kept.stream().map(Recording.Event::type).toList());
        assertEquals(events.get(2), kept.get(0), "the last three before the outage, not the first three");
    }

    /**
     * A run in which the outage never came keeps the last three data messages and nothing else, since everything it
     * saw came before an outage that never happened.
     */
    @Test
    public void theCapOfARunWithoutAnOutageKeepsTheLastThree() {
        List<Recording.Event> events = new ArrayList<>();
        for (int i = 0; i < 5; i++) events.add(dataEvent(i));

        List<Recording.Event> kept = OutageRecording.capped(events, -1, -1);

        assertEquals(List.of(events.get(2), events.get(3), events.get(4)), kept);
    }

    /**
     * The data messages kept from before the outage are the last three, not the first three.
     */
    @Test
    public void theDataMessagesKeptFromBeforeTheOutageAreTheLastOnes() throws Exception {
        Run run = new Run(NO_PATIENCE);
        run.begin();
        CorrelationID id = run.subscriptionId();

        for (int i = 0; i < 5; i++) run.give(subscriptionData(id, i));
        run.end(OutageRecording.Stopped.TIME_LIMIT);

        List<Recording.Event> kept = run.readRaw(OutageRecording.SUBSCRIPTION_NAME).events();
        assertEquals(3, kept.size());
        for (int i = 0; i < 3; i++) {
            assertEquals(recordedDataMessage(i + 2).element(), kept.get(i).messages().get(0).element(),
                    "data message " + (i + 2) + " of the recording");
        }
    }

    // ---- what the probes say --------------------------------------------------------------------------------------

    /**
     * A probe that is not answered is the outage showing itself, and the first one answered afterwards is the
     * connection back. Nothing else has to arrive for either: the first live run showed that logging out of the
     * terminal drops nothing of itself, so the state is only visible in what is asked for.
     */
    @Test
    public void aProbeThatIsNotAnsweredIsTheOutageAndOneAnsweredIsTheConnectionBack() throws Exception {
        Run run = new Run(LIMITS);
        run.begin();
        assertTrue(run.lines.contains("PROBE 1 answered"), run.lines.toString());

        run.awaitLine(OutageRecording.LOGGED_OUT_SEEN);
        run.answers.add(response());

        assertEquals(OutageRecording.Stopped.RECONNECTED, run.recording.awaitStop());
        run.end(OutageRecording.Stopped.RECONNECTED);
        assertTrue(run.lines.contains("PROBE 2 timed out"), run.lines.toString());
        assertTrue(run.lines.contains(OutageRecording.RECONNECTED), run.lines.toString());
        String note = run.read(OutageRecording.SESSION_NAME).note();
        assertNotNull(note);
        assertTrue(note.contains("The outage showed itself because probe 2 timed out"), note);
        assertTrue(note.contains("the connection was seen to be back because probe "), note);
        assertTrue(note.contains(" was answered"), note);
    }

    /**
     * A probe Bloomberg refuses with a request status is the outage too, and the progress line names the message it
     * was refused with.
     */
    @Test
    public void aProbeRefusedWithARequestStatusIsTheOutage() throws Exception {
        Run run = new Run(LIMITS);

        run.begin(requestStatus());
        run.awaitLine(OutageRecording.LOGGED_OUT_SEEN);
        run.end(OutageRecording.Stopped.TIME_LIMIT);

        assertTrue(run.lines.contains("PROBE 2 refused ReferenceDataResponse"), run.lines.toString());
    }

    /**
     * Every probe is kept whole, in the order the probes went out, under the slot a request answers to; the note
     * says which second of the run each was sent at and how it ended, which is how the events of one exchange are
     * told from the next.
     */
    @Test
    public void everyProbeIsRecordedInFull() throws Exception {
        Run run = new Run(NO_PATIENCE);
        run.begin();

        run.end(OutageRecording.Stopped.TIME_LIMIT);

        Recording request = run.read(OutageRecording.REQUEST_NAME);
        assertEquals(List.of("RESPONSE"), request.events().stream().map(Recording.Event::type).toList());
        assertEquals("request", request.events().get(0).messages().get(0).correlationSlot());
        String note = request.note();
        assertNotNull(note);
        assertTrue(note.contains("1 probe was sent"), note);
        assertTrue(note.contains("probe 1 at 0s answered, 1 event"), note);
    }

    // ---- what stops a run -----------------------------------------------------------------------------------------

    /**
     * A connection that comes back up after the outage was seen stops the run, and the two lines that tell the person
     * at the terminal what to do are said as the two messages arrive.
     */
    @Test
    public void aConnectionComingBackUpStopsTheRun() throws Exception {
        Run run = new Run(NO_PATIENCE);
        run.begin();

        run.give(sessionStatus(CONNECTION_DOWN));
        run.give(sessionStatus(CONNECTION_UP));

        assertEquals(OutageRecording.Stopped.RECONNECTED, run.recording.awaitStop());
        run.end(OutageRecording.Stopped.RECONNECTED);
        assertTrue(run.lines.contains(OutageRecording.LOGGED_OUT_SEEN), run.lines.toString());
        assertTrue(run.lines.contains(OutageRecording.RECONNECTED), run.lines.toString());
        String note = run.read(OutageRecording.SESSION_NAME).note();
        assertNotNull(note);
        assertTrue(note.startsWith("The Bloomberg terminal was logged out by hand while this session was running, "
                + "and was then logged back in."), note);
        assertTrue(note.contains("autoRestartOnDisconnection on"), note);
    }

    /**
     * A subscription that loses its stream is the outage, and its data resuming is the connection back, so a run in
     * which the session status says nothing at all still records both moments.
     */
    @Test
    public void aSubscriptionLosingItsStreamIsTheOutageAndItsDataResumingIsTheConnectionBack() throws Exception {
        Run run = new Run(NO_PATIENCE);
        run.begin();
        CorrelationID id = run.subscriptionId();

        run.give(subscriptionData(id, 0));
        run.give(subscriptionStatus(id, SUBSCRIPTION_TERMINATED));
        run.give(subscriptionData(id, 1));

        assertEquals(OutageRecording.Stopped.RECONNECTED, run.recording.awaitStop());
        run.end(OutageRecording.Stopped.RECONNECTED);
        assertTrue(run.lines.contains("SUBSCRIPTION " + SUBSCRIPTION_TERMINATED), run.lines.toString());
        assertTrue(run.lines.contains(OutageRecording.DATA_RESUMED), run.lines.toString());
        String note = run.read(OutageRecording.SESSION_NAME).note();
        assertNotNull(note);
        assertTrue(note.contains("the subscription sent a " + SUBSCRIPTION_TERMINATED), note);
        assertTrue(note.contains("the subscription's data resumed"), note);
    }

    /**
     * A connection that comes up without an outage having been seen is the one a session gets when it starts, and
     * stops nothing.
     */
    @Test
    public void aConnectionComingUpOnItsOwnStopsNothing() throws Exception {
        Run run = new Run(NO_PATIENCE);
        run.begin();

        run.give(sessionStatus(CONNECTION_UP));

        assertEquals(OutageRecording.Stopped.TIME_LIMIT, run.recording.awaitStop());
        run.end(OutageRecording.Stopped.TIME_LIMIT);
        assertFalse(run.lines.contains(OutageRecording.RECONNECTED), run.lines.toString());
    }

    /**
     * A session Bloomberg ends stops the run too, since nothing follows it.
     */
    @Test
    public void aSessionThatEndsStopsTheRun() throws Exception {
        Run run = new Run(NO_PATIENCE);
        run.begin();

        run.give(sessionStatus(SESSION_TERMINATED));

        assertEquals(OutageRecording.Stopped.TERMINATED, run.recording.awaitStop());
        run.end(OutageRecording.Stopped.TERMINATED);
        assertTrue(run.lines.contains(OutageRecording.TERMINATED), run.lines.toString());
    }

    /**
     * A run nobody attends ends by itself and says so in the note, so that a file written by a run in which nothing
     * happened is not mistaken for a recording of an outage.
     */
    @Test
    public void aRunNobodyAttendsEndsByItself() throws Exception {
        Run run = new Run(NO_PATIENCE);
        run.begin();

        assertEquals(OutageRecording.Stopped.TIME_LIMIT, run.recording.awaitStop());
        run.end(OutageRecording.Stopped.TIME_LIMIT);

        String note = run.read(OutageRecording.SESSION_NAME).note();
        assertNotNull(note);
        assertTrue(note.contains("the outage never came"), note);
    }

    // ---- what is written ------------------------------------------------------------------------------------------

    /**
     * Three recordings under the two roots, each saying by hand what it is: the session sequence, the subscription
     * under the library's own subscription string, and the probes under their operation and service. The names carry
     * the blpapi option the run was made with, so that the two runs an outage needs never overwrite one another.
     */
    @Test
    public void theThreeRecordingsAreWritten() throws Exception {
        Run run = new Run(NO_PATIENCE);
        run.begin();

        List<Path> written = run.end(OutageRecording.Stopped.TIME_LIMIT);

        assertEquals(6, written.size(), written.toString());
        for (Path file : written) {
            assertTrue(Files.isRegularFile(file), file + " was not written");
            assertTrue(file.getFileName().toString().contains("-with-auto-restart-"), file.toString());
        }

        Recording session = run.read(OutageRecording.SESSION_NAME);
        assertEquals(Recording.Kind.SESSION, session.kind());
        assertEquals(Recording.Source.MANUAL, session.source());

        Recording subscription = run.read(OutageRecording.SUBSCRIPTION_NAME);
        assertEquals(Recording.Kind.SUBSCRIPTION, subscription.kind());
        assertEquals(Recording.Source.MANUAL, subscription.source());
        assertEquals(OutageRecording.subscriptionString(), subscription.subscription());

        Recording request = run.read(OutageRecording.REQUEST_NAME);
        assertEquals(Recording.Kind.REQUEST, request.kind());
        assertEquals(Recording.Source.MANUAL, request.source());
        assertEquals("ReferenceDataRequest", request.operation());
        assertEquals("//blp/refdata", request.service());
        for (Recording recording : List.of(session, subscription, request)) {
            assertTrue(recording.sanitised(), "the committed copy of " + recording.kind());
            String note = recording.note();
            assertNotNull(note, "the note of " + recording.kind());
            assertTrue(note.startsWith("The Bloomberg terminal was to be logged out by hand"), note);
        }
    }

    /**
     * A run in which the outage never came recorded nothing anybody asked for, so its files go where they cannot
     * replace a committed recording and it says so in place of {@code DONE}. This is what an unattended run leaves
     * behind: {@code RecordSessionEvents} gives it {@code build/recorded-by-hand} for the purpose.
     */
    @Test
    public void aRunThatSawNoOutageWritesWhereItCannotReplaceACommittedRecording() throws Exception {
        Run run = new Run(NO_PATIENCE);
        run.begin();

        List<Path> written = run.end(OutageRecording.Stopped.TIME_LIMIT);

        assertEquals(6, written.size(), written.toString());
        for (Path file : written) {
            assertTrue(file.startsWith(rawWithoutAnOutage().toAbsolutePath())
                            || file.startsWith(recordedWithoutAnOutage().toAbsolutePath()),
                    file + " is not under the roots of a run that saw no outage");
        }
        assertTrue(run.lines.contains(OutageRecording.DONE_WITHOUT_AN_OUTAGE), run.lines.toString());
        assertFalse(run.lines.contains(OutageRecording.DONE), run.lines.toString());
    }

    /**
     * A run that saw the outage is the one those recordings are made by, so it writes the session and the
     * subscription where they are committed and says {@code DONE}. The probes, which no test replays, go where nothing
     * is committed.
     */
    @Test
    public void aRunThatSawTheOutageWritesTheCommittedRecordings() throws Exception {
        Run run = new Run(NO_PATIENCE);
        run.begin();

        run.give(sessionStatus(CONNECTION_DOWN));
        List<Path> written = run.end(OutageRecording.Stopped.TIME_LIMIT);

        assertEquals(6, written.size(), written.toString());
        for (Path file : written.subList(0, 4)) {
            assertTrue(file.startsWith(raw().toAbsolutePath()) || file.startsWith(recorded().toAbsolutePath()),
                    file + " is not under the roots the committed recordings are made in");
        }
        for (Path file : written.subList(4, 6)) {
            assertTrue(file.startsWith(rawWithoutAnOutage().toAbsolutePath())
                            || file.startsWith(recordedWithoutAnOutage().toAbsolutePath()),
                    file + " is under the roots the committed recordings are made in");
        }
        assertTrue(run.lines.contains(OutageRecording.DONE), run.lines.toString());
    }

    /**
     * The files hold what Bloomberg sent while the run watched, not what the run provokes when it ends: the answers to
     * its own unsubscribe and to stopping its own session would be taken for what Bloomberg sends on an outage.
     */
    @Test
    public void whatEndingTheRunProvokes_isNotRecorded() throws Exception {
        Run run = new Run(NO_PATIENCE);
        doAnswer(invocation -> {
            run.give(subscriptionStatus(run.subscriptionId(), SUBSCRIPTION_TERMINATED));
            return null;
        }).when(run.session).unsubscribe(any(SubscriptionList.class));
        doAnswer(invocation -> {
            run.give(sessionStatus(SESSION_TERMINATED));
            return null;
        }).when(run.session).stop();
        run.begin();
        run.give(sessionStatus(CONNECTION_DOWN));

        run.end(OutageRecording.Stopped.TIME_LIMIT);

        List<String> session = messageTypes(run.read(OutageRecording.SESSION_NAME));
        assertTrue(session.contains(CONNECTION_DOWN), session.toString());
        assertFalse(session.contains(SESSION_TERMINATED), session.toString());
        List<String> subscription = messageTypes(run.read(OutageRecording.SUBSCRIPTION_NAME));
        assertFalse(subscription.contains(SUBSCRIPTION_TERMINATED), subscription.toString());
    }

    /**
     * A run with the option off writes files of its own, so that the recording of a session that reconnects by itself
     * and the recording of one that does not can sit side by side.
     */
    @Test
    public void aRunWithoutAutoRestartWritesItsOwnFiles() {
        assertEquals("manual-terminal-logged-out-and-back-without-auto-restart",
                OutageRecording.nameOf(OutageRecording.SESSION_NAME, false));
        assertEquals("manual-terminal-logged-out-and-back-with-auto-restart",
                OutageRecording.nameOf(OutageRecording.SESSION_NAME, true));
    }

    // ---- the run --------------------------------------------------------------------------------------------------

    /**
     * One outage run against a Bloomberg that answers nothing of itself: what it is given, it is given here. Each
     * probe gets an event queue of its own, and what the queues hand out is what the test has put in
     * {@link #answers}; a probe that finds nothing there times out, which is what an outage looks like.
     */
    private final class Run {

        private final Session session = mock(Session.class);
        private final Service service = mock(Service.class);
        private final Request request = mock(Request.class, RETURNS_DEEP_STUBS);
        private final Queue<Event> answers = new ConcurrentLinkedQueue<>();
        private final List<String> lines = new CopyOnWriteArrayList<>();
        private final OutageRecording recording;
        private volatile @Nullable SubscriptionList subscribed;
        private List<Path> written = List.of();

        Run(OutageRecording.Limits limits) throws Exception {
            when(session.start()).thenReturn(true);
            when(session.openService(anyString())).thenReturn(true);
            when(session.getService(anyString())).thenReturn(service);
            when(service.createRequest(anyString())).thenReturn(request);
            when(session.sendRequest(any(Request.class), any(EventQueue.class), any(CorrelationID.class)))
                    .thenAnswer(invocation -> invocation.getArgument(2));
            doAnswer(invocation -> {
                subscribed = invocation.getArgument(0);
                return null;
            }).when(session).subscribe(any(SubscriptionList.class));
            recording = new OutageRecording(new OutageRecording.Roots(raw(), recorded()),
                    new OutageRecording.Roots(rawWithoutAnOutage(), recordedWithoutAnOutage()), lines::add, limits,
                    AUTO_RESTART);
        }

        /**
         * A queue of its own for one probe, which hands out what the test has scripted and nothing else.
         */
        private EventQueue queue() {
            EventQueue queue = mock(EventQueue.class);
            try {
                // doAnswer rather than when(...): when() would call nextEvent for real and eat a scripted event.
                doAnswer(invocation -> answers.poll()).when(queue).nextEvent(anyLong());
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
            return queue;
        }

        /**
         * Starts the run with Bloomberg answering, as a real one starts: the first probe finds a response waiting,
         * and what a test scripts after it is what the probes that follow find, in order. A probe that finds nothing
         * times out, which is what an outage looks like.
         */
        void begin(Event... then) throws IOException, InterruptedException {
            answers.add(response());
            answers.addAll(List.of(then));
            recording.begin(session, this::queue);
        }

        List<Path> end(OutageRecording.Stopped why) {
            written = recording.end(why);
            return written;
        }

        /**
         * Delivers an event as Bloomberg's dispatcher would.
         */
        void give(Event event) {
            recording.handler().processEvent(event, session);
        }

        void awaitLine(String line) throws InterruptedException {
            for (int i = 0; i < 500; i++) {
                if (lines.contains(line)) return;
                Thread.sleep(10);
            }
            throw new AssertionError("The run never said " + line + "; it said " + lines);
        }

        CorrelationID subscriptionId() {
            return one().correlationID();
        }

        String subscriptionString() {
            return one().subscriptionString();
        }

        private Subscription one() {
            SubscriptionList list = subscribed;
            if (list == null || list.size() != 1)
                throw new AssertionError("The run subscribed to "
                        + (list == null ? "no list" : list.size() + " subscriptions"));
            return list.get(0);
        }

        /**
         * The sanitised copy of one of the three recordings, from whichever root the run wrote into.
         */
        Recording read(String base) {
            return read(rootOf(0), base);
        }

        /**
         * The raw copy, which is what the run was given before the values were replaced.
         */
        Recording readRaw(String base) {
            return read(rootOf(1), base);
        }

        /**
         * The root the run wrote into: {@link OutageRecording#end} answers the two files of each recording, the
         * sanitised one first, and each of them sits in a folder of its root.
         */
        private Path rootOf(int copy) {
            if (written.isEmpty()) throw new AssertionError("The run has written nothing yet");
            return written.get(copy).getParent().getParent();
        }

        private Recording read(Path root, String base) {
            String name = OutageRecording.nameOf(base, AUTO_RESTART);
            Path file = Recordings.find(folderOf(root, base), Recordings.keyHex(Recordings.hash(name)));
            if (file == null) throw new AssertionError("No recording named " + name + " under " + root);
            return Recordings.read(file);
        }
    }

    /**
     * Where a run that saw the outage writes, which stands for the committed folders here.
     */
    private Path raw() {
        return root.resolve("raw");
    }

    private Path recorded() {
        return root.resolve("recorded");
    }

    /**
     * Where a run that saw no outage writes, which stands for the folders under {@code build}.
     */
    private Path rawWithoutAnOutage() {
        return root.resolve("raw-without-an-outage");
    }

    private Path recordedWithoutAnOutage() {
        return root.resolve("recorded-without-an-outage");
    }

    private static Path folderOf(Path root, String base) {
        return base.equals(OutageRecording.REQUEST_NAME)
                ? root.resolve("ReferenceDataRequest")
                : root.resolve(base.equals(OutageRecording.SESSION_NAME) ? "session" : "subscription");
    }

    // ---- the messages the tests deliver ---------------------------------------------------------------------------

    /**
     * A session status event carrying the recorded message of that name, or, for the two names no recording carries
     * yet, a recorded session status message under that name.
     */
    private static Event sessionStatus(String messageType) {
        return Recordings.event(new Recording.Event(Event.EventType.SESSION_STATUS.toString(),
                List.of(sessionMessage(messageType))), slot -> new CorrelationID());
    }

    private static Recording.Message sessionMessage(String messageType) {
        Recording.Message recorded = null;
        for (Recording recording : recordings(Recording.Kind.SESSION)) {
            for (Recording.Event event : recording.events()) {
                for (Recording.Message message : event.messages()) {
                    if (message.messageType().equals(messageType)) return message;
                    if (message.messageType().equals(CONNECTION_UP)) recorded = message;
                }
            }
        }
        if (recorded == null) throw new AssertionError("No session recording carries a " + CONNECTION_UP);
        return named(recorded, messageType);
    }

    /**
     * The same message under another name, which is all the mechanism reads of a session status.
     */
    private static Recording.Message named(Recording.Message message, String messageType) {
        Recording.Element element = message.element();
        return new Recording.Message(messageType, message.topic(), message.correlationSlot(),
                new Recording.Element(messageType, element.datatype(), element.array(), element.isNull(),
                        element.value(), element.children(), element.values()));
    }

    /**
     * The n-th recorded data message of the {@code ESA Index} subscription, counting from zero and starting again
     * when they run out, addressed to that correlation id.
     */
    private static Event subscriptionData(CorrelationID id, int message) {
        return Recordings.event(new Recording.Event(Event.EventType.SUBSCRIPTION_DATA.toString(),
                List.of(recordedDataMessage(message))), slot -> id);
    }

    /**
     * The n-th recorded data message as the recording holds it, for a test of the cap on its own, which reads an
     * event list rather than a session.
     */
    private static Recording.Event dataEvent(int message) {
        return new Recording.Event(Event.EventType.SUBSCRIPTION_DATA.toString(),
                List.of(recordedDataMessage(message)));
    }

    private static Recording.Event statusEvent(String messageType) {
        for (Recording.Message message : subscriptionMessages(Event.EventType.SUBSCRIPTION_STATUS)) {
            if (message.messageType().equals(messageType)) {
                return new Recording.Event(Event.EventType.SUBSCRIPTION_STATUS.toString(), List.of(message));
            }
        }
        throw new AssertionError("The recorded subscription carries no " + messageType);
    }

    private static Recording.Message recordedDataMessage(int message) {
        List<Recording.Message> data = subscriptionMessages(Event.EventType.SUBSCRIPTION_DATA);
        return data.get(message % data.size());
    }

    private static Event subscriptionStatus(CorrelationID id, String messageType) {
        for (Recording.Message message : subscriptionMessages(Event.EventType.SUBSCRIPTION_STATUS)) {
            if (!message.messageType().equals(messageType)) continue;
            return Recordings.event(new Recording.Event(Event.EventType.SUBSCRIPTION_STATUS.toString(),
                    List.of(message)), slot -> id);
        }
        throw new AssertionError("The recorded subscription carries no " + messageType);
    }

    /**
     * The messages of that kind of event in the recording of the very subscription the run makes.
     */
    private static List<Recording.Message> subscriptionMessages(Event.EventType type) {
        Path folder = Recordings.folder(Recordings.RECORDED, Recording.Kind.SUBSCRIPTION);
        Path file = Recordings.find(folder, Recordings.keyHex(Recordings.hash(OutageRecording.subscriptionString())));
        if (file == null) throw new AssertionError("No recording of " + OutageRecording.subscriptionString());
        List<Recording.Message> messages = new ArrayList<>();
        for (Recording.Event event : Recordings.read(file).events()) {
            if (event.type().equals(type.toString())) messages.addAll(event.messages());
        }
        if (messages.isEmpty()) throw new AssertionError("The recorded subscription carries no " + type);
        return messages;
    }

    /**
     * What Bloomberg answered the very request a probe sends, as the response that ends it.
     */
    private static Event response() {
        return probeAnswer(Event.EventType.RESPONSE);
    }

    /**
     * The same message on a request status, which is how a request Bloomberg refuses arrives: what a run reads of
     * such an event is its type and the name of the message on it.
     */
    private static Event requestStatus() {
        return probeAnswer(Event.EventType.REQUEST_STATUS);
    }

    private static Event probeAnswer(Event.EventType type) {
        Path folder = Recordings.RECORDED.resolve("ReferenceDataRequest");
        Path file = Recordings.find(folder, Recordings.keyHex(Recordings.hash(PROBE_KEY)));
        if (file == null) throw new AssertionError("No recorded answer to " + PROBE_KEY + " under " + folder);
        Recording.Message message = Recordings.read(file).events().get(0).messages().get(0);
        return Recordings.event(new Recording.Event(type.toString(), List.of(message)),
                slot -> new CorrelationID());
    }

    private static List<Recording> recordings(Recording.Kind kind) {
        Path folder = Recordings.folder(Recordings.RECORDED, kind);
        try (Stream<Path> files = Files.list(folder)) {
            return files.sorted().map(Recordings::read).toList();
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot list the recordings in " + folder, e);
        }
    }

    private static List<String> messageTypes(Recording recording) {
        List<String> types = new ArrayList<>();
        for (Recording.Event event : recording.events()) {
            for (Recording.Message message : event.messages()) types.add(message.messageType());
        }
        return types;
    }
}
