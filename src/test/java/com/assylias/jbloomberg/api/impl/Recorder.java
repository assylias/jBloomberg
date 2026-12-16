package com.assylias.jbloomberg.api.impl;

import com.bloomberglp.blpapi.CorrelationID;
import com.bloomberglp.blpapi.Element;
import com.bloomberglp.blpapi.Event;
import com.bloomberglp.blpapi.EventQueue;
import com.bloomberglp.blpapi.Message;
import com.bloomberglp.blpapi.Name;
import com.bloomberglp.blpapi.Request;
import com.bloomberglp.blpapi.Schema;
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
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

/**
 * Asks Bloomberg a question the recordings do not answer yet and writes what it says, so that a run with
 * {@code -Precord} is its own recorder.
 * <p>
 * The library never sees any of this. It builds its request on the service the double gave it, built from an extract;
 * the recorder copies what the library wrote onto a request of the terminal's own service and sends that on its
 * own session, on a queue and a correlation id of its own, and drains the queue until Bloomberg has finished. The
 * exchange is written as a pair of files, the raw one and the {@link Sanitiser sanitised} copy that is committed, and
 * the sanitised recording is what the double then delivers, so a test sees the same answer whether it was recorded
 * now or replayed from a file.
 * <p>
 * What Bloomberg refuses is recorded like anything else: a {@code RequestFailure} on a {@code REQUEST_STATUS} event
 * ends the exchange and is written, so replaying the file fails the same way. Silence is not: a request Bloomberg has
 * not finished answering within {@link #LIMIT} fails the test rather than leaving a recording of nothing behind. A
 * request the real service refuses while it is being built, an element name its schema does not know, throws where it
 * is written and never reaches the recorder, which is what a consumer would see.
 * <p>
 * A subscription is recorded the same way, with the terminal's own subscription in place of the request: the same
 * subscription string is subscribed to on the real session under a correlation id of the recorder's own, everything
 * Bloomberg sends for it is kept until {@link #MESSAGES} messages or {@link #SUBSCRIPTION_LIMIT} have gone by, the
 * subscription is dropped and the message that ends it is kept too. Silence is a recording here, since an instrument
 * that is not trading says nothing and that is worth seeing in the file. A session-level sequence is recorded from
 * the events its collector saw, since no call of this class produces it.
 */
final class Recorder {

    /**
     * The slot every message of a request recording is addressed to; replay resolves it to the correlation id of the
     * call being answered.
     */
    private static final String REQUEST_SLOT = "request";

    private static final String REQUEST_FAILURE = "RequestFailure";

    /**
     * The services of the operations {@link RequestName} does not name, which a caller reaches through the
     * any-request path and a recorder therefore has to be told about.
     */
    private static final Map<String, String> OTHER_SERVICES = Map.of("instrumentListRequest", "//blp/instruments");

    private static final String SUBSCRIPTION_TERMINATED = "SubscriptionTerminated";

    /**
     * The names of the session recordings, which answer no request and are therefore named after themselves: the
     * events a session emits when it starts, when it is started against a port nothing listens on, when it is started
     * against a terminal nobody is logged in to, and when a service that does not exist is opened.
     */
    static final String SESSION_STARTED = "started";
    static final String SESSION_STARTUP_FAILURE = "startup-failure-on-a-closed-port";
    static final String SESSION_TERMINAL_NOT_LOGGED_IN = "manual-terminal-not-logged-in";
    static final String SERVICE_NOT_OPENED = "service-that-does-not-exist";

    /**
     * How long Bloomberg is given to finish answering one request.
     */
    private static final Duration LIMIT = Duration.ofMinutes(2);

    /**
     * How much of a subscription is kept: whichever of the two comes first, then the message that ends it.
     */
    private static final int MESSAGES = 20;
    private static final Duration SUBSCRIPTION_LIMIT = Duration.ofSeconds(5);
    private static final Duration TERMINATION_LIMIT = Duration.ofSeconds(5);

