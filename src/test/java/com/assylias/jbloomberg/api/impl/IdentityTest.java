package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.Authorisation;
import com.assylias.jbloomberg.api.AuthorisationException;
import com.assylias.jbloomberg.api.BloombergSession;
import com.assylias.jbloomberg.api.Connection;
import com.assylias.jbloomberg.api.ConnectionException;
import com.assylias.jbloomberg.api.Fields;
import com.assylias.jbloomberg.api.Identity;
import com.assylias.jbloomberg.api.RequestException;
import com.assylias.jbloomberg.api.RequestTimeoutException;
import com.assylias.jbloomberg.api.SessionChange;
import com.assylias.jbloomberg.api.Subscription;
import com.assylias.jbloomberg.api.SubscriptionEvent;
import com.assylias.jbloomberg.api.SubscriptionOptions;
import com.bloomberglp.blpapi.AuthOptions;
import com.bloomberglp.blpapi.CorrelationID;
import com.bloomberglp.blpapi.Element;
import com.bloomberglp.blpapi.EventQueue;
import com.bloomberglp.blpapi.Request;
import com.bloomberglp.blpapi.Service;
import com.bloomberglp.blpapi.SubscriptionList;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What an identity is for its user: when Bloomberg withdraws it, which session it belongs to, how long it lives and
 * what its entitlements are.
 */
@Unrecorded("Each test chooses the outcome of its authorisations, which a desktop terminal never gives, and no change "
        + "of a user's entitlements and no seat type has been seen")
class IdentityTest {

    private static final String SECURITY = "ESA Index";
    private static final String EQUITY = "IBM US Equity";
    private static final Authorisation USER = Authorisation.serverApi(1234, "10.0.0.1");

    record Quote(@Nullable Double lastPrice, @Nullable Double ask, @Nullable Integer askSize) {}

    private static Element authorised() {
        return Invented.seq("AuthorizationSuccess").build();
    }

    private static Element entitlements(int... eids) {
        Invented.Arr array = Invented.arr("eids");
        for (int eid : eids) array.add(Invented.integer("eid", eid));
        return Invented.seq("UserEntitlementsResponse").with("eids", array.build()).build();
    }

    // ---- revocation -----------------------------------------------------------------------------------------------

    @Nested
    class Revocation {

        @Test
        void anIdentityBloombergRevokedSaysWhy() {
            FakeTerminal terminal = new FakeTerminal().authorisesWith(authorised());
            try (BloombergSession session = terminal.connect()) {
                Identity identity = session.authorise(USER);
                assertTrue(identity.revocation().isEmpty());

                terminal.revoke(terminal.identities().get(0));

                SessionChange.Reason reason = identity.revocation().orElseThrow(
                        () -> new AssertionError("the identity does not know it was revoked"));
                assertEquals("NO_AUTH", reason.category());
                assertEquals("INVALID_DISPLAY", reason.subcategory());
                assertEquals(103, reason.code());
                assertEquals("Bloomberg Professional Service is not on the specified display", reason.description());
            }
        }

        @Test
        void aRequestAfterTheRevocationIsRefusedBeforeItIsSent() {
            FakeTerminal terminal = new FakeTerminal().authorisesWith(authorised())
                    .answers(RequestName.REFERENCE_DATA, values -> values.set(EQUITY, "PX_LAST", 123.5));
            try (BloombergSession session = terminal.connect()) {
                BloombergSession view = session.as(session.authorise(USER));
                terminal.revoke(terminal.identities().get(0));
                int sent = terminal.sent().size();

                AuthorisationException e = assertThrows(AuthorisationException.class,
                        () -> view.get(EQUITY, Fields.PX_LAST));

                assertEquals("NO_AUTH", e.category());
                assertTrue(e.getMessage().contains("not on the specified display"), e.getMessage());
                assertEquals(sent, terminal.sent().size(), "the request was sent");
            }
        }

        @Test
        void aSubscriptionAfterTheRevocationIsRefused() {
            FakeTerminal terminal = new FakeTerminal().authorisesWith(authorised());
            try (BloombergSession session = terminal.connect()) {
                BloombergSession view = session.as(session.authorise(USER));
                terminal.revoke(terminal.identities().get(0));

                assertThrows(AuthorisationException.class, () -> view.subscribe(List.of(SECURITY), Quote.class,
                        SubscriptionOptions.defaults(), e -> { }));
                assertTrue(terminal.subscribed().isEmpty());
            }
        }

