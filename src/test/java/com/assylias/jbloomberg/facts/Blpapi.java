package com.assylias.jbloomberg.facts;

import com.bloomberglp.blpapi.CorrelationID;
import com.bloomberglp.blpapi.Datetime;
import com.bloomberglp.blpapi.Element;
import com.bloomberglp.blpapi.Event;
import com.bloomberglp.blpapi.EventHandler;
import com.bloomberglp.blpapi.Message;
import com.bloomberglp.blpapi.Request;
import com.bloomberglp.blpapi.Session;
import com.bloomberglp.blpapi.SessionOptions;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the tests of Bloomberg's behaviour share: a raw blpapi session on the desktop API, the messages it hands over
 * in arrival order, a reference data request, and the file the facts a person must read are written to. Nothing here
 * goes through the library, so what the tests check is Bloomberg's behaviour and not the library's.
 */
@SuppressWarnings("deprecation")
final class Blpapi {

    static final String MKTDATA = "//blp/mktdata";
    static final String REFDATA = "//blp/refdata";

    /**
     * Where {@link #report} writes: one file per test class, under the build directory.
     */
    private static final Path REPORTS = Path.of("build", "terminal-facts");

    private static final java.util.Set<String> STARTED = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private Blpapi() {
    }

    /**
     * One message as it arrived.
     */
    record Seen(int seq, Instant at, String eventType, String messageType, @Nullable Long correlation,
                String fragment, String recap, Message message) {

        Element element() {
            return message.asElement();
        }

        boolean has(long cid) {
            return correlation != null && correlation == cid;
        }

        boolean is(String type) {
            return messageType.equals(type);
        }

        /**
         * The market data event type and subtype, for example {@code TRADE/NEW} or {@code SUMMARY/INITPAINT}, or an
         * empty string for a message that has none.
         */
        String marketDataEvent() {
            Element e = element();
            if (!e.hasElement("MKTDATA_EVENT_TYPE")) return "";
            String subtype = e.hasElement("MKTDATA_EVENT_SUBTYPE") ? e.getElementAsString("MKTDATA_EVENT_SUBTYPE") : "";
            return e.getElementAsString("MKTDATA_EVENT_TYPE") + "/" + subtype;
        }

        boolean isData() {
            return eventType.equals("SUBSCRIPTION_DATA");
        }
    }

    /**
     * Every message the session hands to its handler, in arrival order.
     */
    static final class Feed implements EventHandler {

        private final List<Seen> seen = new CopyOnWriteArrayList<>();

        @Override
        public synchronized void processEvent(Event event, Session session) {
            Instant at = Instant.now();
            for (Message m : event) {
                Long correlation = null;
                CorrelationID id = m.correlationID();
                if (id != null && id.isValue()) correlation = id.value();
                seen.add(new Seen(seen.size(), at, event.eventType().toString(), m.messageType().toString(), correlation,
                        m.fragmentType().toString(), m.recapType().toString(), m));
            }
        }

        List<Seen> all() {
            return new ArrayList<>(seen);
        }

        List<Seen> where(Predicate<Seen> condition) {
            return seen.stream().filter(condition).toList();
        }

        List<Seen> of(long correlation) {
            return where(s -> s.correlation() != null && s.correlation() == correlation);
        }

        boolean any(Predicate<Seen> condition) {
            return seen.stream().anyMatch(condition);
        }

        /**
         * Waits until a message satisfies the condition, for at most the time given.
         */
        boolean await(Predicate<Seen> condition, Duration limit) throws InterruptedException {
            return Blpapi.await(() -> any(condition), limit);
        }
    }

