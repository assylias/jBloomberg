## [v4.0.0]

4.0 replaces the 3.x API with a new one, in the package `com.assylias.jbloomberg.api`. 4.0 removes
`DefaultBloombergSession`, the request builders, `TypedObject`, `RealtimeField` and `DataChangeListener`. The section
"Coming from 3.x" below lists what 4.0 does less than 3.7, or differently.

- 4.0 requires Java 21 or later. On Java 8 to 20, use 3.7.
- The library is built with blpapi 3.26.10.1; 3.x used 3.16.1. This project publishes that blpapi, unmodified, as
  `com.assylias:blpapi:3.26.10.1`. Maven and Gradle fetch it together with jbloomberg, so you no longer have to
  install it by hand into `~/.m2`.
- The library depends on blpapi, JSpecify and SLF4J 2. It no longer depends on Guava.
- Only `com.assylias.jbloomberg.api` is the API, together with `com.assylias.jbloomberg.api.testing` in the test
  fixtures. The types of `com.assylias.jbloomberg.api.impl` are not part of the API.

### What 4.0 offers

Connections:

- `Bloomberg.connect()` connects to the terminal on this machine.
- `Bloomberg.connect(Connection)` and `connectAsync` connect with a `Connection`. A `Connection` comes from one of
  three factories:
  - `desktop()`;
  - `server(host, port)`, for a Server API or B-PIPE host;
  - `zfp(...)`, for B-PIPE Zero-Footprint, a connection that needs no Bloomberg hardware on site.
- A `Connection` also sets:
  - TLS credentials (`Connection.Tls`);
  - a session identity, which is the identity under which the whole session runs;
  - connect and request timeouts;
  - auto-restart, with which the session reconnects by itself when the connection drops;
  - a state listener (`onStateChange`, `SessionChange`).
- blpapi's session options are settings of `Connection` (`keepAlive`, `maxQueuedEvents`, `maxPendingRequests`,
  `slowConsumerWarning`, `sessionName`, `api`...). An option that you leave unset keeps blpapi's default.
- Exceptions are unchecked. They are all subclasses of `BloombergException`:
  - `ConnectionException`;
  - `RequestException`, with Bloomberg's category, subcategory and code;
  - `RequestTimeoutException`;
  - `AuthorisationException`;
  - `BloombergDataException`, which carries one or more `DataError`s;
  - `MissingValueException`, for a value that Bloomberg did not send or a field that it says does not apply. A field
    that Bloomberg does not know, a value that the library cannot read and a security that Bloomberg refused throw
    `BloombergDataException` instead. In a history, Bloomberg refuses a misspelt field as a field with no history, so
    there it reads as missing, with the message "Invalid field".

Requests:

- `get` reads reference data into a record of your own. Each component of the record names a field: `pxLast` is
  `PX_LAST`, and `bestEPS` is `BEST_EPS`. The annotations `@Field.Name`, `@Overriding("KEY=VALUE")` and `@Field.Scale`
  adjust the mapping. A bulk field, which is a field whose value is a table, reads into a `List` of records.
- `Field<T>` and `FieldData` serve fields chosen at run time. `Field.bulk` and `Field.bulkRows` create bulk fields.
  A `Field` refuses a name with no letter or digit, a scale of 0 or that is not finite, and a scale on a type that is
  not a number.
- A call for one security returns its value or throws. A call for several securities returns a `Result`. The `Result`
  holds the values that succeeded, and a `SecurityError` or `FieldError` for each failure. Each error gives Bloomberg's
  category, subcategory, code and message.
- `Missing` decides what happens when a primitive component has no value: its record fails, or a floating-point
  component reads `NaN`. A boxed or `@Nullable` component reads null.
- The package documentation has a table of the Java types that a field can be read as. `Ccy` reads Bloomberg's
  currency codes. These include the codes of minor units (`GBp`, `ZAr`) and codes outside ISO 4217 (`CNH`).
