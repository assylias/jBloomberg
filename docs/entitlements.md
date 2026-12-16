# Checking a user's entitlements (Server API and B-PIPE)

[User guide](README.md)

Bloomberg attaches entitlement ids (EIDs) to some data. An EID is a number that names a data product. A user may see
the data only if the user holds every EID attached to it.

An application may fetch data once and hand it to several users. It must then check each user first:

1. Set `with("returnEids", true)` on the request's `Ref` or `History`.
2. Read the EIDs of each security's data in
   [`Result.eids()`](https://javadoc.io/doc/com.assylias/jbloomberg/latest/com/assylias/jbloomberg/api/Result.html).
3. Call `identity.hasEntitlements("//blp/refdata", eids)`. Here `identity` is the user's
   [`Identity`](https://javadoc.io/doc/com.assylias/jbloomberg/latest/com/assylias/jbloomberg/api/Identity.html),
   which `session.authorise(...)` returned. The call says whether that user may see the data.

## Which data carries an EID

- On the Desktop API, Bloomberg attaches an EID to an equity's data. It attaches none to the data of an index future
  (`ESA Index`). A Server API host did the same for a request made as a user.
- A subscription may ask for the `EID` field like any other field (`@Nullable Integer eid`). The Desktop API accepts
  the field, but no message carries it. So on the Desktop API, a subscription gives no EID.

## Observed on a Server API host

These observations were made with blpapi 3.26.10.1, in November 2026:

- A subscription made as a user receives `EID` for an equity, and none for an index future.
- `hasEntitlements` agreed with `entitlements()`:
  - It answered true for ids that the user holds, and false for other ids.
  - With no ids, it answered true for `//blp/refdata` and `//blp/mktdata`.
- `seatType()` answered BPS for a terminal user. BPS, the Bloomberg Professional Service, is the terminal
  subscription.
- After Bloomberg revoked the identity, `seatType()`, `entitlements()` and `hasEntitlements(...)` threw
  `AuthorisationException` (`NO_AUTH`).
- Some hosts serve users only. On such a host, a subscription made as the session itself stayed pending, with no data
  and no error. Instead, subscribe through the user's identity view, which `session.as(identity)` returns.
