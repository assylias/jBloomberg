package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.Authorisation;
import com.assylias.jbloomberg.api.AuthorisationException;
import com.assylias.jbloomberg.api.BloombergException;
import com.assylias.jbloomberg.api.Connection;
import com.assylias.jbloomberg.api.Identity;
import com.assylias.jbloomberg.api.RequestException;
import com.assylias.jbloomberg.api.RequestTimeoutException;
import com.assylias.jbloomberg.api.SessionChange;
import com.bloomberglp.blpapi.AuthApplication;
import com.bloomberglp.blpapi.AuthOptions;
import com.bloomberglp.blpapi.AuthToken;
import com.bloomberglp.blpapi.AuthUser;
import com.bloomberglp.blpapi.CorrelationID;
import com.bloomberglp.blpapi.Element;
import com.bloomberglp.blpapi.Name;
import com.bloomberglp.blpapi.NotFoundException;
import com.bloomberglp.blpapi.Request;
import com.bloomberglp.blpapi.Session;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/**
 * Turns an {@link Authorisation} into an identity Bloomberg accepts.
 * <p>
 * Every identity but the Server API's users goes through the API's own {@code AuthOptions}: the token exchange a user
 * identity needs happens inside blpapi, and the outcome arrives as an authorization status event on the session's
 * handler. A Server API user, named by UUID or by id with the address of their machine, blpapi only accepts as an
 * authorization request on the {@code //blp/apiauth} service, also answered on the session's handler.
 */
final class Authorising {

    private static final Logger logger = LoggerFactory.getLogger(Authorising.class);
    private static final Name AUTHORIZATION_SUCCESS = Name.getName("AuthorizationSuccess");
    private static final Name AUTHORIZATION_FAILURE = Name.getName("AuthorizationFailure");
    private static final Name AUTHORIZATION_REVOKED = Name.getName("AuthorizationRevoked");
    private static final Name UPDATE = Name.getName("Update");
    private static final Name REQUEST_FAILURE = Name.getName("RequestFailure");
    private static final Name REASON = Name.getName("reason");
    private static final Name UUID = Name.getName("uuid");
    private static final Name AUTH_ID = Name.getName("authId");
    private static final Name IP_ADDRESS = Name.getName("ipAddress");

    /**
     * What Bloomberg said about an identity: {@code AuthorizationSuccess}; a refusal with its reason, which is an
     * {@code AuthorizationFailure}, the {@code RequestFailure} of an authorisation request, or the
     * {@code AuthorizationRevoked} of an identity it had authorised; or any other news, which is a change of the
     * identity's entitlements.
     *
     * @param source the part of Bloomberg that gave the reason, empty when it did not say
     */
    record Outcome(String messageType, @Nullable ErrorInfo error, String source) {

        Outcome(String messageType, @Nullable ErrorInfo error) {
            this(messageType, error, "");
        }

        /**
         * Reads the outcome of an authorisation message.
         *
         * @return the outcome a message carries, or null for a message that says nothing about an identity
         */
        static @Nullable Outcome of(Element message) {
            Name type = message.name();
            if (AUTHORIZATION_SUCCESS.equals(type) || UPDATE.equals(type)) return new Outcome(type.toString(), null);
            if (AUTHORIZATION_FAILURE.equals(type) || REQUEST_FAILURE.equals(type)
                    || AUTHORIZATION_REVOKED.equals(type)) {
                if (!message.hasElement(REASON, true)) {
                    return new Outcome(type.toString(), new ErrorInfo("NO_AUTH", null, 0, Errors.oneLine(message)));
                }
                Element reason = message.getElement(REASON);
                ErrorInfo info = Errors.of(reason);
                if (info.category().isEmpty()) {
                    info = new ErrorInfo("NO_AUTH", info.subcategory(), info.code(), info.message());
                }
                return new Outcome(type.toString(), info, Errors.source(reason));
            }
            return null;
        }

        /**
         * The outcome an authorisation status message carries: a message the library does not know is news about
         * the identity's entitlements, which blpapi documents that event to carry besides the outcome.
         */
        static Outcome ofStatus(Element message) {
            Outcome outcome = of(message);
            return outcome != null ? outcome : new Outcome(message.name().toString(), null);
        }

        boolean isSuccess() {
            return error == null && AUTHORIZATION_SUCCESS.toString().equals(messageType);
        }

