package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.Bar;
import com.assylias.jbloomberg.api.BloombergSession;
import com.assylias.jbloomberg.api.Connection;
import com.assylias.jbloomberg.api.Field;
import com.assylias.jbloomberg.api.SessionChange;
import com.assylias.jbloomberg.api.SessionState;
import com.assylias.jbloomberg.api.Tick;
import com.assylias.jbloomberg.api.TickType;
import com.bloomberglp.blpapi.AuthOptions;
import com.bloomberglp.blpapi.CorrelationID;
import com.bloomberglp.blpapi.Datetime;
import com.bloomberglp.blpapi.Element;
import com.bloomberglp.blpapi.Event;
import com.bloomberglp.blpapi.EventHandler;
import com.bloomberglp.blpapi.EventQueue;
import com.bloomberglp.blpapi.Identity;
import com.bloomberglp.blpapi.Name;
import com.bloomberglp.blpapi.Request;
import com.bloomberglp.blpapi.Service;
import com.bloomberglp.blpapi.Session;
import com.bloomberglp.blpapi.SubscriptionList;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.function.Consumer;

/**
 * Bloomberg as the consumer fake sees it: a terminal that answers each request from a recorded response of that
 * operation carrying the values the consumer scripted.
 * <p>
 * The session in front of it is the real one, so parsing, override grouping, completion, conflation and
 * status handling are the production code. This decides only what Bloomberg says: which securities a response holds,
 * which fields it refuses, when a real-time message arrives and what the session state is. The shapes come from
 * {@link ScriptedShapes}; nothing here builds an element Bloomberg has not sent.
 */
public final class RecordedTerminal implements RecordedSession.Terminal {

    /**
     * The slot a recorded response is addressed to, resolved to the correlation id of the call being answered.
     */
    private static final String REQUEST_SLOT = "request";

    /**
     * The host the session says it starts to: nothing is connected to, and the name says so.
     */
    private static final Connection.Host NO_HOST = new Connection.Host("FakeBloombergSession", 8194);

    private final Session session = new RecordedSession(this);

    private final Set<String> known = ConcurrentHashMap.newKeySet();
    private final Map<String, Map<String, Object>> reference = new ConcurrentHashMap<>();
    private final Map<String, ScriptedShapes.Failed> securityErrors = new ConcurrentHashMap<>();
    private final Map<String, Map<String, ScriptedShapes.Refusal>> refusals = new ConcurrentHashMap<>();
    private final Map<String, Map<String, NavigableMap<LocalDate, Object>>> history = new ConcurrentHashMap<>();
    private final Map<String, List<Bar>> bars = new ConcurrentHashMap<>();
    private final Map<String, List<Tick>> ticks = new ConcurrentHashMap<>();
    private final Map<String, Field.Info> fieldInfos = new ConcurrentHashMap<>();
    private final Map<String, List<Map<String, Object>>> rawResponses = new ConcurrentHashMap<>();

    private final List<com.bloomberglp.blpapi.Subscription> subscribed = new CopyOnWriteArrayList<>();
    private final Set<String> everSubscribed = new CopyOnWriteArraySet<>();
    private final Object handling = new Object();
    private volatile @Nullable EventHandler handler;
    private volatile @Nullable DefaultSession connected;
    private volatile @Nullable SessionState sessionState;

    /**
     * A session over this terminal, started as a consumer's session is, whose state changes go to that listener.
     */
    public BloombergSession connect(Consumer<SessionChange> listener) {
        Connection connection = Connection.desktop().hosts(List.of(NO_HOST)).autoStartBbcomm(false)
                .connectTimeout(Duration.ofSeconds(5)).onStateChange(listener);
        DefaultSession session = Sessions.connect(connection, (options, eventHandler) -> {
            handler = eventHandler;
            return this.session;
        }, this::newQueue, (host, deadline) -> { });
        connected = session;
        return session;
    }