    /**
     * Where a recorder sends: one Bloomberg session, its services by uri, a queue per request, and the routing of
     * subscription messages to whoever is recording them. The real one is {@link DesktopTerminal}; a test of the
     * recorder itself puts its own stand-in here, which is also how the mechanism is exercised on a machine with no
     * terminal.
     */
    interface Terminal {

        Session session();

        /**
         * The service of that uri, opened if it is not open yet.
         */
        Service service(String uri);

        /**
         * A queue for one request, on which its own events arrive.
         */
        EventQueue queue();

        /**
         * Sends the subscription status and data messages of that correlation id to the collector until it is
         * {@link #forget forgotten}. Registering comes before subscribing, so that nothing Bloomberg sends between
         * the two is lost.
         */
        void collect(CorrelationID correlationId, Collector collector);

        /**
         * Stops routing that correlation id anywhere.
         */
        void forget(CorrelationID correlationId);
    }

    /**
     * What one subscription's messages are handed to, on Bloomberg's dispatcher thread.
     */
    interface Collector {

        /**
         * @param type     the type of the event they arrived on
         * @param messages the messages of that event addressed to this collector, in order
         */
        void onMessages(Event.EventType type, List<Message> messages);
    }

    /**
     * Where a recording goes when no run asked for one: a test that records in a mode it chose itself writes here
     * when the JVM was not started with {@code -Precord}, so that only a run that asked to record writes what is
     * committed.
     */
    static final Path RAW_BY_TESTS = Path.of("build", "recorded-by-tests", "raw");
    static final Path RECORDED_BY_TESTS = Path.of("build", "recorded-by-tests", "recorded");

    /**
     * Where the recordings of a run by hand go when it did not see the state it was started to record.
     */
    static final Path RAW_BY_HAND = Path.of("build", "recorded-by-hand", "raw");
    static final Path RECORDED_BY_HAND = Path.of("build", "recorded-by-hand", "recorded");

    private final Terminal terminal;
    private final Path rawRoot;
    private final Path recordedRoot;

    /**
     * @param rawRoot      where the raw recordings go
     * @param recordedRoot where the sanitised recordings go, and where the double looks for them
     */
    Recorder(Terminal terminal, Path rawRoot, Path recordedRoot) {
        this.terminal = terminal;
        this.rawRoot = rawRoot;
        this.recordedRoot = recordedRoot;
    }

    /**
     * A recorder on that terminal writing where this run may: into the committed folders when the JVM was started
     * with {@code -Precord}, which is the run that asked for the recordings it makes, and under
     * {@link #RECORDED_BY_TESTS} when it was not.
     */
    static Recorder writingWhereTheRunMay(Terminal terminal) {
        return RecordingMode.current() == RecordingMode.REPLAY
                ? new Recorder(terminal, RAW_BY_TESTS, RECORDED_BY_TESTS)
                : new Recorder(terminal, Recordings.RECORDED_RAW, Recordings.RECORDED_SOURCE);
    }

    /**
     * Where this recorder writes the sanitised recordings, which is where they are looked up.
     */
    Path recordedRoot() {
        return recordedRoot;
    }

    /**
     * Where this recorder writes the raw copies, with the values Bloomberg sent.
     */
    Path rawRoot() {
        return rawRoot;
    }

    /**
     * A request of the terminal's own service carrying everything the library wrote on the given one, which was
     * built from an extract: that is what is sent to Bloomberg.
     */
    private Request onTheTerminal(String operation, Request request) {
        String service = serviceOf(operation);
        if (service == null) {
            throw new AssertionError("Cannot record " + operation + ": no service is known for that operation");
        }
        Request real = terminal.service(service).createRequest(operation);
        copy(request.asElement(), real.asElement());
        return real;
    }

