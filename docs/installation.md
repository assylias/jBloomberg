# Installation

[User guide](README.md)

The Maven and Gradle dependencies are in the [README](../README.md#dependency).

## Bloomberg's Java API (blpapi)

Bloomberg does not publish its Java SDK on Maven Central. So this project publishes it, unmodified, as
`com.assylias:blpapi:3.26.10.1`. From 4.0.0, Maven and Gradle fetch it together with `jbloomberg`.

## If you already use Bloomberg's own jar

Your application may already depend on Bloomberg's own `blpapi` jar, from Bloomberg's site or from an internal
repository. Keep only one of the two jars:

- The two jars hold the same Java package under different Maven coordinates. So neither Maven nor Gradle sees a
  conflict, and both jars end up on the class path.
- Bloomberg's jar seals its package: all the classes of the package must come from one jar. If the two jars hold
  different versions, the JVM may load classes of the package from both. The first class that it loads from the other
  jar then fails with `SecurityException: sealing violation`.

jBloomberg is built and tested with 3.26.10.1. To keep your own jar instead, exclude the one that jBloomberg brings.

Maven:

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

Gradle (Kotlin DSL):

```kotlin
implementation("com.assylias:jbloomberg:4.0.0") {
    exclude(group = "com.assylias", module = "blpapi")
}
```

## Third-party dependencies

Runtime dependencies of `jbloomberg`:

- Bloomberg BLPAPI `3.26.10.1` (`com.assylias:blpapi:3.26.10.1`), under Bloomberg's binary redistribution licence:
  see [`lib/BLPAPI-LICENSE.txt`](../lib/BLPAPI-LICENSE.txt)
- JSpecify `1.0.1` (Apache License v2.0)
- SLF4J API `2.0.17` (MIT License)

Runtime dependencies of the `test-fixtures` artifact:

- `jbloomberg` itself, with its runtime dependencies above
- in 4.0.0 only, Jackson Databind `2.21.2` (Apache License v2.0), which reads the recorded responses. It brings
  Jackson Core `2.21.2` and Jackson Annotations `2.21` (Apache License v2.0). See [Unit testing](testing.md#dependency)
  for Maven. Later versions read them without Jackson.
