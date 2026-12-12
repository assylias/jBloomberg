package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.SessionChange;
import com.assylias.jbloomberg.api.SessionState;
import com.bloomberglp.blpapi.CorrelationID;
import com.bloomberglp.blpapi.Datetime;
import com.bloomberglp.blpapi.Element;
import com.bloomberglp.blpapi.Event;
import com.bloomberglp.blpapi.Message;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Ported from {@code BloombergEventHandlerTest}.
 * <p>
 * Its request half (a parser registered by correlation id, messages routed to it, {@code noMoreMessages} on the last
 * event) has no equivalent: requests are pulled from their own event queue now, so the handler never sees one. What
 * remains is what only the handler can do: read session status, turn a subscription message into one whole
 * {@link SubscriptionMessage} rather than a field at a time, and report an identity's authorisation.
 * <p>
 * The session and subscription status messages are the ones Bloomberg sent, read from the recordings of a session
 * that started, of a session started against a port nothing listens on, of a session started against a terminal
 * nobody was logged in to, of a terminal logged out by hand and logged back in, and of the subscriptions of a good
 * security, of one with a field it refuses, of a ticker it does not know, and of one held open through that outage.
 * The handler is given them on events of this test's own making, since which event carries a message is delivery.
 */
@Tag("unit")
@SuppressWarnings("deprecation")
public class SessionHandlerTest {

    private static final String MARKET_DATA = "MarketDataEvents";
    private static final String MARKET_DATA_SERVICE = "//blp/mktdata";

    /**
     * The session sequence recorded by logging a terminal out by hand and back in, with blpapi's restart on.
     */
    private static final String OUTAGE_WITH_RESTART = OutageRecording.nameOf(OutageRecording.SESSION_NAME, true);

    /**
     * The subscription held open through that outage, and the one that was resubscribed with more fields while it was
     * open: both carry the pair of streams messages, and they mean different things.
     */
    private static final String SUBSCRIPTION_THROUGH_THE_OUTAGE =
            OutageRecording.nameOf(OutageRecording.SUBSCRIPTION_NAME, true);
    private static final String RESUBSCRIPTION = SubscriptionRecordingTest.RESUBSCRIPTION;

    /**
     * A change the handler hands over: the new state and the reason Bloomberg gave, if any.
     */
    private record Change(SessionState state, SessionChange.@Nullable Reason reason) {}

    private final List<Change> changes = new ArrayList<>();
    private final List<SubscriptionMessage> messages = new ArrayList<>();
    private final List<CorrelationID> ids = new ArrayList<>();
    private final List<Authorising.Outcome> outcomes = new ArrayList<>();
    private final List<CorrelationID> authorisationIds = new ArrayList<>();
    private final AtomicReference<Throwable> failure = new AtomicReference<>();

    private final SessionHandler handler = new SessionHandler(
            (state, reason) -> changes.add(new Change(state, reason)),
            (id, message) -> {
                ids.add(id);
                messages.add(message);
            },
            (id, outcome) -> {
                authorisationIds.add(id);
                outcomes.add(outcome);
            },
            failure::set);

    // ---- what Bloomberg sent --------------------------------------------------------------------------------------

    /**
     * The events of the session sequence recorded under that name, as Bloomberg sent them.
     */
    private static List<Event> sessionEvents(String name) {
        List<Event> events = new ArrayList<>();
        for (Recording.Event event : recordedSession(name).events()) {
            events.add(Recordings.event(event, slot -> new CorrelationID()));
        }
        return events;
    }

    /**
     * The service status events of that recording naming that service, one event per message, as Bloomberg sent them.
     */
    private static List<Event> serviceStatusEvents(String name, String service) {
        List<Event> events = new ArrayList<>();
        for (Recording.Event event : recordedSession(name).events()) {
            if (!Event.EventType.SERVICE_STATUS.toString().equals(event.type())) continue;
            for (Recording.Message message : event.messages()) {
                if (!service.equals(Recordings.element(message.element()).getElementAsString("serviceName"))) continue;
                events.add(Recordings.event(new Recording.Event(event.type(), List.of(message)),
                        slot -> new CorrelationID()));
            }
        }
        return events;
    }

