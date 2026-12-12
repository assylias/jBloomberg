package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.Authorisation;
import com.assylias.jbloomberg.api.AuthorisationException;
import com.assylias.jbloomberg.api.Identity;
import com.assylias.jbloomberg.api.SessionChange;
import org.jspecify.annotations.Nullable;

import java.util.Collection;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * An authorised identity. The blpapi {@code Identity} stays inside: a caller can only hand it back to the session that
 * authorised it, and ask it which entitlements and which seat its user has.
 * <p>
 * Entitlements are fetched on first use rather than at authorisation, because they are a second Bloomberg round trip
 * that most callers never need, and fetched again after Bloomberg says they changed.
 */
final class IdentityImpl implements Identity {

    /**
     * What Bloomberg has said about an identity since it was asked to authorise it: whether it revoked it, and how many
     * times it changed its entitlements. Kept by the session under the authorisation's correlation id, from before the
     * authorisation is sent, so that nothing Bloomberg says about it is missed.
     */
    static final class Standing {

        private volatile SessionChange.@Nullable Reason revocation;
        private final AtomicInteger changes = new AtomicInteger();

        void revoke(SessionChange.Reason reason) {
            if (revocation == null) revocation = reason;
        }

        void entitlementsChanged() {
            changes.incrementAndGet();
        }

        SessionChange.@Nullable Reason revocation() {
            return revocation;
        }
    }

    /**
     * Entitlements as Bloomberg answered them after that many changes.
     */
    private record Entitlements(int changes, Set<Integer> eids) {}

    private static final AtomicInteger NUMBERS = new AtomicInteger();

    private final Authorisation authorisation;
    private final String name;
    private final com.bloomberglp.blpapi.Identity identity;
    private final DefaultSession session;
    private final Standing standing;
    private volatile @Nullable Entitlements cached;

    /**
     * @param name     what names it, from {@link #name(Authorisation)}
     * @param session  the session that authorised it, a root session, never a view
     * @param standing what Bloomberg has said about it so far
     */
    IdentityImpl(Authorisation authorisation, String name, com.bloomberglp.blpapi.Identity identity,
                 DefaultSession session, Standing standing) {
        this.authorisation = authorisation;
        this.name = name;
        this.identity = identity;
        this.session = session;
        this.standing = standing;
    }

    /**
     * An identity Bloomberg has said nothing about.
     */
    IdentityImpl(Authorisation authorisation, com.bloomberglp.blpapi.Identity identity, DefaultSession session) {
        this(authorisation, name(authorisation), identity, session, new Standing());
    }

    @Override
    public Authorisation authorisation() {
        return authorisation;
    }

    @Override
    public Set<Integer> entitlements() {
        checkNotRevoked();
        session.checkOpen();
        int changes = standing.changes.get();
        Entitlements known = cached;
        if (known != null && known.changes() == changes) return known.eids();
        Set<Integer> eids = new Authorising(session).entitlements(authorisation);
        cached = new Entitlements(changes, eids);
        checkNotRevoked();
        return eids;
    }

    @Override
    public boolean hasEntitlements(String service, Collection<Integer> eids) {
        Objects.requireNonNull(service, "The service must not be null");
        Integer[] given = eids.toArray(new Integer[0]);
        int[] ids = new int[given.length];
        for (int i = 0; i < given.length; i++) {
            ids[i] = Objects.requireNonNull(given[i], "An entitlement id must not be null");
        }
        checkNotRevoked();
        boolean entitled = identity.hasEntitlements(ids, session.service(service));
        checkNotRevoked();
        return entitled;
    }

    @Override
    public Optional<SeatType> seatType() {
        checkNotRevoked();
        session.checkOpen();
        com.bloomberglp.blpapi.Identity.SeatType seat = identity.seatType();
        checkNotRevoked();
        return switch (seat) {
            case BPS -> Optional.of(SeatType.BPS);
            case NONBPS -> Optional.of(SeatType.NON_BPS);
            default -> Optional.empty();
        };
    }

    @Override
    public Optional<SessionChange.Reason> revocation() {
        return Optional.ofNullable(standing.revocation());
    }

    /**
     * @throws AuthorisationException if Bloomberg revoked this identity
     */
    void checkNotRevoked() {
        SessionChange.Reason reason = standing.revocation();
        if (reason != null) throw revoked(name, reason);
    }

    /**
     * What names an identity in messages: a number of the library's own, which tells two identities of one kind apart,
     * and the authorisation, whose {@code toString} leaves out tokens, user ids and addresses.
     */
    static String name(Authorisation authorisation) {
        return "identity #" + NUMBERS.incrementAndGet() + " (" + authorisation + ")";
    }

    static AuthorisationException revoked(String name, SessionChange.Reason reason) {
        return new AuthorisationException(reason.category(), "Bloomberg revoked " + name + ": " + reason);
    }

    /**
     * Whether this identity was authorised by that session, which must be a root session.
     */
    boolean belongsTo(DefaultSession root) {
        return session == root;
    }

    com.bloomberglp.blpapi.Identity identity() {
        return identity;
    }

    @Override
    public String toString() {
        return name;
    }
}