- A record component can be a `BigDecimal`, in every record the library reads: reference data, history, bulk rows,
  subscriptions, ticks and bars. Bloomberg sends prices and amounts as doubles, and a `BigDecimal` reads the shortest
  decimal that reads back as that double: `0.52`, not `0.520000000000000017763568394002504646778106689453125`. That
  gives a price exactly, but adds no precision to a computed value. A missing `BigDecimal` reads null, whatever the
  `Missing` policy.
- `history` returns a `NavigableMap<LocalDate, T>` for each security. `historyStream` returns a
  `ResponseStream<Dated<T>>`. `History` sets the periodicity, period adjustment, fill, days, price adjustment
  (`Adjustment`), maximum number of points, currency and overrides.
- `bars` returns intraday bars (`Bar`). `ticks` streams intraday ticks (`Tick`, `TickType`). Both can also read into a
  record of your own, with `@Element`.
- An element is a named parameter of a Bloomberg request. `with(element, value)` on `Ref`, `History`, `Bars` and
  `Ticks` sets an element that they have no method for. The library checks the element against Bloomberg's definition
  of the request before it sends anything.
- `request(service, operation, body)` sends any request to any service. It answers each message as a map.
- `fieldInfo` and `fieldSearch` look up fields in Bloomberg's field service (`Field.Info`).
- Your code reads responses one message at a time (`ResponseStream`). The library holds what the reader has not
  reached yet, up to `Connection.backlogLimit()`. A slow or abandoned stream never holds back the rest of the session.

Subscriptions:

- `subscribe` takes a record or a list of `Field`s. It delivers complete snapshots, in order, on a virtual thread of
  the subscription's own. A snapshot holds the latest value of every field.
- Every event of a security reaches the consumer, which is the code that receives the subscription's events. The
  events are `Update`, `StatusChanged`, `Failed`, `Overflow` and `Terminated`. A security's status is `Pending`,
  `Live`, `Disconnected`, `Failed` or `NotSubscribed`.
- `latest` and `latestTimed` return a security's current snapshot. `add` and `remove` change the securities. `throttle`
  changes the interval of a live subscription. `rejectedFields()` lists the fields that Bloomberg refused.
- `SubscriptionOptions` sets:
  - `throttle`, which the library sends as Bloomberg's `interval`: zero, or 0.1 s to 86,400 s;
  - `Conflation`: `NONE`, `CHANGED_ONLY` or `LATEST`. The conflation policy says what the library does with a
    security's updates while the consumer is behind: keep them all, skip those that change nothing, or keep only the
    latest;
  - `bufferSize`, by default 1,024 updates per security. Past that size, the library drops the oldest update and
    delivers an `Overflow`;
  - `with(option, value)`, for Bloomberg's other options.

Server API and B-PIPE:

- `authorise(Authorisation)` returns an `Identity`. `as(identity)` makes requests and subscriptions under that
  identity. An `Authorisation` can be:
  - a user (logon, Active Directory, manual);
  - an application;
  - a user and an application;
  - a token;
  - a Server API user (`Authorisation.serverApi(uuid, ipAddress)`).
- `Identity` offers `entitlements()`, `revocation()`, `hasEntitlements(service, eids)` and `seatType()`. `seatType()`
  says whether the user holds a Bloomberg terminal (BPS) seat, as blpapi's `Identity` told 3.x users.
- A request that sets `returnEids` gives the entitlement ids (EIDs) of each security's data in `Result.eids()`. An EID
  is a number that names a data product, which a user must be entitled to see. With the EIDs, an application that
  fetches data once can check each user before it hands the data on.

Tests:

- `FakeBloombergSession`, in the `test-fixtures` artifact, is a `BloombergSession` that answers with data that your
  test provides in advance. Its answers have the shape of Bloomberg answers recorded with blpapi 3.26.10.1. Your test
  can also make it publish subscription updates and failures, and change the session's state. The fake lists the
  calls made to it (`requests()`).