        boolean isRevocation() {
            return AUTHORIZATION_REVOKED.toString().equals(messageType);
        }

        boolean isUpdate() {
            return error == null && !isSuccess();
        }

        /**
         * Bloomberg's reason, given as a session's reason is.
         */
        SessionChange.Reason reason() {
            ErrorInfo info = error != null ? error : new ErrorInfo("", null, 0, messageType);
            return new SessionChange.Reason(source, info.code(), info.category(), info.subcategory(), info.message());
        }
    }

    /**
     * The session the identity is authorised on: a root session, whose identities its views share.
     */
    private final DefaultSession session;

    Authorising(DefaultSession session) {
        this.session = session;
    }

    Identity authorise(Authorisation authorisation) {
        String name = IdentityImpl.name(authorisation);
        logger.debug("Authorising {}", name);
        Identity identity = switch (authorisation) {
            case Authorisation.ServerApi user -> byRequest(authorisation, name, request -> {
                request.set(UUID, user.uuid());
                request.set(IP_ADDRESS, user.ipAddress());
            });
            case Authorisation.User(Authorisation.AuthUser.Manual manual) -> byRequest(authorisation, name, request -> {
                request.set(AUTH_ID, manual.userId());
                request.set(IP_ADDRESS, manual.ipAddress());
            });
            default -> byOptions(authorisation, name);
        };
        logger.debug("Authorised {}", name);
        return identity;
    }

    private Identity byOptions(Authorisation authorisation, String name) {
        Session blp = session.bloombergSession();
        CorrelationID correlationId = new CorrelationID();
        IdentityImpl.Standing standing = new IdentityImpl.Standing();
        CompletableFuture<Outcome> outcome = session.expectAuthorisation(correlationId, standing);
        try {
            blp.generateAuthorizedIdentity(toBlp(authorisation), correlationId);
        } catch (RuntimeException e) {
            session.forgetAuthorisation(correlationId);
            throw new BloombergException("Could not request the authorisation of " + name, e);
        }
        await(outcome, correlationId, name);
        com.bloomberglp.blpapi.Identity identity;
        try {
            identity = blp.getAuthorizedIdentity(correlationId);
        } catch (NotFoundException e) {
            session.forgetAuthorisation(correlationId);
            SessionChange.Reason reason = standing.revocation();
            throw reason != null ? IdentityImpl.revoked(name, reason)
                    : new AuthorisationException("NO_AUTH", "Bloomberg withdrew " + name
                    + " as soon as it authorised it: " + e.getMessage());
        }
        return authorised(authorisation, name, identity, correlationId, standing);
    }

    /**
     * The Server API flow: a user named by UUID, or by EMRS id, and the address of the user's machine, sent as an
     * authorization request against an identity the session creates. The request has no queue of its own: its answer,
     * and anything Bloomberg says later about the identity, arrives on the session's handler.
     *
     * @param user writes the user and the address into the request
     */
    private Identity byRequest(Authorisation authorisation, String name, Consumer<Request> user) {
        Request request = session.newAuthorisationRequest();
        user.accept(request);
        Session blp = session.bloombergSession();
        com.bloomberglp.blpapi.Identity identity = blp.createIdentity();
        CorrelationID correlationId = new CorrelationID();
        IdentityImpl.Standing standing = new IdentityImpl.Standing();
        CompletableFuture<Outcome> outcome = session.expectAuthorisation(correlationId, standing);
        // Purging the queue a Server API authorisation was sent with cancels the authorisation: the identity is no
        // longer authorised, and every request made as it fails CANCELLED "Request cancelled due to authorization
        // failure"; with the queue left alone it serves requests and is still authorised ten seconds later. Sent
        // without a queue, the AuthorizationSuccess arrives on the session's handler as a RESPONSE event, and the
        // AuthorizationRevoked that follows when the user logs out of the terminal arrives there as an
        // AUTHORIZATION_STATUS event. Seen with the Server API, blpapi 3.26.10.1, November 2026;
        // ServerApiAuthorisationTest and ServerApiRevocationTest check it again.
        try {
            blp.sendAuthorizationRequest(request, identity, correlationId);
        } catch (IOException | RuntimeException e) {
            session.forgetAuthorisation(correlationId);
            throw new BloombergException("Could not send the authorisation request for " + name, e);
        }
        await(outcome, correlationId, name);
        return authorised(authorisation, name, identity, correlationId, standing);
    }

