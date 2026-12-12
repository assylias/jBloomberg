package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.SessionChange;
import com.assylias.jbloomberg.api.SessionState;
import com.bloomberglp.blpapi.CorrelationID;
import com.bloomberglp.blpapi.Element;
import com.bloomberglp.blpapi.Event;
import com.bloomberglp.blpapi.EventHandler;
import com.bloomberglp.blpapi.Message;
import com.bloomberglp.blpapi.Name;
import com.bloomberglp.blpapi.Session;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * The session's asynchronous event handler. It sees only what cannot be pulled: session status, subscriptions and
 * the outcome of an identity's authorisation, including the answer to the Server API's authorisation request, which
 * is sent without a queue so that the identity outlives it. Every other request has its own event queue (see
 * {@link MessageStream}), so there is no parser registry here and nothing to remove from it when a request ends.
 * <p>
 * Bloomberg also announces each service going down and coming back when the connection does. The session status
 * carries that news for the whole session, and blpapi brings the services back with the connection and answers
 * requests on them again, so a service status is logged and nothing more.
 * <p>
 * The Bloomberg API calls this on its own threads. It does as little as possible on them: read the message, hand it
 * over, return.
 */
final class SessionHandler implements EventHandler {

    private static final Logger logger = LoggerFactory.getLogger(SessionHandler.class);

    private static final Name SESSION_STARTED = Name.getName("SessionStarted");
    private static final Name SESSION_STARTUP_FAILURE = Name.getName("SessionStartupFailure");
    private static final Name SESSION_CONNECTION_UP = Name.getName("SessionConnectionUp");
    private static final Name SESSION_CONNECTION_DOWN = Name.getName("SessionConnectionDown");
    private static final Name SESSION_TERMINATED = Name.getName("SessionTerminated");
    private static final Name SUBSCRIPTION_STARTED = Name.getName("SubscriptionStarted");
    private static final Name SERVICE_OPENED = Name.getName("ServiceOpened");
    private static final Name SERVICE_OPEN_FAILURE = Name.getName("ServiceOpenFailure");
    private static final Name SUBSCRIPTION_STREAMS_ACTIVATED = Name.getName("SubscriptionStreamsActivated");
    private static final Name SUBSCRIPTION_STREAMS_DEACTIVATED = Name.getName("SubscriptionStreamsDeactivated");
    /**
     * The two subscription status messages that mean a security is not being served any more. The streams messages
     * that bracket a failover, or an outage the connection comes back from, say that the connection stopped and
     * resumed serving the subscription rather than that the security is gone, and {@code SubscriptionStarted} is the
     * start itself; treating any of them as an error would tear down a subscription that is working.
     */
    private static final Set<Name> FAILURES =
            Set.of(Name.getName("SubscriptionFailure"), Name.getName("SubscriptionTerminated"));
    private static final Name REASON = Name.getName("reason");
    private static final Name EXCEPTIONS = Name.getName("exceptions");
    private static final Name FIELD_ID = Name.getName("fieldId");
    private static final Name DATA_LOSS = Name.getName("DataLoss");
    private static final Name NUM_MESSAGES_DROPPED = Name.getName("numMessagesDropped");
    private static final Name SLOW_CONSUMER_WARNING = Name.getName("SlowConsumerWarning");
    private static final Name SLOW_CONSUMER_WARNING_CLEARED = Name.getName("SlowConsumerWarningCleared");

    private final BiConsumer<SessionState, SessionChange.@Nullable Reason> onState;
    private final BiConsumer<CorrelationID, SubscriptionMessage> onSubscription;
    private final BiConsumer<CorrelationID, Authorising.Outcome> onAuthorisation;
    private final BiConsumer<CorrelationID, @Nullable ErrorInfo> onServiceStatus;
    private final Consumer<Throwable> onHandlerFailure;