    /**
     * The fields a record type asks for, with their overrides, or none when the type is not one the session accepts,
     * which the session then says.
     */
    public static List<Field<?>> fieldsOf(Class<? extends Record> type) {
        try {
            return Records.fieldsOf(type);
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    // ---- what the consumer scripted -------------------------------------------------------------------------------

    /**
     * A value, or with null a valid field with no value, in place of whatever was scripted for that field.
     */
    public void reference(String security, String field, @Nullable Object value) {
        scripted(security);
        forget(refusals, security, field);
        if (value == null) {
            forget(reference, security, field);
        } else {
            reference.computeIfAbsent(security, s -> new ConcurrentHashMap<>()).put(field, value);
        }
    }

    public void securityError(String security, String category, String message) {
        securityErrors.put(security, new ScriptedShapes.Failed(category, message));
    }

    /**
     * Bloomberg's refusal of a field that does not apply to the security, in place of the value scripted for it.
     */
    public void notApplicable(String security, String field) {
        refuse(security, field, ScriptedShapes.Refusal.NOT_APPLICABLE);
    }

    /**
     * Bloomberg's refusal of a field it does not know, in place of the value scripted for it.
     */
    public void invalidField(String security, String field) {
        refuse(security, field, ScriptedShapes.Refusal.INVALID_FIELD);
    }

    /**
     * A refusal in place of the value scripted for that field. A history scripted for it is kept, and answers the
     * historical requests instead of the refusal.
     */
    private void refuse(String security, String field, ScriptedShapes.Refusal refusal) {
        scripted(security);
        forget(reference, security, field);
        refusals.computeIfAbsent(security, s -> new ConcurrentHashMap<>()).put(field, refusal);
    }

    /**
     * Values merged into the history scripted for that field. A refusal scripted for it is kept for the reference
     * requests.
     */
    public void history(String security, String field, Map<LocalDate, ?> values) {
        scripted(security);
        history.computeIfAbsent(security, s -> new ConcurrentHashMap<>())
                .computeIfAbsent(field, f -> new ConcurrentSkipListMap<>())
                .putAll(values);
    }

    public void bars(String security, List<Bar> scripted) {
        scripted(security);
        bars.put(security, List.copyOf(scripted));
    }

    public void ticks(String security, List<Tick> scripted) {
        scripted(security);
        ticks.put(security, List.copyOf(scripted));
    }

    public void fieldInfo(Field.Info info) {
        ScriptedShapes.checkDescribable(info);
        fieldInfos.put(Field.normalise(info.name()), info);
        fieldInfos.putIfAbsent(Field.normalise(info.mnemonic()), info);
    }

    public void responds(String operation, List<Map<String, Object>> messages) {
        ScriptedShapes.raw(operation, messages);
        rawResponses.put(operation, List.copyOf(messages));
    }

    /**
     * Whether a consumer said what an operation of its own answers with.
     */
    public boolean responds(String operation) {
        return rawResponses.containsKey(operation);
    }

    /**
     * The bars scripted for a security within a range, both ends included, in the order scripted.
     */
    public List<Bar> bars(String security, Instant from, Instant to) {
        List<Bar> served = new ArrayList<>();
        for (Bar bar : bars.getOrDefault(security, List.of())) {
            if (!bar.time().isBefore(from) && !bar.time().isAfter(to)) served.add(bar);
        }
        return served;
    }

    /**
     * A security something is scripted for is one Bloomberg knows, and no longer rejects.
     */
    private void scripted(String security) {
        known.add(security);
        securityErrors.remove(security);
    }

    private static void forget(Map<String, ? extends Map<String, ?>> scripts, String security, String field) {
        Map<String, ?> bySecurity = scripts.get(security);
        if (bySecurity != null) bySecurity.remove(field);
    }

    // ---- what the consumer pushes ---------------------------------------------------------------------------------

    /**
     * Delivers a recorded real-time message carrying those fields to every subscription of that security.
     */
    public void publish(String security, Map<String, ?> fields) {
        requireLive();
        List<com.bloomberglp.blpapi.Subscription> watching = watching(security);
        Set<String> asked = new LinkedHashSet<>();
        for (com.bloomberglp.blpapi.Subscription subscription : watching) {
            asked.addAll(fieldsOf(subscription));
        }
        Map<String, Object> values = new LinkedHashMap<>();
        fields.forEach((field, value) -> {
            String name = Field.normalise(field);
            if (!watching.isEmpty() && !asked.contains(name)) {
                throw new IllegalArgumentException("No subscription of " + security + " asked for " + field
                        + ": they asked for " + asked);
            }
            if (value == null) {
                throw new IllegalArgumentException(field + " has no value: a real-time message carries a field only "
                        + "with a value, so leave it out");
            }
            if (!ScriptedShapes.isMarketData(name)) {
                throw new IllegalArgumentException(field + " is not in the definition of //blp/mktdata that the test "
                        + "fixtures hold, so no real-time message can carry it");
            }
            values.put(name, value);
        });
        Recording.Element message = ScriptedShapes.marketData(values);
        for (com.bloomberglp.blpapi.Subscription subscription : watching) {
            send(Event.EventType.SUBSCRIPTION_DATA, new Recording.Message(message.name(), security, REQUEST_SLOT,
                    message), subscription.correlationID());
        }
    }

    /**
     * Fails every subscription of that security, as Bloomberg fails one it will not serve.
     */
    public void fail(String security, String category, String message) {
        requireLive();
        List<com.bloomberglp.blpapi.Subscription> watching = watching(security);
        Recording.Message failure = ScriptedShapes.subscriptionFailure(
                new ScriptedShapes.Failed(category, message));
        for (com.bloomberglp.blpapi.Subscription subscription : watching) {
            send(Event.EventType.SUBSCRIPTION_STATUS, failure, subscription.correlationID());
        }
    }

    /**
     * Delivers the session status message that puts a started session in that state.
     */
    public void state(SessionState state) {
        requireLive();
        if (state == SessionState.STARTING || state == SessionState.STARTED) {
            throw new IllegalArgumentException("A started session goes to CONNECTION_DOWN, CONNECTION_UP or "
                    + "TERMINATED: Bloomberg reports " + state + " only while a session starts");
        }
        announce(state);
    }

    private void requireLive() {
        if (sessionState == SessionState.TERMINATED) {
            throw new IllegalStateException("The session has terminated: Bloomberg says nothing more to it");
        }
    }

    /**
     * Delivers the session status message that puts the session in that state. The connection going down or coming
     * back is followed, as with Bloomberg, by the message that says each subscription's streams stopped or serve it
     * again.
     */
    private void announce(SessionState state) {
        announce(state, true);
    }

    /**
     * Delivers it as {@link #announce(SessionState)} does, waiting for the session to tell its listener and its
     * subscriptions' consumers only when asked to. A stop does not wait: blpapi's stop() hands its last events over and
     * returns, and the session tells them once the close that called the stop is over.
     */
    private void announce(SessionState state, boolean await) {
        Recording.Event event = ScriptedShapes.sessionStatus(state);
        sessionState = state;
        deliver(Recordings.event(event, slot -> new CorrelationID()), await);
        String streams = switch (state) {
            case CONNECTION_DOWN -> "SubscriptionStreamsDeactivated";
            case CONNECTION_UP -> "SubscriptionStreamsActivated";
            default -> null;
        };
        if (streams == null) return;
        Recording.Message message = ScriptedShapes.subscriptionStreams(streams);
        for (com.bloomberglp.blpapi.Subscription subscription : subscribed) {
            deliver(Recordings.event(new Recording.Event(Event.EventType.SUBSCRIPTION_STATUS.toString(),
                    List.of(message)), slot -> subscription.correlationID()), await);
        }
    }

    private void send(Event.EventType type, Recording.Message message, CorrelationID correlationId) {
        deliver(Recordings.event(new Recording.Event(type.toString(), List.of(message)), slot -> correlationId));
    }

    /**
     * Hands an event to the session, one at a time as Bloomberg's event thread does, and waits until every
     * subscription has passed on what it was given, so that what a consumer pushed has reached the code under test by
     * the time the push returns.
     */
    private void deliver(Event event) {
        deliver(event, true);
    }

    private void deliver(Event event, boolean await) {
        EventHandler eventHandler = handler;
        if (eventHandler == null) throw new IllegalStateException("No session is connected to this terminal");
        synchronized (handling) {
            eventHandler.processEvent(event, session);
        }
        DefaultSession open = connected;
        if (await && open != null) open.awaitDelivery();
    }

    /**
     * The open subscriptions of a security, spelt as the test spells it: none once its subscriptions have ended.
     */
    private List<com.bloomberglp.blpapi.Subscription> watching(String security) {
        if (!everSubscribed.contains(security)) {
            throw new IllegalArgumentException("No subscription was made to " + security + ": the securities "
                    + "subscribed to are " + everSubscribed);
        }
        List<com.bloomberglp.blpapi.Subscription> watching = new ArrayList<>();
        for (com.bloomberglp.blpapi.Subscription subscription : subscribed) {
            if (securityOf(subscription).equals(security)) watching.add(subscription);
        }
        return watching;
    }

    private static String securityOf(com.bloomberglp.blpapi.Subscription subscription) {
        return subscription.subscriptionString().split("\\?", 0)[0];
    }

    /**
     * The fields a subscription asked Bloomberg for.
     */
    private static List<String> fieldsOf(com.bloomberglp.blpapi.Subscription subscription) {
        String[] parts = subscription.subscriptionString().split("\\?", 2);
        return fieldsIn(parts.length > 1 ? parts[1] : "");
    }

    /**
     * The fields of a subscription string's options.
     */
    private static List<String> fieldsIn(String options) {
        for (String option : options.split("&", 0)) {
            if (option.startsWith("fields=")) return List.of(option.substring("fields=".length()).split(","));
        }
        return List.of();
    }

    // ---- what the session asks of the terminal --------------------------------------------------------------------

    /**
     * Says the connection is up, then that the session started, as a session that starts does.
     */
    @Override
    public void startAsync() {
        announce(SessionState.CONNECTION_UP);
        announce(SessionState.STARTED);
    }

    /**
     * Takes the connection down, unless it already is, then terminates the session with an empty reason, as a started
     * session does when it is stopped.
     */
    @Override
    public void stop() {
        // On a started session, blpapi's stop() delivers SessionConnectionDown then SessionTerminated with an empty
        // reason before it returns: seen with the Desktop API and the Server API, blpapi 3.26.10.1, November 2026.
        // SessionRecordingTest.stoppingAStartedSessionTakesItsConnectionDownThenEndsItWithNoReason checks it again.
        SessionState current = sessionState;
        if (current == null || current == SessionState.TERMINATED) return;
        if (current != SessionState.CONNECTION_DOWN) announce(SessionState.CONNECTION_DOWN, false);
        announce(SessionState.TERMINATED, false);
    }

    @Override
    public void openServiceAsync(String uri, CorrelationID correlationId) {
        deliver(Recordings.event(ScriptedShapes.serviceStatus(true), slot -> correlationId));
    }

    @Override
    public Service service(String uri) {
        return Schemas.service(uri);
    }

    @Override
    public CorrelationID sendRequest(Request request, com.bloomberglp.blpapi.@Nullable Identity identity,
                                     EventQueue queue, CorrelationID correlationId) {
        List<Recording.Element> messages = answer(RequestKey.operation(request), request);
        List<Recording.Message> recorded = new ArrayList<>();
        for (Recording.Element message : messages) {
            recorded.add(new Recording.Message(message.name(), null, REQUEST_SLOT, message));
        }
        Event response = Recordings.event(new Recording.Event(Event.EventType.RESPONSE.toString(), recorded),
                slot -> correlationId);
        queue(queue).add(List.of(response));
        return correlationId;
    }

    @Override
    public void subscribe(SubscriptionList subscriptions, com.bloomberglp.blpapi.@Nullable Identity identity) {
        for (com.bloomberglp.blpapi.Subscription subscription : subscriptions) {
            subscribed.add(subscription);
            everSubscribed.add(securityOf(subscription));
        }
    }

    /**
     * Each subscription asks, from then on, for what it is resubscribed with, under the correlation id it already has.
     */
    @Override
    public void resubscribe(SubscriptionList subscriptions) {
        for (com.bloomberglp.blpapi.Subscription subscription : subscriptions) {
            CorrelationID id = subscription.correlationID();
            subscribed.replaceAll(open -> open.correlationID().equals(id) ? subscription : open);
        }
    }

    @Override
    public void unsubscribe(SubscriptionList subscriptions) {
        for (com.bloomberglp.blpapi.Subscription subscription : subscriptions) {
            subscribed.removeIf(open -> open.correlationID().equals(subscription.correlationID()));
        }
    }

    @Override
    public void cancel(CorrelationID correlationId) {
    }

    @Override
    public Identity createIdentity() {
        throw authorisesNobody();
    }

    @Override
    public void generateAuthorizedIdentity(AuthOptions options, CorrelationID correlationId) {
        throw authorisesNobody();
    }

    @Override
    public Identity authorizedIdentity(CorrelationID correlationId) {
        throw authorisesNobody();
    }

    @Override
    public CorrelationID sendAuthorizationRequest(Request request, Identity identity, @Nullable EventQueue queue,
                                                  CorrelationID correlationId) {
        throw authorisesNobody();
    }

    private static UnsupportedOperationException authorisesNobody() {
        return new UnsupportedOperationException("This session answers from recordings made on a desktop terminal, "
                + "and a desktop terminal authorises no identity: there is no recording of an authorisation to "
                + "answer with");
    }

    private EventQueue newQueue() {
        return new RecordedQueue();
    }

    private static RecordedQueue queue(EventQueue queue) {
        if (queue instanceof RecordedQueue recorded) return recorded;
        throw new IllegalStateException("A request of this terminal is answered on its own queue, not on "
                + queue.getClass().getName());
    }

    // ---- the answers ----------------------------------------------------------------------------------------------

    /**
     * The messages Bloomberg answers a request with: one for a reference, bar, tick or field request, one per
     * security for a historical one, and whatever a consumer registered for an operation of its own.
     */
    private List<Recording.Element> answer(String operation, Request request) {
        if (RequestName.REFERENCE_DATA.toString().equals(operation)) return List.of(reference(request));
        if (RequestName.HISTORICAL_DATA.toString().equals(operation)) return history(request);
        if (RequestName.INTRADAY_BAR.toString().equals(operation)) return List.of(bars(request));
        if (RequestName.INTRADAY_TICK.toString().equals(operation)) return List.of(ticks(request));
        if (RequestName.FIELD_INFO.toString().equals(operation)) return List.of(fieldInfo(request));
        if (RequestName.FIELD_SEARCH.toString().equals(operation)) return List.of(fieldSearch(request));
        return raw(operation);
    }

    /**
     * Why Bloomberg rejects a security as a whole: what was scripted, or, for a security nothing was scripted for,
     * what it answers a security it does not know with; null when it answers for it.
     */
    private ScriptedShapes.@Nullable Failed rejection(String security) {
        ScriptedShapes.Failed error = securityErrors.get(security);
        if (error != null) return error;
        return known.contains(security) ? null : ScriptedShapes.unknownSecurity();
    }

    private Recording.Element reference(Request request) {
        List<String> securities = RequestKey.securities(request);
        List<ScriptedShapes.Security> scripted = new ArrayList<>();
        for (String security : securities) {
            scripted.add(new ScriptedShapes.Security(security, rejection(security),
                    reference.getOrDefault(security, Map.of()), refusals.getOrDefault(security, Map.of())));
        }
        return ScriptedShapes.reference(RequestKey.fields(request), overrideIds(request), scripted);
    }

    /**
     * One message per security, as Bloomberg answers a historical request. A field whose scripted values are not
     * numbers is refused, as Bloomberg refuses a field it keeps no history of, and a field with a scripted refusal and
     * no scripted history is refused as scripted. A request that overrides a field scripted as unknown for one of its
     * securities is refused as a whole.
     */
    private List<Recording.Element> history(Request request) {
        List<String> securities = RequestKey.securities(request);
        for (String override : overrideIds(request)) {
            for (String security : securities) {
                if (refusals.getOrDefault(security, Map.of()).get(override) == ScriptedShapes.Refusal.INVALID_FIELD) {
                    return List.of(ScriptedShapes.historyOverrideRefused());
                }
            }
        }
        List<String> fields = RequestKey.fields(request);
        LocalDate from = date(request, "startDate");
        LocalDate to = date(request, "endDate");
        boolean carryForward = "PREVIOUS_VALUE".equals(text(request, "nonTradingDayFillMethod"));
        String days = text(request, "nonTradingDayFillOption");
        List<Recording.Element> messages = new ArrayList<>();
        for (String security : securities) {
            ScriptedShapes.Failed error = rejection(security);
            Map<String, NavigableMap<LocalDate, Object>> scripted = history.getOrDefault(security, Map.of());
            Map<String, ScriptedShapes.Refusal> refusing = refusals.getOrDefault(security, Map.of());
            Map<String, NavigableMap<LocalDate, Object>> served = new LinkedHashMap<>();
            List<String> refused = new ArrayList<>();
            Map<String, ScriptedShapes.Refusal> failed = new LinkedHashMap<>();
            for (String field : fields) {
                NavigableMap<LocalDate, Object> values = scripted.get(field);
                if (values == null) {
                    ScriptedShapes.Refusal refusal = refusing.get(field);
                    if (refusal != null) {
                        failed.put(field, refusal);
                    } else if (reference.getOrDefault(security, Map.of()).containsKey(field)) {
                        refused.add(field);
                    }
                    continue;
                }
                if (values.values().stream().allMatch(ScriptedShapes::isHistorical)) {
                    served.put(field, values);
                } else {
                    refused.add(field);
                }
            }
            messages.add(ScriptedShapes.history(security,
                    ScriptedShapes.rows(served, from, to, carryForward, days == null ? "" : days), refused, failed,
                    error));
        }
        return messages;
    }

    private Recording.Element bars(Request request) {
        String security = RequestKey.securities(request).isEmpty() ? "" : RequestKey.securities(request).get(0);
        ScriptedShapes.Failed error = rejection(security);
        if (error != null) return ScriptedShapes.barsRefused(error);
        return ScriptedShapes.bars(bars(security, instant(request, "startDateTime"), instant(request, "endDateTime")));
    }

    private Recording.Element ticks(Request request) {
        String security = RequestKey.securities(request).isEmpty() ? "" : RequestKey.securities(request).get(0);
        ScriptedShapes.Failed error = rejection(security);
        if (error != null) return ScriptedShapes.ticksRefused(error);
        Instant from = instant(request, "startDateTime");
        Instant to = instant(request, "endDateTime");
        List<TickType> types = new ArrayList<>();
        for (String type : strings(request, "eventTypes")) types.add(TickType.valueOf(type));
        List<Tick> scripted = new ArrayList<>();
        for (Tick tick : ticks.getOrDefault(security, List.of())) {
            if (!types.contains(tick.type())) continue;
            if (!tick.time().isBefore(from) && !tick.time().isAfter(to)) scripted.add(tick);
        }
        return ScriptedShapes.ticks(scripted, Boolean.parseBoolean(text(request, "includeConditionCodes")),
                Boolean.parseBoolean(text(request, "includeExchangeCodes")));
    }

    private Recording.Element fieldInfo(Request request) {
        List<String> ids = strings(request, "id");
        Map<String, Field.@Nullable Info> found = new LinkedHashMap<>();
        for (String id : ids) found.put(id, fieldInfos.get(Field.normalise(id)));
        return ScriptedShapes.fields(found);
    }

    private Recording.Element fieldSearch(Request request) {
        String text = text(request, "searchSpec");
        String needle = text == null ? "" : text.toLowerCase(Locale.ROOT);
        Map<String, Field.@Nullable Info> found = new LinkedHashMap<>();
        for (Field.Info info : new LinkedHashSet<>(fieldInfos.values())) {
            if (info.name().toLowerCase(Locale.ROOT).contains(needle)
                    || info.mnemonic().toLowerCase(Locale.ROOT).contains(needle)
                    || info.description().toLowerCase(Locale.ROOT).contains(needle)) {
                found.put(info.name(), info);
            }
        }
        return ScriptedShapes.fields(Map.copyOf(found));
    }

    private List<Recording.Element> raw(String operation) {
        List<Map<String, Object>> messages = rawResponses.get(operation);
        if (messages == null) {
            throw new IllegalStateException("Nothing was scripted for " + operation + ": a consumer says what an "
                    + "operation of its own answers with responds(operation, messages)");
        }
        return ScriptedShapes.raw(operation, messages);
    }

    // ---- reading the request --------------------------------------------------------------------------------------

    private static @Nullable String text(Request request, String name) {
        Element element = request.asElement();
        Name elementName = Name.getName(name);
        return element.hasElement(elementName, true) ? element.getElementAsString(elementName) : null;
    }

    private static LocalDate date(Request request, String name) {
        String value = text(request, name);
        if (value == null) throw new IllegalStateException("The request carries no " + name);
        return LocalDate.parse(value, Requests.REQUEST_DATE);
    }

    private static Instant instant(Request request, String name) {
        Element element = request.asElement();
        Name elementName = Name.getName(name);
        if (!element.hasElement(elementName, true)) throw new IllegalStateException("The request carries no " + name);
        Datetime value = element.getElement(elementName).getValueAsDatetime();
        return BbDates.toOffsetDateTime(value).toInstant();
    }

    private static List<String> strings(Request request, String name) {
        Element element = request.asElement();
        Name elementName = Name.getName(name);
        if (!element.hasElement(elementName, true)) return List.of();
        Element array = element.getElement(elementName);
        List<String> values = new ArrayList<>(array.numValues());
        for (int i = 0; i < array.numValues(); i++) values.add(array.getValueAsString(i));
        return values;
    }

    /**
     * The fields a request overrides.
     */
    private static List<String> overrideIds(Request request) {
        Element element = request.asElement();
        Name overrides = Name.getName("overrides");
        if (!element.hasElement(overrides, true)) return List.of();
        Element array = element.getElement(overrides);
        List<String> ids = new ArrayList<>(array.numValues());
        for (int i = 0; i < array.numValues(); i++) {
            ids.add(Field.normalise(array.getValueAsElement(i).getElementAsString(Name.getName("fieldId"))));
        }
        return ids;
    }

}