        @Test
        void theSubscriptionsOfARevokedIdentityFailNamingTheRevocation() {
            List<SubscriptionEvent<Quote>> events = new CopyOnWriteArrayList<>();
            FakeTerminal terminal = new FakeTerminal().authorisesWith(authorised());
            try (BloombergSession session = terminal.connect()) {
                BloombergSession view = session.as(session.authorise(USER));
                Subscription<Quote> subscription = view.subscribe(List.of(SECURITY), Quote.class,
                        SubscriptionOptions.defaults(), events::add);
                terminal.push(terminal.correlationIdOf(SECURITY), q -> q.set("LAST_PRICE", 1.5));

                terminal.revoke(terminal.identities().get(0));
                ((DefaultSession) session).awaitDelivery();

                SubscriptionEvent.Failed<Quote> failed = events.stream()
                        .filter(e -> e instanceof SubscriptionEvent.Failed<Quote>)
                        .map(e -> (SubscriptionEvent.Failed<Quote>) e)
                        .findFirst().orElseThrow(() -> new AssertionError("no Failed: " + events));
                assertEquals("NO_AUTH", failed.error().category(), failed.toString());
                assertTrue(failed.error().message().contains("not on the specified display"), failed.toString());
                assertTrue(subscription.securities().isEmpty());
            }
        }

        /**
         * A request in flight when the identity is revoked fails as Bloomberg cancels it, within milliseconds of the
         * revocation, rather than waiting for an answer that never comes.
         */
        @Test
        @Timeout(10)
        void aRequestInFlightWhenTheIdentityIsRevokedFails() throws Exception {
            FakeTerminal terminal = new FakeTerminal().authorisesWith(authorised());
            try (BloombergSession session = terminal.connect(Connection.desktop()
                    .requestTimeout(Duration.ofSeconds(30)))) {
                BloombergSession view = session.as(session.authorise(USER));
                terminal.answersAfter(Duration.ofMinutes(1));
                CompletableFuture<Throwable> thrown = new CompletableFuture<>();
                Thread.ofVirtual().start(() -> {
                    try {
                        view.get(EQUITY, Fields.PX_LAST);
                        thrown.complete(new AssertionError("answered"));
                    } catch (RuntimeException e) {
                        thrown.complete(e);
                    }
                });
                while (terminal.answered().isEmpty()) Thread.onSpinWait();

                terminal.revoke(terminal.identities().get(0));

                RequestException e = assertInstanceOf(RequestException.class, thrown.get(5, TimeUnit.SECONDS));
                assertEquals("CANCELLED", e.category());
                assertTrue(e.getMessage().contains("Request cancelled due to authorization failure"), e.getMessage());
            }
        }

        @Test
        void theEntitlementsOfARevokedIdentityAreRefused() {
            FakeTerminal terminal = new FakeTerminal().authorisesWith(authorised());
            try (BloombergSession session = terminal.connect()) {
                Identity identity = session.authorise(USER);
                assertEquals(Set.of(1, 2, 3), identity.entitlements());

                terminal.revoke(terminal.identities().get(0));

                AuthorisationException e = assertThrows(AuthorisationException.class, identity::entitlements);
                assertEquals("NO_AUTH", e.category());
            }
        }

        @Test
        void entitlementsFollowAChangeOfEntitlements() {
            FakeTerminal terminal = new FakeTerminal().authorisesWith(authorised())
                    .answersInvented(RequestName.USER_ENTITLEMENTS, entitlements(1));
            try (BloombergSession session = terminal.connect()) {
                Identity identity = session.authorise(USER);
                assertEquals(Set.of(1), identity.entitlements());
                terminal.answersInvented(RequestName.USER_ENTITLEMENTS, entitlements(2));

                terminal.changeEntitlements(terminal.identities().get(0));

                assertEquals(Set.of(2), identity.entitlements());
                assertEquals(Set.of(2), identity.entitlements());
                assertEquals(2, terminal.sent(RequestName.USER_ENTITLEMENTS).size(), "the new set is kept");
            }
        }