    SessionHandler(BiConsumer<SessionState, SessionChange.@Nullable Reason> onState,
                   BiConsumer<CorrelationID, SubscriptionMessage> onSubscription,
                   BiConsumer<CorrelationID, Authorising.Outcome> onAuthorisation,
                   Consumer<Throwable> onHandlerFailure) {
        this(onState, onSubscription, onAuthorisation, (correlationId, failure) -> { }, onHandlerFailure);
    }

    /**
     * @param onServiceStatus told the outcome of a service opened under a correlation id: null when it opened,
     *                        Bloomberg's reason when it did not
     */
    SessionHandler(BiConsumer<SessionState, SessionChange.@Nullable Reason> onState,
                   BiConsumer<CorrelationID, SubscriptionMessage> onSubscription,
                   BiConsumer<CorrelationID, Authorising.Outcome> onAuthorisation,
                   BiConsumer<CorrelationID, @Nullable ErrorInfo> onServiceStatus,
                   Consumer<Throwable> onHandlerFailure) {
        this.onState = onState;
        this.onSubscription = onSubscription;
        this.onAuthorisation = onAuthorisation;
        this.onServiceStatus = onServiceStatus;
        this.onHandlerFailure = onHandlerFailure;
    }

    @Override
    public void processEvent(Event event, Session session) {
        try {
            Event.EventType type = event.eventType();
            if (type == Event.EventType.SESSION_STATUS) {
                sessionStatus(event);
            } else if (type == Event.EventType.SUBSCRIPTION_DATA) {
                subscriptionData(event);
            } else if (type == Event.EventType.SUBSCRIPTION_STATUS) {
                subscriptionStatus(event);
            } else if (type == Event.EventType.AUTHORIZATION_STATUS) {
                authorisationStatus(event);
            } else if (type == Event.EventType.SERVICE_STATUS) {
                serviceStatus(event);
            } else if (type == Event.EventType.ADMIN) {
                admin(event);
            } else if (type == Event.EventType.RESPONSE || type == Event.EventType.PARTIAL_RESPONSE
                    || type == Event.EventType.REQUEST_STATUS) {
                authorisationResponse(event);
            } else if (logger.isDebugEnabled()) {
                for (Message message : event) logger.debug("[{}] {}", type, message);
            }
        } catch (RuntimeException | Error e) {
            // The JVM running out of memory or stack is not this handler's to hide.
            if (e instanceof VirtualMachineError fatal) throw fatal;
            // Nothing above us can catch this: the stack belongs to the Bloomberg API. What concerns a consumer's
            // security reaches that consumer as an event; what is left here is a fault of the library itself.
            logger.error("Error in the Bloomberg event handler", e);
            onHandlerFailure.accept(e);
        }
    }

    private void sessionStatus(Event event) {
        for (Message message : event) {
            logger.debug("[SESSION_STATUS] {}", message);
            Name type = message.messageType();
            if (SESSION_STARTED.equals(type)) {
                onState.accept(SessionState.STARTED, null);
            } else if (SESSION_STARTUP_FAILURE.equals(type) || SESSION_TERMINATED.equals(type)) {
                onState.accept(SessionState.TERMINATED, sessionReason(message));
            } else if (SESSION_CONNECTION_UP.equals(type)) {
                onState.accept(SessionState.CONNECTION_UP, null);
            } else if (SESSION_CONNECTION_DOWN.equals(type)) {
                onState.accept(SessionState.CONNECTION_DOWN, null);
            }
        }
    }

    private void serviceStatus(Event event) {
        for (Message message : event) {
            logger.debug("[SERVICE_STATUS] {}", message);
            Name type = message.messageType();
            if (SERVICE_OPENED.equals(type)) {
                onServiceStatus.accept(message.correlationID(), null);
            } else if (SERVICE_OPEN_FAILURE.equals(type)) {
                Element element = message.asElement();
                onServiceStatus.accept(message.correlationID(), element.hasElement(REASON, true)
                        ? Errors.of(element.getElement(REASON))
                        : new ErrorInfo("SERVICE_OPEN_FAILURE", null, 0, Errors.oneLine(element)));
            }
        }
    }