    private static void copy(Element from, Element to) {
        for (int i = 0; i < from.numElements(); i++) {
            Element child = from.getElement(i);
            Name name = child.name();
            if (child.isArray()) {
                Element array = to.getElement(name);
                for (int j = 0; j < child.numValues(); j++) {
                    if (child.datatype() == Schema.Datatype.SEQUENCE || child.datatype() == Schema.Datatype.CHOICE) {
                        copy(child.getValueAsElement(j), array.appendElement());
                    } else {
                        array.appendValue(child.getValueAsString(j));
                    }
                }
            } else if (child.datatype() == Schema.Datatype.SEQUENCE || child.datatype() == Schema.Datatype.CHOICE) {
                copy(child, to.getElement(name));
            } else if (!child.isNull()) {
                Schema.Datatype datatype = child.datatype();
                if (datatype == Schema.Datatype.DATE || datatype == Schema.Datatype.TIME
                        || datatype == Schema.Datatype.DATETIME) {
                    to.setElement(name, child.getValueAsDatetime());
                } else {
                    to.setElement(name, child.getValueAsString());
                }
            }
        }
    }

    /**
     * Sends the request to Bloomberg, writes the pair of files, and answers the sanitised recording, which is what
     * the test is given.
     */
    Recording record(String operation, Request request) {
        Request real = onTheTerminal(operation, request);
        Recording raw = new Recording(Recording.Kind.REQUEST, operation, serviceOf(operation), null,
                new Recording.Key(RequestKey.canonicalText(request), RequestKey.key(request)), Instant.now().toString(),
                VersionInfo.versionIdentifier(), false, Recording.Source.AUTOMATIC, null, exchange(operation, real));
        return write(raw, RequestKey.shortDescription(request), Recordings.keyHex(RequestKey.key(request)));
    }

    /**
     * Subscribes to the same subscription string on the terminal, keeps what Bloomberg sends until the bound is
     * reached, unsubscribes, keeps the message that ends the subscription, and writes the pair of files. The
     * recording is keyed by the subscription string itself, so a test that asks for the same security, fields and
     * options finds it whatever else it does.
     */
    Recording recordSubscription(String subscriptionString) {
        String hash = Recordings.hash(subscriptionString);
        Recording raw = new Recording(Recording.Kind.SUBSCRIPTION, null, null, subscriptionString,
                new Recording.Key(subscriptionString, hash), Instant.now().toString(),
                VersionInfo.versionIdentifier(), false, Recording.Source.AUTOMATIC, null,
                subscribe(subscriptionString));
        return write(raw, shortDescriptionOf(subscriptionString), Recordings.keyHex(hash));
    }

    /**
     * Subscribes to the first subscription string, keeps what Bloomberg sends until the bound is reached, resubscribes
     * the same correlation id to the enlarged one, keeps what Bloomberg sends for that until the bound is reached
     * again, unsubscribes and keeps the message that ends it.
     * <p>
     * The two strings are one exchange and are written as one file. A recording is keyed by its subscription string,
     * and there are two of those here, so this one is keyed by the name it is looked up under, as a manual recording
     * is: its subscription is the string that was subscribed and its note names the string it was enlarged to.
     */
    Recording recordResubscription(String name, String subscriptionString, String enlarged) {
        Resubscribed collected = resubscribe(subscriptionString, enlarged);
        Recording raw = new Recording(Recording.Kind.SUBSCRIPTION, null, null, subscriptionString,
                new Recording.Key(name, Recordings.hash(name)), Instant.now().toString(),
                VersionInfo.versionIdentifier(), false, Recording.Source.AUTOMATIC,
                "Subscribed to " + subscriptionString + ", then resubscribed under the same correlation id to "
                        + enlarged + " while it was open; the first " + collected.before()
                        + " messages are what arrived before the resubscribe", collected.events());
        return write(raw, name, Recordings.keyHex(Recordings.hash(name)));
    }

    /**
     * The messages of a subscription that was enlarged while it was open, and how many of them arrived before it was.
     */
    private record Resubscribed(List<Recording.Event> events, int before) {}

