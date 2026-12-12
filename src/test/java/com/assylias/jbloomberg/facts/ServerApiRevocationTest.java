package com.assylias.jbloomberg.facts;

import com.assylias.jbloomberg.facts.Blpapi.Feed;
import com.assylias.jbloomberg.facts.Blpapi.Seen;
import com.assylias.jbloomberg.facts.ServerApiAuthorisationTest.Host;
import com.assylias.jbloomberg.facts.ServerApiAuthorisationTest.Outcome;
import com.bloomberglp.blpapi.CorrelationID;
import com.bloomberglp.blpapi.Element;
import com.bloomberglp.blpapi.Identity;
import com.bloomberglp.blpapi.Request;
import com.bloomberglp.blpapi.Service;
import com.bloomberglp.blpapi.Session;
import com.bloomberglp.blpapi.SessionOptions;
import com.bloomberglp.blpapi.Subscription;
import com.bloomberglp.blpapi.SubscriptionList;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What Bloomberg sends when the identity of a user in use on a Server API host is revoked (Server API, blpapi
 * 3.26.10.1, first observed in November 2026, by logging the user out of the Bloomberg terminal). A person must act:
 * the test asks for the revocation, in its output and in {@code build/terminal-facts/server-api-revocation.txt}, and
 * waits up to five minutes. Same environment variables as {@link ServerApiAuthorisationTest}; skipped without them.
 * <p>
 * Run with {@code ./gradlew test -Pgroups=manual --tests "*ServerApiRevocationTest" -i}, then log the user out of the
 * terminal when told.
 * <p>
 * The facts: the session receives the message {@code AuthorizationRevoked} (event type {@code AUTHORIZATION_STATUS})
 * with a reason in the category {@code NO_AUTH} ({@code INVALID_DISPLAY}, code 103, when the user logged out of the
 * terminal); within a second, in practice a few milliseconds, the subscription made as the identity ends with
 * {@code SubscriptionTerminated}, category {@code CANCELLED}, which does not name the authorisation, and a request made
 * as the identity and still in flight fails with {@code RequestFailure}, category {@code CANCELLED}, "Request
 * cancelled due to authorization failure"; requests made as the identity after the revocation are not refused by
 * blpapi itself but reach Bloomberg as if without a user, and fail with {@code NO_AUTH}; the identity is then no longer
 * authorised for the service.
 */
@Tag("manual")
@SuppressWarnings("deprecation")
class ServerApiRevocationTest {

    @Test
    @Timeout(value = 15, unit = TimeUnit.MINUTES)
    void revokingTheIdentityEndsItsSubscriptionsAndFailsItsLaterRequests() throws Exception {
        Host host = Host.fromEnvironment();
        Feed feed = new Feed();
        SessionOptions options = new SessionOptions();
        options.setServerHost(host.name());
        options.setServerPort(host.port());
        Session session = new Session(options, feed);
        assertTrue(session.start(), "the session did not start");
        assertTrue(session.openService("//blp/apiauth") && session.openService(Blpapi.REFDATA)
                && session.openService(Blpapi.MKTDATA), "a service did not open");
        try {
            Request authorisation = session.getService("//blp/apiauth").createAuthorizationRequest();
            authorisation.set("uuid", host.uuid());
            authorisation.set("ipAddress", host.ip());
            Identity identity = session.createIdentity();
            session.sendAuthorizationRequest(authorisation, identity, new CorrelationID(1));
            assertTrue(feed.await(s -> s.is("AuthorizationSuccess"), Duration.ofSeconds(30)), "not authorised in 30 s");
            Service refdata = session.getService(Blpapi.REFDATA);
            assertTrue(identity.isAuthorized(refdata));

            SubscriptionList list = new SubscriptionList();
            list.add(new Subscription(host.security(), List.of("LAST_PRICE", "BID", "ASK"), List.of("useGMT"), new CorrelationID(2)));
            session.subscribe(list, identity);
            assertTrue(feed.await(s -> s.is("SubscriptionStarted"), Duration.ofSeconds(30)), "no SubscriptionStarted");
            Thread requests = Thread.ofVirtual().start(() -> {
                for (long n = 100; !feed.any(s -> s.is("AuthorizationRevoked")); n++) {
                    try {
                        Request request = refdata.createRequest("ReferenceDataRequest");
                        request.append("securities", host.security());
                        request.append("fields", "PX_LAST");
                        session.sendRequest(request, identity, new CorrelationID(n));
                        Thread.sleep(100);
                    } catch (InterruptedException e) {
                        return;
                    } catch (Exception e) {
                        Blpapi.report("server-api-revocation", "a request threw " + e);
                    }
                }
            });

            Blpapi.report("server-api-revocation", "REVOKE THE IDENTITY NOW: log the user out of the Bloomberg terminal"
                    + " (waiting up to 5 minutes)");
            assertTrue(feed.await(s -> s.is("AuthorizationRevoked"), Duration.ofMinutes(5)), "no AuthorizationRevoked in 5 minutes");
            Thread.sleep(10_000);
            requests.interrupt();
            requests.join(5_000);

            Seen revoked = feed.where(s -> s.is("AuthorizationRevoked")).get(0);
            assertEquals("AUTHORIZATION_STATUS", revoked.eventType());
            assertEquals("NO_AUTH", revoked.element().getElement("reason").getElementAsString("category"),
                    Blpapi.oneLine(revoked.message()));
            Seen terminated = feed.where(s -> s.is("SubscriptionTerminated")).stream().findFirst().orElse(null);
            assertNotNull(terminated, "the subscription was not terminated");
            Element reason = terminated.element().getElement("reason");
            assertEquals("CANCELLED", reason.getElementAsString("category"), Blpapi.oneLine(terminated.message()));
            assertFalse(Blpapi.oneLine(terminated.message()).toLowerCase(Locale.ROOT).contains("authori"),
                    "the termination names the authorisation: " + Blpapi.oneLine(terminated.message()));
            assertTrue(Duration.between(revoked.at(), terminated.at()).toMillis() < 1_000,
                    "the subscription ended " + Duration.between(revoked.at(), terminated.at()) + " after the revocation");
            Seen cancelled = feed.where(s -> s.is("RequestFailure")).stream().findFirst().orElse(null);
            assertNotNull(cancelled, "no request in flight failed");
            assertTrue(Blpapi.oneLine(cancelled.message()).contains("CANCELLED")
                    && Blpapi.oneLine(cancelled.message()).contains("Request cancelled due to authorization failure"),
                    Blpapi.oneLine(cancelled.message()));
            assertTrue(Duration.between(revoked.at(), cancelled.at()).toMillis() < 1_000,
                    "the request in flight failed " + Duration.between(revoked.at(), cancelled.at())
                            + " after the revocation");

            Outcome after = Outcome.of(session, host, identity);
            assertEquals(null, after.price(), "a request as the revoked identity returned a price");
            assertTrue(after.refusal().contains("NO_AUTH"), after.refusal());
            assertFalse(identity.isAuthorized(refdata), "the identity is still authorised");
            Blpapi.report("server-api-revocation", "revoked: " + Blpapi.oneLine(revoked.message()));
        } finally {
            session.stop();
        }
    }
}
