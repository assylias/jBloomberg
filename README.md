## Welcome to jBloomberg

[![Build](https://github.com/assylias/jBloomberg/actions/workflows/build.yml/badge.svg?branch=master)](https://github.com/assylias/jBloomberg/actions/workflows/build.yml)

jBloomberg is a high-level Java wrapper around the [Bloomberg Java API (`blpapi`)](https://www.bloomberg.com/professional/support/api-library/).
It reads reference, historical, intraday and real-time data. It works with the Desktop API, the Server API and B-PIPE.

**Upgrading from 3.x:** code written for 3.x won't compile with 4.0, which has a new API and requires Java 21. See
["Coming from 3.x"](CHANGELOG.md#coming-from-3x) in the CHANGELOG. 3.x remains at tag
[`jbloomberg-3.7`](https://github.com/assylias/jBloomberg/tree/jbloomberg-3.7).

- **Typed queries:** each component of a Java record names a Bloomberg field. For example, `pxLast` reads `PX_LAST`.
- **Explicit errors:** a call for one security returns the value or throws. A call for several securities returns the
  values that succeeded, and one error for each failure.
- **Streaming responses:** your code reads large historical and tick responses one message at a time.
- **Ordered real-time snapshots:** each security's snapshots arrive in the order in which Bloomberg sent them.
- **Virtual-thread friendly:** blocking calls do not pin virtual threads, and can be interrupted.
- **Unit testing without a terminal:** `FakeBloombergSession` answers with data that your test provides.

### Requirements

Java 21 or later. For Java 8 to 20, use jBloomberg 3.7.

### Dependency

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

This brings Bloomberg's Java API too. If your application already uses Bloomberg's own `blpapi` jar, see
[Installation](docs/installation.md).

### Examples

Connect to the Bloomberg terminal on this machine:

```java
try (BloombergSession session = Bloomberg.connect()) {
    // use session
}
```

Read reference and historical data:

```java
record Quote(double pxLast, @Nullable String name) {}

// One security: the record, or an exception
Quote ibm = session.get("IBM US Equity", Quote.class);

// Several securities: the values that succeeded, and one error for each failure
Result<Map<String, Quote>> result = session.get(List.of("IBM US Equity", "SIE GY Equity"), Quote.class);

// One value per day
Field<Double> pxLast = Field.of("PX_LAST", Double.class);
NavigableMap<LocalDate, Double> closes = session.history("IBM US Equity", pxLast,
        History.between(LocalDate.of(2026, 1, 1), LocalDate.of(2026, 6, 30)));
```

Subscribe to real-time data:

```java
record LiveQuote(@Nullable Double lastPrice, @Nullable Double bid, @Nullable Double ask) {}

Subscription<LiveQuote> sub = session.subscribe(List.of("ESA Index"), LiveQuote.class, SubscriptionOptions.defaults(),
        event -> System.out.println(event));
LiveQuote latest = sub.latest("ESA Index"); // null until the first message
sub.close();
```

### Documentation

- [User guide](docs/README.md)
- [Javadoc](https://javadoc.io/doc/com.assylias/jbloomberg)
- [CHANGELOG](CHANGELOG.md)
- [CONTRIBUTING](CONTRIBUTING.md): building from source, and checking Bloomberg's behaviour

### Issues

If you find a bug or want to request a feature, please open an issue on [GitHub Issues](https://github.com/assylias/jBloomberg/issues).
For general questions, use the [`jbloomberg` tag on Stack Overflow](https://stackoverflow.com/tags/jbloomberg/info).

### License

Copyright 2013-2026 Yann Le Tallec

Licensed under the Apache License, Version 2.0: see [LICENSE.md](LICENSE.md). The [NOTICE](NOTICE) file comes with
the source and with the published jars. The [third-party dependencies](docs/installation.md#third-party-dependencies)
have their own licences.
