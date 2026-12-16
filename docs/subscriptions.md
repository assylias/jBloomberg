# Real-time subscriptions (`session.subscribe`)

[User guide](README.md)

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

## How a subscription delivers

The consumer is the code that receives the subscription's events: the last argument of `subscribe`.

- A subscription delivers complete snapshots. A snapshot holds the latest value of every field.
- Each subscription delivers on a virtual thread of its own.
- Each security's events arrive in the order in which Bloomberg sent them.
- The consumer receives an event for every status change, including each reason why a security stops updating.

## Records for subscriptions

Every component of a subscription record must be boxed or `@Nullable`. `subscribe` refuses a primitive component with
an `IllegalArgumentException`.

When a subscription starts, Bloomberg sends the current value of each field. This is the initial summary. It may span
several messages.

- The security's first message gives its first snapshot.
- A field that this message lacks reads null until Bloomberg sends it. Before the market opens, for example, an
  equity's initial summary may carry no bid or ask.
- Until the security's first message arrives, `latest` returns null and `status` returns `Pending`.

A field also reads null when Bloomberg refuses it, or sends a value that the component cannot hold.
`rejectedFields()` lists such a field.

## When the consumer falls behind

A `Conflation` policy says what happens to a security's updates while the consumer is behind:

- `NONE`, the default, keeps every update. Each security keeps at most 1,024 updates waiting for the consumer
  (`SubscriptionOptions.bufferSize(n)` changes that limit). When that buffer is full, the library drops the oldest
  update.
- `CHANGED_ONLY` skips the updates that change nothing.
- `LATEST` keeps only the newest update of each security. Use it when the consumer needs only the current value.

An `Overflow` event says that the library dropped updates of a security, because the consumer fell behind.

## Changing the rate

`sub.throttle(Duration.ofSeconds(1))` changes Bloomberg's interval for a live subscription. The interval is the
shortest time between two updates of a security.

- Each security keeps its snapshot and its status.
- The consumer first receives the security's current values again.
- Then the updates come at the new rate.

## Fields and time stamps

A subscription asks Bloomberg for the fields of its record, and for no other field.

`update.received()` is when the update arrived. For Bloomberg's own time of the event, declare a time field like any
other:

- `@Nullable Instant tradeUpdateStampRt` reads `TRADE_UPDATE_STAMP_RT`, the time of the last trade.
- `BID_UPDATE_STAMP_RT` and `ASK_UPDATE_STAMP_RT` give the times of the quotes.

For each field that you ask for, Bloomberg sends a message whenever an event changes that field. So:

- Add the bid and ask time stamps to a `LAST_PRICE` subscription, and it also receives every quote. On a terminal,
  this doubled the messages of a busy currency pair.
- Within one session, all subscriptions to a security receive the messages that any of them asks for. The library
  still delivers to each subscription only the updates of its own fields.

## Subscription options

`SubscriptionOptions.with(option, value)` adds a subscription option. Bloomberg does not check subscription options.
It ignores a misspelt option without saying so.