### Coming from 3.x

This section lists what 4.0 does less than 3.7, or differently, apart from the new API. Where there is a way around a
difference, the item gives it.

Subscriptions:

- 3.x never dropped a subscription update. By default, 4.0 keeps at most 1,024 updates of a security waiting for the
  consumer. Past that, it drops the oldest update and tells the consumer with a `SubscriptionEvent.Overflow`. Handle
  that event. Or, to keep every update as 3.x did, set `SubscriptionOptions.bufferSize(Integer.MAX_VALUE)`, at the
  cost of memory.
- 3.x called a listener only when a field's value changed, and passed the old value and the new one. 4.0 delivers
  every message that touches a subscribed field, repeated values included, and passes only the new snapshot.
  `Conflation.CHANGED_ONLY` skips the repeated values. To compare with the old values, keep the previous snapshot.
- A subscription's consumer runs on one thread, where 3.x ran listeners on a pool of 10 threads. So a consumer with
  heavy work falls behind sooner. Hand the work to an executor, or split the securities over several subscriptions.
- A subscription has one consumer, where 3.x accepted several listeners. Open one subscription per consumer, with
  equal `SubscriptionOptions`: such subscriptions share one Bloomberg subscription. Or pass the events on from one
  consumer yourself.
- 4.0 has no setting for `SessionOptions.setDefaultSubscriptionService` or `setDefaultTopicPrefix`. Write the whole
  topic as the security instead, such as `//blp/mktvwap/ticker/IBM US Equity` or `/isin/US4592001014`. The topic is
  the string that tells Bloomberg what to subscribe to. 4.0 sends it as written.
- As in 3.x, a subscription asks Bloomberg only for the fields that it declares. To get Bloomberg's time of an event,
  declare a time field, such as `TRADE_UPDATE_STAMP_RT`.

Requests:

- 3.x's `submit` and `authorise` returned a `CompletableFuture`. In 4.0, most request methods block the calling
  thread until Bloomberg has answered: `get`, `history`, `bars` into `Bar`, `fieldInfo`, `fieldSearch` and
  `authorise`. The methods that return a `ResponseStream` return once the request is sent: `historyStream`, `ticks`,
  `bars` into a record of your own, and `request`. The thread that reads the stream then waits for Bloomberg. Call a
  blocking method from a virtual thread or through an executor:
  `CompletableFuture.supplyAsync(() -> session.get(...), executor)`.
- In 3.x, `submit(...).get(timeout, unit)` gave each call a deadline. In 4.0, `Connection.requestTimeout` bounds how
  long Bloomberg may stay silent, and it applies to every call of the connection. To give one call a deadline, run the
  call on an executor, wait with `Future.get(timeout, unit)`, then call `cancel(true)`: the interrupt cancels the
  request.
- Nothing limits the number of requests in flight. 3.x ran at most 10 at a time per session and queued the others.
  4.0 sends each call at once. blpapi limits the number of waiting requests to 1,024, unless
  `Connection.maxPendingRequests` sets another limit. Past that limit, a call fails with `BloombergException`. To bound
  the number of concurrent calls, use a `Semaphore`.
- 3.x read a reference date-time as an `OffsetDateTime`, adding a UTC offset to a value that Bloomberg sends without
  one. 3.x also truncated a fraction read as an `int`. 4.0 fails the field in both cases. With the single-security
  form, a boxed or `@Nullable` component then reads null, with no error. To avoid this, declare `LocalDateTime`,
  `LocalTime` or `Temporal` for a date-time, and `Double` for a number with a fraction. Or use the collection form,
  whose `Result.errors()` reports the failed field.
- Bloomberg's answer may hold neither data nor an error for a security. 4.0 reports such a security as a
  `SecurityError` with the category `NO_DATA`. 3.x left the security out of the result without a word.
