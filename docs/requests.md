# Requests: reference, historical and intraday data

[User guide](README.md)

The examples use a `session` that `Bloomberg.connect()` returned (see [Connecting](connecting.md)).

## Records and fields

Each component of a Java record names a Bloomberg field: `pxLast` reads `PX_LAST`. `@Field.Name`, `@Overriding` and
`@Field.Scale` adjust the mapping. An override is a field set in the request. It changes how Bloomberg computes
another field.

A bulk field is a field whose value is a table. A component reads it as a list of records.

The [package Javadoc](https://javadoc.io/doc/com.assylias/jbloomberg/latest/com/assylias/jbloomberg/api/package-summary.html)
gives the full naming rule and a table of the Java types that a field can be read as.

Times in reference and historical data are in the terminal's time zone (its `TZDF` setting). In reference data,
Bloomberg's `useUTCTime` option does not change that.

Your record does not have to be public. On the module path, however, the library needs access to a record that is
not public, or that is not in an exported package. Open the record's package to the module `com.assylias.jbloomberg`,
for example with `opens com.example.quotes to com.assylias.jbloomberg;`.

## Reference data (`session.get`)

```java
record Quote(
        double pxLast,
        @Nullable String name,
        @Field.Scale(1e6) @Nullable Double eqyShOut,
        @Overriding("BEST_FPERIOD_OVERRIDE=1FY") @Nullable Double bestEps) {}

// One security
Quote ibm = session.get("IBM US Equity", Quote.class);

// Several securities
Result<Map<String, Quote>> result = session.get(List.of("IBM US Equity", "SIE GY Equity"), Quote.class);
Map<String, Quote> quotes = result.valueReporting(errors ->
        errors.forEach(e -> log.warn("{} {}: {}", e.security(), e.category(), e.message())));

// Bulk reference data (e.g. dividend history or index members)
record Dividend(LocalDate declaredDate, LocalDate exDate, double dividendAmount, String dividendType) {}
Field<List<Dividend>> dvdHist = Field.bulk("DVD_HIST", Dividend.class)
        .override("DVD_START_DT", "20260101")
        .override("DVD_END_DT", "20260630");
List<Dividend> dividends = session.get("IBM US Equity", dvdHist);

// Fields chosen at run time, through Field<T> and FieldData
Field<Double> pxLast = Field.of("PX_LAST", Double.class);
Field<String> name = Field.of("NAME", String.class);
FieldData data = session.get("IBM US Equity", List.of(pxLast, name));
```

## Errors

A call for one security returns the value or throws. The call reads a record, or one `Field`
(`session.get(security, field)`).

- It throws `BloombergDataException` when Bloomberg rejects the security. It also throws it when Bloomberg rejects the
  field of a primitive component, or the one `Field`. The exception carries the errors.
- It throws `MissingValueException`, a subclass of `BloombergDataException`, when such a field has no value. It also
  throws it when Bloomberg says that the field does not apply to the security.
- A boxed or `@Nullable` component reads `null` when Bloomberg cannot deliver its field. There is no exception.

A call for several securities never throws because of an error on a security or a field. It returns a `Result<T>`.
The result holds the values that succeeded, and one `SecurityError` or `FieldError` for each failure. Each error gives
Bloomberg's category, subcategory, code and message.

To query one security without exceptions, pass a list that holds only that security. `result.value()` alone ignores
the errors. `valueReporting` and `orThrow()` do not.

In a history, Bloomberg refuses a misspelt field in the same way as a field that has no history
(`NOT_APPLICABLE_TO_HIST_DATA`). So the misspelt field reads as missing. Only the message of its error, "Invalid
field", says that Bloomberg does not know it. A reference request tells the two cases apart (`INVALID_FIELD`).

## Overrides

- A request fails only when Bloomberg does not know an override field.
- Bloomberg ignores, with no error, an override that does not apply to the security, or that is not an override at
  all.
- If Bloomberg cannot read an override's value, the overridden field disappears from the answer, with no error. So it
  looks like "no data".

## Historical data (`session.history`)

```java
record DailyBar(double pxOpen, double pxHigh, double pxLow, double pxLast, long pxVolume) {}
History daily = History.between(LocalDate.of(2026, 8, 24), LocalDate.of(2026, 8, 30)).adjusted();
NavigableMap<LocalDate, DailyBar> series = session.history("IBM US Equity", DailyBar.class, daily);
```

On some dates, such as a weekend or a holiday, Bloomberg sends no value for any of the fields asked for. Such a date
is not in the series.

## Intraday bars (`session.bars`) and ticks (`session.ticks`)

```java
// Intraday OHLCV bars
Bars barOptions = Bars.between(from, to, Duration.ofMinutes(5))
        .adjusted()
        .fillInitialBar(true);
List<Bar> bars = session.bars("SPX Index", barOptions);
```

```java
// Ticks into a record of your own: each component reads the tick's element of the same name
record Trade(Instant time, double value, long size, @Nullable String exchangeCode) {}
try (ResponseStream<Trade> trades = session.ticks("IBM US Equity", Trade.class,
        Ticks.between(from, to, TickType.TRADE).exchangeCodes(true))) {
    for (Trade trade : trades) {
        System.out.println(trade);
    }
}
```

## Request elements without a method

Elements are the named parameters of a Bloomberg request. `Ref`, `History`, `Bars` and `Ticks` have no method for
some of them. Set those with `with(element, value)`:

```java
History yields = History.between(from, to).with("pricingOption", "PRICING_OPTION_YIELD");
```

If Bloomberg's schema for the request has no such element, or does not accept the value, the call throws
`IllegalArgumentException`. It throws before it sends anything.

## Large responses and memory

Some methods, such as `session.historyStream` and `session.ticks`, return a `ResponseStream<T>`. Your code reads it
one message at a time.

- If your code keeps up, memory use stays small.
- If your code reads more slowly than Bloomberg sends, the library holds in memory what the reader has not reached
  yet.
- The limit is `Connection.backlogLimit()` for each response. By default, the limit is the smaller of 1 GB and a
  quarter of the maximum heap.
- Past that limit, the library cancels the request and the reader fails.
- A slow or forgotten stream never holds back the rest of the session.

Read each stream to its end, or close it.