    static boolean await(BooleanSupplier condition, Duration limit) throws InterruptedException {
        long deadline = System.nanoTime() + limit.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) return false;
            Thread.sleep(50);
        }
        return true;
    }

    /**
     * A session on the Bloomberg Desktop API of this machine (localhost, port 8194) with the services opened, started
     * and handing its events to the handler. A terminal that is not logged in fails the test: it is not skipped.
     */
    static Session desktop(@Nullable EventHandler handler, boolean autoRestart, String... services) throws Exception {
        SessionOptions options = new SessionOptions();
        options.setServerHost("localhost");
        options.setServerPort(8194);
        options.setAutoRestartOnDisconnection(autoRestart);
        Session session = handler == null ? new Session(options) : new Session(options, handler);
        assertTrue(session.start(), "the session did not start: is the Bloomberg terminal running and logged in?");
        for (String service : services) assertTrue(session.openService(service), "could not open " + service);
        return session;
    }

    static Session desktop(@Nullable EventHandler handler, String... services) throws Exception {
        return desktop(handler, true, services);
    }

    /**
     * The {@code fieldData} of each security of a reference data request, with the securities that Bloomberg refused
     * left out. The session must have {@code //blp/refdata} open and no handler of its own.
     */
    static Map<String, Element> reference(Session session, List<String> securities, List<String> fields,
                                          Map<String, Boolean> options) throws Exception {
        Request request = session.getService(REFDATA).createRequest("ReferenceDataRequest");
        for (String security : securities) request.append("securities", security);
        for (String field : fields) request.append("fields", field);
        options.forEach(request::set);
        session.sendRequest(request, new CorrelationID(9_000));
        Map<String, Element> data = new LinkedHashMap<>();
        while (true) {
            Event event = session.nextEvent(60_000);
            assertTrue(event.eventType() != Event.EventType.TIMEOUT, "no answer to the reference data request in 60 s");
            if (event.eventType() != Event.EventType.RESPONSE && event.eventType() != Event.EventType.PARTIAL_RESPONSE) {
                continue;
            }
            for (Message m : event) {
                Element securityData = m.getElement("securityData");
                for (int i = 0; i < securityData.numValues(); i++) {
                    Element one = securityData.getValueAsElement(i);
                    if (!one.hasElement("securityError")) data.put(one.getElementAsString("security"), one.getElement("fieldData"));
                }
            }
            if (event.eventType() == Event.EventType.RESPONSE) return data;
        }
    }

    /**
     * Whether the element is present with a value.
     */
    static boolean hasValue(Element element, String name) {
        return element.hasElement(name) && !element.getElement(name).isNull();
    }

    /**
     * The time of day of a date-time that has a time part, in seconds since midnight.
     */
    static double secondsOfDay(Datetime time) {
        return time.hour() * 3600 + time.minute() * 60 + time.second() + time.millisecond() / 1000.0;
    }

    /**
     * The signed distance in seconds, in (-12 h, +12 h], from the UTC time of day of an instant to a time of day.
     */
    static double secondsAfterUtc(Datetime time, Instant now) {
        double utc = LocalTime.ofInstant(now, ZoneOffset.UTC).toSecondOfDay();
        double d = (secondsOfDay(time) - utc) % 86_400;
        if (d > 43_200) d -= 86_400;
        if (d <= -43_200) d += 86_400;
        return d;
    }

    /**
     * Prints a line the person running a test must read and writes it to {@code build/terminal-facts/<name>.txt}, which the first line of a run replaces
     * (Gradle shows the output of a passing test only with {@code -i}).
     */
    static void report(String name, String line) {
        String text = Instant.now() + " " + line;
        System.out.println(name + " " + text);
        try {
            Files.createDirectories(REPORTS);
            Files.writeString(REPORTS.resolve(name + ".txt"), text + System.lineSeparator(), StandardCharsets.UTF_8,
                    STARTED.add(name) ? new StandardOpenOption[]{StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE}
                            : new StandardOpenOption[]{StandardOpenOption.CREATE, StandardOpenOption.APPEND});
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static String oneLine(Message message) {
        return message.toString().replaceAll("\\s+", " ").trim();
    }
}