- `PortfolioRequestBuilder` (PRTU portfolios), `BloombergSearchRequestBuilder` (SRCH screens) and
  `InstrumentListRequestBuilder` have no typed replacement. Send their requests with `request(service, operation,
  body)`, which answers maps:
  - for PRTU, `//blp/refdata` `PortfolioDataRequest`;
  - for SRCH, `//blp/exrsvc` `ExcelGetGridRequest`;
  - for instrument lists, `//blp/instruments` `instrumentListRequest`.
- `UserEntitlementsRequestBuilder` looked up the entitlements of any UUID, Bloomberg's number for a user.
  `Identity.entitlements()` gives only those of an identity that the session authorised. For another UUID, send the
  `//blp/apiauth` `UserEntitlementsRequest` with `request`.
- `RequestBuilder` and `ResultParser` let you write a request with blpapi's own types and read its raw messages.
  `request` takes maps instead. It answers each message as a map of the message's elements, converted to Java values
  (a date-time to `java.time`). The map leaves out the message's type name, correlation id and fragment type.
- `request` and `with(element, value)` write booleans, characters, numbers, strings, enum constants, `LocalDate`,
  `Instant`, `OffsetDateTime`, lists and maps. `RequestBuilder` wrote any value that blpapi takes. Three kinds of
  value have no Java type in 4.0: a time of day alone, a date-time without an offset, and a byte array. 4.0 hands a
  string to blpapi as it is.
- `history` takes one `Field` or a record class. `HistoricalRequestBuilder` took a list of fields chosen at run time.
  In 4.0, such a list needs one `history` call per field, or `request`.
- The methods `includeBrokerCodes()`, `includeRpsCodes()`, `includeBicMicCodes()` and `includeNonPlottableEvents()`
  of `IntradayTickRequestBuilder` become `Ticks.with("includeBrokerCodes", true)`, and so on. Read such ticks into a
  record of your own with `ticks(security, Class, Ticks)`.
- `RealtimeField` and the enums of services and requests are gone. Strings name the fields, and `fieldInfo` checks
  them. Results are keyed by security. `ReferenceData.forField` and `HistoricalData.forField` gave a view by field. In
  4.0, you have to build that view from the results.

Connections and dependencies:

- `Connection.desktop()` turns auto-restart on, where 3.x left it off. As a result:
  - a terminal logout no longer ends the session;
  - a start against a port where nothing listens is retried for about 8 s before it fails.

  `Connection.desktop()` also waits at most 30 s for the start, and at most 5 minutes for each event of a response.
  3.x had no timeout of its own. `autoRestart(false)`, `connectTimeout(...)` and
  `requestTimeout(Connection.NO_TIMEOUT)` change these defaults.
- 3.x started bbcomm when it was not running. bbcomm is the Bloomberg process, on the terminal's machine, that the
  Desktop API connects to. 4.0 starts bbcomm only when asked, with `Connection.desktop().autoStartBbcomm(true)`, and
  then waits until bbcomm accepts connections.
  - The setting applies only to the terminal on this machine: a host written `localhost`, or written as one of the
    machine's addresses. 3.x also resolved a host name, such as `MYPC:8194`. Write `localhost`, as
    `Connection.desktop()` does, or `hosts(List.of(new Connection.Host("localhost", 8194)))`.
  - A connection set to the Server API alone, `api(Connection.Api.SERVER)`, is not the terminal, wherever its host.
  - Any other connection ignores the setting, and logs a warning.
- 4.0 has no setting for `SessionOptions.setConnectTimeout`, blpapi's timeout for each connection attempt (5 s by
  default). Instead, `Connection.connectTimeout` bounds the whole start, and `startAttempts` sets the number of
  attempts.
- 3.x could set two things through its `SessionOptions`, with a newer blpapi on the class path: an application
  identity key (`setApplicationIdentityKey`) and a SOCKS5 proxy. 4.0 offers neither.