        /**
         * blpapi gives the identity's authorisation outcome first and its identity after: a revocation in between
         * leaves no identity to hand out.
         */
        @Test
        void anIdentityRevokedBeforeAuthoriseReturnsIsRefused() {
            FakeTerminal terminal = new FakeTerminal().authorisesWith(authorised());
            try (BloombergSession session = terminal.connect(Connection.desktop(),
                    calls -> new RevokingAtOnce(terminal))) {
                AuthorisationException e = assertThrows(AuthorisationException.class,
                        () -> session.authorise(Authorisation.user()));
                assertEquals("NO_AUTH", e.category());
            }
        }
    }

    // ---- entitlement checks ---------------------------------------------------------------------------------------

    @Nested
    class EntitlementChecks {

        private static final String REFDATA = "//blp/refdata";
        private static final String MKTDATA = "//blp/mktdata";

        @Test
        void anIdentityHasTheEntitlementsItHoldsAndNoOther() {
            FakeTerminal terminal = new FakeTerminal().authorisesWith(authorised()).entitles(14005, 14006);
            try (BloombergSession session = terminal.connect()) {
                Identity identity = session.authorise(USER);

                assertTrue(identity.hasEntitlements(REFDATA, List.of(14005)));
                assertTrue(identity.hasEntitlements(REFDATA, Set.of(14005, 14006)));
                assertFalse(identity.hasEntitlements(REFDATA, List.of(14005, 99)));
            }
        }

        @Test
        void theCheckIsBlpapisForTheServiceNamedWhichIsOpenedFirst() {
            FakeTerminal terminal = new FakeTerminal().authorisesWith(authorised()).entitles(14005);
            try (BloombergSession session = terminal.connect()) {
                Identity identity = session.authorise(USER);

                identity.hasEntitlements(MKTDATA, List.of(14005, 7));
                identity.hasEntitlements(REFDATA, List.of());

                assertEquals(List.of(new FakeTerminal.EntitlementCheck(MKTDATA, List.of(14005, 7)),
                        new FakeTerminal.EntitlementCheck(REFDATA, List.of())), terminal.entitlementChecks());
                assertTrue(terminal.openedServices().contains(MKTDATA), terminal.openedServices().toString());
            }
        }

        @Test
        void aRevokedIdentityIsRefusedWithoutAskingBlpapi() {
            FakeTerminal terminal = new FakeTerminal().authorisesWith(authorised()).entitles(14005);
            try (BloombergSession session = terminal.connect()) {
                Identity identity = session.authorise(USER);
                assertTrue(identity.hasEntitlements(REFDATA, List.of(14005)));

                terminal.revoke(terminal.identities().get(0));

                AuthorisationException e = assertThrows(AuthorisationException.class,
                        () -> identity.hasEntitlements(REFDATA, List.of(14005)));
                assertEquals("NO_AUTH", e.category());
                assertEquals(1, terminal.entitlementChecks().size());
            }
        }

        @Test
        void aCheckAfterTheSessionClosedIsRefused() {
            FakeTerminal terminal = new FakeTerminal().authorisesWith(authorised()).entitles(14005);
            BloombergSession session = terminal.connect();
            Identity identity = session.authorise(USER);
            session.close();

            assertThrows(IllegalStateException.class, () -> identity.hasEntitlements(REFDATA, List.of(14005)));
            assertTrue(terminal.entitlementChecks().isEmpty());
        }

        @Test
        void aNullIdIsRefused() {
            FakeTerminal terminal = new FakeTerminal().authorisesWith(authorised()).entitles(14005);
            try (BloombergSession session = terminal.connect()) {
                Identity identity = session.authorise(USER);
                List<Integer> withNull = new ArrayList<>();
                withNull.add(null);

                assertThrows(NullPointerException.class, () -> identity.hasEntitlements(REFDATA, withNull));
                assertTrue(terminal.entitlementChecks().isEmpty());
            }
        }
    }

    // ---- seat type ------------------------------------------------------------------------------------------------

    @Nested
    class SeatTypes {

