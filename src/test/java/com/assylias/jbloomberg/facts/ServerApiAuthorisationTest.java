package com.assylias.jbloomberg.facts;

import com.bloomberglp.blpapi.CorrelationID;
import com.bloomberglp.blpapi.Element;
import com.bloomberglp.blpapi.Event;
import com.bloomberglp.blpapi.EventQueue;
import com.bloomberglp.blpapi.Identity;
import com.bloomberglp.blpapi.Message;
import com.bloomberglp.blpapi.Request;
import com.bloomberglp.blpapi.Service;
import com.bloomberglp.blpapi.Session;
import com.bloomberglp.blpapi.SessionOptions;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Authorising a user on a Server API host, seen through blpapi alone (Server API, blpapi 3.26.10.1, first observed in
 * November 2026). These tests need a host and a user the host entitles, and are skipped unless the environment
 * variables {@code SAPI_HOST}, {@code SAPI_UUID} and {@code SAPI_IP} are set ({@code SAPI_PORT}, default 8194, and
 * {@code SAPI_SECURITY}, default {@value #DEFAULT_SECURITY}, are optional). The user is authorised by the UUID and the
 * IP address of the machine where that user is logged in to a Bloomberg terminal.
 * <p>
 * Run with {@code ./gradlew test -Pgroups=requires-bloomberg --tests "*ServerApiAuthorisationTest"}.
 */
@Tag("requires-bloomberg")
@SuppressWarnings("deprecation")
class ServerApiAuthorisationTest {

    static final String DEFAULT_SECURITY = "IBM US Equity";

    /**
     * The settings of the host, from the environment.
     */
    record Host(String name, int port, int uuid, String ip, String security) {

        static Host fromEnvironment() {
            String name = System.getenv("SAPI_HOST");
            String uuid = System.getenv("SAPI_UUID");
            String ip = System.getenv("SAPI_IP");
            Assumptions.assumeTrue(name != null && !name.isBlank() && uuid != null && !uuid.isBlank()
                    && ip != null && !ip.isBlank(), "set SAPI_HOST, SAPI_UUID and SAPI_IP to run against a Server API host");
            String port = System.getenv("SAPI_PORT");
            String security = System.getenv("SAPI_SECURITY");
            return new Host(name.trim(), port == null || port.isBlank() ? 8194 : Integer.parseInt(port.trim()),
                    Integer.parseInt(uuid.trim()), ip.trim(), security == null || security.isBlank() ? DEFAULT_SECURITY : security.trim());
        }

        Session start() throws Exception {
            SessionOptions options = new SessionOptions();
            options.setServerHost(name);
            options.setServerPort(port);
            Session session = new Session(options);
            assertTrue(session.start(), "the session did not start");
            assertTrue(session.openService("//blp/apiauth"), "//blp/apiauth did not open");
            assertTrue(session.openService(Blpapi.REFDATA), "//blp/refdata did not open");
            return session;
        }

        /**
         * Authorises the user, leaving the queue the authorisation was sent with open or purging it.
         */
        Identity authorise(Session session, boolean purgeTheQueue) throws Exception {
            Request request = session.getService("//blp/apiauth").createAuthorizationRequest();
            request.set("uuid", uuid);
            request.set("ipAddress", ip);
            Identity identity = session.createIdentity();
            EventQueue queue = new EventQueue();
            session.sendAuthorizationRequest(request, identity, queue, new CorrelationID("authorisation"));
            boolean success = false;
            while (true) {
                Event event = queue.nextEvent(30_000);
                for (Message m : event) success |= m.messageType().toString().equals("AuthorizationSuccess");
                if (event.eventType() == Event.EventType.RESPONSE || event.eventType() == Event.EventType.REQUEST_STATUS
                        || event.eventType() == Event.EventType.TIMEOUT) break;
            }
            assertTrue(success, "the user was not authorised");
            if (purgeTheQueue) queue.purge();
            return identity;
        }
    }

    /**
     * The outcome of a reference data request for the last price, as the identity, or as nobody when the identity is
     * null: the price, or a description of the refusal.
     */
    record Outcome(Double price, String refusal) {

        static Outcome of(Session session, Host host, Identity identity) throws Exception {
            Service refdata = session.getService(Blpapi.REFDATA);
            Request request = refdata.createRequest("ReferenceDataRequest");
            request.append("securities", host.security());
            request.append("fields", "PX_LAST");
            EventQueue queue = new EventQueue();
            if (identity == null) session.sendRequest(request, queue, new CorrelationID("request"));
            else session.sendRequest(request, identity, queue, new CorrelationID("request"));
            Double price = null;
            StringBuilder refusal = new StringBuilder();
            while (true) {
                Event event = queue.nextEvent(30_000);
                for (Message m : event) {
                    if (m.messageType().toString().equals("ReferenceDataResponse") && !m.hasElement("responseError")) {
                        Element securities = m.getElement("securityData");
                        Element fieldData = securities.getValueAsElement(0).getElement("fieldData");
                        if (fieldData.hasElement("PX_LAST")) price = fieldData.getElementAsFloat64("PX_LAST");
                    } else {
                        refusal.append(event.eventType()).append(' ').append(Blpapi.oneLine(m)).append(" | ");
                    }
                }
                if (event.eventType() == Event.EventType.RESPONSE || event.eventType() == Event.EventType.REQUEST_STATUS
                        || event.eventType() == Event.EventType.TIMEOUT) break;
            }
            return new Outcome(price, refusal.toString());
        }
    }

    /**
     * On a Server API host in user mode a request without an identity is refused with the category {@code NO_AUTH}.
     */
    @Test
    @Timeout(value = 3, unit = TimeUnit.MINUTES)
    void aRequestWithoutAnIdentityIsRefused() throws Exception {
        Host host = Host.fromEnvironment();
        Session session = host.start();
        try {
            Outcome outcome = Outcome.of(session, host, null);
            assertEquals(null, outcome.price(), outcome.refusal());
            assertTrue(outcome.refusal().contains("NO_AUTH"), outcome.refusal());
        } finally {
            session.stop();
        }
    }

    /**
     * An authorised identity serves requests as long as the queue its authorisation was sent with is left alone, and
     * stays authorised ten seconds later.
     */
    @Test
    @Timeout(value = 3, unit = TimeUnit.MINUTES)
    void anIdentityWhoseAuthorisationQueueIsKeptServesRequests() throws Exception {
        Host host = Host.fromEnvironment();
        Session session = host.start();
        try {
            Identity identity = host.authorise(session, false);
            Service refdata = session.getService(Blpapi.REFDATA);
            assertTrue(identity.isAuthorized(refdata));
            Outcome first = Outcome.of(session, host, identity);
            assertTrue(first.price() != null && first.price() > 0, first.refusal());
            Thread.sleep(10_000);
            assertTrue(identity.isAuthorized(refdata), "no longer authorised after 10 s");
            Outcome later = Outcome.of(session, host, identity);
            assertTrue(later.price() != null && later.price() > 0, later.refusal());
        } finally {
            session.stop();
        }
    }

    /**
     * Purging the queue an authorisation was sent with cancels the authorisation: the identity is no longer authorised
     * for the service, and a request as that identity fails with {@code REQUEST_STATUS}, {@code RequestFailure},
     * category {@code CANCELLED}, "Request cancelled due to authorization failure".
     */
    @Test
    @Timeout(value = 3, unit = TimeUnit.MINUTES)
    void purgingTheAuthorisationQueueCancelsTheAuthorisation() throws Exception {
        Host host = Host.fromEnvironment();
        Session session = host.start();
        try {
            Identity identity = host.authorise(session, true);
            assertFalse(identity.isAuthorized(session.getService(Blpapi.REFDATA)));
            Outcome outcome = Outcome.of(session, host, identity);
            assertEquals(null, outcome.price());
            assertTrue(outcome.refusal().contains("RequestFailure") && outcome.refusal().contains("CANCELLED")
                    && outcome.refusal().contains("Request cancelled due to authorization failure"), outcome.refusal());
        } finally {
            session.stop();
        }
    }

    /**
     * An authorisation cancelled before Bloomberg answered it is withdrawn: nothing arrives for it afterwards, neither
     * an outcome nor a failure, over fifteen seconds.
     */
    @Test
    @Timeout(value = 3, unit = TimeUnit.MINUTES)
    void anAuthorisationCancelledBeforeItIsAnsweredIsWithdrawn() throws Exception {
        Host host = Host.fromEnvironment();
        Blpapi.Feed feed = new Blpapi.Feed();
        SessionOptions options = new SessionOptions();
        options.setServerHost(host.name());
        options.setServerPort(host.port());
        Session session = new Session(options, feed);
        assertTrue(session.start(), "the session did not start");
        assertTrue(session.openService("//blp/apiauth"), "//blp/apiauth did not open");
        try {
            Request request = session.getService("//blp/apiauth").createAuthorizationRequest();
            request.set("uuid", host.uuid());
            request.set("ipAddress", host.ip());
            CorrelationID correlationId = new CorrelationID(1);
            session.sendAuthorizationRequest(request, session.createIdentity(), correlationId);
            session.cancel(correlationId);
            Thread.sleep(15_000);
            assertEquals(List.of(), feed.of(1).stream().map(s -> s.eventType() + " " + s.messageType()).toList());
        } finally {
            session.stop();
        }
    }
}
