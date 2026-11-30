package com.assylias.jbloomberg.api.impl;

import com.bloomberglp.blpapi.CorrelationID;
import com.bloomberglp.blpapi.Event;
import com.bloomberglp.blpapi.EventQueue;
import com.bloomberglp.blpapi.Message;
import com.bloomberglp.blpapi.Service;
import com.bloomberglp.blpapi.Session;
import com.bloomberglp.blpapi.SessionOptions;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The Bloomberg terminal a recording run talks to: one session on the desktop API, its services, a queue per request,
 * and the handler everything that is not pulled from a queue arrives on.
 * <p>
 * There is one of these per test JVM, {@link #SHARED}, however many doubles a run makes, and it costs nothing until
 * something is recorded: the session is started on first need with Bloomberg's own defaults, which is localhost on
 * port 8194, and each service is opened once. Several requests are recorded at a time, since the library sends the
 * chunks of a tick request and the securities of a batch from several threads, so starting the session and opening a
 * service happen one at a time and every caller after the first finds them done. The session is stopped when the JVM
 * exits; a run that fails half way therefore still leaves nothing behind.
 * <p>
 * The events of a request go to the queue the request was sent with. Everything else arrives here: the subscription
 * status and data messages of a subscription being recorded are routed by correlation id to the collector that
 * registered for it, and the session and service status events are kept as they arrive, since they are what a session
 * recording is made of. Anything else is dropped.
 */
final class DesktopTerminal implements Recorder.Terminal {

    /**
     * The one terminal of this JVM.
     */
    static final DesktopTerminal SHARED = new DesktopTerminal();

    /**
     * The slot a status message with a correlation id of blpapi's own is recorded under, one per kind of status: a
     * session recording answers nothing a test asked for, so the ids in it mean nothing to a later run.
     */
    private static final String SESSION_SLOT = "session";
    private static final String SERVICE_SLOT = "service";

    private final Map<String, Service> services = new HashMap<>();
    private final Map<CorrelationID, Recorder.Collector> collectors = new ConcurrentHashMap<>();
    private final List<Recording.Event> status = new CopyOnWriteArrayList<>();
    private @Nullable Session started;

    private DesktopTerminal() {
    }

    @Override
    public synchronized Session session() {
        Session session = started;
        if (session != null) return session;
        SessionOptions options = new SessionOptions();
        session = new Session(options, (event, source) -> dispatch(event));
        boolean running;
        try {
            running = session.start();
        } catch (IOException e) {
            throw new UncheckedIOException("Could not start a Bloomberg session for recording", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted while starting a Bloomberg session for recording", e);
        }
        if (!running) {
            throw new AssertionError("The Bloomberg session for recording did not start on " + options.getServerHost()
                    + ":" + options.getServerPort() + "; recording needs a terminal that is running and logged in");
        }
        Session stopping = session;
        Runtime.getRuntime().addShutdownHook(new Thread(() -> stop(stopping), "stop the recording session"));
        started = session;
        return session;
    }

    @Override
    public synchronized Service service(String uri) {
        Service open = services.get(uri);
        if (open != null) return open;
        Session session = session();
        boolean opened;
        try {
            opened = session.openService(uri);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not open " + uri + " for recording", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted while opening " + uri + " for recording", e);
        }
        if (!opened) throw new AssertionError("Bloomberg did not open " + uri + " for recording");
        Service service = session.getService(uri);
        services.put(uri, service);
        return service;
    }

    @Override
    public EventQueue queue() {
        return new EventQueue();
    }

    @Override
    public void collect(CorrelationID correlationId, Recorder.Collector collector) {
        collectors.put(correlationId, collector);
    }

    @Override
    public void forget(CorrelationID correlationId) {
        collectors.remove(correlationId);
    }

    /**
     * The session and service status events this terminal has seen, in the order they arrived, from the moment the
     * session was created. A session recording is a slice of this list.
     */
    List<Recording.Event> statusEvents() {
        return List.copyOf(status);
    }

    /**
     * Called on Bloomberg's dispatcher thread. Every message is converted where it arrives, since a recording is what
     * blpapi handed over rather than what a later thread makes of it.
     */
    private void dispatch(Event event) {
        Event.EventType type = event.eventType();
        if (type == Event.EventType.SESSION_STATUS || type == Event.EventType.SERVICE_STATUS) {
            String slot = type == Event.EventType.SESSION_STATUS ? SESSION_SLOT : SERVICE_SLOT;
            try {
                status.add(Recordings.of(event, id -> slot));
            } catch (RuntimeException e) {
                System.out.println("[" + type + "] this event could not be converted: " + e);
            }
            return;
        }
        if (type != Event.EventType.SUBSCRIPTION_STATUS && type != Event.EventType.SUBSCRIPTION_DATA) return;
        Map<CorrelationID, List<Message>> byCorrelationId = new LinkedHashMap<>();
        for (Message message : event) {
            CorrelationID id = message.correlationID();
            if (id != null && collectors.containsKey(id)) {
                byCorrelationId.computeIfAbsent(id, key -> new ArrayList<>()).add(message);
            }
        }
        byCorrelationId.forEach((id, messages) -> {
            Recorder.Collector collector = collectors.get(id);
            if (collector != null) collector.onMessages(type, messages);
        });
    }

    private static void stop(Session session) {
        try {
            session.stop();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
