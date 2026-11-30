package com.assylias.jbloomberg.api;

import java.util.Collection;
import java.util.Optional;
import java.util.Set;

/**
 * An authorised identity, as {@link BloombergSession#authorise(Authorisation)} returns it. Pass it to
 * {@link BloombergSession#as(Identity)} to send requests and open subscriptions under that identity.
 * <p>
 * Only an identity returned by {@code authorise} on the same session, or on a view of it, is accepted there. Another
 * implementation of this interface, or an identity of another session, is refused.
 * <p>
 * An identity lives as long as the session that authorised it. It cannot be released, neither by the library nor
 * through Bloomberg's API. Authorise each user once and reuse the identity, rather than authorise one per request.
 * <p>
 * Bloomberg may revoke an identity while the session runs, for instance when its user logs out of the terminal. From
 * then on:
 * <ul>
 *   <li>{@link #revocation()} says why;</li>
 *   <li>a request or subscription made through a view of the identity throws {@link AuthorisationException} with that
 *       reason, before anything is sent;</li>
 *   <li>the identity's subscriptions fail with that reason;</li>
 *   <li>{@link #entitlements()}, {@link #hasEntitlements(String, Collection)} and {@link #seatType()} throw.</li>
 * </ul>
 * Authorise the user again for a new identity.
 * <p>
 * Methods may be added to this interface in any 4.x release.
 */
public interface Identity {

    /**
     * Returns the authorisation this identity was made from.
     *
     * @return the authorisation passed to {@link BloombergSession#authorise(Authorisation)}
     */
    Authorisation authorisation();

    /**
     * Returns the entitlement ids of a Server API user: the numbers of the data products the user may see.
     * <p>
     * They come from a {@code UserEntitlements} request, made on first use and again after Bloomberg changes them.
     * Only an identity authorised with {@link Authorisation#serverApi(int, String)}, the only one named by UUID, has
     * any.
     *
     * @return the entitlement ids; empty for any identity but one of {@link Authorisation#serverApi(int, String)}
     * @throws AuthorisationException if Bloomberg revoked the identity
     * @throws RequestException       if Bloomberg refused the lookup
     * @throws IllegalStateException  if the session that authorised the identity was closed
     * @throws ConnectionException    if Bloomberg ended that session
     */
    Set<Integer> entitlements();

    /**
     * Returns whether this identity may see data of that service carrying these entitlement ids.
     * <p>
     * This is the check an application makes before it hands to this identity's user data it fetched once, as itself
     * or as another identity. The ids are those Bloomberg attached to the data: {@link Result#eids()} for a request
     * that set {@code returnEids}. On the Desktop API a subscription gives none: asking for the {@code EID} field is
     * accepted, but no message carries it. Observed on a Server API host (blpapi 3.26.10.1, November 2026), a
     * subscription as the user that declares {@code EID} receives it for an equity and none for an index future.
     * With no id, the answer says whether the identity is authorised for the
     * service. The answer is blpapi's {@code Identity.hasEntitlements} for the identity and the service.
     * Observed on a Server API host (blpapi 3.26.10.1, November 2026): it answers true for ids the user holds and false
     * for an id outside {@link #entitlements()}, and with no id true for {@code //blp/refdata} and {@code //blp/mktdata}.
     * After Bloomberg revoked the identity it throws, where blpapi's own check would have answered false.
     *
     * @param service the service the data came from, {@code "//blp/refdata"} or {@code "//blp/mktdata"} for example;
     *                the session opens it if it has not yet
     * @param eids    the entitlement ids Bloomberg attached to the data
     * @return whether the identity is authorised for the service and holds every one of the ids
     * @throws AuthorisationException if Bloomberg revoked the identity
     * @throws IllegalStateException  if the session that authorised the identity was closed
     * @throws ConnectionException    if Bloomberg ended that session
     * @throws BloombergException     if the service could not be opened
     */
    boolean hasEntitlements(String service, Collection<Integer> eids);

    /**
     * Returns the kind of seat Bloomberg says this identity's user holds: a Bloomberg Professional Service (terminal)
     * seat or another. Some data is only for users with a BPS seat. The answer is blpapi's {@code Identity.seatType}
     * for the identity, read when asked. Observed on a Server API host (blpapi 3.26.10.1, November 2026): BPS for a user
     * with a terminal.
     *
     * @return the seat type; empty when blpapi reports it as invalid or as a type this library does not know
     * @throws AuthorisationException if Bloomberg revoked the identity
     * @throws IllegalStateException  if the session that authorised the identity was closed
     * @throws ConnectionException    if Bloomberg ended that session
     */
    Optional<SeatType> seatType();

    /**
     * The kind of seat a user holds, as Bloomberg's API reports it.
     */
    enum SeatType {
        /**
         * A Bloomberg Professional Service seat: the user has a Bloomberg terminal subscription.
         */
        BPS,
        /**
         * Any other seat: the user is entitled to data without a Bloomberg terminal subscription.
         */
        NON_BPS
    }

    /**
     * Returns why Bloomberg revoked this identity.
     *
     * @return the reason Bloomberg gave, or empty while it has not revoked the identity
     */
    Optional<SessionChange.Reason> revocation();
}