        private Optional<Identity.SeatType> seatTypeOf(com.bloomberglp.blpapi.Identity.SeatType reported) {
            FakeTerminal terminal = new FakeTerminal().authorisesWith(authorised()).seats(reported);
            try (BloombergSession session = terminal.connect()) {
                return session.authorise(USER).seatType();
            }
        }

        @Test
        void aBpsUserHasABpsSeat() {
            assertEquals(Optional.of(Identity.SeatType.BPS),
                    seatTypeOf(com.bloomberglp.blpapi.Identity.SeatType.BPS));
        }

        @Test
        void aNonBpsUserHasANonBpsSeat() {
            assertEquals(Optional.of(Identity.SeatType.NON_BPS),
                    seatTypeOf(com.bloomberglp.blpapi.Identity.SeatType.NONBPS));
        }

        @Test
        void aSeatTypeBlpapiCannotGiveIsEmpty() {
            assertEquals(Optional.empty(), seatTypeOf(com.bloomberglp.blpapi.Identity.SeatType.INVALID_SEAT));
        }

        @Test
        void theSeatTypeOfARevokedIdentityIsRefused() {
            FakeTerminal terminal = new FakeTerminal().authorisesWith(authorised())
                    .seats(com.bloomberglp.blpapi.Identity.SeatType.BPS);
            try (BloombergSession session = terminal.connect()) {
                Identity identity = session.authorise(USER);
                terminal.revoke(terminal.identities().get(0));

                AuthorisationException e = assertThrows(AuthorisationException.class, identity::seatType);
                assertEquals("NO_AUTH", e.category());
                assertTrue(e.getMessage().contains(identity.toString()), e.getMessage());
            }
        }

        @Test
        void theSeatTypeAfterTheSessionClosedIsRefused() {
            FakeTerminal terminal = new FakeTerminal().authorisesWith(authorised())
                    .seats(com.bloomberglp.blpapi.Identity.SeatType.BPS);
            BloombergSession session = terminal.connect();
            Identity identity = session.authorise(USER);
            session.close();

            assertThrows(IllegalStateException.class, identity::seatType);
        }
    }

    // ---- which session, how long ----------------------------------------------------------------------------------

    @Nested
    class Lifetime {

        @Test
        void anIdentityAuthorisedOnAnotherSessionIsRefused() {
            FakeTerminal first = new FakeTerminal().authorisesWith(authorised());
            FakeTerminal second = new FakeTerminal();
            try (BloombergSession a = first.connect(); BloombergSession b = second.connect()) {
                Identity identity = a.authorise(USER);

                IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> b.as(identity));
                assertTrue(e.getMessage().contains("another session"), e.getMessage());
            }
        }

        @Test
        void entitlementsOutliveTheViewThatAuthorisedTheIdentity() {
            FakeTerminal terminal = new FakeTerminal().authorisesWith(authorised())
                    .answersInvented(RequestName.USER_ENTITLEMENTS, entitlements(1));
            try (BloombergSession session = terminal.connect()) {
                BloombergSession view = session.as(session.authorise(USER));
                Identity other = view.authorise(Authorisation.serverApi(5678, "10.0.0.2"));
                view.close();

                assertEquals(Set.of(1), other.entitlements());
                assertEquals(null, terminal.sends().getLast().identity(), "looked up as the session, not the view");
            }
        }

        @Test
        void entitlementsAfterTheSessionClosedAreRefused() {
            FakeTerminal terminal = new FakeTerminal().authorisesWith(authorised());
            BloombergSession session = terminal.connect();
            Identity identity = session.authorise(USER);
            session.close();

            assertThrows(IllegalStateException.class, identity::entitlements);
        }

        @Test
        void entitlementsReadBeforeTheSessionClosedAreRefusedAfter() {
            FakeTerminal terminal = new FakeTerminal().authorisesWith(authorised());
            BloombergSession session = terminal.connect();
            Identity identity = session.authorise(USER);
            assertEquals(Set.of(1, 2, 3), identity.entitlements());
            session.close();

            assertThrows(IllegalStateException.class, identity::entitlements);
        }