    /**
     * Why Bloomberg refused to start a session or ended one, or null when it said nothing: a reason names its source
     * and carries the same category, subcategory, code and description as any other Bloomberg error.
     */
    private static SessionChange.@Nullable Reason sessionReason(Message message) {
        Element element = message.asElement();
        if (!element.hasElement(REASON, true)) return null;
        Element reason = element.getElement(REASON);
        // Bloomberg ends a session with a reason that holds nothing, when the terminal is logged out with blpapi's
        // restart off and when the session is stopped: seen with the Desktop API, blpapi 3.26.10.1, November 2026.
        // SessionRecordingTest.stoppingAStartedSessionTakesItsConnectionDownThenEndsItWithNoReason checks it again for
        // a stop, OutageBehaviourTest.withoutAutoRestart for a logout.
        if (reason.numElements() == 0) return null;
        ErrorInfo info = Errors.of(reason);
        return new SessionChange.Reason(Errors.source(reason), info.code(), info.category(), info.subcategory(),
                info.message());
    }

    /**
     * Hands over each message of the event on its own: one that cannot be handed over costs only itself, not the
     * messages after it, which may be other securities' or other consumers'.
     */
    private void subscriptionData(Event event) {
        Instant received = Instant.now();
        for (Message message : event) {
            try {
                Map<String, Object> fields = fieldsOf(message);
                if (fields.isEmpty()) continue;
                onSubscription.accept(message.correlationID(), SubscriptionMessage.of(fields, received));
            } catch (RuntimeException e) {
                logger.error("[SUBSCRIPTION_DATA] could not hand over a message: {}", message, e);
            }
        }
    }

    /**
     * The fields of a data message that hold a value. An element that cannot be read is handed over as
     * {@link SubscriptionMessage.Unreadable}: the summary carries hundreds of fields no consumer asked for, and one of
     * them must cost nothing, while a consumer that declares it must hear that its value did not reach it.
     */
    private static Map<String, Object> fieldsOf(Message message) {
        Element element = message.asElement();
        Map<String, Object> fields = new LinkedHashMap<>();
        for (int i = 0; i < element.numElements(); i++) {
            Element field = element.getElement(i);
            if (field.isNull()) continue;
            Object value;
            try {
                value = Values.GMT.of(field);
            } catch (RuntimeException e) {
                logger.debug("[SUBSCRIPTION_DATA] a field the library cannot read: {}", field.name(), e);
                value = new SubscriptionMessage.Unreadable(String.valueOf(e.getMessage()));
            }
            if (value == null) {
                logger.debug("[SUBSCRIPTION_DATA] ignoring a field without a usable value: {}", field);
                continue;
            }
            fields.put(field.name().toString(), value);
        }
        return fields;
    }

    private void subscriptionStatus(Event event) {
        Instant received = Instant.now();
        for (Message message : event) {
            logger.debug("[SUBSCRIPTION_STATUS] {}", message);
            Name type = message.messageType();
            if (FAILURES.contains(type)) {
                SubscriptionMessage failure = SubscriptionMessage.error(type.toString(), reason(message), received);
                onSubscription.accept(message.correlationID(), failure);
            } else if (SUBSCRIPTION_STARTED.equals(type)) {
                onSubscription.accept(message.correlationID(), SubscriptionMessage.started(rejections(message), received));
            } else if (SUBSCRIPTION_STREAMS_DEACTIVATED.equals(type) || SUBSCRIPTION_STREAMS_ACTIVATED.equals(type)) {
                SubscriptionMessage.Streams streams = SUBSCRIPTION_STREAMS_DEACTIVATED.equals(type)
                        ? SubscriptionMessage.Streams.DEACTIVATED
                        : SubscriptionMessage.Streams.ACTIVATED;
                onSubscription.accept(message.correlationID(), SubscriptionMessage.streams(streams, received));
            }
        }
    }

