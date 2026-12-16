# Connecting to Bloomberg

[User guide](README.md)

## Three ways to reach Bloomberg

- The **Desktop API** goes through the Bloomberg terminal that runs on the same machine. `Bloomberg.connect()` uses
  it.
- The **Server API** connects applications on your servers to a Bloomberg server, called the host.
- **B-PIPE** is Bloomberg's market data feed for enterprises.

On the Server API and B-PIPE, each user or application must be authorised. The Desktop API needs no authorisation.

```java
// Custom timeout
Connection connection = Connection.desktop().requestTimeout(Duration.ofSeconds(30));
try (BloombergSession session = Bloomberg.connect(connection)) {
    // use session
}

// A Server API or B-PIPE host, here a B-PIPE session running as a registered application
Connection bpipe = Connection.server("bpipe.example.com", 8194)
        .sessionIdentity(Authorisation.application("myApp"));
```

## Timeouts and threads

`requestTimeout` limits how long a call waits for Bloomberg's next event. It does not limit the whole call:

- An answer that keeps coming has no limit.
- A call sends one request for each set of overrides that its fields carry. Each request has its own timeout.

A blocking call never pins a virtual thread to its carrier, the platform thread underneath. Every blocking call can be
interrupted.

## Session options of blpapi

`Connection` also sets blpapi's own session options, such as `maxQueuedEvents`. An option that you do not set keeps
blpapi's default. The
[`Connection` Javadoc](https://javadoc.io/doc/com.assylias/jbloomberg/latest/com/assylias/jbloomberg/api/Connection.html)
lists them.

## What was tested where

No B-PIPE host was available. So the B-PIPE features were tested only against a simulation of Bloomberg's responses:

- the authorisation of an application, and of a user together with an application;
- a session identity: the identity under which the whole session runs;
- TLS;
- Zero-Footprint connections: B-PIPE connections that need no Bloomberg hardware on site.

Authorisation and revocation on the Server API were also checked on a real host. See
[Checking Bloomberg's behaviour](../CONTRIBUTING.md#checking-bloombergs-behaviour).