- A start may fail because nobody is logged in to the terminal. blpapi 3.26 then gives the reason `IO_ERROR` "Failed to
  finish connect. Connection refused: getsockopt" (code -1). blpapi 3.16 said `CONNECTION_FAILURE`. The library's
  message says that the terminal must be running and logged in.
- TLS credentials come from files only (`Connection.Tls.of`). 4.0 accepts no key held in memory and no `SSLContext` of
  your own. It has no timeout for the TLS handshake, nor for fetching a certificate revocation list (CRL). Write the
  key to a file. There is no way around the missing timeouts.
- 3.x logged through SLF4J 1.7. 4.0 logs through SLF4J 2 (`slf4j-api` 2.0.17). SLF4J 2 ignores a binding written for
  SLF4J 1.7, such as logback 1.2 or `slf4j-log4j12`. So the application's backend must be an SLF4J 2 provider, or the
  application must force `slf4j-api` 1.7. See "Logging" in the README.
- In jbloomberg's POM and Gradle metadata, blpapi and `slf4j-api` are runtime dependencies. 3.x had them at compile
  scope. Guava, which 3.x brought at compile scope, is gone. Code that uses blpapi, SLF4J or Guava directly must
  declare them itself.

Server API and B-PIPE:

- `Authorisation` is sealed. In 3.x, it was an open interface, which could write any element of blpapi's
  `AuthorizationRequest`. In 4.0, `serverApi(uuid, ipAddress)` and `user(AuthUser.manual(id, ipAddress))` send that
  request with those two elements only. The nearest equivalent of 3.x's `EnterpriseId(authId, ipAddress, appName)` is
  `userAndApplication(AuthUser.manual(id, ipAddress), appName)`. blpapi authorises the latter through its
  `AuthOptions` instead, and it has not been tried on B-PIPE.
- 3.x could generate a token from a session, for an `Authorisation` of its own, with the authentication options of its
  `SessionOptions`. 4.0 cannot: `Authorisation.token(token)` takes a token made elsewhere.
- blpapi's `Identity.hasEntitlements(eids, service, failed)` listed the ids that a user lacks. 4.0's
  `Identity.hasEntitlements` answers only true or false. To find the missing ids, ask once per id.

## [v3.7]

### Added

- `BloombergSearchRequestBuilder` to query SRCH screens
- `InstrumentListRequestBuilder` to search instruments containing a given string
- `PortfolioRequestBuilder` to query PRTU portfolios

### Fixed

- Added an automatic module name for Java 9+ compatibility
- bbcomm.exe can also be located in a custom location, which can be configured using an environment variable `jbloomberg.bbcomm`

## [v3.6]

### Fixed

- bbcomm.exe can also be located in c:/blp/DAPI
- the price adjustments in `HistoricalRequestBuilder` and `IntradayBarRequestBuilder` depended on the terminal's DPDF settings (DPDF is the terminal function where a user chooses the default price adjustments)

### Changed

- deprecate the `adjustDefault` method in `HistoricalRequestBuilder` and `IntradayBarRequestBuilder` as this is now the default behaviour
- add an `ignorePricingDefaults` method
- `BloombergException` is now unchecked

## [v3.5]

### Added

- Added a few methods to monitor errors encountered when subscribing to real time data
- Added new method `<T> T as(TypeReference<T> type)` on `TypedObject` to allow "casting" into a generic type

### Fixed

- When subscribing to an expired security twice an exception was thrown
- Deal with incorrect date/time type returned by the real time feed

### Changed

- removed dependency on external library Big Blue Utils
- package of TypedObject changed from com.assylias.bigblue.utils to com.assylias.jbloomberg

## [v3.4]

### Added

- Allow to use custom SessionOptions
- Add a facility to monitor the state of the session

### Fixed

- Conversion between Bloomberg dates/datetimes and java.time LocalDate/OffsetDateTime/OffsetTime more robust
- Various javadoc errors
- Don't start local bbcomm process if using remote hosts only

### Changed

- OffsetDateTime is now used instead of ZonedDateTime
