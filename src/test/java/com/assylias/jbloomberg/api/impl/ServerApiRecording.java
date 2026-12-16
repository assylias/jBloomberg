package com.assylias.jbloomberg.api.impl;

import com.bloomberglp.blpapi.CorrelationID;
import com.bloomberglp.blpapi.Event;
import com.bloomberglp.blpapi.Identity;
import com.bloomberglp.blpapi.Message;
import com.bloomberglp.blpapi.Name;
import com.bloomberglp.blpapi.Request;
import com.bloomberglp.blpapi.Service;
import com.bloomberglp.blpapi.Session;
import com.bloomberglp.blpapi.SessionOptions;
import com.bloomberglp.blpapi.Subscription;
import com.bloomberglp.blpapi.SubscriptionList;
import com.bloomberglp.blpapi.VersionInfo;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Records what Bloomberg sends when a Server API user identity in use is revoked: a program run by hand on a machine
 * that reaches a Server API host, with blpapi alone, so that what it writes is what blpapi delivered.
 * <p>
 * It authorises a user by UUID and IP address, asks for that user's entitlements as the session, subscribes to a security
 * as that identity, sends a reference request as the identity every two seconds, all on the session's own handler so that the order of everything that arrives
 * is kept, then prints {@code REVOKE THE IDENTITY NOW}. The person logs that user out of the Bloomberg terminal. The
 * run keeps going until the revocation has been seen and half a minute more has passed, or the wait runs out, then
 * writes its recordings, and only then stops the session, so that nothing stopping it produces is in them.
 * <p>
 * Three recordings, each as a pair under the output folder ({@code <out>/raw} with Bloomberg's values, which stays on
 * that machine, and {@code <out>/recorded}, sanitised, which is what is sent back and committed):
 * <ul>
 *     <li>{@value #SEQUENCE_NAME}, a session recording of every event in the order received, its correlation slots
 *     {@code authorisation}, {@code subscription} and {@code request-1}, {@code request-2}...; only the first
 *     {@value #DATA_MESSAGES} data messages of the subscription are kept. The committed copy was then cut to the events
 *     the tests read: the connection and the start of the session, then the revocation, the end of the
 *     subscription, the request that failed and the first request refused after it. It holds no data message. A new
 *     run writes every event again, so cut its copy the same way before committing it;</li>
 *     <li>the first answer to the reference request sent as the user, keyed as that request sent as a user;</li>
 *     <li>the answer to the entitlements request, keyed as that request for the user {@value #STAND_IN_UUID}, the UUID
 *     a test asks about, since the real one is private.</li>
 * </ul>
 * The host, its address, the user's UUID and IP address and this machine's names are taken out of the sanitised
 * copies, and the run refuses to write a sanitised copy in which any of them is still found; the sanitiser itself
 * replaces the id Bloomberg knows the host by and keeps three of the user's entitlement ids, as stand-ins.
 * <p>
 * Run with the system properties {@code jbloomberg.sapi.host}, {@code .port} (8194 by default), {@code .uuid},
 * {@code .ip}, and optionally {@code .security} ({@code IBM US Equity}), {@code .wait} (minutes, 5) and {@code .out}
 * ({@code recorded-sapi}).
 */
public final class ServerApiRecording {

    static final String SEQUENCE_NAME = "manual-server-api-identity-revoked";
    private static final int DATA_MESSAGES = 10;
    private static final String FIELD = "PX_LAST";
    private static final String REFERENCE_DATA = "//blp/refdata";
    private static final String OPERATION = "ReferenceDataRequest";
    private static final String AUTHORISATION = "//blp/apiauth";
    private static final String ENTITLEMENTS = "UserEntitlementsRequest";
    static final int STAND_IN_UUID = 1234;

    private final List<Recording.Event> events = new ArrayList<>();
    private final Map<CorrelationID, String> slots = new ConcurrentHashMap<>();
    private final CountDownLatch authorised = new CountDownLatch(1);
    private final CountDownLatch revoked = new CountDownLatch(1);
    private final CountDownLatch entitled = new CountDownLatch(1);
    private int dataMessages;
    private Recording.@Nullable Event firstAnswer;
    private Recording.@Nullable Event entitlementsAnswer;

    private ServerApiRecording() {
    }

    public static void main(String[] args) throws Exception {
        String host = required("host");
        int port = Integer.parseInt(property("port", "8194"));
        int uuid = Integer.parseInt(required("uuid"));
        String ip = required("ip");
        String security = property("security", "IBM US Equity");
        Duration wait = Duration.ofMinutes(Long.parseLong(property("wait", "5")));
        Path out = Path.of(property("out", "recorded-sapi"));
        List<String> secrets = new ArrayList<>(List.of(host, ip, Integer.toString(uuid)));
        for (InetAddress address : InetAddress.getAllByName(host)) secrets.add(address.getHostAddress());
        new ServerApiRecording().run(host, port, uuid, ip, security, wait, out, secrets);
    }

    private void run(String host, int port, int uuid, String ip, String security, Duration wait, Path out,
                     List<String> secrets) throws Exception {
        SessionOptions options = new SessionOptions();
        options.setServerHost(host);
        options.setServerPort(port);
        Session session = new Session(options, (event, source) -> record(event));
        try {
            if (!session.start()) throw new IllegalStateException("The session did not start");
            for (String service : List.of(AUTHORISATION, REFERENCE_DATA, "//blp/mktdata")) {
                if (!session.openService(service)) throw new IllegalStateException(service + " did not open");
            }
            Request authorisation = session.getService(AUTHORISATION).createAuthorizationRequest();
            authorisation.asElement().setElement(Name.getName("uuid"), uuid);
            authorisation.asElement().setElement(Name.getName("ipAddress"), ip);
            Identity identity = session.createIdentity();
            session.sendAuthorizationRequest(authorisation, identity, slot("authorisation"));
            if (!authorised.await(30, TimeUnit.SECONDS)) throw new IllegalStateException("Not authorised in 30 s");
            Request entitlements = session.getService(AUTHORISATION).createRequest(ENTITLEMENTS);
            Requests.userEntitlements(entitlements, uuid);
            session.sendRequest(entitlements, slot("entitlements"));
            if (!entitled.await(30, TimeUnit.SECONDS)) print("no answer to the entitlements request in 30 s");
            SubscriptionList list = new SubscriptionList();
            list.add(new Subscription(security, List.of("LAST_PRICE", "BID", "ASK"), List.of("useGMT"),
                    slot("subscription")));
            session.subscribe(list, identity);
            Service refdata = session.getService(REFERENCE_DATA);
            Thread requests = Thread.ofVirtual().start(() -> ask(session, refdata, identity, security));
            Thread.sleep(10_000);
            print("REVOKE THE IDENTITY NOW: log that user out of the Bloomberg terminal; waiting up to " + wait);
            boolean seen = revoked.await(wait.toMillis(), TimeUnit.MILLISECONDS);
            print(seen ? "the revocation was seen; listening for 30 s more" : "no revocation was seen");
            if (seen) Thread.sleep(30_000);
            requests.interrupt();
            requests.join(30_000);
            write(out, security, secrets, seen);
        } finally {
            session.stop();
            print("stopped");
        }
    }

    private void ask(Session session, Service refdata, Identity identity, String security) {
        for (int n = 1; !Thread.currentThread().isInterrupted(); n++) {
            try {
                Request request = refdata.createRequest(OPERATION);
                request.getElement(Name.getName("securities")).appendValue(security);
                request.getElement(Name.getName("fields")).appendValue(FIELD);
                session.sendRequest(request, identity, slot("request-" + n));
                Thread.sleep(2_000);
            } catch (InterruptedException e) {
                return;
            } catch (Exception e) {
                print("request " + n + " threw " + e);
            }
        }
    }

    private CorrelationID slot(String name) {
        CorrelationID id = new CorrelationID(name);
        slots.put(id, name);
        return id;
    }

    @SuppressWarnings("deprecation")
    private synchronized void record(Event event) {
        List<Recording.Message> messages = new ArrayList<>();
        for (Message message : event) {
            String type = message.messageType().toString();
            boolean data = event.eventType() == Event.EventType.SUBSCRIPTION_DATA;
            if (!data) print(event.eventType() + " " + type + " " + message.correlationID());
            if (data && ++dataMessages > DATA_MESSAGES) continue;
            messages.add(Recordings.of(message, id -> slots.computeIfAbsent(id, unseen -> "other-" + slots.size())));
            if (type.equals("AuthorizationSuccess")) authorised.countDown();
            if (type.equals("AuthorizationRevoked")) revoked.countDown();
        }
        if (messages.isEmpty()) return;
        Recording.Event recorded = new Recording.Event(event.eventType().toString(), messages);
        events.add(recorded);
        String slot = messages.get(0).correlationSlot();
        if ("entitlements".equals(slot) && (event.eventType() == Event.EventType.RESPONSE
                || event.eventType() == Event.EventType.REQUEST_STATUS)) {
            entitlementsAnswer = recorded;
            entitled.countDown();
        }
        if (firstAnswer == null && event.eventType() == Event.EventType.RESPONSE && slot != null
                && slot.startsWith("request-")) {
            firstAnswer = recorded;
        }
    }

    private synchronized void write(Path out, String security, List<String> secrets, boolean seen) throws IOException {
        String note = "A Server API user identity, authorised by UUID and IP address, was used for a subscription to "
                + security + " and for a " + OPERATION + " of " + FIELD + " every 2 s, every event going to the "
                + "session's handler, then that user was to be logged out of the Bloomberg terminal by hand. "
                + (seen ? "Bloomberg revoked the identity, and the run listened for 30 s more. "
                        : "No revocation was seen while the run waited. ")
                + "This was written before the session was stopped. Only the first " + DATA_MESSAGES
                + " data messages of the subscription are kept, of " + dataMessages + ".";
        Recording sequence = new Recording(Recording.Kind.SESSION, null, null, null, null, Instant.now().toString(),
                VersionInfo.versionIdentifier(), false, Recording.Source.MANUAL, note, List.copyOf(events));
        write(out, sequence, SEQUENCE_NAME, Recordings.keyHex(Recordings.hash(SEQUENCE_NAME)), secrets);
        writeEntitlements(out, secrets);
        Recording.Event answer = firstAnswer;
        if (answer == null) {
            print("no request was answered: no recording of a request sent as a user is written");
            return;
        }
        Request keyed = Schemas.service(REFERENCE_DATA).createRequest(OPERATION);
        keyed.getElement(Name.getName("securities")).appendValue(security);
        keyed.getElement(Name.getName("fields")).appendValue(FIELD);
        Recording request = new Recording(Recording.Kind.REQUEST, OPERATION, REFERENCE_DATA, null,
                new Recording.Key(RequestKey.canonicalText(keyed, true), RequestKey.key(keyed, true)),
                Instant.now().toString(), VersionInfo.versionIdentifier(), false, Recording.Source.MANUAL,
                "The first answer to a " + OPERATION + " sent as a Server API user identity.",
                List.of(asTheRequest(answer)));
        write(out, request, RequestKey.shortDescription(keyed), Recordings.keyHex(RequestKey.key(keyed, true)),
                secrets);
    }

    /**
     * The answer to the entitlements request, keyed as the request a test sends for {@value #STAND_IN_UUID}.
     */
    private void writeEntitlements(Path out, List<String> secrets) throws IOException {
        Recording.Event answer = entitlementsAnswer;
        if (answer == null) {
            print("the entitlements request was not answered: no recording of it is written");
            return;
        }
        Request keyed = Schemas.service(AUTHORISATION).createRequest(ENTITLEMENTS);
        Requests.userEntitlements(keyed, STAND_IN_UUID);
        Recording request = new Recording(Recording.Kind.REQUEST, ENTITLEMENTS, AUTHORISATION, null,
                new Recording.Key(RequestKey.canonicalText(keyed), RequestKey.key(keyed, false)),
                Instant.now().toString(), VersionInfo.versionIdentifier(), false, Recording.Source.MANUAL,
                "The answer to a " + ENTITLEMENTS + " sent as the session for the user just authorised, on a Server "
                        + "API host. The key names the UUID " + STAND_IN_UUID + " in place of that user's.",
                List.of(asTheRequest(answer)));
        write(out, request, RequestKey.shortDescription(keyed), Recordings.keyHex(RequestKey.key(keyed, false)),
                secrets);
    }

    /**
     * The answer with its slot named as a replayed request's is, {@code request}.
     */
    private static Recording.Event asTheRequest(Recording.Event answer) {
        List<Recording.Message> messages = new ArrayList<>();
        for (Recording.Message message : answer.messages()) {
            messages.add(new Recording.Message(message.messageType(), message.topic(), "request", message.element()));
        }
        return new Recording.Event(answer.type(), messages);
    }

    private static void write(Path out, Recording raw, String name, String keyHex, List<String> secrets)
            throws IOException {
        List<String> names = new ArrayList<>(secrets);
        String computer = System.getenv("COMPUTERNAME");
        if (computer != null && !computer.isBlank()) names.add(computer.trim());
        names.add(InetAddress.getLocalHost().getHostName());
        Recording sanitised = Sanitiser.sanitise(raw, names);
        String json = RecordingWriter.toJson(sanitised);
        for (String secret : secrets) {
            if (json.toLowerCase(Locale.ROOT).contains(secret.toLowerCase(Locale.ROOT))) {
                throw new IllegalStateException("The sanitised copy of " + name + " still holds " + secret
                        + ": nothing written");
            }
        }
        Path recorded = Recordings.file(out.resolve("recorded"), sanitised, name, keyHex);
        Path rawFile = Recordings.file(out.resolve("raw"), raw, name, keyHex);
        Files.createDirectories(recorded.getParent());
        Files.createDirectories(rawFile.getParent());
        Files.writeString(recorded, json, StandardCharsets.UTF_8);
        Files.writeString(rawFile, RecordingWriter.toJson(raw), StandardCharsets.UTF_8);
        print("sanitised recording: " + recorded.toAbsolutePath());
        print("raw recording, which stays on this machine: " + rawFile.toAbsolutePath());
    }

    private static String required(String name) {
        String value = System.getProperty("jbloomberg.sapi." + name);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("jbloomberg.sapi." + name + " is not set");
        }
        return value.trim();
    }

    private static String property(String name, String fallback) {
        String value = System.getProperty("jbloomberg.sapi." + name);
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private static void print(String line) {
        System.out.println("SAPI " + Instant.now() + " " + line);
    }
}
