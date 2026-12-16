# Unit testing without a Bloomberg terminal (`FakeBloombergSession`)

[User guide](README.md)

`com.assylias.jbloomberg.api.testing.FakeBloombergSession` is a `BloombergSession` that answers with data that your
test provides. It needs no terminal.

## Dependency

The fake is in the `test-fixtures` artifact.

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
```

The fixtures of 4.0.0 also need `jackson-databind`, which Maven does not bring, since the fixtures have no POM of
their own. Maven users of 4.0.0 must add it:

```xml
<dependency>
  <groupId>com.fasterxml.jackson.core</groupId>
  <artifactId>jackson-databind</artifactId>
  <version>2.21.2</version>
  <scope>test</scope>
</dependency>
```

The fixtures of later versions read the recorded responses themselves. They need nothing beyond jBloomberg.

The fixtures run on the class path only, because they share a package with the library. If your project has a
`module-info.java` and runs its tests with Maven Surefire, set `useModulePath` to `false` in Surefire's configuration.

## Example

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

## What the fake does not do

- To the fake, a security without data is unknown. A call for it fails with `BAD_SEC`.
- The fake does not apply some options, such as a periodicity other than daily, a currency, or a request element set
  with `with`. A call with such an option throws `UnsupportedOperationException`. To get the data that your test
  provided instead, call `servingAsScripted()`.

`session.requests()` lists every call made to the fake, with its options and its overrides, those of each field
included.
