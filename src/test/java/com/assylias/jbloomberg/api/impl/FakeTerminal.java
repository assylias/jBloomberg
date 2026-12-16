package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.BloombergSession;
import com.assylias.jbloomberg.api.Connection;
import com.bloomberglp.blpapi.AuthOptions;
import com.bloomberglp.blpapi.CorrelationID;
import com.bloomberglp.blpapi.Element;
import com.bloomberglp.blpapi.Event;
import com.bloomberglp.blpapi.EventHandler;
import com.bloomberglp.blpapi.EventQueue;
import com.bloomberglp.blpapi.Identity;
import com.bloomberglp.blpapi.Message;
import com.bloomberglp.blpapi.NotFoundException;
import com.bloomberglp.blpapi.Request;
import com.bloomberglp.blpapi.Service;
import com.bloomberglp.blpapi.Session;
import com.bloomberglp.blpapi.SessionOptions;
import com.bloomberglp.blpapi.SubscriptionList;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * A Bloomberg terminal that answers from the recordings.
 * <p>
 * This is what makes the session testable at the blpapi seam: how the Bloomberg session is created, and where a
 * request's event queue comes from, are filled with the stand-ins of the test fixtures, {@link RecordedSession},
 * {@link RecordedQueue} and {@link RecordedIdentity}, with services and requests built by blpapi from the extracts of
 * {@link Schemas}, so a whole request round trip runs as a unit test. Consumers get their own double,
 * {@link com.assylias.jbloomberg.api.testing.FakeBloombergSession}, at the API seam.
 * <p>
 * A request is answered from the recording its {@link RequestKey#key(Request) key} names, under
 * {@link Recordings#RECORDED}, and fails saying how to record it when there is none; a test that chooses its own values
 * on the recorded shape registers a {@link Substitution}. A test that no recording can answer at all says why with
 * {@link Unrecorded} and gives the response itself through {@link #answersInvented(RequestName, Element)}, which takes
 * precedence over the recording.
 * <p>
 * In a recording run, {@link RecordingMode#MISSING} or {@link RecordingMode#ALL}, a request with no recording is
 * asked of a real terminal by the {@link Recorder} instead of failing, and the answer is written to file and then
 * delivered exactly as a replayed one is, substitutions included. So a test sees the same answer either way, and the
 * suite records what it needs by being run.
 * <p>
 * Connecting and subscribing are answered from recordings in the same way. The session status events a connection
 * delivers are the ones a real session emitted when it started, or, for a start the double refuses, the ones the
 * session recording named to {@link #startupFails(String)} holds, and {@link #pushState(String, String)} delivers any
 * other message of the session recording it names;
 * the subscription status a test pushes with {@link #pushRecordedStatus(CorrelationID, String)} is the message
 * Bloomberg sent for that subscription string, and the data a test pushes with
 * {@link #push(CorrelationID, Consumer)} and {@link #pushRecorded(CorrelationID, int)} is a message Bloomberg sent on
 * it. Both status pushes also take the name of a recording, for a message several recordings carry and whose run
 * matters: the outage recorded with blpapi's restart on and the one recorded with it off carry messages of the same
 * names and say different things.
 * So the double decides only delivery: which message arrives, when, and to whom. In a recording run a
 * subscription is made on the terminal for real and written; in replay it goes no further than {@link #subscribed()}.
 * A subscription enlarged with more fields goes no further than {@link #resubscribed()} either way: what Bloomberg
 * sends when one is enlarged is recorded once, by {@link SubscriptionRecordingTest}, as one exchange.
 */
final class FakeTerminal implements RecordedSession.Terminal {

    /**
     * A call of blpapi's session a test can make throw, with the checked exception blpapi's method declares, if any.
     */
    enum Call {
        STOP(InterruptedException.class),
        SUBSCRIBE(IOException.class),
        RESUBSCRIBE(IOException.class),
        UNSUBSCRIBE(IOException.class),
        CANCEL(null),
        /**
         * {@code generateAuthorizedIdentity}: every authorisation but the Server API's.
         */
        AUTHORISE(null),
        /**
         * {@code sendAuthorizationRequest}: the Server API's authorisation.
         */
        AUTHORISATION_REQUEST(IOException.class);

        private final @Nullable Class<? extends Exception> declared;

        Call(@Nullable Class<? extends Exception> declared) {
            this.declared = declared;
        }
    }

    /**
     * The slot a recorded request response is addressed to, resolved to the correlation id of the call being answered.
     */
    private static final String REQUEST_SLOT = "request";

    /**
     * The session status messages after which a session is no longer started.
     */
    private static final Set<String> ENDED = Set.of("SessionTerminated", "SessionStartupFailure");
    private static final String CONNECTION_DOWN = "SessionConnectionDown";
    private static final String TERMINATED = "SessionTerminated";
    private static final String AUTHORIZATION_SUCCESS = "AuthorizationSuccess";
    private static final String REVOKED = "AuthorizationRevoked";
    private static final String SESSION_STARTED = "SessionStarted";

    /**
     * The subscription status message that lists the fields Bloomberg refused, and where it lists them.
     */
    private static final String SUBSCRIPTION_STARTED = "SubscriptionStarted";

    /**
     * The subscription Bloomberg answered with a field it refused, the refusal {@link #pushRejectedField} renames.
     */
    static final String REFUSED_FIELD_SUBSCRIPTION = "ESA Index?fields=LAST_PRICE,NOT_A_FIELD,TRADE_UPDATE_STAMP_RT,"
            + "BID_UPDATE_STAMP_RT,ASK_UPDATE_STAMP_RT,EVENT_TIME,TIME&useGMT";
    private static final String EXCEPTIONS = "exceptions";
    private static final String FIELD_ID = "fieldId";

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    /**
     * Every recording read in this JVM, by file, since a recording is the same however many tests replay it.
     */
    private static final Map<Path, Recording> recordings = new ConcurrentHashMap<>();

    private final Session session = new RecordedSession(this);
    private volatile @Nullable Request authorisationRequest;

    /**
     * What the double delivers for an operation instead of its recording: an invented response, or a timeout.
     */
    private final Map<String, List<Event>> scripts = new HashMap<>();
    private final Map<String, Consumer<Substitution>> substitutions = new HashMap<>();

    /**
     * The test that registered the substitution of an operation without saying why no recording answers it, for the
     * substitutions that leave out or repeat a whole entry of the response.
     */
    private final Map<String, String> unlabelledSubstitutions = new HashMap<>();

    /**
     * What the double throws for an operation instead of answering it at all.
     */
    private final Map<String, Throwable> failures = new HashMap<>();

    private final Map<String, Recording> subscriptionRecordings = new ConcurrentHashMap<>();
    private @Nullable Element authorisationOutcome;
    private final List<CorrelationID> cancelled = new CopyOnWriteArrayList<>();
    private final RecordingMode mode;
    private final Recorder recorder;
    private final List<Sent> sent = new CopyOnWriteArrayList<>();
    private final List<String> openedServices = new CopyOnWriteArrayList<>();
    private final AtomicInteger starts = new AtomicInteger();
    private final AtomicInteger stops = new AtomicInteger();
    private final List<Event> answered = new CopyOnWriteArrayList<>();
    private final List<com.bloomberglp.blpapi.Subscription> subscribed = new CopyOnWriteArrayList<>();
    private final List<com.bloomberglp.blpapi.Subscription> resubscribed = new CopyOnWriteArrayList<>();
    private final List<CorrelationID> unsubscribed = new CopyOnWriteArrayList<>();
    private final List<AuthOptions> authorisations = new CopyOnWriteArrayList<>();
    private final List<Identity> identities = new CopyOnWriteArrayList<>();
    private final Map<CorrelationID, Identity> authorised = new ConcurrentHashMap<>();
    private final Map<Identity, ServerApiAuthorisation> serverApiAuthorised = new ConcurrentHashMap<>();
    private final Map<CorrelationID, Identity> subscribedAs = new ConcurrentHashMap<>();
    private final Set<Identity> revoked = ConcurrentHashMap.newKeySet();
    private final List<EntitlementCheck> entitlementChecks = new CopyOnWriteArrayList<>();
    private volatile @Nullable Set<Integer> entitlements;
    private volatile Identity.@Nullable SeatType seatType;

    /**
     * The requests sent as an identity and not answered yet, each with the queue it is answered on.
     */
    private final Map<CorrelationID, InFlight> inFlight = new ConcurrentHashMap<>();
    private final List<Event> handled = new CopyOnWriteArrayList<>();
    private final Map<Call, Queue<Exception>> throwing = new ConcurrentHashMap<>();

    private @Nullable EventHandler handler;
    private @Nullable Connection connection;
    private boolean startsOk = true;
    private String startupFailure = Recorder.SESSION_STARTUP_FAILURE;
    private boolean serviceOpens = true;
    private boolean serviceSilent;
    private @Nullable RuntimeException openServiceFailure;
    private @Nullable Exception startFailure;
    private int queueCapacity = Integer.MAX_VALUE;
    private Duration answerDelay = Duration.ZERO;
    private @Nullable ExecutorService deliverer;
    private @Nullable ExecutorService eventThread;

    /**
     * The last session status message delivered, or null before the first.
     */
    private volatile @Nullable String sessionStatus;

    FakeTerminal() {
        this(RecordingMode.current());
    }

    /**
     * A double in a mode of its own, whatever the run is in, for a test of the recording mechanism itself: such a
     * test would otherwise send a real request or fail depending on how the suite was started.
     * <p>
     * A double that records writes where the run may: the committed folders belong to a run started with
     * {@code -Precord}, and a mode the test chose for itself in a run started without it records under
     * {@link Recorder#RECORDED_BY_TESTS} instead. So a test that reads back what it recorded reads it from
     * {@link #recordedRoot()} and {@link #rawRoot()} rather than from the committed folders. A double that replays
     * records nothing and reads the committed recordings.
     */
    FakeTerminal(RecordingMode mode) {
        this(mode, mode == RecordingMode.REPLAY
                ? new Recorder(DesktopTerminal.SHARED, Recordings.RECORDED_RAW, Recordings.RECORDED_SOURCE)
                : Recorder.writingWhereTheRunMay(DesktopTerminal.SHARED));
    }

    /**
     * A double that records through the given recorder, for a test that puts its own terminal and its own folders
     * behind it.
     */
    FakeTerminal(RecordingMode mode, Recorder recorder) {
        this.mode = mode;
        this.recorder = recorder;
    }

    // ---- what the session asks of the terminal --------------------------------------------------------------------

    @Override
    public void startAsync() throws IOException {
        starts.incrementAndGet();
        Exception failure = startFailure;
        if (failure instanceof IOException e) throw e;
        if (failure instanceof RuntimeException e) throw e;
        if (failure != null) throw new AssertionError("A start can only fail with an IOException or an unchecked one",
                failure);
        Connection c = connection;
        boolean identity = startsOk && c != null && c.sessionIdentity() != null && authorisationOutcome != null;
        for (Event event : sessionEvents(startsOk ? Recorder.SESSION_STARTED : startupFailure)) {
            if (identity && carries(event, SESSION_STARTED)) {
                // An assumption, never observed: a session identity needs a B-PIPE, and none was available. blpapi's
                // Javadoc of SessionOptions.setSessionIdentityOptions says the identity is authorised before the session
                // starts and that the session terminates if it is refused; that the outcome comes as an
                // AuthorizationSuccess or AuthorizationFailure before SessionStarted, and that a refusal is followed by
                // a SessionStartupFailure, is assumed here.
                sendAuthorisation(Sessions.SESSION_IDENTITY);
                if (!AUTHORIZATION_SUCCESS.equals(java.util.Objects.requireNonNull(authorisationOutcome).name().toString())) {
                    send(Event.EventType.SESSION_STATUS, Invented.message(Invented.seq("SessionStartupFailure")
                            .with(Invented.seq("reason")
                                    .with(Invented.string("source", "FakeTerminal"))
                                    .with(Invented.integer("errorCode", 0))
                                    .with(Invented.string("category", "NO_AUTH"))
                                    .with(Invented.string("description", "The session identity was refused")))
                            .build()));
                    return;
                }
            }
            send(event);
        }
    }

    private static boolean carries(Event event, String messageType) {
        for (Message message : event) {
            if (messageType.equals(message.messageType().toString())) return true;
        }
        return false;
    }

    /**
     * Stops the session. On a session that started, the connection goes down, unless it already is, and the session
     * terminates with an empty reason, both before this returns. Under {@link #queuesHold(int)} it first waits for
     * every answer queued so far to be delivered.
     */
    @Override
    public void stop() throws InterruptedException {
        stops.incrementAndGet();
        throwIfScripted(Call.STOP, InterruptedException.class);
        awaitDeliveries();
        try {
            stopSession();
        } finally {
            awaitHandler();
        }
    }

    private void stopSession() {
        // On a started session, blpapi's stop() delivers SessionConnectionDown then SessionTerminated with an empty
        // reason before it returns: seen with the Desktop API and the Server API, blpapi 3.26.10.1, November 2026.
        // SessionRecordingTest.stoppingAStartedSessionTakesItsConnectionDownThenEndsItWithNoReason checks it again.
        String status = sessionStatus;
        if (status == null || ENDED.contains(status)) return;
        connectionDown();
        pushState(OutageRecording.nameOf(OutageRecording.SESSION_NAME, false), TERMINATED);
    }

    @Override
    public void openServiceAsync(String uri, CorrelationID correlationId) {
        openedServices.add(uri);
        if (openServiceFailure != null) throw openServiceFailure;
        if (serviceSilent) return;
        send(Recordings.event(ScriptedShapes.serviceStatus(serviceOpens), slot -> correlationId));
    }

    @Override
    public Service service(String uri) {
        return Schemas.service(uri);
    }

    @Override
    public CorrelationID sendRequest(Request request, com.bloomberglp.blpapi.@Nullable Identity sentAs,
                                     EventQueue queue, CorrelationID correlationId) throws IOException {
        return respond(request, sentAs, queue, correlationId);
    }

    @Override
    public void subscribe(SubscriptionList subscriptions, com.bloomberglp.blpapi.@Nullable Identity sentAs)
            throws IOException {
        throwIfScripted(Call.SUBSCRIBE, IOException.class);
        for (com.bloomberglp.blpapi.Subscription s : subscriptions) {
            subscribed.add(s);
            if (sentAs != null) subscribedAs.put(s.correlationID(), sentAs);
            recordSubscription(s.subscriptionString());
        }
    }

    @Override
    public void resubscribe(SubscriptionList subscriptions) throws IOException {
        throwIfScripted(Call.RESUBSCRIBE, IOException.class);
        for (com.bloomberglp.blpapi.Subscription s : subscriptions) resubscribed.add(s);
    }

    @Override
    public void unsubscribe(SubscriptionList subscriptions) throws IOException {
        throwIfScripted(Call.UNSUBSCRIBE, IOException.class);
        for (com.bloomberglp.blpapi.Subscription s : subscriptions) {
            unsubscribed.add(s.correlationID());
            subscribedAs.remove(s.correlationID());
        }
    }

    @Override
    public void cancel(CorrelationID correlationId) {
        throwIfScripted(Call.CANCEL, RuntimeException.class);
        cancelled.add(correlationId);
    }

    @Override
    public Identity createIdentity() {
        return newIdentity();
    }

    @Override
    public void generateAuthorizedIdentity(AuthOptions options, CorrelationID correlationId) {
        throwIfScripted(Call.AUTHORISE, RuntimeException.class);
        authorisations.add(options);
        if (authorisationOutcome != null) later(() -> sendAuthorisation(correlationId));
    }

    /**
     * The identity a successful authorisation under that correlation id made, a new one for every authorisation.
     */
    @Override
    public Identity authorizedIdentity(CorrelationID correlationId) {
        Identity identity = authorised.get(correlationId);
        if (identity == null) throw new NotFoundException("No identity was authorised under " + correlationId);
        return identity;
    }

    /**
     * The Server API flow: an authorisation request, answered with a {@code RESPONSE} event on the request's queue, or
     * on the session's handler when it was sent without one. A success authorises the identity it was sent as, until
     * that queue is purged.
     */
    @Override
    public CorrelationID sendAuthorizationRequest(Request request, Identity sentAs, @Nullable EventQueue queue,
                                                  CorrelationID correlationId) throws IOException {
        throwIfScripted(Call.AUTHORISATION_REQUEST, IOException.class);
        authorisationRequest = request;
        Element outcome = authorisationOutcome;
        if (outcome == null) return correlationId;
        RecordedQueue recorded = queue == null ? null : queue(queue);
        if (AUTHORIZATION_SUCCESS.equals(outcome.name().toString())) {
            serverApiAuthorised.put(sentAs, new ServerApiAuthorisation(correlationId, recorded,
                    recorded == null ? 0 : recorded.purges()));
        }
        deliver(recorded, Invented.event(Event.EventType.RESPONSE, Invented.message(outcome, correlationId)));
        return correlationId;
    }

    /**
     * A Server API authorisation Bloomberg accepted: its correlation id, and the queue it was sent with, if any, with
     * how many times that queue had been purged when it was sent.
     */
    private record ServerApiAuthorisation(CorrelationID correlationId, @Nullable RecordedQueue queue, long purges) {

        /**
         * Whether the authorisation was cancelled, which purging its queue does: the identity is no longer authorised
         * and every request made as it fails.
         */
        boolean cancelled() {
            // Seen with the Server API, blpapi 3.26.10.1, November 2026; ServerApiAuthorisationTest
            // .purgingTheAuthorisationQueueCancelsTheAuthorisation checks it again.
            return queue != null && queue.purges() != purges;
        }
    }

    /**
     * Delivers an event of a request where blpapi does: to the request's queue when it was sent with one, else to the
     * session's handler.
     */
    private void deliver(@Nullable RecordedQueue queue, Event event) {
        if (queue == null) {
            send(event);
        } else {
            deliver(queue, List.of(event));
        }
    }

    private Identity newIdentity() {
        String name = "identity " + (identities.size() + 1) + " of the double";
        Set<Integer> held = entitlements;
        Identity.SeatType seat = seatType;
        Identity identity = held == null && seat == null ? new RecordedIdentity(name)
                : new EntitledIdentity(name, held, seat);
        identities.add(identity);
        return identity;
    }

    /**
     * Throws the next failure registered for that call, if there is one.
     *
     * @param declared the checked exception the call declares, or {@link RuntimeException} when it declares none
     */
    private <E extends Exception> void throwIfScripted(Call call, Class<E> declared) throws E {
        Queue<Exception> failures = throwing.get(call);
        Exception failure = failures == null ? null : failures.poll();
        if (failure == null) return;
        if (failure instanceof RuntimeException e) throw e;
        throw declared.cast(failure);
    }

    // ---- what the double answers ----------------------------------------------------------------------------------

    /**
     * Answers an operation with a response built in code, delivered instead of any recording. Only a test that says
     * why no recording answers it may ask for one: the caller is checked as {@link Invented} checks its own.
     * <p>
     * An invented answer and {@link #answers(RequestName, Consumer) values substituted into the recording} are
     * alternatives: whichever is registered last for an operation is what the double does.
     */
    FakeTerminal answersInvented(RequestName request, Element response) {
        Invented.checkTheTestSaysWhy();
        scripts.put(request.toString(), List.of(responseEvent(response)));
        substitutions.remove(request.toString());
        return this;
    }

    /**
     * Answers an operation with events built in code, delivered in order instead of any recording: a response in as
     * many parts as the test needs. Only a test that says why no recording answers it may ask for one.
     */
    FakeTerminal answersInvented(RequestName request, List<Event> events) {
        Invented.checkTheTestSaysWhy();
        scripts.put(request.toString(), List.copyOf(events));
        substitutions.remove(request.toString());
        return this;
    }

    /**
     * Registers the values a test chooses on the recording found for every request of this kind, until another
     * registration for the same kind replaces it. The recording itself is left as it is: the substitution is applied
     * to a copy on the way out, since the same file answers every test that replays it.
     * <p>
     * Substituting values and {@link #answersInvented(RequestName, Element) an invented answer} are alternatives:
     * whichever is registered last for an operation is what the double does.
     */
    FakeTerminal answers(RequestName request, Consumer<Substitution> substitution) {
        return answers(request.toString(), substitution);
    }

    /**
     * Registers the values a test chooses on the recording found for any operation, including one the typed API does
     * not know.
     */
    FakeTerminal answers(String operation, Consumer<Substitution> substitution) {
        substitutions.put(operation, substitution);
        String unlabelled = Invented.testWithoutTheLabel();
        if (unlabelled == null) unlabelledSubstitutions.remove(operation);
        else unlabelledSubstitutions.put(operation, unlabelled);
        scripts.remove(operation);
        return this;
    }

    /**
     * Makes every request of this kind throw where it is sent, instead of being answered at all. Nothing is built and
     * nothing is delivered, so no recording is involved: this is how a test says that sending failed outright, as it
     * does when a request has no recording, or when the machine runs out of memory.
     */
    FakeTerminal sendingThrows(RequestName request, Throwable failure) {
        failures.put(request.toString(), failure);
        return this;
    }

    /**
     * Scripts a request that Bloomberg never answers: its event queue delivers a timeout.
     */
    FakeTerminal timesOut(RequestName request) {
        scripts.put(request.toString(), List.of(Invented.event(Event.EventType.TIMEOUT)));
        return this;
    }

    private static Event responseEvent(Element response) {
        return Invented.event(Event.EventType.RESPONSE, Invented.message(response));
    }

    /**
     * A start Bloomberg refuses, delivering the recorded failure of a session started against a port nothing listens
     * on.
     */
    FakeTerminal startupFails() {
        return startupFails(Recorder.SESSION_STARTUP_FAILURE);
    }

    /**
     * A start Bloomberg refuses, delivering the session recording of that name: which refusal a test replays is which
     * recording it names.
     */
    FakeTerminal startupFails(String recording) {
        startsOk = false;
        startupFailure = recording;
        return this;
    }

    FakeTerminal startThrows(Exception e) {
        startFailure = e;
        return this;
    }

    FakeTerminal serviceDoesNotOpen() {
        serviceOpens = false;
        return this;
    }

    /**
     * Bloomberg never answers the opening of a service, as when the terminal is logged out.
     */
    FakeTerminal serviceNeverOpens() {
        serviceSilent = true;
        return this;
    }

    FakeTerminal openServiceThrows(RuntimeException e) {
        openServiceFailure = e;
        return this;
    }

    /**
     * What Bloomberg answers when an identity is authorised: an {@code AuthorizationSuccess} or an
     * {@code AuthorizationFailure} message, delivered on the session's handler, or, for a Server API authorisation
     * request, where that request's events go.
     * <p>
     * A desktop terminal authorises no identity, so no recording carries either message and the test that asks for one
     * has to say so: the caller is checked as {@link Invented} checks its own.
     */
    FakeTerminal authorisesWith(Element outcome) {
        Invented.checkTheTestSaysWhy();
        authorisationOutcome = outcome;
        return this;
    }

    /**
     * Makes every identity made from now on hold these entitlement ids, for every service, and answer blpapi's
     * {@code hasEntitlements} from them; an identity made without it answers no question. No recording carries an
     * identity's entitlements, so the test that gives some has to say why: the caller is checked as {@link Invented}
     * checks its own.
     */
    FakeTerminal entitles(Integer... eids) {
        Invented.checkTheTestSaysWhy();
        entitlements = Set.of(eids);
        return this;
    }

    /**
     * Makes every identity made from now on report that seat type to blpapi's {@code seatType}; an identity made
     * without it answers no question. No recording carries a seat type, so the test that gives one has to say why: the
     * caller is checked as {@link Invented} checks its own.
     */
    FakeTerminal seats(Identity.SeatType seat) {
        Invented.checkTheTestSaysWhy();
        seatType = seat;
        return this;
    }

    /**
     * Makes the next call of that kind throw, as blpapi throws when it refuses one; registering again makes the call
     * after it throw too. A refused call reaches nothing, so it is left out of {@link #subscribed()},
     * {@link #resubscribed()}, {@link #unsubscribed()}, {@link #cancelled()} and {@link #authorisations()};
     * {@link #stops()} counts every call.
     * <p>
     * Besides an unchecked exception, a call throws only the checked exception blpapi's method declares: an
     * {@link IOException} from subscribing, resubscribing, unsubscribing and sending an authorisation request, an
     * {@link InterruptedException} from stopping.
     */
    FakeTerminal throwsOnce(Call call, Exception failure) {
        if (!(failure instanceof RuntimeException) && (call.declared == null || !call.declared.isInstance(failure))) {
            throw new AssertionError("blpapi's " + call + " does not declare " + failure.getClass().getName());
        }
        throwing.computeIfAbsent(call, c -> new ConcurrentLinkedQueue<>()).add(failure);
        return this;
    }

    /**
     * Answers every request, and every authorisation but the Server API's, that long after it was made, from a thread
     * of the double's own.
     */
    FakeTerminal answersAfter(Duration delay) {
        answerDelay = delay;
        return this;
    }

    /**
     * Each request's queue holds at most that many events, and every answer is queued from one thread of the double,
     * in the order the requests were sent. A queue nobody reads stops that thread once it is full, so every later
     * answer of the session, to any request, waits until that queue is read or purged, and so does {@link #stop()}.
     */
    FakeTerminal queuesHold(int events) {
        if (events < 1) throw new IllegalArgumentException("A queue holds at least one event: " + events);
        // An unread request queue that is full stops every other answer of the session, and stop() waits on it: seen
        // with the Desktop API, blpapi 3.26.10.1, November 2026, on an abandoned tick stream, where an unrelated
        // request on the same session timed out and stopping the session did not return.
        // facts.ResponseQueueTest.aFullUnreadQueueHoldsBackEveryOtherAnswerOfTheSession checks it again.
        queueCapacity = events;
        if (deliverer == null) {
            deliverer = Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "FakeTerminal answers");
                thread.setDaemon(true);
                return thread;
            });
        }
        return this;
    }

    /**
     * The session's handler is called on one thread of the double, in the order the events were sent, as blpapi calls
     * it on its own event thread, rather than on the thread that caused each event; {@link #stop()} waits until that
     * thread has handled everything sent before it returns, as blpapi's does.
     */
    FakeTerminal handlesOnItsOwnThread() {
        if (eventThread == null) {
            eventThread = Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "FakeTerminal events");
                thread.setDaemon(true);
                return thread;
            });
        }
        return this;
    }

    /**
     * Waits until the handler has handled every event sent so far, when it runs on a thread of the double's.
     */
    void awaitHandler() throws InterruptedException {
        ExecutorService thread = eventThread;
        if (thread == null) return;
        try {
            thread.submit(() -> { }).get();
        } catch (ExecutionException e) {
            throw new AssertionError("Nothing is handled after an empty task", e);
        }
    }

    // ---- connecting -----------------------------------------------------------------------------------------------

    BloombergSession connect() {
        return connect(Connection.desktop().connectTimeout(Duration.ofSeconds(5)));
    }

    BloombergSession connect(Connection connection) {
        return connect(connection, UnaryOperator.identity());
    }

    /**
     * Connects through calls the test wraps: what the session asks of the terminal goes to {@code calls} applied to
     * this double, so a test can delay, hold or fail one call and pass the others on.
     */
    BloombergSession connect(Connection connection, UnaryOperator<RecordedSession.Terminal> calls) {
        return connecting(connection, calls).get();
    }

    /**
     * What {@link #connect(Connection, UnaryOperator)} does, for a test that connects on a thread of its own.
     */
    Supplier<BloombergSession> connecting(Connection connection, UnaryOperator<RecordedSession.Terminal> calls) {
        return connecting(connection, calls, (host, deadline) -> { }, (port, tls) -> new SessionOptions());
    }

    /**
     * Connects with the given bbcomm and Zero-Footprint lookup.
     */
    Supplier<BloombergSession> connecting(Connection connection, UnaryOperator<RecordedSession.Terminal> calls,
                                          Bbcomm.Start bbcomm, Sessions.ZfpLookup zfp) {
        this.connection = connection;
        Session wrapped = new RecordedSession(calls.apply(this));
        return () -> Sessions.connect(connection, (options, eventHandler) -> {
            handler = eventHandler;
            return wrapped;
        }, this::newQueue, bbcomm, zfp);
    }

    // ---- pushing --------------------------------------------------------------------------------------------------

    /**
     * Pushes a recorded data message of this subscription with the values the test chose, in an event of its own.
     * <p>
     * The message is the first recorded one that carries every field the substitution addresses. The first message of
     * a subscription is the summary Bloomberg paints when it starts, and it carries the fields the instrument had a
     * value for at that moment rather than every field asked for, so a field that has not traded or been quoted yet
     * arrives in a later message. Bloomberg often sends several messages in one event; the others of that event are
     * left out, so that one push is one message. A field no recorded message carries fails saying what the messages
     * carry.
     */
    void push(CorrelationID correlationId, Consumer<Substitution> substitution) {
        String subscriptionString = subscriptionStringOf(correlationId);
        List<Recording.Event> data = dataEvents(subscriptionRecording(subscriptionString));
        Set<String> addressed = Substitution.fieldsAddressed(substitution);
        Recording.Message chosen = firstCarrying(data, addressed, subscriptionString);
        Recording.Event alone = new Recording.Event(Event.EventType.SUBSCRIPTION_DATA.toString(), List.of(chosen));
        send(event(Substitution.apply(oneEvent(alone), substitution), correlationId));
    }

    /**
     * Pushes the n-th recorded data event of this subscription as Bloomberg sent it, counting from zero, with every
     * message in it. This is how a test that is about order or about what one event contains says which it means.
     */
    void pushRecorded(CorrelationID correlationId, int message) {
        String subscriptionString = subscriptionStringOf(correlationId);
        List<Recording.Event> data = dataEvents(subscriptionRecording(subscriptionString));
        if (message < 0 || message >= data.size()) {
            throw new AssertionError("No data event " + message + " in the recording of " + subscriptionString
                    + "; it has " + data.size());
        }
        send(event(oneEvent(data.get(message)), correlationId));
    }

    /**
     * Pushes the n-th recorded data event of this subscription with each of its messages changed as the test says:
     * how a test delivers an element Bloomberg has never sent in a message that is otherwise Bloomberg's. Only a
     * test that says why may ask for one: the caller is checked as {@link Invented} checks its own.
     */
    void pushRecorded(CorrelationID correlationId, int message, UnaryOperator<Recording.Message> change) {
        Invented.checkTheTestSaysWhy();
        String subscriptionString = subscriptionStringOf(correlationId);
        List<Recording.Event> data = dataEvents(subscriptionRecording(subscriptionString));
        Recording.Event event = data.get(message);
        List<Recording.Message> changed = new ArrayList<>();
        for (Recording.Message m : event.messages()) changed.add(change.apply(m));
        send(event(oneEvent(new Recording.Event(event.type(), changed)), correlationId));
    }

    /**
     * Pushes the n-th recorded data event of the subscription recording of that name, counting from zero: how a test
     * says which run a data event comes from when several recordings carry the same subscription. The recording has
     * to be one of the subscription this correlation id was subscribed with, so what arrives is still what Bloomberg
     * sent for those securities, fields and options.
     */
    void pushRecorded(CorrelationID correlationId, String recording, int message) {
        String subscriptionString = subscriptionStringOf(correlationId);
        Recording named = namedRecording(Recording.Kind.SUBSCRIPTION, recording);
        if (!asRecorded(subscriptionString).equals(asRecorded(named.subscription()))) {
            throw new AssertionError("The recording " + recording + " is of " + named.subscription() + ", not of "
                    + subscriptionString);
        }
        List<Recording.Event> data = dataEvents(named);
        if (message < 0 || message >= data.size()) {
            throw new AssertionError("No data event " + message + " in the subscription recording " + recording
                    + "; it has " + data.size());
        }
        send(event(oneEvent(data.get(message)), correlationId));
    }

    /**
     * The data events of a subscription recording, in the order received, each with all the messages Bloomberg sent in
     * it: a consumer sees them arrive together, and the library handles them as one event.
     */
    private static List<Recording.Event> dataEvents(Recording recording) {
        List<Recording.Event> data = new ArrayList<>();
        for (Recording.Event event : recording.events()) {
            if (Event.EventType.SUBSCRIPTION_DATA.toString().equals(event.type())) data.add(event);
        }
        return data;
    }

    private static Recording.Message firstCarrying(List<Recording.Event> data, Set<String> fields,
                                                   String subscriptionString) {
        for (Recording.Event event : data) {
            for (Recording.Message message : event.messages()) {
                if (fieldsOf(message).containsAll(fields)) return message;
            }
        }
        StringBuilder carried = new StringBuilder();
        for (int i = 0; i < data.size(); i++) {
            List<Recording.Message> messages = data.get(i).messages();
            for (int j = 0; j < messages.size(); j++) {
                carried.append("\n  event ").append(i).append(", message ").append(j).append(": ")
                        .append(String.join(", ", fieldsOf(messages.get(j))));
            }
        }
        throw new AssertionError("No data message of " + subscriptionString + " carries " + fields
                + ". The recording carries:" + carried);
    }

    private static List<String> fieldsOf(Recording.Message message) {
        List<String> fields = new ArrayList<>();
        List<Recording.Element> children = message.element().children();
        if (children != null) children.forEach(child -> fields.add(child.name()));
        return fields;
    }

    /**
     * One event on its own, so that a substitution reaches the message a test asked for and nothing else.
     */
    private static Recording oneEvent(Recording.Event event) {
        return new Recording(Recording.Kind.SUBSCRIPTION, null, null, null, null, "", "", true,
                Recording.Source.AUTOMATIC, null, List.of(event));
    }

    private static Event event(Recording recording, CorrelationID correlationId) {
        return Recordings.event(recording.events().get(0), slot -> correlationId);
    }

    /**
     * Pushes the status message of that type from the recording of the subscription this correlation id was
     * subscribed with, addressed to that correlation id. What the consumer sees is what Bloomberg sent for that
     * security, fields and options: its own category, code and description.
     */
    void pushRecordedStatus(CorrelationID correlationId, String messageType) {
        String subscriptionString = subscriptionStringOf(correlationId);
        pushFrom(subscriptionRecording(subscriptionString), messageType, slot -> correlationId,
                "The recording of " + subscriptionString);
    }

    /**
     * Pushes the status message of that type from the subscription recording of that name, addressed to that
     * correlation id: how a test says which run a message comes from when several recordings carry the same
     * subscription. The recording has to be one of the subscription this correlation id was subscribed with, so what
     * arrives is still what Bloomberg sent for those securities, fields and options.
     */
    void pushRecordedStatus(CorrelationID correlationId, String recording, String messageType) {
        String subscriptionString = subscriptionStringOf(correlationId);
        Recording named = namedRecording(Recording.Kind.SUBSCRIPTION, recording);
        if (!asRecorded(subscriptionString).equals(asRecorded(named.subscription()))) {
            throw new AssertionError("The recording " + recording + " is of " + named.subscription() + ", not of "
                    + subscriptionString);
        }
        pushFrom(named, messageType, slot -> correlationId, "The subscription recording " + recording);
    }

    /**
     * Pushes the recorded event that holds the first message of that type, with every message Bloomberg sent in it.
     *
     * @param what how the recording is named in the failure when it carries no such message
     */
    private void pushFrom(Recording recording, String messageType, Function<String, CorrelationID> correlationIdOf,
                          String what) {
        List<String> types = new ArrayList<>();
        for (Recording.Event event : recording.events()) {
            for (Recording.Message message : event.messages()) {
                types.add(message.messageType());
                if (!messageType.equals(message.messageType())) continue;
                send(Recordings.event(event, correlationIdOf));
                return;
            }
        }
        throw new AssertionError(what + " carries no " + messageType + " message; it carries " + types);
    }

    /**
     * The committed recording of that kind and name, for a session sequence or a subscription a test names rather
     * than looks up.
     */
    private static Recording namedRecording(Recording.Kind kind, String name) {
        Path file = Recordings.find(Recordings.folder(Recordings.RECORDED, kind),
                Recordings.keyHex(Recordings.hash(name)));
        if (file == null) {
            throw new AssertionError("No recorded " + kind.name().toLowerCase(Locale.ROOT) + " named " + name);
        }
        return recordings.computeIfAbsent(file, Recordings::read);
    }

    /**
     * Pushes the recorded {@code SubscriptionStarted} that lists a field Bloomberg refused, with the name of the
     * refused field replaced by the given one.
     * <p>
     * Bloomberg refuses a field it does not know, and the recording of that is what
     * {@link #pushRecordedStatus(CorrelationID, String)} delivers. It has never refused a field it does know, so a
     * test about what the session does when one of its own time stamp fields is refused takes the recorded refusal
     * and changes the one value: the name of the field. Such a test is labelled {@link Unrecorded}. The refusal is
     * the one recorded for {@link #REFUSED_FIELD_SUBSCRIPTION}, named here so that no other recording can take its
     * place.
     */
    void pushRejectedField(CorrelationID correlationId, String fieldId) {
        Recording recording = namedRecording(Recording.Kind.SUBSCRIPTION, REFUSED_FIELD_SUBSCRIPTION);
        for (Recording.Event event : recording.events()) {
            for (Recording.Message message : event.messages()) {
                if (!SUBSCRIPTION_STARTED.equals(message.messageType())) continue;
                Recording.Element renamed = withRefusedField(message.element(), fieldId);
                if (renamed == null) continue;
                send(Recordings.event(new Recording.Event(event.type(), List.of(new Recording.Message(
                                message.messageType(), message.topic(), message.correlationSlot(), renamed))),
                        slot -> correlationId));
                return;
            }
        }
        throw new AssertionError("The recorded " + SUBSCRIPTION_STARTED + " of " + REFUSED_FIELD_SUBSCRIPTION
                + " lists no field Bloomberg refused");
    }

    /**
     * The message with the name of every field it says was refused replaced, or null when it says none was refused.
     */
    private static Recording.@Nullable Element withRefusedField(Recording.Element message, String fieldId) {
        List<Recording.Element> children = message.children();
        if (children == null) return null;
        List<Recording.Element> replaced = new ArrayList<>(children.size());
        boolean refused = false;
        for (Recording.Element child : children) {
            List<Recording.Element> exceptions = EXCEPTIONS.equals(child.name()) ? child.values() : null;
            if (exceptions == null || exceptions.isEmpty()) {
                replaced.add(child);
                continue;
            }
            refused = true;
            List<Recording.Element> renamed = new ArrayList<>(exceptions.size());
            for (Recording.Element exception : exceptions) renamed.add(renamedField(exception, fieldId));
            replaced.add(new Recording.Element(child.name(), child.datatype(), true, child.isNull(), null, null,
                    renamed));
        }
        return refused ? withChildren(message, replaced) : null;
    }

    /**
     * One refused field under another name, with the reason Bloomberg gave for refusing it left as it is.
     */
    private static Recording.Element renamedField(Recording.Element exception, String fieldId) {
        List<Recording.Element> children = exception.children();
        if (children == null) return exception;
        List<Recording.Element> renamed = new ArrayList<>(children.size());
        for (Recording.Element child : children) {
            renamed.add(FIELD_ID.equals(child.name())
                    ? new Recording.Element(child.name(), child.datatype(), false, false, NODES.textNode(fieldId),
                            null, null)
                    : child);
        }
        return withChildren(exception, renamed);
    }

    private static Recording.Element withChildren(Recording.Element element, List<Recording.Element> children) {
        return new Recording.Element(element.name(), element.datatype(), element.array(), element.isNull(), null,
                children, null);
    }

    /**
     * Pushes the message of that name from the session recording of that name, as Bloomberg sent it and on the kind
     * of event that carried it. A test always names the recording, so that a recording added later never changes the
     * message it gets.
     */
    void pushState(String recording, String messageType) {
        pushFrom(namedRecording(Recording.Kind.SESSION, recording), messageType, slot -> new CorrelationID(),
                "The session recording " + recording);
    }

    /**
     * Pushes a session status message of a name no recording carries, whose event a terminal that stays up never
     * sends. Only a test that says so may ask for one: the caller is checked as {@link Invented} checks its own.
     */
    void pushInventedState(String messageType) {
        Invented.checkTheTestSaysWhy();
        send(Event.EventType.SESSION_STATUS, Invented.message(Invented.seq(messageType).build()));
    }

    /**
     * Pushes an administrative message blpapi makes itself, such as the {@code DataLoss} it sends when its event
     * queue overflows, which a terminal that keeps up never causes. Only a test that says so may ask for one: the
     * caller is checked as {@link Invented} checks its own.
     */
    void pushInventedAdmin(Message message) {
        Invented.checkTheTestSaysWhy();
        send(Event.EventType.ADMIN, message);
    }

    /**
     * Bloomberg ends the session, as it does when the terminal is logged out and blpapi's restart is off: the
     * connection goes down, unless it already is, then the session terminates with an empty reason. Both messages are
     * the recorded ones.
     */
    void terminate() {
        connectionDown();
        pushState(OutageRecording.nameOf(OutageRecording.SESSION_NAME, false), TERMINATED);
    }

    /**
     * Bloomberg ends the session as {@link #terminate()} does, saying why. Every termination recorded carries an
     * empty reason, so only a test that says why it needs one may give one: the caller is checked as {@link Invented}
     * checks its own.
     */
    void terminate(Element reason) {
        Invented.checkTheTestSaysWhy();
        connectionDown();
        send(Event.EventType.SESSION_STATUS, Invented.message(Invented.seq(TERMINATED).with(reason).build()));
    }

    private void connectionDown() {
        if (!CONNECTION_DOWN.equals(sessionStatus)) {
            pushState(OutageRecording.nameOf(OutageRecording.SESSION_NAME, false), CONNECTION_DOWN);
        }
    }

    /**
     * Delivers the outcome of an authorisation. A success makes a new identity, which
     * {@link #authorizedIdentity(CorrelationID)} answers for that correlation id from then on.
     */
    private void sendAuthorisation(CorrelationID correlationId) {
        Element outcome = authorisationOutcome;
        if (outcome == null) return;
        if (AUTHORIZATION_SUCCESS.equals(outcome.name().toString())) authorised.put(correlationId, newIdentity());
        send(Event.EventType.AUTHORIZATION_STATUS, Invented.message(outcome, correlationId));
    }

    /**
     * Bloomberg revokes an identity, as it does when the user logs out of the terminal, with the messages the Server
     * API recording {@value ServerApiRecording#SEQUENCE_NAME} holds: an {@code AuthorizationRevoked}, {@code NO_AUTH},
     * addressed to the authorisation's correlation id and delivered where that authorisation's events go; then every
     * subscription made as the identity ends {@code SubscriptionTerminated}, {@code CANCELLED}, in a message that does
     * not name the authorisation, and every request made as it and not answered yet fails {@code RequestFailure},
     * {@code CANCELLED}. A request made as it afterwards reaches Bloomberg without a user and is refused
     * {@code NO_AUTH}. An authorisation already cancelled is not revoked again: nothing is delivered.
     */
    // subscribedAs and inFlight are concurrent maps, which tolerate removal while they are iterated
    @SuppressWarnings("ModifyCollectionInEnhancedForLoop")
    void revoke(Identity identity) {
        // Seen with the Server API, blpapi 3.26.10.1, November 2026, when the user logged out of the terminal: the
        // revocation (NO_AUTH, INVALID_DISPLAY, code 103), then within milliseconds the end of the identity's
        // subscriptions and the failure of its request in flight, then later requests refused as if sent without a
        // user. ServerApiRevocationTest checks it again. The recording keeps only the first refused request.
        Recording sequence = namedRecording(Recording.Kind.SESSION, ServerApiRecording.SEQUENCE_NAME);
        ServerApiAuthorisation authorisation = serverApiAuthorised.remove(identity);
        if (authorisation != null) {
            if (authorisation.cancelled()) return;
            deliver(authorisation.queue(), recorded(sequence, REVOKED, null, authorisation.correlationId()));
        } else {
            // An assumption, never observed: no B-PIPE was available, so an identity authorised through AuthOptions
            // is taken to be revoked with the same messages as a Server API one.
            CorrelationID correlationId = authorised.entrySet().stream()
                    .filter(entry -> entry.getValue() == identity)
                    .map(Map.Entry::getKey)
                    .findFirst()
                    .orElseThrow(() -> new AssertionError(identity + " was not authorised"));
            authorised.remove(correlationId);
            send(recorded(sequence, REVOKED, null, correlationId));
        }
        revoked.add(identity);
        for (Map.Entry<CorrelationID, Identity> subscription : subscribedAs.entrySet()) {
            if (subscription.getValue() != identity) continue;
            subscribedAs.remove(subscription.getKey());
            send(recorded(sequence, "SubscriptionTerminated", REVOKED, subscription.getKey()));
        }
        for (Map.Entry<CorrelationID, InFlight> request : inFlight.entrySet()) {
            if (request.getValue().sentAs() != identity || !inFlight.remove(request.getKey(), request.getValue())) {
                continue;
            }
            deliver(request.getValue().queue(),
                    List.of(recorded(sequence, "RequestFailure", REVOKED, request.getKey())));
        }
    }

    /**
     * The event of a recording that carries the first message of that type, after the first message of another type
     * when one is named, addressed to the correlation id given.
     */
    private static Event recorded(Recording recording, String messageType, @Nullable String after,
                                  CorrelationID correlationId) {
        boolean past = after == null;
        for (Recording.Event event : recording.events()) {
            for (Recording.Message message : event.messages()) {
                if (past && messageType.equals(message.messageType())) {
                    return Recordings.event(event, slot -> correlationId);
                }
                if (!past && message.messageType().equals(after)) past = true;
            }
        }
        throw new AssertionError("The recording carries no " + messageType + (after == null ? "" : " after " + after));
    }

    /**
     * A request sent as an identity and not answered yet.
     */
    private record InFlight(Identity sentAs, RecordedQueue queue) {}

    /**
     * Bloomberg changes the entitlements of an authorised identity.
     * <p>
     * An assumption, never observed: no Server API user's entitlements could be changed during a run. blpapi's
     * documentation says entitlement changes arrive as {@code AUTHORIZATION_STATUS} events; the message's name,
     * {@code Update} as the authorisation service's schema names one, and its address, the authorisation's
     * correlation id, are assumed.
     */
    void changeEntitlements(Identity identity) {
        Invented.checkTheTestSaysWhy();
        ServerApiAuthorisation authorisation = serverApiAuthorised.get(identity);
        if (authorisation == null) throw new AssertionError(identity + " was not authorised by a Server API request");
        deliver(authorisation.queue(), Invented.event(Event.EventType.AUTHORIZATION_STATUS,
                Invented.message(Invented.seq("Update")
                        .with(Invented.errorInfo("reason", "", "", 0, "Entitlements changed")).build(),
                        authorisation.correlationId())));
    }

    private void send(Event.EventType type, Message... messages) {
        send(Invented.event(type, messages));
    }

    private void send(Event event) {
        EventHandler eventHandler = handler;
        if (eventHandler == null) throw new IllegalStateException("No session is connected to this terminal");
        if (event.eventType() == Event.EventType.SESSION_STATUS) {
            for (Message message : event) sessionStatus = message.messageType().toString();
        }
        handled.add(event);
        ExecutorService thread = eventThread;
        if (thread == null) {
            eventHandler.processEvent(event, session);
        } else {
            thread.execute(() -> eventHandler.processEvent(event, session));
        }
    }

    // ---- requests -------------------------------------------------------------------------------------------------

    private @Nullable List<Event> scripted(Request request) {
        return scripts.get(RequestKey.operation(request));
    }

    /**
     * Queues the response on the request's own event queue, which is where the caller will pull it from: what the
     * test scripted for this operation, or the recording the request's key names.
     */
    private CorrelationID respond(Request request, com.bloomberglp.blpapi.@Nullable Identity sentAs, EventQueue queue,
                                  CorrelationID correlationId) throws IOException {
        sent.add(new Sent(request, sentAs, correlationId));
        Throwable failure = failures.get(RequestKey.operation(request));
        if (failure instanceof IOException e) throw e;
        if (failure instanceof RuntimeException e) throw e;
        if (failure instanceof Error e) throw e;
        if (failure != null) {
            throw new AssertionError("Sending a request can only fail with an IOException, an unchecked exception or "
                    + "an error", failure);
        }
        ServerApiAuthorisation authorisation = sentAs == null ? null : serverApiAuthorised.get(sentAs);
        if (authorisation != null && authorisation.cancelled()) {
            deliver(queue(queue), List.of(cancelledByAuthorisation(correlationId)));
            return correlationId;
        }
        if (sentAs != null && revoked.contains(sentAs)) {
            deliver(queue(queue), List.of(refusedWithoutAUser(correlationId)));
            return correlationId;
        }
        List<Event> script = scripted(request);
        List<Event> response = script != null ? script : replayed(request, sentAs != null, correlationId);
        RecordedQueue recordedQueue = queue(queue);
        InFlight pending = sentAs == null ? null : new InFlight(sentAs, recordedQueue);
        if (pending != null) inFlight.put(correlationId, pending);
        later(() -> {
            if (pending == null || inFlight.remove(correlationId, pending)) deliver(recordedQueue, response);
        });
        answered.addAll(response);
        return correlationId;
    }

    /**
     * What a request made as a revoked identity gets: blpapi sends it as if without a user, and Bloomberg refuses it
     * with a {@code responseError} that does not say the identity was revoked, as the Server API recording of a
     * revocation holds.
     */
    private static Event refusedWithoutAUser(CorrelationID correlationId) {
        return recorded(namedRecording(Recording.Kind.SESSION, ServerApiRecording.SEQUENCE_NAME),
                "ReferenceDataResponse", "RequestFailure", correlationId);
    }

    /**
     * What a request made as an identity whose authorisation was cancelled gets: a {@code RequestFailure} in the
     * category {@code CANCELLED}, as seen with the Server API, blpapi 3.26.10.1, November 2026.
     */
    private static Event cancelledByAuthorisation(CorrelationID correlationId) {
        Element failure = Invented.seq("RequestFailure")
                .with(Invented.seq("reason")
                        .with(Invented.string("category", "CANCELLED"))
                        .with(Invented.string("description", "Request cancelled due to authorization failure")))
                .build();
        return Invented.event(Event.EventType.REQUEST_STATUS, Invented.message(failure, correlationId));
    }

    /**
     * Gives an answer now, or from a thread of its own after the delay of {@link #answersAfter(Duration)}.
     */
    private void later(Runnable answer) {
        Duration delay = answerDelay;
        if (delay.isZero()) {
            answer.run();
            return;
        }
        Thread.ofVirtual().start(() -> {
            try {
                Thread.sleep(delay);
            } catch (InterruptedException e) {
                return;
            }
            answer.run();
        });
    }

    /**
     * Queues an answer on its request's queue: at once, or from the double's own thread under
     * {@link #queuesHold(int)}. A purge of the queue after the request was sent drops what is not queued yet.
     */
    private void deliver(RecordedQueue queue, List<Event> events) {
        ExecutorService thread = deliverer;
        if (thread == null) {
            queue.add(events);
            return;
        }
        long purges = queue.purges();
        thread.execute(() -> {
            try {
                for (Event event : events) {
                    if (!queue.put(event, purges)) return;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    /**
     * Waits until every answer queued so far under {@link #queuesHold(int)} is delivered.
     */
    private void awaitDeliveries() throws InterruptedException {
        ExecutorService thread = deliverer;
        if (thread == null) return;
        try {
            thread.submit(() -> { }).get();
        } catch (ExecutionException e) {
            throw new AssertionError("Nothing is delivered after an empty task", e);
        }
    }

    /**
     * One request as it was sent: what the library wrote on it, the identity it went as, and the correlation id its
     * answer is addressed to.
     */
    record Sent(Request request, com.bloomberglp.blpapi.@Nullable Identity identity, CorrelationID correlationId) {}

    /**
     * One entitlement check asked of an identity: the service named and the ids, in the order given.
     */
    record EntitlementCheck(String service, List<Integer> eids) {}

    /**
     * An identity holding the entitlement ids {@link #entitles} gave, for every service, and the seat type
     * {@link #seats} gave. It answers the integer form of {@code hasEntitlements} from its ids, logging each check, and
     * {@code seatType} from its seat type; a question it was given nothing for, and any other, throws, as
     * {@link RecordedIdentity}'s do.
     */
    private final class EntitledIdentity implements Identity {

        private final String name;
        private final @Nullable Set<Integer> held;
        private final @Nullable SeatType seat;

        EntitledIdentity(String name, @Nullable Set<Integer> held, @Nullable SeatType seat) {
            this.name = name;
            this.held = held;
            this.seat = seat;
        }

        @Override
        public boolean hasEntitlements(int[] eids, Service service) {
            return hasEntitlements(eids, service, null);
        }

        @Override
        public boolean hasEntitlements(int[] eids, Service service, @Nullable List<Integer> failed) {
            Set<Integer> held = this.held;
            if (held == null) throw unsupported("hasEntitlements(int[], Service, List)");
            List<Integer> asked = Arrays.stream(eids).boxed().toList();
            entitlementChecks.add(new EntitlementCheck(service.name(), asked));
            List<Integer> missing = asked.stream().filter(eid -> !held.contains(eid)).toList();
            if (failed != null) failed.addAll(missing);
            return missing.isEmpty();
        }

        @Override
        public boolean hasEntitlements(Element eids, Service service) {
            throw unsupported("hasEntitlements(Element, Service)");
        }

        @Override
        public boolean hasEntitlements(Element eids, Service service, List<Integer> failed) {
            throw unsupported("hasEntitlements(Element, Service, List)");
        }

        @Override
        public boolean isAuthorized(Service service) {
            throw unsupported("isAuthorized(Service)");
        }

        @Override
        public SeatType seatType() {
            SeatType given = seat;
            if (given == null) throw unsupported("seatType()");
            return given;
        }

        private UnsupportedOperationException unsupported(String method) {
            return new UnsupportedOperationException("The double's identity does not implement " + method
                    + "; identity: " + name);
        }

        @Override
        public String toString() {
            return name;
        }
    }

    private static RecordedQueue queue(EventQueue queue) {
        if (queue instanceof RecordedQueue recorded) return recorded;
        throw new AssertionError("A request of this double is answered on its own queue, not on "
                + queue.getClass().getName());
    }

    /**
     * The events of the request's recording, each addressed to the correlation id of this call. The recording is the
     * file the request's key names, or, in a recording run, what Bloomberg has just answered.
     *
     * @param asUser whether the request was sent as an identity of its own rather than as the session
     */
    private List<Event> replayed(Request request, boolean asUser, CorrelationID correlationId) {
        String operation = RequestKey.operation(request);
        Recording recording = recordingOf(operation, request, asUser);
        Consumer<Substitution> substitution = substitutions.get(operation);
        if (substitution != null) {
            String unlabelled = unlabelledSubstitutions.get(operation);
            if (unlabelled != null && Substitution.reshapes(recording, substitution)) {
                throw new AssertionError(unlabelled + " leaves out or repeats a whole entry of a recorded response, a "
                        + "shape no recording shows. Answer it from a recording, or annotate the test @Unrecorded with "
                        + "the reason.");
            }
            recording = Substitution.apply(recording, substitution);
        }
        return Recordings.events(recording, slot -> REQUEST_SLOT.equals(slot) ? correlationId : null);
    }

    /**
     * The recording that answers the request: the file its key names, or a fresh one from the terminal when the run
     * records everything, or when it records what is missing and this is missing. A request sent as a user's identity
     * is not the request sent as the session, so only a recording of a request sent as a user answers it.
     */
    private Recording recordingOf(String operation, Request request, boolean asUser) {
        Path file = Recordings.find(recorder.recordedRoot().resolve(operation),
                Recordings.keyHex(RequestKey.key(request, asUser)));
        if (asUser && file == null) {
            throw new AssertionError("No recorded response for " + operation + " sent as a user "
                    + String.join(", ", RequestKey.securities(request)) + " / "
                    + String.join(", ", RequestKey.fields(request)) + ". A desktop terminal answers as the session "
                    + "only: a request sent as a user is recorded on a Server API host, by ServerApiRecording.");
        }
        if (!asUser && (mode == RecordingMode.ALL || (mode == RecordingMode.MISSING && file == null))) {
            return recorder.record(operation, request);
        }
        if (file == null) {
            throw new AssertionError("No recorded response for " + operation + " "
                    + String.join(", ", RequestKey.securities(request)) + " / "
                    + String.join(", ", RequestKey.fields(request))
                    + ". Run ./gradlew test -Precord=missing on a machine with a Bloomberg terminal.");
        }
        return recordings.computeIfAbsent(file, Recordings::read);
    }

    // ---- subscriptions and session events -------------------------------------------------------------------------

    /**
     * Asks Bloomberg for this subscription when the run records: every subscription in {@link RecordingMode#ALL}, and
     * one with no file yet in {@link RecordingMode#MISSING}. Nothing goes out in replay, since a subscription
     * delivers nothing of itself: what a test pushes back is read from the file when it pushes it.
     */
    private void recordSubscription(String subscriptionString) {
        boolean record = mode == RecordingMode.ALL
                || (mode == RecordingMode.MISSING && subscriptionFile(subscriptionString) == null);
        if (record) subscriptionRecordings.put(subscriptionString, recorder.recordSubscription(subscriptionString));
    }

    /**
     * The recording of a subscription string: what this run has just recorded for it, or the file it names.
     */
    private Recording subscriptionRecording(String subscriptionString) {
        Recording recorded = subscriptionRecordings.get(subscriptionString);
        if (recorded != null) return recorded;
        Path file = subscriptionFile(subscriptionString);
        if (file == null) {
            throw new AssertionError("No recorded subscription for " + subscriptionString
                    + ". Run ./gradlew test -Precord=missing on a machine with a Bloomberg terminal.");
        }
        return recordings.computeIfAbsent(file, Recordings::read);
    }

    /**
     * The file of a subscription string's recording. The subscriptions were recorded when the library asked for the
     * time stamp fields on every subscription, so a string without them is answered from the recording of the same
     * string with them, which holds every message Bloomberg sends for it and the quotes the time fields draw besides.
     */
    private @Nullable Path subscriptionFile(String subscriptionString) {
        Path folder = Recordings.folder(recorder.recordedRoot(), Recording.Kind.SUBSCRIPTION);
        Path file = Recordings.find(folder, Recordings.keyHex(Recordings.hash(subscriptionString)));
        String recorded = asRecorded(subscriptionString);
        if (file != null || recorded.equals(subscriptionString)) return file;
        return Recordings.find(folder, Recordings.keyHex(Recordings.hash(recorded)));
    }

    /**
     * A subscription string as the library wrote it when the subscriptions were recorded: with the time stamp fields
     * after the fields asked for.
     */
    static String asRecorded(String subscriptionString) {
        String[] parts = subscriptionString.split("\\?", 2);
        if (parts.length < 2) return subscriptionString;
        List<String> options = new ArrayList<>();
        for (String option : parts[1].split("&", 0)) {
            options.add(option.startsWith("fields=")
                    ? "fields=" + String.join(",", Recordings.withRecordedTimeFields(
                            Arrays.asList(option.substring("fields=".length()).split(",", 0))))
                    : option);
        }
        return parts[0] + "?" + String.join("&", options);
    }

    /**
     * The subscription string the library gave Bloomberg for a correlation id.
     */
    private String subscriptionStringOf(CorrelationID correlationId) {
        return subscribed.stream()
                .filter(s -> correlationId.equals(s.correlationID()))
                .map(com.bloomberglp.blpapi.Subscription::subscriptionString)
                .findFirst()
                .orElseThrow(() -> new AssertionError(correlationId + " is not subscribed; subscribed: " + subscribed));
    }

    /**
     * The events of a session recording, as Bloomberg sent them. A session status message answers nothing a test
     * asked for, so a slot in one is resolved to a correlation id of this run rather than to anything a consumer
     * knows.
     * <p>
     * These come from the committed recordings whatever root a double records into, since a session sequence is
     * recorded by {@link SessionRecordingTest} rather than through a double: a test that puts its own folders behind
     * this one is recording requests or subscriptions, and still has to connect.
     */
    private static List<Event> sessionEvents(String name) {
        Path file = Recordings.find(Recordings.folder(Recordings.RECORDED, Recording.Kind.SESSION),
                Recordings.keyHex(Recordings.hash(name)));
        if (file == null) {
            throw new AssertionError("No recorded session events named " + name + ". Run ./gradlew test "
                    + "-Pgroups=requires-bloomberg --tests \"*SessionRecordingTest*\" on a machine with a Bloomberg "
                    + "terminal.");
        }
        Recording recording = recordings.computeIfAbsent(file, Recordings::read);
        List<Event> events = new ArrayList<>();
        for (Recording.Event event : recording.events()) {
            events.add(Recordings.event(event, slot -> new CorrelationID()));
        }
        return events;
    }

    /**
     * A queue of its own for one request, holding as many events as {@link #queuesHold(int)} says.
     */
    private EventQueue newQueue() {
        return new RecordedQueue(queueCapacity);
    }

    // ---- what happened --------------------------------------------------------------------------------------------

    Session session() {
        return session;
    }

    /**
     * Every identity the double made, in order: one per {@code createIdentity} and one per successful authorisation.
     */
    List<Identity> identities() {
        return identities;
    }

    /**
     * The authorisation request of the Server API flow, for a test to check what was set on it.
     */
    Request authorisationRequest() {
        Request request = authorisationRequest;
        if (request == null) throw new AssertionError("No authorisation request was sent");
        return request;
    }

    /**
     * The data requests that reached Bloomberg, in order. Authorisations are not requests and do not appear here.
     */
    List<Request> sent() {
        return sent.stream().map(Sent::request).toList();
    }

    /**
     * Those requests with the identity each went as and the correlation id its answer was addressed to.
     */
    List<Sent> sends() {
        return sent;
    }

    /**
     * How many times the session was asked to start, and how many times to stop.
     */
    int starts() {
        return starts.get();
    }

    int stops() {
        return stops.get();
    }

    /**
     * The entitlement checks asked of the identities of the double, in order.
     */
    List<EntitlementCheck> entitlementChecks() {
        return entitlementChecks;
    }

    /**
     * The services the session was asked to open, in order, one entry per call.
     */
    List<String> openedServices() {
        return openedServices;
    }

    /**
     * The requests the caller told Bloomberg to stop answering, in order.
     */
    List<CorrelationID> cancelled() {
        return cancelled;
    }

    /**
     * The events queued in answer to those requests, in order, for a test to check what was delivered and to whom.
     */
    List<Event> answered() {
        return answered;
    }

    /**
     * The events delivered to the session's handler, in order.
     */
    List<Event> handled() {
        return handled;
    }

    /**
     * Whether this run replays recordings or makes them, from the {@code jbloomberg.record} system property.
     */
    RecordingMode mode() {
        return mode;
    }

    /**
     * Where this double's recorder writes the sanitised recordings and looks them up: the committed folders in a run
     * started with {@code -Precord}, and a folder under {@code build} in a run that did not ask to record.
     */
    Path recordedRoot() {
        return recorder.recordedRoot();
    }

    /**
     * Where this double's recorder writes the raw copies, beside {@link #recordedRoot()}.
     */
    Path rawRoot() {
        return recorder.rawRoot();
    }

    /**
     * The requests of one kind that reached Bloomberg.
     */
    List<Request> sent(RequestName name) {
        return sent.stream()
                .map(Sent::request)
                .filter(request -> name.toString().equals(RequestKey.operation(request)))
                .toList();
    }

    /**
     * The identities Bloomberg was asked to authorise, in order.
     */
    List<AuthOptions> authorisations() {
        return authorisations;
    }

    /**
     * The subscriptions Bloomberg was asked to start, one per security: the count the acceptance of one subscription
     * per security is read from.
     */
    List<com.bloomberglp.blpapi.Subscription> subscribed() {
        return subscribed;
    }

    /**
     * The subscriptions Bloomberg was asked to resend under the correlation id it already knows them by, in order,
     * each with the fields it was enlarged to.
     */
    List<com.bloomberglp.blpapi.Subscription> resubscribed() {
        return resubscribed;
    }

    List<CorrelationID> unsubscribed() {
        return unsubscribed;
    }

    /**
     * The correlation id Bloomberg was given for a security, so a test can push messages back for it.
     */
    CorrelationID correlationIdOf(String security) {
        return subscribed.stream()
                .filter(s -> s.subscriptionString().split("\\?", 0)[0].equals(security))
                .map(com.bloomberglp.blpapi.Subscription::correlationID)
                .findFirst()
                .orElseThrow(() -> new AssertionError(security + " is not subscribed; subscribed: " + subscribed));
    }
}
