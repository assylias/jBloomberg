package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.Field;
import com.assylias.jbloomberg.api.Fields;
import com.bloomberglp.blpapi.CorrelationID;
import com.bloomberglp.blpapi.Event;
import com.bloomberglp.blpapi.EventHandler;
import com.bloomberglp.blpapi.EventQueue;
import com.bloomberglp.blpapi.Message;
import com.bloomberglp.blpapi.Request;
import com.bloomberglp.blpapi.Service;
import com.bloomberglp.blpapi.Session;
import com.bloomberglp.blpapi.Subscription;
import com.bloomberglp.blpapi.SubscriptionList;
import com.bloomberglp.blpapi.VersionInfo;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * One run through a Bloomberg outage: a session with a subscription open and a small request going out every so
 * often while the person at the terminal logs out and logs back in, and the three recordings that run leaves behind.
 * <p>
 * This is the mechanism of {@link RecordSessionEvents#terminalLoggedOutAndBack()}, kept apart from it so that the
 * routing, the window of data messages that is kept, the probes and the rules that stop a run can be exercised
 * without a terminal. Everything Bloomberg sends is sorted where it arrives: the messages of the subscription go to
 * the collector of their correlation id, and every other message, whatever the event carrying it, goes to the
 * session collector, since a session recording is what a session was told rather than what one consumer was.
 * <p>
 * The state has to be asked for. The first live run showed that logging out of the terminal does not drop the socket
 * between blpapi and bbcomm, so nothing arrives of itself: the session sits there and only what is asked for comes
 * back changed. That is what the probes are for. Every {@link Limits#probeEvery()} the run sends a
 * {@code ReferenceDataRequest} for one security and one field on an event queue of its own and drains it within
 * {@link Limits#probeLimit()}; a probe that is refused or that times out is the outage showing itself, and the first
 * probe answered afterwards is the connection back.
 * <p>
 * A request cannot be held in flight by pulling its queue slowly. The first run tried that, with a six-hour tick
 * request pulled one event a second, and the test JVM died with
 * {@code REQUEST QUEUE FAILED - java.lang.OutOfMemoryError: Java heap space}: blpapi delivers a response into the
 * Java queue as fast as Bloomberg sends it, whatever the rate the queue is read at, so the whole answer is in memory
 * long before the reader has taken any of it. Many small requests, one after another, are the way to have something
 * on the wire when the connection goes.
 * <p>
 * What is kept is bounded on purpose. Every session, service and administrative event is kept whole, and so is every
 * subscription status message: those are what an outage is read from. A subscription that is live sends far more
 * data messages than a file should hold, so only the last {@link #DATA_BEFORE_THE_OUTAGE} received before the outage
 * was seen are kept, and then every one until the run stops; the rest are counted and the count goes in the note.
 * Each probe is kept whole, since a probe is a handful of numbers, and the note says which second of the run each
 * was sent at and how it ended, so the events of one exchange can be told from the next.
 * <p>
 * A run stops on its own: {@link Limits#afterReconnect()} after the connection was seen to be back, waited out whole
 * rather than cut short, since blpapi re-establishes the subscription some seconds after the connection returns and
 * the {@code SubscriptionStarted} and {@code SubscriptionStreamsActivated} it sends then are the point of the file;
 * {@link Limits#afterTermination()} after the session ended, since nothing follows that; and
 * {@link Limits#afterReady()} after the run was ready for the outage whatever happened, so that a run nobody attends
 * ends by itself.
 * <p>
 * Where the files go depends on what the run saw. A run that saw the outage writes the session and subscription
 * recordings where the committed recordings are made, since that is how those recordings are made; a run in which
 * nothing showed an outage, and one whose session never started, has recorded nothing anybody asked for, so it writes
 * them under the other {@link Roots} it was given and says {@link #DONE_WITHOUT_AN_OUTAGE} rather than {@link #DONE}.
 * The probes are written under those other roots whatever the run saw: no test replays them, and what they showed is
 * in the notes.
 * <p>
 * There are two recordings to make, since blpapi answers an outage in two ways. With
 * {@code SessionOptions.setAutoRestartOnDisconnection} off, its own default, the first run saw a
 * {@code SessionConnectionDown} some minutes after the log-out, then a {@code SessionTerminated} with no reason
 * before the terminal was back, and the subscription was sent no {@code SubscriptionTerminated}: a
 * {@code SubscriptionTerminated} of category CANCELLED in an outage recording answers the run's own unsubscribe,
 * which a recording written before the run stopped anything cannot hold. With it on, blpapi reconnects
 * and re-subscribes by itself. The library's {@link com.assylias.jbloomberg.api.Connection} has an
 * {@code autoRestart} component that maps to the same blpapi option and is on by default, since with it off a
 * terminal that logs out ends the session for good. Which run a file came from is in its name,
 * {@code -with-auto-restart} or {@code -without-auto-restart}, and in its note.
 */
final class OutageRecording {

    /**
     * The base names the three recordings are written under. The session file is what a test replays for a
     * connection that goes down and comes back, the subscription file is what Bloomberg sent to an open subscription
     * while that happened, and the request file is what the probes were answered with meanwhile, which no test
     * replays.
     */
    static final String SESSION_NAME = "manual-terminal-logged-out-and-back";
    static final String SUBSCRIPTION_NAME = "manual-esa-index-through-an-outage";
    static final String REQUEST_NAME = "manual-requests-through-an-outage";

    /**
     * The security the subscription is on: an index future trades almost around the clock, so a run at any hour has
     * data messages either side of the outage. One subscription stands for both a board and a subscription, since
     * the library opens one blpapi subscription for either.
     */
    private static final String SECURITY = "ESA Index";

    /**
     * The fields a consumer asks for. The library adds its time stamp fields and the {@code useGMT} option to these,
     * so the subscription string this run sends is the one the library sends for the same call, and the file can be
     * read as the recording of that subscription.
     */
    private static final List<String> FIELDS = List.of("LAST_PRICE", "ASK", "ASK_SIZE");
    private static final List<String> OPTIONS = List.of("useGMT");

    /**
     * How much of a live subscription is kept: this many data messages from before the outage was seen, every one
     * between the outage and the connection coming back, and this many from after that. Ninety seconds of a liquid
     * future is a couple of hundred messages and three megabytes of file, all of it saying the same thing; ten is
     * enough to show that the stream came back and what it carried when it did.
     */
    private static final int DATA_BEFORE_THE_OUTAGE = 3;
    private static final int DATA_AFTER_THE_RETURN = 10;

    /**
     * What a probe asks for: one share and its last price, which is the smallest thing the reference data service
     * answers and is built exactly as the library builds it, so the exchange can be replayed as any other.
     */
    private static final String PROBE_SECURITY = "IBM US Equity";
    private static final Field<Double> PROBE_FIELD = Fields.PX_LAST;

    private static final String MARKET_DATA_SERVICE = ServiceUri.MARKET_DATA.uri();
    private static final String REFERENCE_DATA_SERVICE = ServiceUri.REFERENCE_DATA.uri();
    private static final String OPERATION = RequestName.REFERENCE_DATA.toString();

    /**
     * The slot each recording addresses its messages to: symbolic names, since the correlation ids of this run mean
     * nothing to the run that replays the file. Every probe answers to the same slot, since a run that replays one
     * exchange resolves it to the one request it made.
     */
    private static final String SESSION_SLOT = "session";
    private static final String REQUEST_SLOT = "request";
    private static final String SUBSCRIPTION_SLOT = "subscription:" + SECURITY;

    private static final String SESSION_STATUS_CONNECTION_DOWN = "SessionConnectionDown";
    private static final String SESSION_STATUS_CONNECTION_UP = "SessionConnectionUp";
    private static final String SESSION_STATUS_TERMINATED = "SessionTerminated";

    /**
     * The subscription status messages that say the stream is gone, which the library treats as failures.
     */
    private static final List<String> SUBSCRIPTION_FAILURES =
            List.of("SubscriptionTerminated", "SubscriptionFailure");

    static final String STARTED = "STARTED";
    static final String SUBSCRIBED = "SUBSCRIBED";
    static final String REQUEST_SENT = "REQUEST SENT";
    static final String READY = "READY - log out of the terminal now";
    static final String LOGGED_OUT_SEEN = "LOGGED OUT SEEN - log back in now";
    static final String RECONNECTED = "RECONNECTED";
    static final String TERMINATED = "TERMINATED";
    static final String DATA_RESUMED = "DATA RESUMED";
    static final String DONE = "DONE";

    /**
     * What a run says instead of {@link #DONE} when it recorded no outage: its files are under the folder of a run
     * that saw nothing, since a recording of an outage that never came may not replace the committed one.
     */
    static final String DONE_WITHOUT_AN_OUTAGE = "DONE - no outage was seen, so these files are not the committed "
            + "recordings";

    /**
     * How long a run waits for each of the things it waits for.
     *
     * @param probeEvery       how long from the start of one probe to the start of the next
     * @param probeLimit       how long one probe is given to be answered or refused before it counts as timed out
     * @param afterReconnect   how long the run keeps listening after the connection was seen to be back, waited out
     *                         whole: blpapi re-subscribes some seconds later and the status messages it sends then
     *                         are what the file is for
     * @param afterTermination how long the run keeps listening after the session ended
     * @param afterReady       how long the run waits for an outage that may never come, from the moment it is ready
     *                         for one, and, until then, from the moment it started
     * @param settle           how long the session is given to stop once the recordings are written
     */
    record Limits(Duration probeEvery, Duration probeLimit, Duration afterReconnect, Duration afterTermination,
                  Duration afterReady, Duration settle) {
    }

    /**
     * Why a run stopped.
     */
    enum Stopped {

        /**
         * The connection was seen to be back after the outage.
         */
        RECONNECTED,

        /**
         * Bloomberg ended the session.
         */
        TERMINATED,

        /**
         * Neither happened within {@link Limits#afterReady()}.
         */
        TIME_LIMIT
    }

    /**
     * How one probe ended.
     */
    enum Outcome {

        /**
         * Bloomberg answered it, which is the connection working.
         */
        ANSWERED,

        /**
         * Bloomberg refused it with a request status, which is the connection failing out loud.
         */
        REFUSED,

        /**
         * Nothing came within {@link Limits#probeLimit()}, which is the connection failing silently.
         */
        TIMED_OUT,

        /**
         * blpapi would not take the request at all.
         */
        NOT_SENT
    }

    /**
     * What one probe did: which one it was, the second of the run it was sent at, how it ended, the message type or
     * the failure that says how, and how many events it produced, so that the events of one probe can be told from
     * the next in the one list the recording holds.
     */
    private record Probe(int number, long second, Outcome outcome, @Nullable String detail, int events) {

        String describe() {
            return switch (outcome) {
                case ANSWERED -> "answered";
                case REFUSED -> "refused " + detail;
                case TIMED_OUT -> "timed out";
                case NOT_SENT -> "could not be sent - " + detail;
            };
        }
    }

    /**
     * Where a run says what it has done, one line at a time, so that the person at the terminal knows when to log out
     * and when to log back in.
     */
    interface Progress {

        void say(String line);

        /**
         * Appends each line to the file and prints it, and leaves nothing buffered: the file is opened, written and
         * closed for every line, so a reader watching it sees each line as it happens.
         */
        static Progress toFile(Path file) {
            Path folder = file.getParent();
            try {
                if (folder != null) Files.createDirectories(folder);
            } catch (IOException e) {
                throw new UncheckedIOException("Cannot make the folder of " + file, e);
            }
            return line -> {
                System.out.println(line);
                try {
                    Files.writeString(file, line + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                            StandardOpenOption.APPEND);
                } catch (IOException e) {
                    throw new UncheckedIOException("Cannot write to " + file, e);
                }
            };
        }
    }

    /**
     * One subscription's messages: its status messages whole, and the data messages inside the window that is kept,
     * each as an event of its own since that is how a recording is read back one message at a time.
     */
    private final class Subscribed {

        private final List<Recording.Event> events = new ArrayList<>();
        private final Deque<Recording.Event> recent = new ArrayDeque<>();
        private int dataBefore;
        private int dataDuring;
        private int dataAfter;
        private int outageAt = -1;
        private int returnAt = -1;

        void onMessages(Event.EventType type, List<Message> messages, List<String> said) {
            boolean data = type == Event.EventType.SUBSCRIPTION_DATA;
            for (Message message : messages) {
                Recording.Event event;
                try {
                    event = new Recording.Event(type.toString(),
                            List.of(Recordings.of(message, id -> SUBSCRIPTION_SLOT)));
                } catch (RuntimeException e) {
                    said.add("COULD NOT RECORD " + message.messageType() + " - " + e);
                    continue;
                }
                if (!data) {
                    events.add(event);
                    String messageType = event.messages().get(0).messageType();
                    said.add("SUBSCRIPTION " + messageType);
                    if (SUBSCRIPTION_FAILURES.contains(messageType)) {
                        sawTheOutage("the subscription sent a " + messageType, said);
                    }
                    continue;
                }
                if (outageAt < 0) {
                    dataBefore++;
                    events.add(event);
                    recent.addLast(event);
                    while (recent.size() > DATA_BEFORE_THE_OUTAGE) drop(recent.removeFirst());
                    continue;
                }
                if (dataDuring + dataAfter == 0) said.add(DATA_RESUMED);
                if (returnAt < 0) {
                    dataDuring++;
                    events.add(event);
                } else {
                    dataAfter++;
                    if (dataAfter <= DATA_AFTER_THE_RETURN) events.add(event);
                }
                sawTheReturn("the subscription's data resumed", said);
            }
            if (data) ready(true, false, said);
        }

        /**
         * Where the outage and the connection coming back fell in what has been kept so far, so that the same cap
         * can be applied to the events afterwards as to a recording read back from a file.
         */
        void markTheOutage() {
            if (outageAt < 0) outageAt = events.size();
        }

        void markTheReturn() {
            if (returnAt < 0) returnAt = events.size();
        }

        /**
         * Takes one data message back out, by the identity of the entry rather than by its content: two messages of
         * the same security can carry the same fields with the same values, and it is the older of the two that goes.
         */
        private void drop(Recording.Event event) {
            for (int i = 0; i < events.size(); i++) {
                if (events.get(i) == event) {
                    events.remove(i);
                    return;
                }
            }
        }

        List<Recording.Event> kept() {
            return capped(events, outageAt, returnAt);
        }
    }

    /**
     * The events a subscription recording keeps: every status message, whichever they are, and of the data messages
     * the last {@link #DATA_BEFORE_THE_OUTAGE} that came before the outage, every one that came between the outage
     * and the connection coming back, and the first {@link #DATA_AFTER_THE_RETURN} that came after that. The rest are
     * left out and counted in the note.
     * <p>
     * A subscription that is live sends several messages a second, so without this a run's file is megabytes of ticks
     * that say the same thing; what a reader of the file needs is what the stream did on either side of the outage.
     * The rule is written here rather than inside the collector so that a recording already written can be capped
     * from its raw file, through the same reasoning, without asking Bloomberg anything again.
     *
     * @param outage   how many events had been kept when the outage was seen, or -1 if it never was
     * @param returned how many events had been kept when the connection was seen to be back, or -1 if it never was
     */
    static List<Recording.Event> capped(List<Recording.Event> events, int outage, int returned) {
        int outageAt = outage < 0 ? events.size() : outage;
        int returnAt = returned < 0 ? events.size() : Math.max(returned, outageAt);
        List<Integer> before = new ArrayList<>();
        List<Integer> after = new ArrayList<>();
        for (int i = 0; i < events.size(); i++) {
            if (!isData(events.get(i))) continue;
            if (i < outageAt) before.add(i);
            else if (i >= returnAt) after.add(i);
        }
        Set<Integer> dropped = new HashSet<>();
        dropped.addAll(before.subList(0, Math.max(0, before.size() - DATA_BEFORE_THE_OUTAGE)));
        dropped.addAll(after.subList(Math.min(after.size(), DATA_AFTER_THE_RETURN), after.size()));
        List<Recording.Event> kept = new ArrayList<>(events.size() - dropped.size());
        for (int i = 0; i < events.size(); i++) {
            if (!dropped.contains(i)) kept.add(events.get(i));
        }
        return List.copyOf(kept);
    }

    private static boolean isData(Recording.Event event) {
        return event.type().equals(Event.EventType.SUBSCRIPTION_DATA.toString());
    }

    /**
     * The name a recording is written under: the base name and the blpapi option that shaped the run, since a run
     * with the option on and one with it off answer different questions and neither may replace the other.
     */
    static String nameOf(String base, boolean autoRestart) {
        return base + (autoRestart ? "-with-auto-restart" : "-without-auto-restart");
    }

    /**
     * Where a pair of recordings is written: the raw files and the sanitised copies beside them.
     *
     * @param raw      where the raw recordings go
     * @param recorded where the sanitised copies go
     */
    record Roots(Path raw, Path recorded) {}

    private final Roots sawTheOutage;
    private final Roots sawNoOutage;
    private final Progress progress;
    private final Limits limits;
    private final boolean autoRestart;

    private final Object lock = new Object();

    /**
     * Everything below is written from Bloomberg's dispatcher thread, from the thread that sends the probes, and from
     * the thread that runs the exercise, so every read and every write of it holds {@link #lock}.
     */
    private final List<Recording.Event> sessionEvents = new ArrayList<>();
    private final List<Recording.Event> requestEvents = new ArrayList<>();
    private final List<Probe> probes = new ArrayList<>();
    private final Map<CorrelationID, Subscribed> subscriptions = new LinkedHashMap<>();
    private boolean sessionStarted;
    private boolean dataSeen;
    private boolean probeAnswered;
    private boolean readySaid;
    private boolean outageSeen;
    private boolean returnSeen;
    private @Nullable String outageSignal;
    private @Nullable String returnSignal;
    private long startedAt;
    private long probeStartedAt;
    private long deadline;
    private @Nullable Long stopAt;
    private @Nullable Stopped stopped;
    private boolean running;

    private @Nullable Service referenceData;
    private @Nullable Session session;
    private @Nullable Supplier<EventQueue> queues;
    private @Nullable CorrelationID requestId;
    private @Nullable SubscriptionList subscribed;
    private @Nullable Thread prober;

    /**
     * @param sawTheOutage where the recordings go when the run saw the outage it was started for, which is where the
     *                     committed recordings are made
     * @param sawNoOutage  where they go when it did not: a run in which nothing showed an outage, and one whose
     *                     session never started, recorded nothing anybody asked for and may not replace a committed
     *                     recording
     * @param progress     where the run says what it has done
     * @param limits       how long the run waits for each of the things it waits for
     * @param autoRestart  whether the session this run is given was created with
     *                     {@code SessionOptions.setAutoRestartOnDisconnection}, which names the files and goes in
     *                     each note
     */
    OutageRecording(Roots sawTheOutage, Roots sawNoOutage, Progress progress, Limits limits, boolean autoRestart) {
        this.sawTheOutage = sawTheOutage;
        this.sawNoOutage = sawNoOutage;
        this.progress = progress;
        this.limits = limits;
        this.autoRestart = autoRestart;
    }

    /**
     * The handler the session is created with. It never throws: an event it cannot make sense of is said on the
     * progress file and the next one is taken, since blpapi's dispatcher is the only thread that delivers and a run
     * that loses it sees nothing more of the outage.
     */
    EventHandler handler() {
        return (event, ignored) -> {
            try {
                onEvent(event);
            } catch (RuntimeException | Error e) {
                progress.say("HANDLER FAILED - " + e);
            }
        };
    }

    /**
     * Starts the session, opens the two services, subscribes and sends the first probe, saying each step as it is
     * done. The probes then go out on a thread of their own until the run ends.
     *
     * @param queues a fresh event queue for each probe
     */
    void begin(Session session, Supplier<EventQueue> queues) throws IOException, InterruptedException {
        synchronized (lock) {
            this.session = session;
            this.queues = queues;
            startedAt = System.nanoTime();
            deadline = startedAt + limits.afterReady().toNanos();
            running = true;
        }
        if (!session.start()) {
            throw new IllegalStateException("The Bloomberg session did not start; the terminal must be running and "
                    + "logged in before this run begins");
        }
        synchronized (lock) {
            sessionStarted = true;
        }
        progress.say(STARTED);
        open(session, MARKET_DATA_SERVICE);
        open(session, REFERENCE_DATA_SERVICE);
        referenceData = session.getService(REFERENCE_DATA_SERVICE);
        subscribe(session);
        progress.say(SUBSCRIBED);
        progress.say(REQUEST_SENT);
        probe();
        Thread thread = new Thread(this::probeLoop, "probe the Bloomberg connection of the outage recording");
        thread.setDaemon(true);
        prober = thread;
        thread.start();
    }

    /**
     * Waits until one of the rules stops the run and answers which one did.
     */
    Stopped awaitStop() throws InterruptedException {
        synchronized (lock) {
            while (true) {
                long now = System.nanoTime();
                Long at = stopAt;
                if (at != null && now - at >= 0) return stopped == null ? Stopped.TIME_LIMIT : stopped;
                if (now - deadline >= 0) return Stopped.TIME_LIMIT;
                long until = at == null ? deadline : Math.min(at, deadline);
                lock.wait(Math.max(1, (until - now) / 1_000_000));
            }
        }
    }

    /**
     * Stops probing, writes the three recordings, then drops the subscription, cancels the last probe, stops the
     * session and says where the recordings went. They are written first, so that nothing the run provokes itself
     * when it ends, such as the {@code SubscriptionTerminated} answering its own unsubscribe, is taken for what
     * Bloomberg sent. Each step is taken whatever the one before did, since a session that has just lost its
     * connection refuses some of them.
     *
     * @return the files written, the sanitised copy and then the raw one for each recording
     */
    List<Path> end(Stopped why) {
        synchronized (lock) {
            running = false;
        }
        Thread thread = prober;
        if (thread != null) {
            thread.interrupt();
            try {
                thread.join(limits.probeLimit().toMillis() + limits.probeEvery().toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        List<Path> written = write(why);
        Session open;
        SubscriptionList list;
        CorrelationID id;
        synchronized (lock) {
            open = session;
            list = subscribed;
            id = requestId;
        }
        if (open != null) {
            if (list != null) attempt("UNSUBSCRIBE", () -> open.unsubscribe(list));
            if (id != null) attempt("CANCEL THE REQUEST", () -> open.cancel(id));
            attempt("STOP THE SESSION", open::stop);
            attempt("LET THE SESSION STOP", () -> Thread.sleep(limits.settle().toMillis()));
        }
        progress.say(recordedAnOutage() ? DONE : DONE_WITHOUT_AN_OUTAGE);
        written.forEach(file -> progress.say(file.toString()));
        return written;
    }

    /**
     * Whether this run recorded what it was started for: a session that started, and an outage that showed itself.
     * The connection coming back is not required, since with
     * {@code SessionOptions.setAutoRestartOnDisconnection} off Bloomberg ends the session and it never does.
     */
    boolean recordedAnOutage() {
        synchronized (lock) {
            return sessionStarted && outageSeen;
        }
    }

    /**
     * The whole exercise: start, wait for one of the rules to stop the run, then end it and say where the recordings
     * were written.
     * <p>
     * A run that never got going writes nothing, so that a session which could not be started does not replace the
     * recordings of one that was.
     */
    void run(Session session, Supplier<EventQueue> queues) throws IOException, InterruptedException {
        try {
            begin(session, queues);
        } catch (IOException | InterruptedException | RuntimeException e) {
            attempt("STOP THE SESSION", session::stop);
            throw e;
        }
        Stopped why = Stopped.TIME_LIMIT;
        try {
            why = awaitStop();
        } finally {
            end(why);
        }
    }

    // ---- what arrives ---------------------------------------------------------------------------------------------

    private void onEvent(Event event) {
        Event.EventType type = event.eventType();
        if (type != Event.EventType.SUBSCRIPTION_STATUS && type != Event.EventType.SUBSCRIPTION_DATA) {
            List<Message> messages = new ArrayList<>();
            for (Message message : event) messages.add(message);
            onSessionMessages(type, messages);
            return;
        }
        Map<CorrelationID, List<Message>> known = new LinkedHashMap<>();
        List<Message> unknown = new ArrayList<>();
        synchronized (lock) {
            for (Message message : event) {
                CorrelationID id = message.correlationID();
                if (id != null && subscriptions.containsKey(id)) {
                    known.computeIfAbsent(id, key -> new ArrayList<>()).add(message);
                } else {
                    unknown.add(message);
                }
            }
        }
        known.forEach((id, messages) -> onSubscriptionMessages(type, id, messages));
        if (!unknown.isEmpty()) onSessionMessages(type, unknown);
    }

    private void onSubscriptionMessages(Event.EventType type, CorrelationID id, List<Message> messages) {
        List<String> said = new ArrayList<>();
        synchronized (lock) {
            Subscribed collector = subscriptions.get(id);
            if (collector != null) collector.onMessages(type, messages, said);
        }
        said.forEach(progress::say);
    }

    /**
     * Keeps the messages that answer nothing this run asked for, and reads the session status among them: which of
     * them arrived is one of the things that says whether the outage has begun, has ended, or ended the session.
     */
    private void onSessionMessages(Event.EventType type, List<Message> messages) {
        List<String> said = new ArrayList<>();
        synchronized (lock) {
            List<Recording.Message> recorded = new ArrayList<>(messages.size());
            for (Message message : messages) {
                try {
                    recorded.add(Recordings.of(message, id -> SESSION_SLOT));
                } catch (RuntimeException e) {
                    said.add("COULD NOT RECORD " + message.messageType() + " - " + e);
                }
            }
            if (!recorded.isEmpty()) sessionEvents.add(new Recording.Event(type.toString(), recorded));
            if (type == Event.EventType.SESSION_STATUS) {
                for (Recording.Message message : recorded) {
                    String messageType = message.messageType();
                    said.add("SESSION " + messageType);
                    switch (messageType) {
                        case SESSION_STATUS_CONNECTION_DOWN -> sawTheOutage("the session's connection went down", said);
                        case SESSION_STATUS_CONNECTION_UP -> sawTheReturn("the session's connection came back up",
                                said);
                        case SESSION_STATUS_TERMINATED -> {
                            said.add(TERMINATED);
                            stop(Stopped.TERMINATED, limits.afterTermination());
                        }
                        default -> {
                        }
                    }
                }
            }
        }
        said.forEach(progress::say);
    }

    // ---- the probes -----------------------------------------------------------------------------------------------

    /**
     * One probe every {@link Limits#probeEvery()}, counted from the start of the one before, whatever the connection
     * is doing: an outage is exactly the moment something has to be asked, so a probe that fails is written down and
     * the next one goes out all the same.
     */
    private void probeLoop() {
        while (isRunning()) {
            long due;
            synchronized (lock) {
                due = probeStartedAt + limits.probeEvery().toNanos();
            }
            long rest = due - System.nanoTime();
            if (rest > 0) {
                try {
                    Thread.sleep(rest / 1_000_000, (int) (rest % 1_000_000));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            if (!isRunning()) return;
            try {
                probe();
            } catch (RuntimeException | Error e) {
                progress.say("PROBE FAILED - " + e);
            }
        }
    }

    /**
     * Asks Bloomberg one small question on a queue of its own and keeps everything it says. The exchange goes into
     * the one list the request recording holds; the note says which second of the run it was sent at and how it
     * ended, so one exchange can be told from the next.
     */
    private void probe() {
        Service service = referenceData;
        Supplier<EventQueue> supplier = queues;
        Session open = session;
        if (service == null || supplier == null || open == null) return;
        int number;
        long second;
        synchronized (lock) {
            number = probes.size() + 1;
            probeStartedAt = System.nanoTime();
            second = Duration.ofNanos(probeStartedAt - startedAt).toSeconds();
        }
        List<Recording.Event> events = new ArrayList<>();
        CorrelationID id = new CorrelationID();
        EventQueue queue = supplier.get();
        try {
            Request request = service.createRequest(OPERATION);
            Requests.reference(request, List.of(PROBE_SECURITY), List.<Field<?>>of(PROBE_FIELD), Map.of());
            synchronized (lock) {
                requestId = id;
            }
            open.sendRequest(request, queue, id);
        } catch (IOException | RuntimeException e) {
            finish(number, second, Outcome.NOT_SENT, e.toString(), events);
            return;
        }
        Outcome outcome = Outcome.TIMED_OUT;
        String detail = null;
        long deadline = System.nanoTime() + limits.probeLimit().toNanos();
        try {
            while (true) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) break;
                Event event = queue.nextEvent(Math.max(1, remaining / 1_000_000));
                if (event == null || event.eventType() == Event.EventType.TIMEOUT) break;
                try {
                    events.add(Recordings.of(event, correlationId -> REQUEST_SLOT));
                } catch (RuntimeException e) {
                    progress.say("COULD NOT RECORD AN ANSWER TO PROBE " + number + " - " + e);
                }
                if (event.eventType() == Event.EventType.RESPONSE) {
                    outcome = Outcome.ANSWERED;
                    break;
                }
                if (event.eventType() == Event.EventType.REQUEST_STATUS) {
                    outcome = Outcome.REFUSED;
                    detail = firstMessageType(event);
                    break;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException | Error e) {
            progress.say("PROBE " + number + " FAILED - " + e);
        }
        finish(number, second, outcome, detail, events);
    }

    private static @Nullable String firstMessageType(Event event) {
        for (Message message : event) return message.messageType().toString();
        return null;
    }

    /**
     * Writes down what a probe did and reads the outage out of it: a probe that was refused, that timed out or that
     * could not be sent is the connection gone, and the first one answered afterwards is the connection back.
     */
    private void finish(int number, long second, Outcome outcome, @Nullable String detail,
                        List<Recording.Event> events) {
        List<String> said = new ArrayList<>();
        synchronized (lock) {
            Probe probe = new Probe(number, second, outcome, detail, events.size());
            probes.add(probe);
            requestEvents.addAll(events);
            said.add("PROBE " + number + " " + probe.describe());
            if (outcome == Outcome.ANSWERED) {
                sawTheReturn("probe " + number + " was answered", said);
                ready(false, true, said);
            } else {
                sawTheOutage("probe " + number + " " + probe.describe(), said);
            }
        }
        said.forEach(progress::say);
    }

    // ---- the two moments the run turns on -------------------------------------------------------------------------

    /**
     * The outage, the first time anything shows it: a probe that was not answered, a subscription that lost its
     * stream, or a session whose connection went down. Called with the lock held.
     */
    private void sawTheOutage(String because, List<String> said) {
        if (outageSeen) return;
        outageSeen = true;
        outageSignal = because;
        subscriptions.values().forEach(Subscribed::markTheOutage);
        said.add(LOGGED_OUT_SEEN);
    }

    /**
     * The connection back, the first time anything shows it after the outage: a probe answered, a session whose
     * connection came up, or the subscription's data resuming. Called with the lock held.
     */
    private void sawTheReturn(String because, List<String> said) {
        if (!outageSeen || returnSeen) return;
        returnSeen = true;
        returnSignal = because;
        subscriptions.values().forEach(Subscribed::markTheReturn);
        said.add(RECONNECTED);
        stop(Stopped.RECONNECTED, limits.afterReconnect());
    }

    /**
     * Says {@link #READY} once a data message has arrived and a probe has been answered, since only then is there
     * something on both sides for the outage to interrupt, and starts the clock that ends a run nobody attends.
     * Called with the lock held.
     */
    private void ready(boolean data, boolean answered, List<String> said) {
        if (data) dataSeen = true;
        if (answered) probeAnswered = true;
        if (!dataSeen || !probeAnswered || readySaid) return;
        readySaid = true;
        deadline = System.nanoTime() + limits.afterReady().toNanos();
        lock.notifyAll();
        said.add(READY);
    }

    private void stop(Stopped why, Duration in) {
        stopped = why;
        stopAt = System.nanoTime() + in.toNanos();
        lock.notifyAll();
    }

    private boolean isRunning() {
        synchronized (lock) {
            return running;
        }
    }

    // ---- what is sent ---------------------------------------------------------------------------------------------

    private void open(Session session, String uri) throws IOException, InterruptedException {
        if (!session.openService(uri)) throw new IllegalStateException("Bloomberg did not open " + uri);
    }

    private void subscribe(Session session) throws IOException {
        CorrelationID id = new CorrelationID();
        SubscriptionList list = new SubscriptionList();
        list.add(new Subscription(SECURITY, Recordings.withRecordedTimeFields(FIELDS), OPTIONS, id));
        synchronized (lock) {
            subscriptions.put(id, new Subscribed());
            subscribed = list;
        }
        session.subscribe(list);
    }

    /**
     * The subscription string the library sends for these fields and options, which is what the file is a recording
     * of.
     */
    static String subscriptionString() {
        return new Subscription(SECURITY, Recordings.withRecordedTimeFields(FIELDS), OPTIONS, new CorrelationID())
                .subscriptionString();
    }

    /**
     * Takes one of the steps that end a run, saying what happened when it fails: a session whose connection has just
     * gone refuses some of them, and the recordings are written either way.
     */
    private void attempt(String what, Step step) {
        try {
            step.run();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            progress.say("COULD NOT " + what + " - interrupted");
        } catch (IOException | RuntimeException e) {
            progress.say("COULD NOT " + what + " - " + e);
        }
    }

    private interface Step {
        void run() throws IOException, InterruptedException;
    }

    // ---- what is written ------------------------------------------------------------------------------------------

    private List<Path> write(Stopped why) {
        Recording session;
        Recording subscription;
        Recording request;
        synchronized (lock) {
            Subscribed collector = subscriptions.isEmpty()
                    ? new Subscribed()
                    : subscriptions.values().iterator().next();
            session = new Recording(Recording.Kind.SESSION, null, null, null, null, Instant.now().toString(),
                    VersionInfo.versionIdentifier(), false, Recording.Source.MANUAL, sessionNote(why),
                    List.copyOf(sessionEvents));
            subscription = new Recording(Recording.Kind.SUBSCRIPTION, null, null, subscriptionString(), null,
                    Instant.now().toString(), VersionInfo.versionIdentifier(), false, Recording.Source.MANUAL,
                    subscriptionNote(collector), collector.kept());
            request = new Recording(Recording.Kind.REQUEST, OPERATION, REFERENCE_DATA_SERVICE, null, null,
                    Instant.now().toString(), VersionInfo.versionIdentifier(), false, Recording.Source.MANUAL,
                    requestNote(), List.copyOf(requestEvents));
        }
        Roots roots = recordedAnOutage() ? sawTheOutage : sawNoOutage;
        List<Path> written = new ArrayList<>();
        written.addAll(write(session, SESSION_NAME, roots));
        written.addAll(write(subscription, SUBSCRIPTION_NAME, roots));
        written.addAll(write(request, REQUEST_NAME, sawNoOutage));
        return List.copyOf(written);
    }

    private List<Path> write(Recording raw, String base, Roots roots) {
        String name = nameOf(base, autoRestart);
        String keyHex = Recordings.keyHex(Recordings.hash(name));
        Recording sanitised = Recorder.write(roots.raw(), roots.recorded(), raw, name, keyHex);
        return List.of(Recordings.file(roots.recorded(), sanitised, name, keyHex).toAbsolutePath(),
                Recordings.file(roots.raw(), raw, name, keyHex).toAbsolutePath());
    }

    /**
     * How the state was provoked, as it turned out: the run asks for a terminal to be logged out and back in, and
     * says which of the three things happened, and what showed it, rather than what was asked for.
     */
    private String howItWasProvoked() {
        String terminal = !outageSeen
                ? "The Bloomberg terminal was to be logged out by hand while this session was running, and nothing "
                        + "showed an outage while the run lasted. "
                : returnSeen
                        ? "The Bloomberg terminal was logged out by hand while this session was running, and was "
                                + "then logged back in. The outage showed itself because " + outageSignal
                                + ", and the connection was seen to be back because " + returnSignal + ". "
                        : "The Bloomberg terminal was logged out by hand while this session was running, and the "
                                + "connection had not been seen to come back when the run ended. The outage showed "
                                + "itself because " + outageSignal + ". ";
        return terminal + "The session was created with autoRestartOnDisconnection "
                + (autoRestart ? "on" : "off") + ". Throughout, a subscription to " + subscriptionString()
                + " was open and a " + OPERATION + " for " + PROBE_SECURITY + " and " + PROBE_FIELD.name()
                + " was sent every " + limits.probeEvery() + " to ask whether Bloomberg was still answering. ";
    }

    private String sessionNote(Stopped why) {
        return howItWasProvoked() + "Every session, service and administrative event the session received is here, in "
                + "the order received, with every message that answered neither the subscription nor a probe. "
                + "The run stopped because " + why(why) + ", and this was written before the run unsubscribed, "
                + "cancelled its last probe or stopped the session, so nothing here answers those.";
    }

    private String why(Stopped why) {
        return switch (why) {
            case RECONNECTED -> "the connection was seen to be back " + limits.afterReconnect() + " earlier";
            case TERMINATED -> "the session ended " + limits.afterTermination() + " earlier";
            case TIME_LIMIT -> outageSeen
                    ? "it had waited " + limits.afterReady() + " and the connection was never seen to come back"
                    : "it had waited " + limits.afterReady() + " and the outage never came";
        };
    }

    private String subscriptionNote(Subscribed collector) {
        return howItWasProvoked() + "Every status message the subscription received is here. "
                + dataNote(collector.dataBefore, collector.dataDuring, collector.dataAfter);
    }

    /**
     * Where a subscription note starts saying what became of the data messages, so that a recording written before
     * the cap existed can have that sentence replaced when it is capped from its raw file.
     */
    static final String DATA_NOTE = "Of its data messages, ";

    /**
     * What became of the data messages: the rule, and then the counts it was applied to.
     *
     * @param before how many arrived before the outage was seen
     * @param during how many arrived between the outage and the connection coming back
     * @param after  how many arrived after that
     */
    static String dataNote(int before, int during, int after) {
        return DATA_NOTE + "the last " + DATA_BEFORE_THE_OUTAGE + " received before the outage was seen are here, "
                + "every one received between the outage and the connection coming back, and the first "
                + DATA_AFTER_THE_RETURN + " received after that; the rest were counted only. "
                + count(before, "message") + " arrived before the outage was seen and the file has "
                + Math.min(before, DATA_BEFORE_THE_OUTAGE) + " of them; " + count(during, "message")
                + " arrived between the outage and the connection coming back and the file has all of them; "
                + count(after, "message") + " arrived after that and the file has "
                + Math.min(after, DATA_AFTER_THE_RETURN) + " of them.";
    }

    private String requestNote() {
        StringBuilder note = new StringBuilder(howItWasProvoked());
        note.append("Each probe was sent on an event queue of its own and drained within ")
                .append(limits.probeLimit())
                .append(" to its response or its request status. The events below are those exchanges one after "
                        + "another, in the order the probes went out; ")
                .append(count(probes.size(), "probe"))
                .append(probes.size() == 1 ? " was sent" : " were sent")
                .append(", each at this second of the run:");
        for (Probe probe : probes) {
            note.append(" probe ").append(probe.number()).append(" at ").append(probe.second()).append("s ")
                    .append(probe.describe()).append(", ").append(count(probe.events(), "event")).append(";");
        }
        note.setLength(note.length() - 1);
        return note.append(". A probe that timed out has no events, since nothing came.").toString();
    }

    private static String count(int howMany, String noun) {
        return howMany + " " + noun + (howMany == 1 ? "" : "s");
    }
}