    /**
     * Everything the two subscriptions produced, in the order received: the status and data messages of the first,
     * then those of the enlarged one, then whatever Bloomberg sends once it is dropped.
     */
    private Resubscribed resubscribe(String subscriptionString, String enlarged) {
        CorrelationID correlationId = new CorrelationID();
        Collected collected = new Collected(slotOf(securityOf(subscriptionString)));
        SubscriptionList first = new SubscriptionList();
        first.add(new Subscription(subscriptionString, correlationId));
        SubscriptionList more = new SubscriptionList();
        more.add(new Subscription(enlarged, correlationId));
        terminal.collect(correlationId, collected);
        try {
            terminal.session().subscribe(first);
            collected.await(() -> collected.messages() >= MESSAGES, SUBSCRIPTION_LIMIT);
            int before = collected.messages();
            terminal.session().resubscribe(more);
            collected.await(() -> collected.messages() >= before + MESSAGES, SUBSCRIPTION_LIMIT);
            terminal.session().unsubscribe(more);
            collected.await(collected::isTerminated, TERMINATION_LIMIT);
            return new Resubscribed(collected.events(), before);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not resubscribe " + subscriptionString + " on Bloomberg", e);
        } finally {
            terminal.forget(correlationId);
        }
    }

    /**
     * Writes a session-level recording under the name it is looked up by: the events a session emitted while it was
     * being started, or while a service was being opened, as its caller collected them.
     */
    Recording recordSession(String name, List<Recording.Event> events) {
        Recording raw = new Recording(Recording.Kind.SESSION, null, null, null, null, Instant.now().toString(),
                VersionInfo.versionIdentifier(), false, Recording.Source.AUTOMATIC, null, List.copyOf(events));
        return write(raw, name, Recordings.keyHex(Recordings.hash(name)));
    }

    /**
     * Everything one subscription produced, in the order received: the status messages, the data messages up to the
     * bound, and whatever Bloomberg sends once the subscription is dropped.
     */
    private List<Recording.Event> subscribe(String subscriptionString) {
        CorrelationID correlationId = new CorrelationID();
        Collected collected = new Collected(slotOf(securityOf(subscriptionString)));
        SubscriptionList list = new SubscriptionList();
        list.add(new Subscription(subscriptionString, correlationId));
        terminal.collect(correlationId, collected);
        try {
            terminal.session().subscribe(list);
            collected.await(() -> collected.messages() >= MESSAGES, SUBSCRIPTION_LIMIT);
            terminal.session().unsubscribe(list);
            collected.await(collected::isTerminated, TERMINATION_LIMIT);
            return collected.events();
        } catch (IOException e) {
            throw new UncheckedIOException("Could not subscribe to " + subscriptionString + " on Bloomberg", e);
        } finally {
            terminal.forget(correlationId);
        }
    }

    /**
     * The slot the messages of a subscription are addressed to: one per security, since a recording holds one
     * security and replay resolves the slot to whatever correlation id the library subscribed with.
     */
    private static String slotOf(String security) {
        return "subscription:" + security;
    }

    /**
     * The security a subscription string names, which is everything before its fields and options.
     */
    private static String securityOf(String subscriptionString) {
        int options = subscriptionString.indexOf('?');
        return options < 0 ? subscriptionString : subscriptionString.substring(0, options);
    }

    /**
     * What a subscription is about, for the people who read file names: its security and its first two fields.
     */
    private static String shortDescriptionOf(String subscriptionString) {
        String security = securityOf(subscriptionString);
        int from = subscriptionString.indexOf("?fields=");
        if (from < 0) return security;
        String rest = subscriptionString.substring(from + "?fields=".length());
        int to = rest.indexOf('&');
        String[] fields = (to < 0 ? rest : rest.substring(0, to)).split(",");
        return security + "-" + String.join("+", List.of(fields).subList(0, Math.min(2, fields.length)));
    }

    /**
     * The messages of one subscription, converted where they arrive and counted so that the recorder knows when it
     * has enough.
     */
    private static final class Collected implements Collector {

        private final String slot;
        private final List<Recording.Event> events = new ArrayList<>();
        private int messages;
        private boolean terminated;

        Collected(String slot) {
            this.slot = slot;
        }

        @Override
        public synchronized void onMessages(Event.EventType type, List<Message> received) {
            List<Recording.Message> recorded = new ArrayList<>(received.size());
            for (Message message : received) {
                if (SUBSCRIPTION_TERMINATED.equals(message.messageType().toString())) terminated = true;
                try {
                    recorded.add(Recordings.of(message, id -> slot));
                } catch (RuntimeException e) {
                    System.out.println("[" + type + "] " + message.messageType()
                            + " could not be converted: " + e);
                }
            }
            if (recorded.isEmpty()) return;
            events.add(new Recording.Event(type.toString(), recorded));
            messages += recorded.size();
            notifyAll();
        }

