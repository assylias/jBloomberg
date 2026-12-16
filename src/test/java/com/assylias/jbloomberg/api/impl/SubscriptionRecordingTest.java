package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.BloombergSession;
import com.assylias.jbloomberg.api.SubscriptionEvent;
import com.assylias.jbloomberg.api.SubscriptionOptions;
import com.bloomberglp.blpapi.CorrelationID;
import com.bloomberglp.blpapi.Event;
import com.bloomberglp.blpapi.EventQueue;
import com.bloomberglp.blpapi.Service;
import com.bloomberglp.blpapi.Session;
import com.bloomberglp.blpapi.Subscription;
import com.bloomberglp.blpapi.SubscriptionList;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * Subscriptions recorded from the terminal and replayed from their files.
 * <p>
 * A subscription is keyed by the subscription string the library builds, security, fields and options, so a test
 * finds the recording of what it asked for whatever else it does. The terminal tests here write the recordings the
 * catalogue asks for: {@code ESA Index} with its three fields, a ticker Bloomberg does not know, a field it does not
 * know alongside good ones, and {@link #OPTION_OF_ITS_OWN}, which is what Bloomberg answers when it is asked what an
 * option beyond {@code interval} and {@code useGMT} does to a market data subscription.
 */
@Tag("unit")
@SuppressWarnings("deprecation")
public class SubscriptionRecordingTest {

    /**
     * An instrument that trades almost around the clock, so that a recording made outside the hours of a cash market
     * still carries data.
     */
    private static final String SECURITY = "ESA Index";

    /**
     * A ticker Bloomberg does not know. {@code XYZ Equity}, which the tests written before this recording used, is
     * now a listed security and starts a subscription like any other.
     */
    private static final String UNKNOWN_SECURITY = "ZZZZZZ Equity";

    /**
     * A second security recorded with the same fields, for the tests that watch more than one at a time.
     */
    private static final String OTHER_SECURITY = "SIE GY Equity";

    private static final String MARKET_DATA = "MarketDataEvents";

    /**
     * The subscription that was made once to find out what Bloomberg does with an option it does not know: the plain
     * subscription of {@code ESA Index} with one more {@code key=value} on its option string. No code builds this
     * string any more, so it is named here, next to the recording it is the key of.
     */
    private static final String OPTION_OF_ITS_OWN = "ESA Index?fields=LAST_PRICE,ASK,ASK_SIZE,TRADE_UPDATE_STAMP_RT,"
            + "BID_UPDATE_STAMP_RT,ASK_UPDATE_STAMP_RT,EVENT_TIME,TIME&useGMT&VWAP_START_TIME=9:30";

    /**
     * What one subscription of {@code ESA Index} was enlarged from and to, and the name the recording of that exchange
     * is looked up under: it holds two subscription strings, so neither of them can be its key.
     */
    static final String RESUBSCRIPTION = "esa-index-resubscribed-with-more-fields";
    static final List<String> ONE_FIELD = List.of("LAST_PRICE");
    static final List<String> MORE_FIELDS = List.of("LAST_PRICE", "ASK", "ASK_SIZE");

    /**
     * The fields of a subscription, as the record's components name them, with the types Bloomberg sends them with:
     * a price is a FLOAT64 and a size an INT32.
     */
    record Quote(@Nullable Double lastPrice, @Nullable Double ask, @Nullable Integer askSize) {}

    record Bid(@Nullable Double bid) {}

    record QuoteWithUnknownField(@Nullable Double lastPrice, @Nullable Double notAField) {}

    @TempDir
    Path folder;

    // ---- with a stand-in where the terminal is ---------------------------------------------------------------------

    /**
     * A subscription made in a recording run goes to Bloomberg with the string the library built, is kept until the
     * bound rather than until the time limit, is unsubscribed once, and is written as a pair of files that the same
     * double then replays.
     */
    @Test
    public void aSubscriptionIsKeptUntilTheBound_thenUnsubscribedOnce_andWritten() throws Exception {
        StandIn bloomberg = new StandIn();
        FakeTerminal terminal = new FakeTerminal(RecordingMode.MISSING,
                new Recorder(bloomberg, folder.resolve("recorded-raw"), folder.resolve("recorded")));

        Instant from = Instant.now();
        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of("ABC"), Bid.class, SubscriptionOptions.defaults(), e -> { });
        }
        Duration took = Duration.between(from, Instant.now());

        String subscriptionString = terminal.subscribed().get(0).subscriptionString();
        Path file = folder.resolve("recorded").resolve("subscription")
                .resolve(Recordings.fileName("ABC-BID",
                        Recordings.keyHex(Recordings.hash(subscriptionString))));
        assertTrue(Files.exists(file), file.toString());
        assertTrue(Files.exists(folder.resolve("recorded-raw").resolve("subscription").resolve(file.getFileName())),
                "the raw copy");

        Recording recording = Recordings.read(file);
        assertEquals(Recording.Kind.SUBSCRIPTION, recording.kind());
        assertEquals(subscriptionString, recording.subscription());
        assertEquals(subscriptionString, recording.key().text());
        assertEquals(Recording.Source.AUTOMATIC, recording.source());
        assertTrue(recording.sanitised());
        assertEquals(StandIn.MESSAGES + 1, messageTypes(recording).size(), "the messages of the bound and the last one");
        assertEquals("SubscriptionTerminated", messageTypes(recording).get(StandIn.MESSAGES));
        assertEquals(List.of("subscription:ABC"), slots(recording));
        assertTrue(took.compareTo(Duration.ofSeconds(5)) < 0, "the bound ended the capture, not the time limit: " + took);
        verify(bloomberg.session(), times(1)).unsubscribe(any(SubscriptionList.class));
    }

    // ---- against the terminal --------------------------------------------------------------------------------------

    /**
     * The catalogue's live subscription. Running this is how the recording of {@code ESA Index} is refreshed; the
     * instrument has to be trading for the file to carry data.
     * <p>
     * The first data message is the summary Bloomberg paints when a subscription starts, and it carries the fields
     * the instrument has values for at that moment rather than every field asked for: a subscribed field that has
     * not traded or been quoted yet arrives in a later message. So the three fields are looked for over the
     * recording, and the message each first appears in is printed.
     */
    @Test
    @Tag("requires-bloomberg")
    public void aLiveSubscriptionIsRecordedFromTheTerminal() {
        FakeTerminal terminal = new FakeTerminal(RecordingMode.ALL);
        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults(), e -> { });
        }

        Recording recording = read(terminal, SECURITY);
        report(recording);
        assertNotNull(firstMarketData(recording), "no data message arrived: " + messageTypes(recording));
        for (String field : List.of("LAST_PRICE", "ASK", "ASK_SIZE", "TIME", "EVENT_TIME")) {
            int message = firstMessageCarrying(recording, field);
            System.out.println(field + " first arrives in data message " + message + " as "
                    + datatypeOf(recording, field));
            assertTrue(message > 0, field + " is nowhere in the recording");
        }
    }

    /**
     * A second security with the same fields, so that a test about several securities at once has a recording for
     * each of them: a recording is keyed by the subscription string, which names the security, so one recording
     * never answers for two.
     */
    @Test
    @Tag("requires-bloomberg")
    public void aSecondSecurityIsRecordedFromTheTerminal() {
        FakeTerminal terminal = new FakeTerminal(RecordingMode.ALL);
        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of(OTHER_SECURITY), Quote.class, SubscriptionOptions.defaults(), e -> { });
        }

        Recording recording = read(terminal, OTHER_SECURITY);
        report(recording);
        assertNotNull(firstMarketData(recording), "no data message arrived: " + messageTypes(recording));
        assertTrue(firstMessageCarrying(recording, "LAST_PRICE") > 0, "no last price is anywhere in the recording");
    }

    /**
     * A ticker Bloomberg does not know, so that a test can deliver Bloomberg's own refusal.
     */
    @Test
    @Tag("requires-bloomberg")
    public void anUnknownSecurityIsRecordedFromTheTerminal() {
        FakeTerminal terminal = new FakeTerminal(RecordingMode.ALL);
        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of(UNKNOWN_SECURITY), Bid.class, SubscriptionOptions.defaults(), e -> { });
        }

        Recording recording = read(terminal, UNKNOWN_SECURITY);
        report(recording);
        assertTrue(messageTypes(recording).contains("SubscriptionFailure"), messageTypes(recording).toString());
    }

    /**
     * A field Bloomberg does not know, asked for alongside one it does: the subscription starts and the field is
     * listed among the exceptions of the start.
     */
    @Test
    @Tag("requires-bloomberg")
    public void anUnknownFieldIsRecordedFromTheTerminal() {
        FakeTerminal terminal = new FakeTerminal(RecordingMode.ALL);
        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of(SECURITY), QuoteWithUnknownField.class, SubscriptionOptions.defaults(), e -> { });
        }

        Recording recording = read(terminal, SECURITY);
        report(recording);
        assertTrue(messageTypes(recording).contains("SubscriptionStarted"), messageTypes(recording).toString());
    }

    /**
     * The plain subscription of {@code ESA Index} with an option Bloomberg does not document for market data, sent as
     * its string since no code of the library builds it.
     */
    @Test
    @Tag("requires-bloomberg")
    public void anOptionOfItsOwnIsRecordedFromTheTerminal() {
        Recording recording = Recorder.writingWhereTheRunMay(DesktopTerminal.SHARED)
                .recordSubscription(OPTION_OF_ITS_OWN);

        report(recording);
        assertEquals(OPTION_OF_ITS_OWN, recording.subscription());
        assertNotNull(firstMarketData(recording), "no data message arrived: " + messageTypes(recording));
    }

    /**
     * A subscription enlarged with more fields while it is open, which is what a second consumer of the same security
     * causes. Running this is how the recording is refreshed; it is one exchange and one file, keyed by its name
     * because it holds the subscription string it started with and the one it was enlarged to.
     */
    @Test
    @Tag("requires-bloomberg")
    public void aResubscriptionWithMoreFieldsIsRecordedFromTheTerminal() {
        Recorder recorder = Recorder.writingWhereTheRunMay(DesktopTerminal.SHARED);
        String narrow = subscriptionStringOf(SECURITY, ONE_FIELD);
        String enlarged = subscriptionStringOf(SECURITY, MORE_FIELDS);

        Recording recording = recorder.recordResubscription(RESUBSCRIPTION, narrow, enlarged);

        System.out.println("note: " + recording.note());
        report(recording);
        assertEquals(narrow, recording.subscription());
        assertNotNull(firstMarketData(recording), "no data message arrived: " + messageTypes(recording));
        assertTrue(messageTypes(recording).contains("SubscriptionStarted"), messageTypes(recording).toString());
    }

    /**
     * The subscription string of a security and those fields with the time stamp fields after them, as the library
     * wrote it when the subscriptions were recorded: what a recording is keyed by.
     */
    static String subscriptionStringOf(String security, List<String> fields) {
        return new Subscription(security, Recordings.withRecordedTimeFields(fields),
                Subscriptions.options(SubscriptionOptions.defaults()), new CorrelationID()).subscriptionString();
    }

    // ---- replay ------------------------------------------------------------------------------------------------------

    /**
     * What Bloomberg does with an option of its own on a market data subscription, from the recording that was made to
     * find out: the security and fields of the plain recording, with {@code VWAP_START_TIME=9:30} added to the option
     * string. Bloomberg started the subscription, named no exception, failed nothing and sent the data it sends
     * without the option. Nothing it said or sent shows the option reached anything, which is why
     * {@link SubscriptionOptions} lets a consumer set none.
     */
    @Test
    public void bloombergSaysNothingAboutASubscriptionOptionItDoesNotKnow() {
        Path file = file(Recordings.RECORDED, OPTION_OF_ITS_OWN);
        assertNotNull(file, "no recording of " + OPTION_OF_ITS_OWN);
        Recording recording = Recordings.read(file);

        assertEquals(OPTION_OF_ITS_OWN, recording.subscription());
        assertTrue(messageTypes(recording).contains("SubscriptionStarted"), messageTypes(recording).toString());
        assertFalse(messageTypes(recording).contains("SubscriptionFailure"), messageTypes(recording).toString());
        assertEquals(List.of(), exceptionsOfTheStart(recording), "Bloomberg named no exception");
        assertNotNull(firstMarketData(recording), "no data arrived: " + messageTypes(recording));
    }

    /**
     * What Bloomberg does when an open subscription is resubscribed with more fields, from the recording of one.
     * <p>
     * It starts a second stream under the correlation id it already knows, stops the first, serves the subscription
     * from the second and paints the whole summary again. So the existing consumer loses nothing and hears no
     * failure: the eleven messages it had received are followed by a fresh initial paint of four, then by the
     * updates of the enlarged subscription, and the streams stopping and starting again both say a resubscription is
     * the reason, which is how the session tells them from the pair a failover sends.
     */
    @Test
    public void aResubscriptionSwapsTheStreamAndPaintsTheSummaryAgain() {
        Recording recording = Recordings.read(named(RESUBSCRIPTION));

        assertEquals(subscriptionStringOf(SECURITY, ONE_FIELD), recording.subscription());
        List<String> expected = new ArrayList<>(List.of("SubscriptionStarted", "SubscriptionStreamsActivated"));
        expected.addAll(Collections.nCopies(11, MARKET_DATA));
        expected.addAll(List.of("SubscriptionStarted", "SubscriptionStreamsDeactivated",
                "SubscriptionStreamsActivated"));
        expected.addAll(Collections.nCopies(20, MARKET_DATA));
        expected.add("SubscriptionTerminated");
        assertEquals(expected, messageTypes(recording));
        assertEquals(List.of("Subscriber made a subscription", "Subscriber made a subscription",
                        "Subscriber made a resubscription", "Subscriber made a resubscription",
                        "Subscriber made a resubscription"),
                reasonsOfTheStatusMessages(recording), "what Bloomberg says the streams messages are the consequence of");
        assertEquals(List.of(), exceptionsOfTheStart(recording), "Bloomberg refused no field either time");
        for (int message = 12; message <= 15; message++) {
            assertEquals("INITPAINT", subtypeOfDataMessage(recording, message),
                    "data message " + message + " is part of the summary painted after the resubscribe");
        }
    }

    /**
     * The reason of each subscription status message that carries one as a string. A failure's reason is an error
     * rather than a string, and is left out.
     */
    private static List<String> reasonsOfTheStatusMessages(Recording recording) {
        return recording.events().stream()
                .flatMap(event -> event.messages().stream())
                .flatMap(message -> children(message.element()).stream())
                .filter(child -> child.name().equals("reason") && child.value() != null)
                .map(child -> ((Recording.Text) java.util.Objects.requireNonNull(child.value())).text())
                .toList();
    }

    /**
     * The subtype of the n-th data message of a recording, counting from one, which says whether Bloomberg was
     * painting a summary or reporting an event.
     */
    private static String subtypeOfDataMessage(Recording recording, int message) {
        int seen = 0;
        for (Recording.Event event : recording.events()) {
            for (Recording.Message data : event.messages()) {
                if (!MARKET_DATA.equals(data.messageType())) continue;
                if (++seen != message) continue;
                return children(data.element()).stream()
                        .filter(child -> child.name().equals("MKTDATA_EVENT_SUBTYPE"))
                        .map(child -> ((Recording.Text) java.util.Objects.requireNonNull(child.value())).text())
                        .findFirst()
                        .orElse("nothing");
            }
        }
        return "no such message";
    }

    /**
     * The refusal a consumer sees for an unknown ticker is the one Bloomberg sent, category, code and description
     * included.
     */
    @Test
    public void anUnknownSecurityIsRefusedWithBloombergsOwnReason() throws Exception {
        FakeTerminal terminal = new FakeTerminal();
        List<SubscriptionEvent<Bid>> events = new CopyOnWriteArrayList<>();
        CountDownLatch received = new CountDownLatch(2);

        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of(UNKNOWN_SECURITY), Bid.class, SubscriptionOptions.defaults(), e -> {
                events.add(e);
                received.countDown();
            });
            terminal.pushRecordedStatus(terminal.correlationIdOf(UNKNOWN_SECURITY), "SubscriptionFailure");

            assertTrue(received.await(5, TimeUnit.SECONDS));
            SubscriptionEvent.Failed<Bid> failed = (SubscriptionEvent.Failed<Bid>) events.get(1);
            assertEquals(UNKNOWN_SECURITY, failed.security());
            assertEquals("BAD_SEC", failed.error().category());
            assertTrue(failed.error().message().contains("Unknown/Invalid Security"), failed.error().message());
        }
    }

    /**
     * A field Bloomberg refused is reported to the consumer with the reason Bloomberg gave, and the subscription
     * keeps running.
     */
    @Test
    public void anUnknownFieldIsRejectedWithBloombergsOwnReason() {
        FakeTerminal terminal = new FakeTerminal();
        try (BloombergSession session = terminal.connect()) {
            com.assylias.jbloomberg.api.Subscription<QuoteWithUnknownField> subscription = session.subscribe(
                    List.of(SECURITY), QuoteWithUnknownField.class, SubscriptionOptions.defaults(), e -> { });
            terminal.pushRecordedStatus(terminal.correlationIdOf(SECURITY), "SubscriptionStarted");

            assertEquals(1, subscription.rejectedFields().size(), subscription.rejectedFields().toString());
            assertEquals("NOT_A_FIELD", subscription.rejectedFields().get(0).field().name());
            assertEquals("BAD_FLD", subscription.rejectedFields().get(0).category());
            assertTrue(subscription.securities().contains(SECURITY), "still subscribed");
        }
    }

    /**
     * A subscription with no recording says how to record it, as a request with none does.
     */
    @Test
    public void aSubscriptionWithNoRecordingNamesTheCommandThatRecordsIt() {
        FakeTerminal terminal = new FakeTerminal(RecordingMode.REPLAY);
        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of("ABC"), Bid.class, SubscriptionOptions.defaults(), e -> { });
            CorrelationID id = terminal.correlationIdOf("ABC");
            AssertionError e = assertThrows(AssertionError.class,
                    () -> terminal.pushRecordedStatus(id, "SubscriptionFailure"));
            assertEquals("No recorded subscription for " + terminal.subscribed().get(0).subscriptionString()
                    + ". Run ./gradlew test -Precord=missing on a machine with a Bloomberg terminal.", e.getMessage());
        }
    }

    // ---- helpers -----------------------------------------------------------------------------------------------------

    /**
     * What the double has just recorded for that security, read from the folder it recorded into: the committed one
     * in a run started with {@code -Precord}, and a folder under {@code build} otherwise.
     */
    private static Recording read(FakeTerminal terminal, String security) {
        String subscriptionString = subscriptionStringOf(terminal, security);
        Path file = file(terminal.recordedRoot(), subscriptionString);
        if (file == null) throw new AssertionError("Nothing was recorded for " + subscriptionString);
        return Recordings.read(file);
    }

    private static String subscriptionStringOf(FakeTerminal terminal, String security) {
        return terminal.subscribed().stream()
                .map(Subscription::subscriptionString)
                .filter(s -> s.split("\\?", 0)[0].equals(security))
                .findFirst()
                .orElseThrow(() -> new AssertionError(security + " was never subscribed"));
    }

    /**
     * The subscription recording looked up by its name rather than by a subscription string.
     */
    private static Path named(String name) {
        Path file = Recordings.find(Recordings.folder(Recordings.RECORDED, Recording.Kind.SUBSCRIPTION),
                Recordings.keyHex(Recordings.hash(name)));
        if (file == null) throw new AssertionError("No subscription recording named " + name);
        return file;
    }

    private static @Nullable Path file(Path root, String subscriptionString) {
        return Recordings.find(Recordings.folder(root, Recording.Kind.SUBSCRIPTION),
                Recordings.keyHex(Recordings.hash(subscriptionString)));
    }

    /**
     * Prints what was recorded, so that a recording run leaves the observation on the console: the messages in order,
     * every status message as a tree, and the fields and datatypes of the first data message, which is what the tests
     * that replay it can rely on.
     */
    private static void report(Recording recording) {
        System.out.println("subscription: " + recording.subscription());
        System.out.println("messages: " + messageTypes(recording));
        for (Recording.Event event : recording.events()) {
            for (Recording.Message message : event.messages()) {
                if (MARKET_DATA.equals(message.messageType())) continue;
                System.out.println(event.type() + ":");
                print(message.element(), "  ");
            }
        }
        Recording.Message data = firstMarketData(recording);
        if (data == null) {
            System.out.println("no data message arrived");
            return;
        }
        System.out.println("the first data message:");
        print(data.element(), "  ");
    }

    private static void print(Recording.Element node, String indent) {
        System.out.println(indent + node.name() + " " + node.datatype() + (node.array() ? "[]" : "")
                + (node.isNull() ? " (null)" : "") + (node.value() == null ? "" : " = " + node.value()));
        for (Recording.Element child : children(node)) print(child, indent + "  ");
    }

    private static Recording.@Nullable Message firstMarketData(Recording recording) {
        for (Recording.Event event : recording.events()) {
            for (Recording.Message message : event.messages()) {
                if (MARKET_DATA.equals(message.messageType())) return message;
            }
        }
        return null;
    }

    private static List<Recording.Element> children(Recording.Element node) {
        if (node.children() != null) return node.children();
        return node.values() == null ? List.of() : node.values();
    }

    /**
     * Which data message of the recording first carries a field, counting from one, or zero when none does.
     */
    private static int firstMessageCarrying(Recording recording, String field) {
        int message = 0;
        for (Recording.Event event : recording.events()) {
            for (Recording.Message data : event.messages()) {
                if (!MARKET_DATA.equals(data.messageType())) continue;
                message++;
                if (children(data.element()).stream().anyMatch(child -> child.name().equals(field))) return message;
            }
        }
        return 0;
    }

    /**
     * The datatype a field was recorded with, which is what Bloomberg sends for it.
     */
    private static String datatypeOf(Recording recording, String field) {
        return recording.events().stream()
                .flatMap(event -> event.messages().stream())
                .filter(message -> MARKET_DATA.equals(message.messageType()))
                .flatMap(message -> children(message.element()).stream())
                .filter(child -> child.name().equals(field))
                .map(Recording.Element::datatype)
                .findFirst()
                .orElse("nothing");
    }

    /**
     * What the start of a subscription says Bloomberg refused, which is empty when it refused nothing.
     */
    private static List<Recording.Element> exceptionsOfTheStart(Recording recording) {
        return recording.events().stream()
                .flatMap(event -> event.messages().stream())
                .filter(message -> "SubscriptionStarted".equals(message.messageType()))
                .flatMap(message -> children(message.element()).stream())
                .filter(child -> child.name().equals("exceptions"))
                .flatMap(child -> children(child).stream())
                .toList();
    }

    private static List<String> messageTypes(Recording recording) {
        List<String> types = new ArrayList<>();
        for (Recording.Event event : recording.events()) {
            for (Recording.Message message : event.messages()) types.add(message.messageType());
        }
        return types;
    }

    private static List<String> slots(Recording recording) {
        return recording.events().stream()
                .flatMap(event -> event.messages().stream())
                .map(Recording.Message::correlationSlot)
                .distinct()
                .toList();
    }

    /**
     * A terminal that answers a subscription with a fixed number of messages and ends it when it is unsubscribed, so
     * that what the recorder does with a subscription is checked without Bloomberg.
     */
    private static final class StandIn implements Recorder.Terminal {

        /**
         * As many messages as the recorder keeps, so that the bound is what ends the capture.
         */
        static final int MESSAGES = 20;

        private final Session session = mock(Session.class);
        private final Map<CorrelationID, Recorder.Collector> collectors = new ConcurrentHashMap<>();

        StandIn() {
            try {
                doAnswer(invocation -> {
                    for (Subscription s : invocation.<SubscriptionList>getArgument(0)) started(s.correlationID());
                    return null;
                }).when(session).subscribe(any(SubscriptionList.class));
                doAnswer(invocation -> {
                    for (Subscription s : invocation.<SubscriptionList>getArgument(0)) terminated(s.correlationID());
                    return null;
                }).when(session).unsubscribe(any(SubscriptionList.class));
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        }

        private void started(CorrelationID id) {
            Recorder.Collector collector = collectors.get(id);
            if (collector == null) throw new AssertionError("Nothing collects " + id + ": it was subscribed first");
            collector.onMessages(Event.EventType.SUBSCRIPTION_STATUS,
                    List.of(Invented.message(Invented.seq("SubscriptionStarted").build(), id)));
            for (int i = 1; i < MESSAGES; i++) {
                collector.onMessages(Event.EventType.SUBSCRIPTION_DATA,
                        List.of(Invented.message(Invented.seq("MarketDataEvents").with(Invented.number("BID", i)).build(), id)));
            }
        }

        private void terminated(CorrelationID id) {
            Recorder.Collector collector = collectors.get(id);
            if (collector != null) {
                collector.onMessages(Event.EventType.SUBSCRIPTION_STATUS,
                        List.of(Invented.message(Invented.seq("SubscriptionTerminated").build(), id)));
            }
        }

        @Override
        public Session session() {
            return session;
        }

        @Override
        public Service service(String uri) {
            throw new UnsupportedOperationException("This stand-in answers subscriptions, not requests");
        }

        @Override
        public EventQueue queue() {
            throw new UnsupportedOperationException("This stand-in answers subscriptions, not requests");
        }

        @Override
        public void collect(CorrelationID correlationId, Recorder.Collector collector) {
            collectors.put(correlationId, collector);
        }

        @Override
        public void forget(CorrelationID correlationId) {
            collectors.remove(correlationId);
        }
    }
}
