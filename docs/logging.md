# Logging

[User guide](README.md)

The library logs through the [SLF4J 2](https://www.slf4j.org/) API, under the loggers `com.assylias.jbloomberg.*`.
It uses the log to report the problems that it cannot throw to a caller.

## What the library logs

At `ERROR`:

- an exception thrown by a subscription's consumer. If the consumer throws an `Error`, the library also closes the
  subscription;
- an exception thrown by the state listener, which `Connection.onStateChange` sets;
- a failure of the library itself while it handles Bloomberg's events. An example is a subscription message that it
  could not read or hand to a consumer.

At `WARN`:

- a response whose unread part reaches 80 per cent of its backlog limit (`Connection.backlogLimit()`);
- an identity whose entitlements Bloomberg changed;
- an identity that Bloomberg revoked;
- subscription data that blpapi dropped because the session's event thread fell behind;
- blpapi's warning that the session's event thread fell behind its event queue;
- a subscription field that Bloomberg refused without naming it;
- an event of an unexpected type in the answer to a request. This is either an authorisation or token event that ends
  the request, or another event that the library reads as part of the response;
- a subscription whose consumer is still busy one second after the subscription was closed;
- a state listener that is still busy one second after `close()` began to wait for it. `close()` waits for the
  listener to be told `TERMINATED`;
- an `autoStartBbcomm` setting that does not apply to the connection. bbcomm is the Bloomberg process that the Desktop
  API connects to.

## Choosing a backend

Your application chooses the logging backend. The backend must be an SLF4J 2 provider, for example:

- `ch.qos.logback:logback-classic` 1.3 or later (Spring Boot 3 uses one);
- `org.apache.logging.log4j:log4j-slf4j2-impl` for Log4j 2;
- `org.slf4j:slf4j-simple` or `org.slf4j:slf4j-jdk14` 2.x.

If no provider is on the class path, everything that the library logs is lost. SLF4J prints one warning on standard
error (`No SLF4J providers were found`) and discards every line.

A binding written for SLF4J 1.7 or earlier is not a provider. Examples are logback 1.2, `slf4j-log4j12` and
`slf4j-simple` 1.7. SLF4J ignores such a binding. It prints a warning on standard error and discards every line, in
the same way. What to do:

- Replace the binding with one of the providers above.
- If your application must keep the binding, force `org.slf4j:slf4j-api` 1.7 for the whole application instead. This
  works because the library uses only `LoggerFactory.getLogger` and the methods of `Logger`. SLF4J 1.7 has them too.