        synchronized int messages() {
            return messages;
        }

        synchronized boolean isTerminated() {
            return terminated;
        }

        synchronized List<Recording.Event> events() {
            return List.copyOf(events);
        }

        /**
         * Waits for what the recorder is after, or for the limit, whichever comes first. A subscription that says
         * nothing is a recording of silence, which is what Bloomberg had to say.
         */
        synchronized void await(BooleanSupplier enough, Duration limit) {
            long deadline = System.nanoTime() + limit.toNanos();
            try {
                while (!enough.getAsBoolean()) {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) return;
                    wait(Math.max(1, remaining / 1_000_000));
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Everything the request produced, in the order received, each message addressed to the request slot.
     */
    private List<Recording.Event> exchange(String operation, Request request) {
        CorrelationID correlationId = new CorrelationID();
        EventQueue queue = terminal.queue();
        List<Recording.Event> events = new ArrayList<>();
        long deadline = System.nanoTime() + LIMIT.toNanos();
        try {
            terminal.session().sendRequest(request, queue, correlationId);
            while (true) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) throw silence(operation);
                Event event = queue.nextEvent(Math.max(1, remaining / 1_000_000));
                if (event == null || event.eventType() == Event.EventType.TIMEOUT) throw silence(operation);
                events.add(Recordings.of(event, id -> correlationId.equals(id) ? REQUEST_SLOT : null));
                if (isLast(event)) return events;
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Could not send " + operation + " to Bloomberg", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted while recording " + operation, e);
        }
    }

    private static AssertionError silence(String operation) {
        return new AssertionError("Bloomberg did not finish answering " + operation + " within " + LIMIT
                + "; nothing was recorded");
    }

    /**
     * Whether Bloomberg has finished: the RESPONSE that closes a response, or the {@code RequestFailure} that refuses
     * the request outright and is followed by nothing.
     */
    private static boolean isLast(Event event) {
        if (event.eventType() == Event.EventType.RESPONSE) return true;
        if (event.eventType() != Event.EventType.REQUEST_STATUS) return false;
        for (Message message : event) {
            if (REQUEST_FAILURE.equals(message.messageType().toString())) return true;
        }
        return false;
    }

    /**
     * Writes the pair. The library sends from several threads, for the chunks of a tick request and for a batch, so
     * two recordings can be finished at once; one writes at a time.
     */
    private synchronized Recording write(Recording raw, String shortDescription, String keyHex) {
        return write(rawRoot, recordedRoot, raw, shortDescription, keyHex);
    }

    /**
     * Writes the raw recording under the raw root and its sanitised copy under the recorded root, each at the
     * {@link Recordings#file} for its root, and answers the sanitised copy. This is the only way to write a recording,
     * and the sanitised file is written first, so a file with real values never exists without the file that is
     * committed in its place.
     */
    static Recording write(Path rawRoot, Path recordedRoot, Recording raw, String shortDescription, String keyHex) {
        Recording sanitised = Sanitiser.sanitise(raw);
        write(sanitised, Recordings.file(recordedRoot, sanitised, shortDescription, keyHex));
        write(raw, Recordings.file(rawRoot, raw, shortDescription, keyHex));
        return sanitised;
    }

    private static void write(Recording recording, Path file) {
        try {
            Path folder = file.getParent();
            if (folder != null) Files.createDirectories(folder);
            Files.writeString(file, RecordingWriter.toJson(recording), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot write " + file, e);
        }
    }

    /**
     * The service an operation belongs to, or null for an operation nothing here knows a service for.
     */
    private static @Nullable String serviceOf(String operation) {
        for (RequestName name : RequestName.values()) {
            if (name.toString().equals(operation)) return name.service().uri();
        }
        return OTHER_SERVICES.get(operation);
    }
}