        /**
         * A view used for one call and dropped costs its root nothing once that call is over.
         */
        @Test
        void aViewHoldingNothingIsNotKeptByItsSession() {
            FakeTerminal terminal = new FakeTerminal().authorisesWith(authorised())
                    .answers(RequestName.REFERENCE_DATA, values -> values.set(EQUITY, "PX_LAST", 123.5));
            try (BloombergSession session = terminal.connect()) {
                Identity identity = session.authorise(USER);
                for (int i = 0; i < 100; i++) session.as(identity).get(EQUITY, Fields.PX_LAST);

                assertEquals(0, ((DefaultSession) session).ownedCount());
            }
        }

        @Test
        void aViewHoldingASubscriptionIsEndedWithItsSession() {
            List<SubscriptionEvent<Quote>> events = new CopyOnWriteArrayList<>();
            FakeTerminal terminal = new FakeTerminal().authorisesWith(authorised());
            BloombergSession session = terminal.connect();
            BloombergSession view = session.as(session.authorise(USER));
            Subscription<Quote> subscription = view.subscribe(List.of(SECURITY), Quote.class,
                    SubscriptionOptions.defaults(), events::add);
            assertEquals(1, ((DefaultSession) session).ownedCount());

            session.close();

            assertTrue(events.stream()
                            .anyMatch(e -> e instanceof SubscriptionEvent.Terminated<Quote> t && t.bySession()),
                    events.toString());
            assertTrue(subscription.securities().isEmpty());
        }