    /**
     * The identity Bloomberg authorised, unless it revoked it before the caller could have it.
     */
    private Identity authorised(Authorisation authorisation, String name, com.bloomberglp.blpapi.Identity identity,
                                CorrelationID correlationId, IdentityImpl.Standing standing) {
        session.authorised(identity, standing);
        SessionChange.Reason reason = standing.revocation();
        if (reason != null) {
            session.forgetAuthorisation(correlationId);
            throw IdentityImpl.revoked(name, reason);
        }
        return new IdentityImpl(authorisation, name, identity, session, standing);
    }

    /**
     * Blocks until Bloomberg has answered about an identity, and throws if it refused it. A caller that stops waiting
     * holds no identity, so the authorisation is withdrawn and forgotten.
     */
    private void await(CompletableFuture<Outcome> outcome, CorrelationID correlationId, String name) {
        Duration timeout = session.requestTimeout();
        Outcome result;
        try {
            result = Connection.NO_TIMEOUT.equals(timeout)
                    ? outcome.get()
                    : outcome.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            abandon(correlationId);
            throw new RequestTimeoutException("Bloomberg did not answer the authorisation of " + name + " within "
                    + timeout);
        } catch (InterruptedException e) {
            abandon(correlationId);
            Thread.currentThread().interrupt();
            throw new BloombergException("Interrupted while authorising " + name, e);
        } catch (ExecutionException e) {
            session.forgetAuthorisation(correlationId);
            if (e.getCause() instanceof RuntimeException ended) throw ended;
            throw new BloombergException("The authorisation of " + name + " failed", e.getCause());
        }
        ErrorInfo error = result.error();
        if (error != null) {
            session.forgetAuthorisation(correlationId);
            if (result.isRevocation()) throw IdentityImpl.revoked(name, result.reason());
            throw new AuthorisationException(error.category(), error.message());
        }
    }

    private void abandon(CorrelationID correlationId) {
        session.forgetAuthorisation(correlationId);
        // A Server API authorisation cancelled before Bloomberg answered it is withdrawn: nothing arrived for it in the
        // fifteen seconds that followed, neither an outcome nor a failure. Seen with the Server API, blpapi 3.26.10.1,
        // November 2026; ServerApiAuthorisationTest.anAuthorisationCancelledBeforeItIsAnsweredIsWithdrawn checks it
        // again. That a cancel withdraws an authorisation made through AuthOptions is an assumption: no B-PIPE was
        // available.
        try {
            session.bloombergSession().cancel(correlationId);
        } catch (RuntimeException e) {
            logger.debug("Could not cancel the authorisation {}", correlationId, e);
        }
    }

    /**
     * The entitlement ids of a Server API user named by UUID, which is the only kind Bloomberg answers a
     * UserEntitlementsRequest for; empty for any other identity.
     *
     * @throws RequestException if Bloomberg refused the lookup
     */
    Set<Integer> entitlements(Authorisation authorisation) {
        if (!(authorisation instanceof Authorisation.ServerApi user)) return Set.of();
        Request request = session.newRequestFor(RequestName.USER_ENTITLEMENTS);
        Requests.userEntitlements(request, user.uuid());
        Parsers.Entitlements parser = new Parsers.Entitlements();
        session.run(request, parser::add);
        return parser.result();
    }
    /**
     * The blpapi options for an authorisation.
     */
    static AuthOptions toBlp(Authorisation authorisation) {
        return switch (authorisation) {
            case Authorisation.User u -> new AuthOptions(toBlp(u.user()));
            case Authorisation.Application a -> new AuthOptions(new AuthApplication(a.name()));
            case Authorisation.UserAndApplication ua -> new AuthOptions(toBlp(ua.user()), new AuthApplication(ua.applicationName()));
            case Authorisation.Token t -> new AuthOptions(new AuthToken(t.token()));
            case Authorisation.ServerApi ignored -> throw new IllegalArgumentException(
                    "A Server API user named by UUID is authorised by request only");
        };
    }

    private static AuthUser toBlp(Authorisation.AuthUser user) {
        return switch (user) {
            case Authorisation.AuthUser.Logon ignored -> AuthUser.createWithLogonName();
            case Authorisation.AuthUser.ActiveDirectory ad -> AuthUser.createWithActiveDirectoryProperty(ad.property());
            case Authorisation.AuthUser.Manual manual -> AuthUser.createWithManualOptions(manual.userId(), manual.ipAddress());
        };
    }
}
