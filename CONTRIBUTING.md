# Contributing to jBloomberg

Bugs and feature requests go to [GitHub Issues](https://github.com/assylias/jBloomberg/issues).

## Building from source

The project builds with Gradle (Kotlin DSL). It compiles with JDK 21.0.8 or later. An older JDK 21 fails the build,
because its compiler crashes on the build's null checks (NullAway). If no JDK 21 is installed locally, Gradle's
toolchain support downloads one automatically.

```bash
./gradlew build
./gradlew test
```

## Test groups and recordings

- A run that names no group needs neither a terminal nor a person.
- `-Pgroups=...` selects JUnit tags, for example `-Pgroups=requires-bloomberg`. `-PexcludedGroups=...` leaves tags
  out.
- The groups `requires-bloomberg`, `manual` and `intraday` run only when you name them. For example:
  `-Pgroups=requires-bloomberg,intraday`.
- `-Precord=missing` records the responses that have no recording yet. `-Precord=all` records every response again.
  Both need a Bloomberg terminal. Without `-Precord`, the tests replay the recorded responses.
- Some recordings are cut to what the tests read. `-Precord=all` writes them again at full size, so cut them again
  before you commit. Delete whole ticks, bars or entries only. Keep the first ones:
  - `EUR Curncy` ticks for `RecordedWindows.OTHER_TICKS`, and for `TICKS` with BID, ASK and TRADE: 3 of each type.
  - `EUR Curncy` TRADE ticks for `TICKS`: the first 20, then the first tick of each later second.
  - `SPX Index` hourly bars for `BARS`: the first 5.
  - The field search for `PX_LAST`: the first entry of each message, and the first entry of each pair of `datatype`
    and `ftype`.
- A run of the whole default suite fails if some committed recording is used by no test. Delete that recording, or
  write a test that uses it.

## Documentation examples

`DocumentedExamplesTest` compiles every Java example of the [README](README.md) and of [`docs/`](docs/README.md), and
runs those that need no terminal. Each example must appear, line by line, in the test's source. So when you change an
example, change the test too.

## Checking Bloomberg's behaviour

The library relies on a few facts about what Bloomberg sends. The tests in `src/test/java/com/assylias/jbloomberg/facts`
check them again, with blpapi alone. If Bloomberg changes its behaviour, they show it in a minute. Each class says in
its Javadoc what it checks and when the fact was first observed.

| Class | Needs |
|---|---|
| `SubscriptionBehaviourTest`, `ThrottleChangeFactsTest`, `QuickResubscriptionFactsTest`, `InitialSummaryTest`, `ReferenceDataFactsTest`, `FieldRefusalFactsTest`, `HistoricalDataFactsTest`, `ResponseQueueTest`, `BbcommProbeTest`, `EntitlementIdsFactsTest` | terminal |
| `TimeFieldsFactsTest` | terminal, open markets |
| `IntradayBarFactsTest`, `BarValueFactsTest`, `IntradayTickFactsTest` | terminal, `intraday` group |
| `ServerApiAuthorisationTest` | Server API host |
| `ServerApiRevocationTest` | Server API host, a person |
| `OutageBehaviourTest`, `LoggedOutTerminalTest` | terminal, a person |
| `SlowConsumerTest` | terminal; it stalls a session |

bbcomm is the Bloomberg process, on the terminal's machine, that the Desktop API connects to. The classes that need
a person, and `SlowConsumerTest`, are in the `manual` group.

```bash
./gradlew test -Pgroups=requires-bloomberg --tests "*facts*"          # terminal, nobody needed, no intraday request
./gradlew test -Pgroups=requires-bloomberg,intraday --tests "*facts*"  # the same, with the intraday requests
./gradlew test -Pgroups=manual --tests "*OutageBehaviourTest.withAutoRestart" -i   # a person logs the terminal out and in
```

- The Server API tests run only when the environment variables `SAPI_HOST`, `SAPI_UUID` and `SAPI_IP` are set.
  Otherwise they are skipped. `SAPI_PORT` and `SAPI_SECURITY` are optional.
- The tests send subscriptions and small reference and historical requests. They never change the terminal's
  settings.
- The intraday requests are heavier than the rest. They may compete with downloads of intraday data on the terminal.
  That is why they need the `intraday` group. They ask about the most recent weekday, and skip themselves when that
  day was a holiday.
- The tests write their output for a person to read in `build/terminal-facts/`.
- `InitialSummaryTest.summaryOfTheSecuritiesYouChoose` shows the initial summary of the securities in the environment
  variable `SUMMARY_SECURITIES`. Its Javadoc says how to see which fields an equity publishes before its first trade.