    /**
     * The fields Bloomberg refused, listed in the {@code exceptions} of a SubscriptionStarted message.
     */
    private static List<SubscriptionMessage.Rejection> rejections(Message message) {
        Element element = message.asElement();
        if (!element.hasElement(EXCEPTIONS, true)) return List.of();
        Element exceptions = element.getElement(EXCEPTIONS);
        List<SubscriptionMessage.Rejection> rejections = new ArrayList<>();
        for (int i = 0; i < exceptions.numValues(); i++) {
            Element exception = exceptions.getValueAsElement(i);
            String fieldId = exception.hasElement(FIELD_ID, true) ? exception.getElementAsString(FIELD_ID) : "";
            ErrorInfo info = exception.hasElement(REASON, true)
                    ? Errors.of(exception.getElement(REASON))
                    : new ErrorInfo("", null, 0, exception.toString());
            rejections.add(new SubscriptionMessage.Rejection(fieldId, info));
        }
        return rejections;
    }

    /**
     * What blpapi says about the session itself. When this handler falls behind, blpapi drops subscription data rather
     * than wait, and says which subscriptions lost what: each of them is told, so that a consumer learns that its
     * snapshot missed messages.
     */
    private void admin(Event event) {
        Instant received = Instant.now();
        for (Message message : event) {
            Name type = message.messageType();
            if (DATA_LOSS.equals(type)) {
                // Desktop API, blpapi 3.26.10.1, November 2026: with the handler held and the event queue full, blpapi
                // sent one DataLoss per subscription that lost data, each carrying that subscription's correlation id
                // and the number of messages dropped in numMessagesDropped. SlowConsumerTest re-checks it.
                Element element = message.asElement();
                long dropped = element.hasElement(NUM_MESSAGES_DROPPED, true)
                        ? element.getElementAsInt64(NUM_MESSAGES_DROPPED) : 0;
                logger.warn("blpapi dropped subscription data because the session's event thread fell behind: {}",
                        message);
                for (int i = 0; i < message.numCorrelationIds(); i++) {
                    onSubscription.accept(message.correlationID(i), SubscriptionMessage.dataLoss(dropped, received));
                }
            } else if (SLOW_CONSUMER_WARNING.equals(type)) {
                // Desktop API, blpapi 3.26.10.1, November 2026: the warning reached the held handler only once it was
                // released, followed at once by SlowConsumerWarningCleared and the DataLoss messages, and named no
                // subscription. SlowConsumerTest re-checks it.
                logger.warn("blpapi reports that the session's event thread fell behind its event queue");
            } else if (SLOW_CONSUMER_WARNING_CLEARED.equals(type)) {
                logger.info("The session's event thread has caught up with blpapi");
            } else {
                logger.debug("[ADMIN] {}", message);
            }
        }
    }

    /**
     * What Bloomberg says about an identity: the outcome of its authorisation, its revocation, or a change of its
     * entitlements, each handed over under the authorisation's correlation id. A revocation arrives here before the
     * ends of the identity's subscriptions that follow it, on this same thread.
     */
    private void authorisationStatus(Event event) {
        for (Message message : event) {
            logger.debug("[AUTHORIZATION_STATUS] {}", message);
            onAuthorisation.accept(message.correlationID(), Authorising.Outcome.ofStatus(message.asElement()));
        }
    }

    /**
     * The answer to the one request sent without a queue of its own, the Server API's authorisation request: its
     * outcome, or the request failure that refused it.
     */
    private void authorisationResponse(Event event) {
        for (Message message : event) {
            logger.debug("[{}] {}", event.eventType(), message);
            Authorising.Outcome outcome = Authorising.Outcome.of(message.asElement());
            if (outcome != null) onAuthorisation.accept(message.correlationID(), outcome);
        }
    }

    private static ErrorInfo reason(Message message) {
        Element element = message.asElement();
        if (element.hasElement(REASON, true)) return Errors.of(element.getElement(REASON));
        return new ErrorInfo("", null, 0, message.toString());
    }
}