        @Test
        void aViewIsLetGoOnceItsSubscriptionIsClosed() {
            FakeTerminal terminal = new FakeTerminal().authorisesWith(authorised());
            try (BloombergSession session = terminal.connect()) {
                BloombergSession view = session.as(session.authorise(USER));
                view.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults(), e -> { }).close();

                assertEquals(0, ((DefaultSession) session).ownedCount());
            }
        }
    }

    // ---- authorising ----------------------------------------------------------------------------------------------

    @Nested
    class Authorising {

        @Test
        @Timeout(10)
        void closingTheSessionReleasesAnAuthoriseWaiting() throws Exception {
            FakeTerminal terminal = new FakeTerminal();
            BloombergSession session = terminal.connect(Connection.desktop().requestTimeout(Duration.ofSeconds(30)));
            CompletableFuture<Throwable> thrown = new CompletableFuture<>();
            Thread.ofVirtual().start(() -> {
                try {
                    session.authorise(Authorisation.user());
                    thrown.complete(new AssertionError("authorised"));
                } catch (RuntimeException e) {
                    thrown.complete(e);
                }
            });
            while (terminal.authorisations().isEmpty()) Thread.onSpinWait();

            session.close();

            assertInstanceOf(IllegalStateException.class, thrown.get(5, TimeUnit.SECONDS));
        }

        /**
         * A caller that gave up on an authorisation holds no identity, so the library withdraws the authorisation
         * rather than leave Bloomberg to authorise an identity nobody holds.
         */
        @Test
        void anAuthorisationThatTimedOutIsCancelledAndForgotten() {
            FakeTerminal terminal = new FakeTerminal().authorisesWith(authorised())
                    .answersAfter(Duration.ofMillis(300));
            try (BloombergSession session = terminal.connect(Connection.desktop().connectTimeout(Duration.ofSeconds(5))
                    .requestTimeout(Duration.ofMillis(50)))) {
                assertThrows(RequestTimeoutException.class, () -> session.authorise(Authorisation.user()));

                assertEquals(1, terminal.cancelled().size(), "the authorisation was not cancelled");
                assertEquals(0, ((DefaultSession) session).authorisationsPending());
            }
        }

        @Test
        void anAuthorisationWhoseCallerIsInterruptedIsCancelledAndForgotten() throws Exception {
            FakeTerminal terminal = new FakeTerminal();
            try (BloombergSession session = terminal.connect(
                    Connection.desktop().requestTimeout(Duration.ofSeconds(30)))) {
                Thread caller = Thread.ofVirtual().start(() -> {
                    try {
                        session.authorise(Authorisation.application("app"));
                    } catch (RuntimeException e) {
                        // expected
                    }
                });
                while (terminal.authorisations().isEmpty()) Thread.onSpinWait();

                caller.interrupt();
                caller.join(5_000);

                assertEquals(1, terminal.cancelled().size(), "the authorisation was not cancelled");
                assertEquals(0, ((DefaultSession) session).authorisationsPending());
            }
        }

        @Test
        void aServerApiAuthorisationRefusedAsARequestIsAnAuthorisationException() {
            Element failure = Invented.seq("RequestFailure")
                    .with(Invented.seq("reason")
                            .with(Invented.string("category", "NO_AUTH"))
                            .with(Invented.string("description", "Not allowed")))
                    .build();
            FakeTerminal terminal = new FakeTerminal().authorisesWith(failure);
            try (BloombergSession session = terminal.connect()) {
                AuthorisationException e = assertThrows(AuthorisationException.class, () -> session.authorise(USER));
                assertEquals("NO_AUTH", e.category());
            }
        }

        @Test
        void aFailedEntitlementLookupIsAnError() {
            Element refused = Invented.seq("ResponseError")
                    .with(Invented.string("category", "NO_AUTH"))
                    .with(Invented.string("subcategory", "INVALID_USER"))
                    .with(Invented.integer("code", 12))
                    .with(Invented.string("message", "Unknown user"))
                    .with(Invented.string("source", "apiauth"))
                    .build();
            FakeTerminal terminal = new FakeTerminal().authorisesWith(authorised())
                    .answersInvented(RequestName.USER_ENTITLEMENTS, refused);
            try (BloombergSession session = terminal.connect()) {
                Identity identity = session.authorise(USER);

                RequestException e = assertThrows(RequestException.class, identity::entitlements);
                assertEquals("NO_AUTH", e.category());
                assertTrue(e.getMessage().contains("Unknown user"), e.getMessage());
            }
        }

        @Test
        void aUuidMustBePositive() {
            assertThrows(IllegalArgumentException.class, () -> Authorisation.serverApi(-5, "10.0.0.1"));
            assertThrows(IllegalArgumentException.class, () -> Authorisation.serverApi(0, "10.0.0.1"));
        }

        /**
         * Only a Server API user named by UUID has entitlements Bloomberg looks up: a user id names none, digits or
         * not, alone or with an application.
         */
        @Test
        void aUserNamedByIdHasNoEntitlementsToLookUp() {
            FakeTerminal terminal = new FakeTerminal().authorisesWith(authorised());
            try (BloombergSession session = terminal.connect()) {
                Identity alone = session.authorise(
                        Authorisation.user(Authorisation.AuthUser.manual("123456", "10.0.0.1")));
                Identity withApplication = session.authorise(Authorisation.userAndApplication(
                        Authorisation.AuthUser.manual("123456", "10.0.0.1"), "app"));

                assertEquals(Set.of(), alone.entitlements());
                assertEquals(Set.of(), withApplication.entitlements());
                assertEquals(List.of(), terminal.sent(RequestName.USER_ENTITLEMENTS));
            }
        }

        /**
         * A close that comes after {@code authorise} checked the session, and before it registered the outcome it
         * waits for, still releases it at once rather than leave it to the request timeout.
         */
        @Test
        @Timeout(10)
        void aCloseRacingAnAuthoriseReleasesIt() {
            FakeTerminal terminal = new FakeTerminal();
            ClosingWhileAuthorising calls = new ClosingWhileAuthorising(terminal);
            BloombergSession session = terminal.connect(Connection.desktop().connectTimeout(Duration.ofSeconds(5))
                    .requestTimeout(Duration.ofSeconds(30)), ignored -> calls);
            calls.session = session;

            assertThrows(IllegalStateException.class, () -> session.authorise(USER));
        }

        @Test
        void aManualUserAloneCannotBeTheSessionIdentity() {
            Connection server = Connection.server("bpipe", 8194);

            assertThrows(IllegalArgumentException.class, () -> server.sessionIdentity(USER));
            assertThrows(IllegalArgumentException.class, () -> server.sessionIdentity(
                    Authorisation.user(Authorisation.AuthUser.manual("user@firm", "10.0.0.1"))));
            server.sessionIdentity(Authorisation.userAndApplication(
                    Authorisation.AuthUser.manual("user@firm", "10.0.0.1"), "app"));
        }
    }

    // ---- secrets --------------------------------------------------------------------------------------------------

    @Nested
    class Secrets {

        private static final String TOKEN = "T0K3N-SECRET";

        @Test
        void aTokenIsNotPrinted() {
            assertFalse(Authorisation.token(TOKEN).toString().contains(TOKEN));
        }

        @Test
        void anIdentityDoesNotPrintItsToken() {
            FakeTerminal terminal = new FakeTerminal().authorisesWith(authorised());
            try (BloombergSession session = terminal.connect()) {
                Identity identity = session.authorise(Authorisation.token(TOKEN));
                assertFalse(identity.toString().contains(TOKEN), identity.toString());
                assertFalse(session.as(identity).toString().contains(TOKEN));
            }
        }

        @Test
        void anAuthorisationTimeoutDoesNotPrintTheToken() {
            try (BloombergSession session = new FakeTerminal().connect(Connection.desktop()
                    .connectTimeout(Duration.ofSeconds(5)).requestTimeout(Duration.ofMillis(50)))) {
                RequestTimeoutException e = assertThrows(RequestTimeoutException.class,
                        () -> session.authorise(Authorisation.token(TOKEN)));
                assertFalse(e.getMessage().contains(TOKEN), e.getMessage());
            }
        }

        @Test
        void aSessionIdentityTimeoutDoesNotPrintTheToken() {
            Connection connection = Connection.server("bpipe", 8194).sessionIdentity(Authorisation.token(TOKEN))
                    .connectTimeout(Duration.ofMillis(200));
            ConnectionException e = assertThrows(ConnectionException.class,
                    () -> new FakeTerminal().connect(connection));
            assertFalse(e.getMessage().contains(TOKEN), e.getMessage());
        }

        @Test
        void theSessionIdentitysCorrelationIdCarriesNoAuthorisation() {
            Connection connection = Connection.server("bpipe", 8194).sessionIdentity(Authorisation.token(TOKEN));
            CorrelationID id = Sessions.options(connection).sessionIdentity();
            assertFalse(String.valueOf(id).contains(TOKEN), String.valueOf(id));
            assertFalse(id.object() instanceof Authorisation, String.valueOf(id));
        }

        private static final String USER_ID = "765432";
        private static final String ADDRESS = "10.1.2.3";

        private static void assertNoUser(String text) {
            assertFalse(text.contains(USER_ID) || text.contains(ADDRESS), text);
        }

        @Test
        void aUserNamedByIdOrUuidIsNotPrinted() {
            Authorisation.AuthUser manual = Authorisation.AuthUser.manual(USER_ID, ADDRESS);
            for (Authorisation authorisation : List.of(Authorisation.serverApi(Integer.parseInt(USER_ID), ADDRESS),
                    Authorisation.user(manual), Authorisation.userAndApplication(manual, "app"))) {
                assertNoUser(authorisation.toString());
            }
        }

        @Test
        void anAuthorisationTimeoutDoesNotPrintTheUser() {
            try (BloombergSession session = new FakeTerminal().connect(Connection.desktop()
                    .connectTimeout(Duration.ofSeconds(5)).requestTimeout(Duration.ofMillis(50)))) {
                RequestTimeoutException e = assertThrows(RequestTimeoutException.class,
                        () -> session.authorise(Authorisation.serverApi(Integer.parseInt(USER_ID), ADDRESS)));
                assertNoUser(e.getMessage());
            }
        }

        /**
         * A revoked identity names neither its user nor its address, yet two identities of the same kind are told
         * apart.
         */
        @Test
        void aRevokedIdentityDoesNotPrintItsUser() {
            FakeTerminal terminal = new FakeTerminal().authorisesWith(authorised());
            try (BloombergSession session = terminal.connect()) {
                Identity identity = session.authorise(Authorisation.serverApi(Integer.parseInt(USER_ID), ADDRESS));
                Identity other = session.authorise(Authorisation.serverApi(Integer.parseInt(USER_ID) + 1, ADDRESS));
                terminal.revoke(terminal.identities().get(0));

                AuthorisationException e = assertThrows(AuthorisationException.class, identity::entitlements);
                assertNoUser(e.getMessage());
                assertNoUser(identity.toString());
                assertNoUser(session.as(other).toString());
                assertNotEquals(identity.toString(), other.toString());
                assertTrue(e.getMessage().contains(identity.toString()), e.getMessage());
            }
        }
    }

    /**
     * Passes every call on to the double.
     */
    private static class Forwarding implements RecordedSession.Terminal {

        final FakeTerminal terminal;

        Forwarding(FakeTerminal terminal) {
            this.terminal = terminal;
        }

        @Override
        public void generateAuthorizedIdentity(AuthOptions options, CorrelationID correlationId) {
            terminal.generateAuthorizedIdentity(options, correlationId);
        }

        @Override
        public void startAsync() throws IOException {
            terminal.startAsync();
        }

        @Override
        public void stop() throws InterruptedException {
            terminal.stop();
        }

        @Override
        public void openServiceAsync(String uri, CorrelationID correlationId) throws IOException {
            terminal.openServiceAsync(uri, correlationId);
        }

        @Override
        public Service service(String uri) {
            return terminal.service(uri);
        }

        @Override
        public CorrelationID sendRequest(Request request, com.bloomberglp.blpapi.@Nullable Identity identity,
                                         EventQueue queue, CorrelationID correlationId) throws IOException {
            return terminal.sendRequest(request, identity, queue, correlationId);
        }

        @Override
        public void subscribe(SubscriptionList subscriptions, com.bloomberglp.blpapi.@Nullable Identity identity)
                throws IOException {
            terminal.subscribe(subscriptions, identity);
        }

        @Override
        public void resubscribe(SubscriptionList subscriptions) throws IOException {
            terminal.resubscribe(subscriptions);
        }

        @Override
        public void unsubscribe(SubscriptionList subscriptions) throws IOException {
            terminal.unsubscribe(subscriptions);
        }

        @Override
        public void cancel(CorrelationID correlationId) {
            terminal.cancel(correlationId);
        }

        @Override
        public com.bloomberglp.blpapi.Identity createIdentity() {
            return terminal.createIdentity();
        }

        @Override
        public com.bloomberglp.blpapi.Identity authorizedIdentity(CorrelationID correlationId) {
            return terminal.authorizedIdentity(correlationId);
        }

        @Override
        public CorrelationID sendAuthorizationRequest(Request request, com.bloomberglp.blpapi.Identity identity,
                                                      @Nullable EventQueue queue, CorrelationID correlationId)
                throws IOException {
            return terminal.sendAuthorizationRequest(request, identity, queue, correlationId);
        }
    }

    /**
     * Revokes an identity authorised through {@code AuthOptions} as soon as Bloomberg has said it is authorised, before
     * the library asks blpapi for it; passes every other call on.
     */
    private static final class RevokingAtOnce extends Forwarding {

        RevokingAtOnce(FakeTerminal terminal) {
            super(terminal);
        }

        @Override
        public void generateAuthorizedIdentity(AuthOptions options, CorrelationID correlationId) {
            super.generateAuthorizedIdentity(options, correlationId);
            terminal.revoke(terminal.authorizedIdentity(correlationId));
        }
    }

    /**
     * Closes the session on another thread when a Server API authorisation creates its identity, which is after
     * {@code authorise} checked that the session is open, and lets the authorisation go on once the close has reached
     * blpapi's stop: whatever the close released at its start is behind it.
     */
    private static final class ClosingWhileAuthorising extends Forwarding {

        private final CountDownLatch stopping = new CountDownLatch(1);
        private volatile @Nullable BloombergSession session;

        ClosingWhileAuthorising(FakeTerminal terminal) {
            super(terminal);
        }

        @Override
        public com.bloomberglp.blpapi.Identity createIdentity() {
            BloombergSession closing = Objects.requireNonNull(session);
            Thread.ofVirtual().start(closing::close);
            try {
                assertTrue(stopping.await(5, TimeUnit.SECONDS), "the close never reached blpapi's stop");
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
            return super.createIdentity();
        }

        @Override
        public void stop() throws InterruptedException {
            stopping.countDown();
            super.stop();
        }
    }
}