    private static Recording recordedSession(String name) {
        Path file = Recordings.find(Recordings.folder(Recordings.RECORDED, Recording.Kind.SESSION),
                Recordings.keyHex(Recordings.hash(name)));
        assertNotNull(file, "no session recording named " + name);
        return Recordings.read(file);
    }

    /**
     * Every message of that type in the recorded subscriptions, in file order.
     */
    private static List<Recording.Message> subscriptionMessages(String messageType) {
        List<Recording.Message> found = new ArrayList<>();
        Path folder = Recordings.folder(Recordings.RECORDED, Recording.Kind.SUBSCRIPTION);
        try (Stream<Path> files = Files.list(folder)) {
            for (Path file : files.sorted().toList()) {
                for (Recording.Event event : Recordings.read(file).events()) {
                    for (Recording.Message message : event.messages()) {
                        if (messageType.equals(message.messageType())) found.add(message);
                    }
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read the recorded subscriptions", e);
        }
        assertFalse(found.isEmpty(), "no recorded " + messageType);
        return found;
    }

    /**
     * Every message of that type in the subscription recording of that name, in the order recorded.
     */
    private static List<Recording.Message> subscriptionMessages(String recording, String messageType) {
        Path file = Recordings.find(Recordings.folder(Recordings.RECORDED, Recording.Kind.SUBSCRIPTION),
                Recordings.keyHex(Recordings.hash(recording)));
        assertNotNull(file, "no subscription recording named " + recording);
        List<Recording.Message> found = new ArrayList<>();
        for (Recording.Event event : Recordings.read(file).events()) {
            for (Recording.Message message : event.messages()) {
                if (messageType.equals(message.messageType())) found.add(message);
            }
        }
        assertFalse(found.isEmpty(), "no " + messageType + " in the recording " + recording);
        return found;
    }

    /**
     * The first recorded message of that type, addressed to the correlation id of this run.
     */
    private static Message subscriptionStatus(String messageType, CorrelationID id) {
        return Recordings.message(subscriptionMessages(messageType).get(0), slot -> id);
    }

    /**
     * A message of that type from the subscription recording of that name, addressed to the correlation id of this
     * run: how a test says which run a message comes from when several recordings carry the same name.
     *
     * @param message which one of that type, counting from zero, and from the end when it is negative
     */
    private static Message subscriptionStatus(String recording, String messageType, int message, CorrelationID id) {
        List<Recording.Message> found = subscriptionMessages(recording, messageType);
        return Recordings.message(found.get(message < 0 ? found.size() + message : message), slot -> id);
    }

    /**
     * The recorded {@code SubscriptionStarted} that lists refused fields, or the one that lists none.
     */
    private static Message started(boolean withRefusedFields, CorrelationID id) {
        for (Recording.Message message : subscriptionMessages("SubscriptionStarted")) {
            Element element = Recordings.element(message.element());
            if (element.getElement("exceptions").numValues() > 0 == withRefusedFields) {
                return Recordings.message(message, slot -> id);
            }
        }
        throw new AssertionError("No recorded SubscriptionStarted "
                + (withRefusedFields ? "listing a refused field" : "without a refused field"));
    }

    private static Event event(Event.EventType type, Message... messages) {
        return Recordings.event(type, List.of(messages));
    }

    /**
     * Every data message of the recorded subscriptions, in file order.
     */
    private static List<Recording.Message> dataMessages() {
        return subscriptionMessages(MARKET_DATA);
    }

    private static List<Recording.Element> fieldsOf(Recording.Message message) {
        List<Recording.Element> children = message.element().children();
        return children == null ? List.of() : children;
    }

    private static List<String> namesOf(Recording.Message message) {
        return fieldsOf(message).stream().map(Recording.Element::name).toList();
    }

    /**
     * The first recorded data message that carries every one of the fields it must and none of the fields it must
     * not.
     */
    private static Recording.Message data(List<String> carries, List<String> without) {
        for (Recording.Message message : dataMessages()) {
            if (namesOf(message).containsAll(carries) && Collections.disjoint(namesOf(message), without)) {
                return message;
            }
        }
        throw new AssertionError("No recorded data message carries " + carries + " without carrying " + without);
    }

    private static Recording.Message dataCarrying(String... fields) {
        return data(List.of(fields), List.of());
    }

    /**
     * The first recorded data message in which Bloomberg sent a field with no value.
     */
    private static Recording.Message dataWithAFieldWithoutAValue() {
        for (Recording.Message message : dataMessages()) {
            if (fieldsOf(message).stream().anyMatch(Recording.Element::isNull)) return message;
        }
        throw new AssertionError("No recorded data message has a field without a value");
    }

    /**
     * The names of the fields a message has a value for, in the order Bloomberg sent them.
     */
    private static List<String> namesWithAValue(Recording.Message message) {
        return fieldsOf(message).stream().filter(field -> !field.isNull()).map(Recording.Element::name).toList();
    }

    /**
     * The same message with the values a test chose substituted into it.
     */
    private static Recording.Message substituted(Recording.Message message, Consumer<Substitution> values) {
        return Substitution.apply(oneMessage(message), values).events().get(0).messages().get(0);
    }

    /**
     * The same message with only the fields Bloomberg sent no value for.
     */
    private static Recording.Message withoutTheFieldsThatHaveAValue(Recording.Message message) {
        Recording.Element element = message.element();
        return new Recording.Message(message.messageType(), message.topic(), message.correlationSlot(),
                new Recording.Element(element.name(), element.datatype(), false, false, null,
                        fieldsOf(message).stream().filter(Recording.Element::isNull).toList(), null));
    }

    private static Recording oneMessage(Recording.Message message) {
        return new Recording(Recording.Kind.SUBSCRIPTION, null, null, null, null, "", "", true,
                Recording.Source.AUTOMATIC, null,
                List.of(new Recording.Event(Event.EventType.SUBSCRIPTION_DATA.toString(), List.of(message))));
    }

    // ---- session status -------------------------------------------------------------------------------------------

    @Test
    public void sessionStatusBecomesAState() {
        for (Event event : sessionEvents(Recorder.SESSION_STARTED)) handler.processEvent(event, null);

        assertEquals(List.of(SessionState.CONNECTION_UP, SessionState.STARTED), states());
        assertTrue(changes.stream().allMatch(change -> change.reason() == null),
                "Bloomberg gives no reason for a session that starts");
    }

    private List<SessionState> states() {
        return changes.stream().map(Change::state).toList();
    }

    /**
     * A connection that goes down and a session that ends are the other two states. They come from the recordings of
     * a terminal logged out by hand: with blpapi's restart on, the start, the outage and the connection coming back
     * once the user logged back in; with it off, the start, the outage and the session ending. Every event of a
     * recording goes through the handler, the service status of each service going down and coming back included.
     */
    @Test
    public void aConnectionGoingDownAndASessionEndingAreStatesToo() {
        for (Event event : sessionEvents(OUTAGE_WITH_RESTART)) handler.processEvent(event, null);

        assertEquals(List.of(SessionState.CONNECTION_UP, SessionState.STARTED, SessionState.CONNECTION_DOWN,
                SessionState.CONNECTION_UP), states());

        changes.clear();
        for (Event event : sessionEvents(OutageRecording.nameOf(OutageRecording.SESSION_NAME, false))) {
            handler.processEvent(event, null);
        }

        assertEquals(List.of(SessionState.CONNECTION_UP, SessionState.STARTED, SessionState.CONNECTION_DOWN,
                SessionState.TERMINATED), states());
    }

    /**
     * The same outage took each service down and brought it back. The market data service describes two of its parts
     * with sequences Bloomberg sends as null: those two messages are given to the handler as they were recorded, and
     * a service status changes no state.
     */
    @Test
    public void aServiceGoingDownAndComingBackChangesNoState() {
        List<Element> parts = new ArrayList<>();

        for (Event event : serviceStatusEvents(OUTAGE_WITH_RESTART, MARKET_DATA_SERVICE)) {
            for (Message message : event) {
                Element element = message.asElement();
                if (element.hasElement("servicePart")) parts.add(element.getElement("servicePart"));
            }
            handler.processEvent(event, null);
        }

        assertEquals(2, parts.size(), "the ServiceDown and the ServiceUp of the market data service");
        for (Element part : parts) {
            for (String name : List.of("publishing", "subscriberResolution")) {
                assertTrue(part.getElement(name).isNull(), name);
                assertEquals(0, part.getElement(name).numElements(), name);
                assertTrue(part.hasElement(name));
                assertFalse(part.hasElement(name, true), name);
            }
        }
        assertTrue(changes.isEmpty(), changes.toString());
    }

    /**
     * The reason Bloomberg gave for refusing the start is passed on whole, source and all, so that whoever is told the
     * session is terminated is told why.
     */
    @Test
    public void aStartupFailureTerminatesTheSessionAndSaysWhy() {
        for (Event event : sessionEvents(Recorder.SESSION_TERMINAL_NOT_LOGGED_IN)) handler.processEvent(event, null);

        assertEquals(List.of(SessionState.TERMINATED), states());
        SessionChange.Reason reason = changes.get(0).reason();
        assertNotNull(reason);
        assertEquals("BLPAPI", reason.source());
        assertEquals(-1, reason.code());
        assertEquals("IO_ERROR", reason.category());
        assertNull(reason.subcategory());
        assertEquals("Failed to finish connect. Connection refused: getsockopt", reason.description());
    }

    @Test
    public void aClosedPortIsRefusedAsAnIoError() {
        for (Event event : sessionEvents(Recorder.SESSION_STARTUP_FAILURE)) handler.processEvent(event, null);

        assertEquals(List.of(SessionState.TERMINATED), states());
        SessionChange.Reason reason = changes.get(0).reason();
        assertNotNull(reason);
        assertEquals("IO_ERROR", reason.category());
        assertEquals(-1, reason.code());
        assertEquals("Failed to finish connect. Connection refused: getsockopt", reason.description());
    }

    /**
     * Bloomberg ends a session with a reason that holds nothing, which is no reason at all.
     */
    @Test
    public void anEmptyReasonIsNoReason() {
        for (Event event : sessionEvents(OutageRecording.nameOf(OutageRecording.SESSION_NAME, false))) {
            handler.processEvent(event, null);
        }

        assertEquals(SessionState.TERMINATED, changes.get(changes.size() - 1).state());
        assertNull(changes.get(changes.size() - 1).reason());
    }

    @Test
    @Unrecorded("No terminal sent a session message the library does not handle; SessionClusterInfo is one blpapi "
            + "defines")
    public void anUnknownSessionMessageIsIgnored() {
        handler.processEvent(Invented.event(Event.EventType.SESSION_STATUS,
                Invented.message(Invented.seq("SessionClusterInfo").with(Invented.string("name", "cluster")).build())),
                null);

        assertTrue(changes.isEmpty());
    }

    // ---- subscription data ----------------------------------------------------------------------------------------

    /**
     * A message reaches the consumer whole, in the order Bloomberg wrote it, and the fields Bloomberg named without
     * sending a value are left out. The datatypes are the recorded ones: a price is a FLOAT64 and a size an INT32.
     */
    @Test
    public void aMessageKeepsItsFieldsAndTheirOrder() {
        CorrelationID id = new CorrelationID(1);
        Recording.Message incomplete = dataWithAFieldWithoutAValue();

        handler.processEvent(event(Event.EventType.SUBSCRIPTION_DATA,
                Recordings.message(incomplete, slot -> id),
                Recordings.message(dataCarrying("ASK", "ASK_SIZE"), slot -> id)), null);

        assertEquals(2, messages.size());
        assertEquals(List.of(id, id), ids);
        assertEquals(namesWithAValue(incomplete), new ArrayList<>(messages.get(0).fields().keySet()),
                "every field Bloomberg sent a value for, in the order it sent them");
        assertInstanceOf(Double.class, messages.get(1).fields().get("ASK"));
        assertInstanceOf(Integer.class, messages.get(1).fields().get("ASK_SIZE"));
    }

    @Test
    @Unrecorded("Bloomberg has never sent a data message in which it named every field and sent no value at all; "
            + "the message here is a recorded one with the fields that had a value taken out")
    public void aMessageWithNothingUsableIsNotForwarded() {
        handler.processEvent(event(Event.EventType.SUBSCRIPTION_DATA,
                Recordings.message(withoutTheFieldsThatHaveAValue(dataWithAFieldWithoutAValue()),
                        slot -> new CorrelationID(1))), null);

        assertTrue(messages.isEmpty());
    }

    /**
     * A field that holds only a time of day is read as one, in UTC since every subscription asks for {@code useGMT}.
     */
    @Test
    public void aTimeOfDayIsReadAsATimeOfDay() {
        Recording.Message timed = substituted(data(List.of("TIME"), List.of("TRADE_UPDATE_STAMP_RT",
                        "BID_UPDATE_STAMP_RT", "ASK_UPDATE_STAMP_RT")),
                fields -> fields.set("TIME", new Datetime(13, 30, 0, 0)));

        handler.processEvent(event(Event.EventType.SUBSCRIPTION_DATA,
                Recordings.message(timed, slot -> new CorrelationID(1))), null);

        assertEquals(OffsetTime.of(13, 30, 0, 0, ZoneOffset.UTC), messages.get(0).fields().get("TIME"));
    }

    // ---- subscription status --------------------------------------------------------------------------------------

    /**
     * A start is forwarded too, refusing nothing: it is how a resubscription's swap of streams is told from an outage.
     */
    @Test
    public void aSubscriptionFailureIsForwardedAndSoIsAPlainStart() {
        CorrelationID id = new CorrelationID(1);

        handler.processEvent(event(Event.EventType.SUBSCRIPTION_STATUS,
                started(false, id),
                subscriptionStatus("SubscriptionFailure", id)), null);

        assertEquals(2, messages.size());
        assertTrue(messages.get(0).started());
        assertFalse(messages.get(0).isRejection());
        SubscriptionMessage message = messages.get(1);
        assertTrue(message.isError());
        assertEquals("BAD_SEC", message.errorFor("XYZ Equity").category());
        assertEquals(2, message.errorFor("XYZ Equity").code());
        assertTrue(message.errorFor("XYZ Equity").message().contains("Unknown/Invalid Security"));
        assertEquals("XYZ Equity", message.errorFor("XYZ Equity").security(),
                "the security comes from the correlation id, not from the deprecated topicName()");
    }

    /**
     * A SubscriptionStarted that lists refused fields is forwarded as a rejection, not as a failure.
     */
    @Test
    public void aStartWithRefusedFieldsIsARejection() {
        handler.processEvent(event(Event.EventType.SUBSCRIPTION_STATUS, started(true, new CorrelationID(1))), null);

        assertEquals(1, messages.size());
        SubscriptionMessage message = messages.get(0);
        assertFalse(message.isError());
        assertTrue(message.isRejection());
        assertEquals("NOT_A_FIELD", message.rejections().get(0).fieldId());
        assertEquals("BAD_FLD", message.rejections().get(0).info().category());
    }

    /**
     * The streams messages that bracket an outage are news about the connection, not about the security: the
     * deactivation says the streams stopped serving the subscription, the activation that they are serving it again,
     * and neither is a failure.
     */
    @Test
    public void theStreamsStoppingAndResumingAreForwarded() {
        CorrelationID id = new CorrelationID(1);

        handler.processEvent(event(Event.EventType.SUBSCRIPTION_STATUS,
                subscriptionStatus(SUBSCRIPTION_THROUGH_THE_OUTAGE, "SubscriptionStreamsDeactivated", 0, id),
                subscriptionStatus(SUBSCRIPTION_THROUGH_THE_OUTAGE, "SubscriptionStreamsActivated", -1, id)), null);

        assertEquals(List.of(SubscriptionMessage.Streams.DEACTIVATED, SubscriptionMessage.Streams.ACTIVATED),
                messages.stream().map(SubscriptionMessage::streams).toList());
        assertFalse(messages.get(0).isError());
        assertFalse(messages.get(0).isRejection());
    }

    /**
     * The pair a resubscription sends is forwarded too, whatever reason Bloomberg words it with: what pairs it with
     * the resubscription is the correlation id the session resubscribed, which the subscriptions know and the handler
     * does not.
     */
    @Test
    public void theStreamsAResubscriptionSwapsAreForwardedWhateverTheirReason() {
        CorrelationID id = new CorrelationID(1);

        handler.processEvent(event(Event.EventType.SUBSCRIPTION_STATUS,
                subscriptionStatus(RESUBSCRIPTION, "SubscriptionStreamsDeactivated", 0, id),
                subscriptionStatus(RESUBSCRIPTION, "SubscriptionStreamsActivated", -1, id)), null);

        assertEquals(List.of(SubscriptionMessage.Streams.DEACTIVATED, SubscriptionMessage.Streams.ACTIVATED),
                messages.stream().map(SubscriptionMessage::streams).toList());
    }

    /**
     * The message that ends a subscription is a failure for its consumer, whatever ended it: the recording is of a
     * subscription the recorder dropped, which Bloomberg reports as cancelled.
     */
    @Test
    public void aTerminationIsAFailure() {
        handler.processEvent(event(Event.EventType.SUBSCRIPTION_STATUS,
                subscriptionStatus("SubscriptionTerminated", new CorrelationID(1))), null);

        assertTrue(messages.get(0).isError());
        assertEquals("CANCELLED", messages.get(0).errorFor("ABC").category());
        assertTrue(messages.get(0).errorFor("ABC").message().contains("Subscription cancelled"));
    }

    // ---- authorisation --------------------------------------------------------------------------------------------

    @Test
    @Unrecorded("A desktop terminal authorises no identity: an AuthorizationSuccess, an AuthorizationFailure and an "
            + "AuthorizationRevoked cannot be recorded from one")
    public void anAuthorisationOutcomeIsForwardedWithItsId() {
        CorrelationID id = new CorrelationID(7);
        Element failure = Invented.seq("AuthorizationFailure")
                .with(Invented.errorInfo("reason", "NO_AUTH", "INVALID_USER", 11, "User not found"))
                .build();

        handler.processEvent(Invented.event(Event.EventType.AUTHORIZATION_STATUS,
                Invented.message(Invented.seq("AuthorizationSuccess").build(), id),
                Invented.message(failure, id),
                Invented.message(Invented.seq("AuthorizationRevoked")
                        .with(Invented.errorInfo("reason", "NO_AUTH", "INVALID_DISPLAY", 103, "Not on the display")
                                .with(Invented.string("source", "AuthorizationManager")))
                        .build(), id),
                Invented.message(Invented.seq("Update")
                        .with(Invented.errorInfo("reason", "", "", 0, "Entitlements changed")).build(), id)), null);

        assertEquals(List.of(id, id, id, id), authorisationIds);
        assertNull(outcomes.get(0).error());
        assertEquals("NO_AUTH", outcomes.get(1).error().category());
        assertEquals("User not found", outcomes.get(1).error().message());
        assertTrue(outcomes.get(2).isRevocation());
        assertEquals("AuthorizationManager", outcomes.get(2).source());
        assertEquals(103, outcomes.get(2).error().code());
        assertTrue(outcomes.get(3).isUpdate());
    }

    /**
     * A refusal that gives no reason is a refusal of the authorisation all the same, whichever way it arrives.
     */
    @Test
    @Unrecorded("A desktop terminal authorises no identity: an AuthorizationFailure cannot be recorded from one")
    public void anAuthorisationFailureWithoutAReasonIsInTheCategoryOfAuthorisations() {
        CorrelationID id = new CorrelationID(9);

        handler.processEvent(Invented.event(Event.EventType.AUTHORIZATION_STATUS,
                Invented.message(Invented.seq("AuthorizationFailure").build(), id)), null);
        handler.processEvent(Invented.event(Event.EventType.RESPONSE,
                Invented.message(Invented.seq("AuthorizationFailure").build(), id)), null);

        assertEquals("NO_AUTH", outcomes.get(0).error().category());
        assertEquals("NO_AUTH", outcomes.get(1).error().category());
    }

    /**
     * A Server API authorisation request sent without a queue is answered on the handler, as a response or as a
     * request failure.
     */
    @Test
    @Unrecorded("A desktop terminal authorises no identity: the answer to an authorisation request cannot be recorded "
            + "from one")
    public void theAnswerToAnAuthorisationRequestIsForwardedWithItsId() {
        CorrelationID id = new CorrelationID(8);
        Element failure = Invented.seq("RequestFailure")
                .with(Invented.seq("reason")
                        .with(Invented.string("category", "CANCELLED"))
                        .with(Invented.string("description", "Request cancelled")))
                .build();

        handler.processEvent(Invented.event(Event.EventType.RESPONSE,
                Invented.message(Invented.seq("AuthorizationSuccess").build(), id)), null);
        handler.processEvent(Invented.event(Event.EventType.REQUEST_STATUS, Invented.message(failure, id)), null);

        assertEquals(List.of(id, id), authorisationIds);
        assertNull(outcomes.get(0).error());
        assertEquals("CANCELLED", outcomes.get(1).error().category());
        assertEquals("Request cancelled", outcomes.get(1).error().message());
    }

    // ---- failures -------------------------------------------------------------------------------------------------

    @Test
    public void aFailureInTheHandlerIsReportedNotLost() {
        Event broken = mock(Event.class);
        when(broken.eventType()).thenThrow(new IllegalStateException("boom"));

        handler.processEvent(broken, null);

        assertEquals("boom", failure.get().getMessage());
        assertFalse(messages.size() > 0);
    }

    /**
     * The JVM running out of memory or stack is not the handler's to hide: it reaches blpapi's thread as it would
     * any other.
     */
    @Test
    public void aVirtualMachineErrorIsNotSwallowed() {
        Event broken = mock(Event.class);
        when(broken.eventType()).thenThrow(new StackOverflowError("deep"));

        org.junit.jupiter.api.Assertions.assertThrows(StackOverflowError.class,
                () -> handler.processEvent(broken, null));
    }

    /**
     * An element that cannot be read is handed over as such, beside the fields that can, so that a consumer that
     * declares it learns its value did not reach it and one that does not loses nothing.
     */
    @Test
    @Unrecorded("Bloomberg has never sent a value that cannot be read; the recorded message here carries a trade "
            + "stamp that is a year on its own, which blpapi accepts")
    public void anElementThatCannotBeReadIsHandedOverAsSuch() {
        Recording.Message message = SubscriptionDataErrorTest.withElement(dataCarrying("ASK", "ASK_SIZE"),
                SubscriptionDataErrorTest.invalidDate("TRADE_UPDATE_STAMP_RT"));

        handler.processEvent(event(Event.EventType.SUBSCRIPTION_DATA,
                Recordings.message(message, slot -> new CorrelationID(1))), null);

        assertInstanceOf(SubscriptionMessage.Unreadable.class, messages.get(0).fields().get("TRADE_UPDATE_STAMP_RT"));
        assertInstanceOf(Double.class, messages.get(0).fields().get("ASK"));
    }

    /**
     * A message that cannot be handed over costs only itself: the next message of the same event still is.
     */
    @Test
    public void aMessageThatCannotBeHandedOverDoesNotLoseTheNextOne() {
        CorrelationID bad = new CorrelationID(1);
        CorrelationID good = new CorrelationID(2);
        List<CorrelationID> handed = new ArrayList<>();
        SessionHandler fragile = new SessionHandler((state, reason) -> {}, (id, message) -> {
            if (id.equals(bad)) throw new IllegalStateException("cannot take it");
            handed.add(id);
        }, (id, outcome) -> {}, e -> {});

        fragile.processEvent(event(Event.EventType.SUBSCRIPTION_DATA,
                Recordings.message(dataCarrying("ASK", "ASK_SIZE"), slot -> bad),
                Recordings.message(dataCarrying("ASK", "ASK_SIZE"), slot -> good)), null);

        assertEquals(List.of(good), handed);
    }
}
