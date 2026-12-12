## Welcome to jBloomberg

[![Build](https://github.com/assylias/jBloomberg/actions/workflows/build.yml/badge.svg?branch=master)](https://github.com/assylias/jBloomberg/actions/workflows/build.yml)

jBloomberg is a high-level Java wrapper around the [Bloomberg Java API (`blpapi`)](https://www.bloomberg.com/professional/support/api-library/).

**Upgrading from 3.x:** code written for 3.x won't compile with 4.0, which has a new API and requires Java 21. See
["Coming from 3.x"](CHANGELOG.md#coming-from-3x) in the CHANGELOG. 3.x remains at tag
[`jbloomberg-3.7`](https://github.com/assylias/jBloomberg/tree/jbloomberg-3.7).

- **Typed queries through Java records**: each component of your record names a Bloomberg field (`pxLast` reads
  `PX_LAST`). Annotations adjust the mapping: `@Field.Name`, `@Overriding` and `@Field.Scale`. An override is a field
  set in the request that changes how Bloomberg computes another field. A component can also hold a bulk field, which
  is a field whose value is a table, as a list of records (`List<Dividend>`). For fields chosen at run time, use
  `Field<T>` and `FieldData`.
- **Explicit error handling**:
  - A call for one security returns the value or throws.
    - It throws `BloombergDataException` when Bloomberg rejects the security, or rejects the field of a primitive
      component or of the one `Field` asked for. The exception carries the errors.
    - It throws `MissingValueException`, a subclass, when a primitive component or the one `Field` asked for has no
      value, or when Bloomberg says that the field does not apply to the security.
    - When Bloomberg cannot deliver a field, a boxed or `@Nullable` component reads `null`, without an exception.
  - A call for several securities never throws because of an error on a security or a field. It returns a
    `Result<T>`. The result holds the values that succeeded, and one `SecurityError` or `FieldError` for each failure.
    Each error gives Bloomberg's category, subcategory, code and message.
  - In a history, Bloomberg refuses a misspelt field as it refuses a field that has no history
    (`NOT_APPLICABLE_TO_HIST_DATA`). So the field reads as missing, and only the message of its error, "Invalid field",
    says that Bloomberg does not know it. A reference request tells the two apart (`INVALID_FIELD`).
  - Only an override field that Bloomberg does not know fails a request. Bloomberg ignores, with no error, an override
    that does not apply to the security or that is not an override at all. An override value that Bloomberg cannot
    read makes the overridden field disappear from the answer with no error, so it looks like "no data".
- **Streaming responses**: your code reads large historical and intraday tick responses one message at a time,
  through `ResponseStream<T>`. If your code keeps up, memory use stays small. If it reads more slowly than Bloomberg
  sends, the library holds in memory what the reader has not reached yet. The limit is `Connection.backlogLimit()` for
  each response. By default, the limit is the smaller of 1 GB and a quarter of the maximum heap. Past that limit, the
  library cancels the request and the reader fails. A slow or forgotten stream never holds back the rest of the
  session. Read each stream to its end, or close it.
- **Ordered real-time snapshots**: a `Subscription<T>` delivers complete snapshots to your consumer, which is the code
  that receives the subscription's events. A snapshot holds the latest value of every field. Each subscription
  delivers on a virtual thread of its own. Each security's events arrive in the order in which Bloomberg sent them.
  - A `Conflation` policy says what the library does with a security's updates while your consumer is behind: keep
    them all, skip those that change nothing, or keep only the latest.
  - `latest(security)` returns the current snapshot at any time.
  - Every status change arrives as an event. So does every way in which a security can stop updating.
- **Virtual-thread friendly**: a blocking call waits without pinning its carrier thread. In other words, a virtual
  thread that waits does not hold on to the platform thread underneath it. Every blocking call can be interrupted.
- **Unit testing without a Bloomberg terminal**: `FakeBloombergSession`, in the `test-fixtures` artifact, lets you
  test your own code without a terminal. It answers with data that your test provides, in the shapes of Bloomberg's
  own responses.

The [Javadoc](https://assylias.github.io/jBloomberg/apidocs/index.html) documents the whole API. The documentation of
the package `com.assylias.jbloomberg.api` includes a table of the Java types that a field can be read as.

### Requirements

- **jBloomberg 4.x requires Java 21+.**
- For Java 8–20, use jBloomberg 3.x (`3.7`).

### Dependency

jBloomberg needs the Bloomberg Java SDK. Bloomberg does not publish that SDK on Maven Central. So this project
publishes it, unmodified, as `com.assylias:blpapi:3.26.10.1`, next to `jbloomberg`. Maven and Gradle therefore fetch
it together with `jbloomberg`, and you do not have to install any jar by hand. This holds from 4.0.0, the first 4.x
release on Maven Central.

Maven:

```xml
<dependency>
  <groupId>com.assylias</groupId>
  <artifactId>jbloomberg</artifactId>
  <version>4.0.0</version>
</dependency>
```

Gradle (Kotlin DSL):

```kotlin
implementation("com.assylias:jbloomberg:4.0.0")
```

Your application may already depend on Bloomberg's own `blpapi` jar, from Bloomberg's site or from an internal
repository. In that case, keep only one of the two jars:

- The two jars hold the same Java package under different Maven coordinates. So neither Maven nor Gradle sees a
  conflict, and both jars end up on the class path.
- Bloomberg's jar seals its package. If the two jars hold different versions, the first class that the JVM loads from
  the other jar fails with `SecurityException: sealing violation`.

jBloomberg is built and tested with 3.26.10.1. To keep your own jar instead, exclude the one that jBloomberg brings:

```xml
<dependency>
  <groupId>com.assylias</groupId>
  <artifactId>jbloomberg</artifactId>
  <version>4.0.0</version>
  <exclusions>
    <exclusion>
      <groupId>com.assylias</groupId>
      <artifactId>blpapi</artifactId>
    </exclusion>
  </exclusions>
</dependency>
```

```kotlin
implementation("com.assylias:jbloomberg:4.0.0") {
    exclude(group = "com.assylias", module = "blpapi")
}
```

### Quick start

#### Connect to Bloomberg

```java
// Local Bloomberg Desktop terminal (localhost:8194)
try (BloombergSession session = Bloomberg.connect()) {
    // use session
}

// Custom timeout
Connection connection = Connection.desktop().requestTimeout(Duration.ofSeconds(30));
try (BloombergSession session = Bloomberg.connect(connection)) {
    // use session
}

// A Server API or B-PIPE host, here a B-PIPE session running as a registered application
Connection bpipe = Connection.server("bpipe.example.com", 8194)
        .sessionIdentity(Authorisation.application("myApp"));
```

Bloomberg offers three ways to connect:

- The **Desktop API** goes through the Bloomberg terminal that runs on the same machine. `Bloomberg.connect()` uses
  it.
- The **Server API** serves applications on a server from a Bloomberg host.
- **B-PIPE** is Bloomberg's market data feed for enterprises.

The Server API and B-PIPE authorise users and applications. The Desktop API does not need that step.

The library's B-PIPE features have been tested only against a simulation of Bloomberg's responses, because no B-PIPE
host was available. These features are:

- the authorisation of an application, and of a user together with an application;
- a session identity, which is the identity under which the whole session runs;
- TLS;
- Zero-Footprint connections, which are B-PIPE connections that need no Bloomberg hardware on site.

Server API authorisation and revocation were also observed on a real Server API host (see
[Checking Bloomberg's behaviour](#checking-bloombergs-behaviour)).

`requestTimeout` limits how long a call waits for Bloomberg's next event. It does not limit the whole call: an answer
that keeps coming has no limit. Some calls send several requests. A call sends one request for each set of overrides
that its fields carry, and each request has its own wait.

blpapi, Bloomberg's Java API, has session options of its own. They are settings of `Connection` too, for example
`Connection.desktop().maxQueuedEvents(50_000).keepAliveIdleTime(Duration.ofSeconds(10)).sessionName("prices")`. Each
option that you do not set keeps blpapi's default. The `Connection` Javadoc lists them all.

#### Reference data (`session.get`)

```java
record Quote(
        double pxLast,
        @Nullable String name,
        @Field.Scale(1e6) @Nullable Double eqyShOut,
        @Overriding("BEST_FPERIOD_OVERRIDE=1FY") @Nullable Double bestEps) {}

// Single security (strict: returns the record or throws BloombergDataException)
Quote ibm = session.get("IBM US Equity", Quote.class);

// Multiple securities (tolerant: returns successful values plus structured errors)
Result<Map<String, Quote>> result = session.get(List.of("IBM US Equity", "SIE GY Equity"), Quote.class);
Map<String, Quote> quotes = result.valueReporting(errors ->
        errors.forEach(e -> log.warn("{} {}: {}", e.security(), e.category(), e.message())));

// Bulk reference data (e.g. dividend history or index members)
record Dividend(LocalDate declaredDate, LocalDate exDate, double dividendAmount, String dividendType) {}
Field<List<Dividend>> dvdHist = Field.bulk("DVD_HIST", Dividend.class)
        .override("DVD_START_DT", "20260101")
        .override("DVD_END_DT", "20260630");
List<Dividend> dividends = session.get("IBM US Equity", dvdHist);

// Dynamic fields via Field<T> and FieldData
Field<Double> pxLast = Field.of("PX_LAST", Double.class);
Field<String> name = Field.of("NAME", String.class);
FieldData data = session.get("IBM US Equity", List.of(pxLast, name));
```

To query one security without exceptions, pass a list that holds only that security. The call then returns a
`Result`. `result.value()` alone ignores the errors. `valueReporting` and `orThrow()` do not.

Your record does not have to be public. On the module path, however, the library needs access to a record that is not
public, or that is not in an exported package. Open the record's package to the module `com.assylias.jbloomberg`, for
example with `opens com.example.quotes to com.assylias.jbloomberg;`.

#### Historical data (`session.history` and `session.historyStream`)

```java
Field<Double> pxLast = Field.of("PX_LAST", Double.class);
History monthly = History.between(LocalDate.of(2026, 1, 1), LocalDate.of(2026, 6, 30))
        .monthly()
        .adjusted();
NavigableMap<LocalDate, Double> closes = session.history("IBM US Equity", pxLast, monthly);

record DailyBar(double pxOpen, double pxHigh, double pxLow, double pxLast, long pxVolume) {}
History daily = History.between(LocalDate.of(2026, 8, 24), LocalDate.of(2026, 8, 30)).adjusted();
NavigableMap<LocalDate, DailyBar> series = session.history("IBM US Equity", DailyBar.class, daily);
```

On some dates, such as a weekend or a holiday, Bloomberg sends no value for any of the fields asked for. Such a date
is not in the series.

#### Intraday bars (`session.bars`) and ticks (`session.ticks`)

```java
// Intraday OHLCV bars
Bars barOptions = Bars.between(from, to, Duration.ofMinutes(5))
        .adjusted()
        .fillInitialBar(true);
List<Bar> bars = session.bars("SPX Index", barOptions);

// Streaming intraday ticks
Ticks tickOptions = Ticks.between(from, to, TickType.TRADE, TickType.BID, TickType.ASK)
        .conditionCodes(true)
        .exchangeCodes(true);
try (ResponseStream<Tick> ticks = session.ticks("IBM US Equity", tickOptions)) {
    for (Tick tick : ticks) {
        System.out.println(tick.time() + " " + tick.type() + " " + tick.value() + " x " + tick.size());
    }
}

// Ticks into a record of your own: each component reads the tick's element of the same name
record Trade(Instant time, double value, long size, @Nullable String exchangeCode) {}
try (ResponseStream<Trade> trades = session.ticks("IBM US Equity", Trade.class,
        Ticks.between(from, to, TickType.TRADE).exchangeCodes(true))) {
    trades.forEach(System.out::println);
}
```

Each Bloomberg request has elements: the named parameters that Bloomberg's definition of the request lists. `Ref`,
`History`, `Bars` and `Ticks` have no method for some of these elements. Set those with `with(element, value)`, for
example `History.between(from, to).with("pricingOption", "PRICING_OPTION_YIELD")`. Bloomberg's definition of the
request may refuse the element or its value. The call then throws `IllegalArgumentException`, before it sends
anything.

`SubscriptionOptions.with(option, value)` adds a subscription option. Bloomberg does not check subscription options:
it ignores a misspelt option without saying so.

#### Real-time subscriptions (`session.subscribe`)

```java
record LiveQuote(@Nullable Double lastPrice, @Nullable Double bid, @Nullable Double ask) {}

SubscriptionOptions options = SubscriptionOptions.defaults();
Subscription<LiveQuote> sub = session.subscribe(List.of("ESA Index"), LiveQuote.class, options, event -> {
    if (event instanceof SubscriptionEvent.Update<LiveQuote> update) {
        System.out.println(update.security() + " @ " + update.received() + ": " + update.snapshot());
    } else if (event instanceof SubscriptionEvent.Overflow<LiveQuote> overflow) {
        System.out.println(overflow.security() + ": " + overflow.dropped() + " updates dropped");
    } else if (event instanceof SubscriptionEvent.Failed<LiveQuote> failed) {
        System.out.println(failed.security() + " failed: " + failed.error().message());
    }
});

// later, from any thread: null until the security's first message has arrived
LiveQuote latest = sub.latest("ESA Index");
sub.close();
```

The last argument of `subscribe` is the consumer: the code that receives every event of the subscription.

An `Overflow` event says that the library dropped updates of a security because the consumer fell behind. Under the
default policy, `Conflation.NONE`, each security keeps at most 1,024 updates waiting for the consumer. When that buffer
is full, the library drops the oldest update.

- `SubscriptionOptions.bufferSize(n)` changes that limit.
- `Conflation.LATEST` keeps only the newest update of each security. Use it when the consumer needs only the current
  value.

`sub.throttle(Duration.ofSeconds(1))` changes Bloomberg's interval for a live subscription. The interval is the
shortest time between two updates of a security. Each security keeps its snapshot and its status. The consumer first
receives the security's current values again, and then the updates come at the new rate.

A subscription asks Bloomberg for the fields of its record, and for no other field. In the example above,
`update.received()` is the time at which the update arrived. To get Bloomberg's own time of the event, declare a time
field like any other. For example, `@Nullable Instant tradeUpdateStampRt` reads `TRADE_UPDATE_STAMP_RT`, the time of
the last trade. `BID_UPDATE_STAMP_RT` and `ASK_UPDATE_STAMP_RT` give the times of the quotes.

Each field that you ask for brings the messages of the events that change it. This has two consequences:

- The bid and ask time stamps make a subscription to `LAST_PRICE` receive every quote as well. On a terminal, this
  doubled the messages of a busy currency pair.
- On one session, Bloomberg sends to every subscription of a security the messages that any of them asks for. So a
  `LAST_PRICE` subscription receives the quotes whenever another subscription of the same session, to the same
  security, asks for `BID`, `ASK` or a time stamp. The library still delivers to each subscription only the updates
  of its own fields.

Every component of a subscription record must be boxed or `@Nullable`. `subscribe` refuses a primitive component with
an `IllegalArgumentException`.

The security's first message gives its first snapshot. A field that this message lacks reads null until Bloomberg
sends it. An initial summary is the message in which Bloomberg sends the current value of the fields of a new
subscription. Before the market opens, for example, an equity's initial summary may carry no bid or ask. Until the
security's first message arrives, `latest` returns null and `status` returns `Pending`.

A field also reads null when Bloomberg refuses it, or when Bloomberg sends a value that the component cannot hold.
`rejectedFields()` lists such a field.

#### Checking a user's entitlements (Server API and B-PIPE)

Bloomberg attaches entitlement ids (EIDs) to some data. An EID is a number that names a data product. A user may see
the data only if the user holds every EID attached to it. An application that fetches data once and hands it to
several users must therefore check each user first:

1. Set `with("returnEids", true)` on the request's `Ref` or `History`.
2. Read the EIDs of each security's data in `Result.eids()`.
3. Call `identity.hasEntitlements("//blp/refdata", eids)`. Here `identity` is the user's `Identity`, which
   `session.authorise(...)` returned. The call says whether that user may see the data.

Which data carries an EID:

- On the Desktop API, Bloomberg attaches an EID to an equity's data, and none to the data of an index future
  (`ESA Index`). A Server API host did the same for a request made as a user.
- A subscription may ask for the `EID` field like any other field (`@Nullable Integer eid`). The Desktop API accepts
  the field, but no message carries it. So on the Desktop API, a subscription gives no EID.

On a Server API host (blpapi 3.26.10.1, November 2026), the following was observed:

- A subscription made as a user receives `EID` for an equity, and none for an index future.
- `hasEntitlements` agreed with `entitlements()`. It answered true for ids that the user holds, and false for other
  ids. With no ids, it answered true for `//blp/refdata` and `//blp/mktdata`.
- `seatType()` answered BPS for a terminal user. BPS, the Bloomberg Professional Service, is the terminal
  subscription.
- After Bloomberg revoked the identity, `seatType()`, `entitlements()` and `hasEntitlements(...)` threw
  `AuthorisationException` (`NO_AUTH`).
- On a host that serves users only, a subscription made as the session itself stayed pending, with no data and no
  error. On such a host, subscribe through the user's identity view, which `session.as(identity)` returns.

### Unit testing without a Bloomberg terminal (`FakeBloombergSession`)

`com.assylias.jbloomberg.api.testing.FakeBloombergSession` is a `BloombergSession` that answers with data that your
test provides in advance. With it, you can unit test code that uses the library without a running Bloomberg terminal.
The fake is published in the `test-fixtures` artifact:

Gradle (Kotlin DSL):

```kotlin
testImplementation(testFixtures("com.assylias:jbloomberg:4.0.0"))
```

Maven:

```xml
<dependency>
  <groupId>com.assylias</groupId>
  <artifactId>jbloomberg</artifactId>
  <version>4.0.0</version>
  <classifier>test-fixtures</classifier>
  <scope>test</scope>
</dependency>
<dependency>
  <groupId>com.fasterxml.jackson.core</groupId>
  <artifactId>jackson-databind</artifactId>
  <version>2.21.2</version>
  <scope>test</scope>
</dependency>
```

The fake builds its answers from Bloomberg responses that were recorded on a real terminal. It reads those recordings
with Jackson. Gradle brings Jackson along with the fixtures. Maven does not, because the fixtures have no POM of their
own. That is why the Maven example declares `jackson-databind` as a second dependency.

The fixtures run on the class path only: they share a package with the library, which the module path refuses. If
your project has a `module-info.java` and runs its tests with Maven Surefire, set `useModulePath` to `false` in
Surefire's configuration.

Example:

```java
Field<Double> pxLast = Field.of("PX_LAST", Double.class);
FakeBloombergSession session = new FakeBloombergSession()
        .reference("IBM US Equity", pxLast, 123.5)
        .history("IBM US Equity", pxLast, Map.of(LocalDate.of(2026, 8, 28), 120.0))
        .securityError("INVALID", "BAD_SEC", "Unknown/Invalid Security");

Subscription<FieldData> quotes = session.subscribe(List.of("IBM US Equity"), List.of(Field.of("LAST_PRICE", Double.class)),
        SubscriptionOptions.defaults(), event -> { });
session.publish("IBM US Equity", Map.of("LAST_PRICE", 124.0));
```

The fake treats a security for which your test provided no data as a security that Bloomberg does not know. A call
for that security fails with `BAD_SEC`.

The fake does not apply some options, such as a periodicity other than daily, a currency, or a request element set
with `with`. A call with such an option throws `UnsupportedOperationException`. To get the data that your test
provided instead, call `servingAsScripted()` on the fake.

`session.requests()` lists every call made to the fake, with its options and overrides, those of each field included.

### Logging

The library logs through the [SLF4J 2](https://www.slf4j.org/) API, under the loggers `com.assylias.jbloomberg.*`. It
uses the log to report the problems that it cannot throw to a caller.

At `ERROR`:

- an exception thrown by a subscription's consumer. If the consumer throws an `Error`, the library also closes the
  subscription;
- an exception thrown by the state listener, which `Connection.onStateChange` sets;
- a failure of the library itself while it handles Bloomberg's events, such as a subscription message that it could
  not read or hand to a consumer.

At `WARN`:

- a response whose unread part reaches 80 per cent of its backlog limit (`Connection.backlogLimit()`);
- an identity whose entitlements Bloomberg changed;
- an identity that Bloomberg revoked;
- subscription data that blpapi dropped because the session's event thread fell behind;
- blpapi's warning that the session's event thread fell behind its event queue;
- a subscription field that Bloomberg refused without naming it;
- an event of an unexpected type in the answer to a request: an authorisation or token event that ends the request,
  or another event that the library reads as part of the response;
- a subscription whose consumer is still busy one second after the subscription was closed;
- a state listener that is still busy one second after `close()` began waiting for it to be told `TERMINATED`;
- an `autoStartBbcomm` setting that does not apply to the connection.

Your application chooses the logging backend. The backend must be an SLF4J 2 provider, for example:

- `ch.qos.logback:logback-classic` 1.3 or later (Spring Boot 3 uses one);
- `org.apache.logging.log4j:log4j-slf4j2-impl` for Log4j 2;
- `org.slf4j:slf4j-simple` or `org.slf4j:slf4j-jdk14` 2.x.

If no provider is on the class path, everything that the library logs is lost. SLF4J prints one warning on standard
error (`No SLF4J providers were found`) and discards every line.

A binding written for SLF4J 1.7 or earlier is not a provider. Examples are logback 1.2, `slf4j-log4j12` and
`slf4j-simple` 1.7. SLF4J ignores such a binding, prints a warning on standard error, and discards every line in the
same way. Replace the binding with one of the providers above. If your application must keep the binding, force
`org.slf4j:slf4j-api` 1.7 for the whole application instead. This works because the library uses only
`LoggerFactory.getLogger` and the methods of `Logger`, which SLF4J 1.7 has too.

### Checking Bloomberg's behaviour

The library relies on a few facts about what Bloomberg sends. These facts were learnt on a real terminal or on a
Server API host. The test classes in `src/test/java/com/assylias/jbloomberg/facts` check the facts again, with blpapi
alone. If Bloomberg changes its behaviour, these tests show it in a minute, instead of a user's bug report showing it
later. Each class says in its Javadoc what it checks and when the fact was first observed.

Classes that need a running terminal:

- `SubscriptionBehaviourTest`:
  - Bloomberg accepts an unknown or invalid subscription option without saying so, and a valid option takes effect.
  - Bloomberg lists an unknown field in the exceptions of the `SubscriptionStarted` message.
  - The field list filters the updates, but not the initial summary.
  - With the `useGMT` option, the times of updates are in UTC.
- `TimeFieldsFactsTest`:
  - The time stamp fields add every quote to a `LAST_PRICE` subscription.
  - When one session has two subscriptions to a security, both receive the events of all the fields that either one
    asks for.
  - `//blp/mktvwap` accepts the time stamp fields, but sends none of them.
- `ThrottleChangeFactsTest`: when a live subscription is resubscribed with another `interval`, Bloomberg starts it
  again. Bloomberg swaps its streams once and sends its initial summary again. The updates then come at the new rate.
- `InitialSummaryTest`:
  - The initial summary can be split over several messages. Every message of the summary has the recap type
    `SOLICITED`. The last message has the fragment type `END`, or `NONE` when the summary is a single message.
  - The summary never holds a null field. A field that a security does not carry is absent from it.
  - An unknown security fails with `BAD_SEC`.
- `ReferenceDataFactsTest`:
  - Times in reference data follow the time zone setting of the terminal, and the `useUTCTime` option changes
    nothing.
  - Bloomberg writes the code of a minor currency unit, such as pence, with a lower-case last letter: `GBp`, `ZAr`,
    `ILs`, `KWd`, `BWp`.
- `HistoricalDataFactsTest`:
  - The `currency` of a historical request accepts minor-unit codes: `GBp` gives 100 times the value in `GBP`.
  - It accepts `CNH` too.
  - An unknown code fails the request with `INVALID_CURRENCY`.
- `ResponseQueueTest`:
  - A request can have an event queue of its own. If that queue is full and nobody reads it, every other answer of the
    session is held back.
  - An event read a minute after it arrived reads the same as one read at once.
- `BbcommProbeTest`: to know whether bbcomm is ready, the library opens a connection to it and closes it at once. A
  running bbcomm tolerates this. bbcomm is the Bloomberg process, on the terminal's machine, that the Desktop API
  connects to.
- `EntitlementIdsFactsTest`:
  - With `returnEids`, a reference or historical answer gives an equity one entitlement id, and an index future none.
  - Without `returnEids`, the answer gives no id.
  - Bloomberg accepts `EID` as a subscription field, but no message carries it.

Classes that need a running terminal and the `intraday` group:

- `IntradayBarFactsTest`: bar requests accept `BID_BEST` and `ASK_BEST` as their event type.
- `BarValueFactsTest`: the `value` of an hourly bar is the sum of price times size, in the quote unit, without the
  contract multiplier.
- `IntradayTickFactsTest`: which elements the options `includeTradeId`, `includeDirtyTicks` and
  `includeNonPlottableEvents` add to each event type of a tick.

Classes that need a Server API host:

- `ServerApiAuthorisationTest`:
  - An identity serves requests as long as its authorisation queue is kept. The authorisation queue is the event
    queue with which the authorisation request was sent.
  - Purging that queue cancels the authorisation.
  - An authorisation cancelled before Bloomberg answers it is withdrawn.
- `ServerApiRevocationTest`, which also needs a person: what Bloomberg sends when it revokes an identity in use. The
  test looks at what reaches the identity's subscriptions and its request in flight.

Classes that need a person:

- `OutageBehaviourTest`: what blpapi sends while the terminal logs out and back in, with and without auto-restart.
  With auto-restart, the session reconnects by itself when the connection drops.
- `LoggedOutTerminalTest`: blpapi refuses to start a session while the terminal runs and nobody is logged in.

A class that stalls a session:

- `SlowConsumerTest`: the session's event handler can fall behind its subscriptions. blpapi then announces the
  subscription data that it drops, for each subscription, with a count.

```bash
./gradlew test -Pgroups=requires-bloomberg --tests "*facts*"          # terminal, nobody needed, no intraday request
./gradlew test -Pgroups=requires-bloomberg,intraday --tests "*facts*"  # the same, with the intraday requests
./gradlew test -Pgroups=manual --tests "*OutageBehaviourTest.withAutoRestart" -i   # a person logs the terminal out and in
```

The Server API tests run only when the environment variables `SAPI_HOST`, `SAPI_UUID` and `SAPI_IP` are set. Otherwise
they are skipped. `SAPI_PORT` and `SAPI_SECURITY` are optional.

The tests send subscriptions and small reference and historical requests. They never change the terminal's settings.

The three classes tagged `intraday` (`IntradayBarFactsTest`, `IntradayTickFactsTest`, `BarValueFactsTest`) send
intraday tick and bar requests. These requests are heavier than the rest, and may compete with downloads of intraday
data on the terminal. So these classes run only when the groups name `intraday`, as in the second command above. They
ask about the most recent weekday, and skip themselves when that day was a holiday.

The tests write what a person must read to `build/terminal-facts/`.

`InitialSummaryTest.summaryOfTheSecuritiesYouChoose` takes its securities from the environment variable
`SUMMARY_SECURITIES`, separated by semicolons. The default is `IBM US Equity`. The test writes to
`build/terminal-facts/initial-summary.txt` the fields that each initial summary holds, with their values.

Bloomberg publishes some fields of an equity, such as `VOLUME`, `BID` and `ASK`, only after the equity's first trade.
To see whether these fields are already in the summary before the market opens, run the test on Gulf equities, from
Sunday to Thursday, before 07:00 UTC:

```powershell
$env:SUMMARY_SECURITIES = '2222 AB Equity;QNBK QD Equity;ABK KK Equity'
./gradlew test -Pgroups=requires-bloomberg --tests "*InitialSummaryTest.summaryOfTheSecuritiesYouChoose"
```

### Building from source

The project builds with Gradle (Kotlin DSL) and compiles with JDK 21.0.8 or later. An older JDK 21 fails the build,
because its compiler crashes on the build's null checks (NullAway). If no JDK 21 is installed locally, Gradle's
toolchain support downloads one automatically.

```bash
./gradlew build
./gradlew test
```

### License

Copyright 2013-2026 Yann Le Tallec

Licensed under the Apache License, Version 2.0: see [LICENSE.md](LICENSE.md). The [NOTICE](NOTICE) file comes with
the source and with the published jars.

### Dependencies

#### Runtime dependencies of `jbloomberg`

- Bloomberg BLPAPI `3.26.10.1` (`com.assylias:blpapi:3.26.10.1`), under Bloomberg's binary redistribution license:
  see `lib/BLPAPI-LICENSE.txt`
- JSpecify `1.0.1` (Apache License v2.0)
- SLF4J API `2.0.17` (MIT License)

#### Runtime dependencies of the `test-fixtures` artifact

- `jbloomberg` itself, with its runtime dependencies above
- Jackson Databind `2.21.2` (Apache License v2.0), which reads the recorded responses. It brings Jackson Core
  `2.21.2` and Jackson Annotations `2.21` (Apache License v2.0). Maven users declare Jackson Databind themselves (see
  [Unit testing without a Bloomberg terminal](#unit-testing-without-a-bloomberg-terminal-fakebloombergsession)).

#### Test dependencies

These are used only by the build's own tests:

- JUnit `6.1.3`, with the JUnit Platform Launcher (Eclipse Public License v2.0)
- Mockito `5.23.0` (MIT License)
- SLF4J Simple `2.0.17` (MIT License), the logging backend of the tests

### Issues

If you find a bug or want to request a feature, please open an issue on [GitHub Issues](https://github.com/assylias/jBloomberg/issues).
For general questions, use the [`jbloomberg` tag on Stack Overflow](https://stackoverflow.com/tags/jbloomberg/info).
