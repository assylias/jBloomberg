/**
 * The jBloomberg 4 API: reads reference, historical, intraday and real-time data from Bloomberg.
 * <p>
 * Connect with {@link com.assylias.jbloomberg.api.Bloomberg#connect()}, then query through the returned
 * {@link com.assylias.jbloomberg.api.BloombergSession}. Name the data either with a Java record, whose components name
 * the fields, or with {@link com.assylias.jbloomberg.api.Field} handles when the fields are known only at run time.
 *
 * <h2>Bloomberg terms</h2>
 * <dl>
 *   <dt>Security</dt>
 *   <dd>A financial instrument, named as Bloomberg names it: {@code "IBM US Equity"}, {@code "SPX Index"}.</dd>
 *   <dt>Field</dt>
 *   <dd>One piece of data about a security, named by a mnemonic: {@code PX_LAST} is the last price. A bulk field holds
 *       a table of rows, such as {@code DVD_HIST}, the dividend history.</dd>
 *   <dt>Override</dt>
 *   <dd>A field set in a request to change how Bloomberg computes the fields asked for:
 *       {@code EQY_FUND_CRNCY=JPY} gives values in yen.</dd>
 *   <dt>Reference, historical, intraday and real-time data</dt>
 *   <dd>Current values; one value per day; bars and ticks within a day; and live updates of a subscription.</dd>
 *   <dt>Desktop API, Server API, B-PIPE</dt>
 *   <dd>The three ways to reach Bloomberg: the terminal on this machine; a Bloomberg server serving applications on a
 *       network; and Bloomberg's market data feed for enterprises. The last two need an
 *       {@link com.assylias.jbloomberg.api.Authorisation}.</dd>
 * </dl>
 *
 * <h2>1. Connect to Bloomberg</h2>
 * {@link com.assylias.jbloomberg.api.Bloomberg#connect()} connects to the Bloomberg terminal on this machine, with
 * default timeouts and automatic reconnection, and blocks until the session is started. Pass a
 * {@link com.assylias.jbloomberg.api.Connection} to change the timeouts, to connect to a Server API or B-PIPE host, to
 * give TLS or Zero-Footprint credentials, or to set the session options of Bloomberg's Java API (blpapi):
 * <pre>{@code
 * // Local Bloomberg terminal (localhost:8194)
 * try (BloombergSession session = Bloomberg.connect()) {
 *     // use session
 * }
 *
 * // Custom request timeout or remote Server API / B-PIPE host
 * Connection connection = Connection.desktop().requestTimeout(Duration.ofSeconds(30));
 * Connection bpipe = Connection.server("bpipe.example.com", 8194)
 *         .sessionIdentity(Authorisation.application("myApp"));
 * try (BloombergSession session = Bloomberg.connect(connection)) {
 *     // use session
 * }
 * }</pre>
 *
 * <h2>2. Reference data ({@code session.get})</h2>
 * A record class names fields through its components. The library converts each camelCase component name to an
 * upper-case Bloomberg mnemonic, keeping acronyms and digit suffixes whole: {@code pxLast} maps to {@code PX_LAST},
 * {@code bestEPS} to {@code BEST_EPS}, {@code chgPct1D} to {@code CHG_PCT_1D}. The full rule is on
 * {@link com.assylias.jbloomberg.api.Field.Name}. Three annotations change the mapping of a component:
 * {@link com.assylias.jbloomberg.api.Field.Name}, the repeatable {@link com.assylias.jbloomberg.api.Overriding}, and
 * {@link com.assylias.jbloomberg.api.Field.Scale}. Field names are normalised: {@code "px last"}, {@code "Px_Last"} and
 * {@code "PX_LAST"} are one field (see {@link com.assylias.jbloomberg.api.Field#normalise(String)}).
 * <p>
 * The first time a record is used, the library checks it. A component of a type no value converts to (see section 9),
 * or an annotation value that makes no sense, is refused with an {@link IllegalArgumentException} naming the
 * component.
 * <p>
 * A record need not be public: the library calls its canonical constructor by reflection. On the module path, a record
 * that is not public, or not in an exported package, needs its package opened to the library's module,
 * {@code com.assylias.jbloomberg} ({@code opens com.example.quotes to com.assylias.jbloomberg;}). When the library is
 * on the class path, open it to {@code ALL-UNNAMED} instead. Otherwise the first call that uses the record throws a
 * {@link com.assylias.jbloomberg.api.BloombergException} saying so.
 * <p>
 * A call for one security is strict: it returns the value or throws a
 * {@link com.assylias.jbloomberg.api.BloombergDataException}. A call for several securities is tolerant: it returns a
 * {@link com.assylias.jbloomberg.api.Result}, which pairs the data of the securities that succeeded with the
 * {@link com.assylias.jbloomberg.api.SecurityError}s and {@link com.assylias.jbloomberg.api.FieldError}s of the
 * others. In both forms, a field Bloomberg cannot deliver reads {@code null} in a boxed or {@code @Nullable}
 * component, with no exception. Only the form for several securities reports the field's error (see
 * {@link com.assylias.jbloomberg.api.BloombergSession}):
 * <pre>{@code
 * record Quote(
 *         double pxLast,
 *         @Nullable String name,
 *         @Field.Scale(1e6) @Nullable Double eqyShOut,
 *         @Overriding("BEST_FPERIOD_OVERRIDE=1FY") @Nullable Double bestEps) {}
 *
 * // Single security (strict)
 * Quote ibm = session.get("IBM US Equity", Quote.class);
 *
 * // Multiple securities (tolerant)
 * Result<Map<String, Quote>> result = session.get(List.of("IBM US Equity", "SIE GY Equity"), Quote.class);
 * Map<String, Quote> quotes = result.valueReporting(errors ->
 *         errors.forEach(e -> log.warn("{}: {}", e.security(), e.message())));
 *
 * // Single field with an override, or dynamic fields returning a FieldData
 * Field<Double> priceInYen = Field.of("CRNCY_ADJ_PX_LAST", Double.class).override("EQY_FUND_CRNCY", "JPY");
 * double spxInYen = session.get("SPX Index", priceInYen);
 *
 * Field<String> name = Field.of("NAME", String.class);
 * FieldData data = session.get("IBM US Equity", List.of(priceInYen, name));
 * }</pre>
 *
 * <h2>3. Bulk reference data ({@code List<Record>} and {@code Field.bulk})</h2>
 * A bulk field, such as {@code DVD_HIST} or {@code INDX_MEMBERS}, holds a table. Read it either as a
 * {@code List<SomeRecord>} component of a record, or with a {@link com.assylias.jbloomberg.api.Field#bulk(String, Class)}
 * handle. Each column fills the component of the row record that has the same normalised name: {@code "Ex-Date"} fills
 * {@code exDate}. A bulk value with a single row is a list of one row.
 * {@link com.assylias.jbloomberg.api.Field#bulkRows(String)} reads the rows as maps instead, with the column names as
 * Bloomberg spells them:
 * <pre>{@code
 * record Dividend(LocalDate declaredDate, LocalDate exDate, double dividendAmount, String dividendType) {}
 * record Dividends(@Field.Name("DVD_HIST") List<Dividend> history) {}
 *
 * // As a record component
 * Dividends dividends = session.get("IBM US Equity", Dividends.class,
 *         Ref.defaults().override("DVD_START_DT", "20260101").override("DVD_END_DT", "20260630"));
 *
 * // Or directly via Field.bulk
 * Field<List<Dividend>> dvdHist = Field.bulk("DVD_HIST", Dividend.class)
 *         .override("DVD_START_DT", "20260101")
 *         .override("DVD_END_DT", "20260630");
 * List<Dividend> history = session.get("IBM US Equity", dvdHist);
 * }</pre>
 *
 * <h2>4. Historical data ({@code session.history} and {@code session.historyStream})</h2>
 * {@link com.assylias.jbloomberg.api.BloombergSession#history} returns a {@link java.util.NavigableMap} from
 * {@link java.time.LocalDate} to value, in chronological order, for one {@link com.assylias.jbloomberg.api.Field} or
 * for a record class. {@link com.assylias.jbloomberg.api.BloombergSession#historyStream} streams a large history of
 * several securities one element at a time, as Bloomberg sends it, holding only what the reader has not reached yet.
 * <p>
 * A date on which Bloomberg sends no value for any field asked for, a weekend or a holiday, is not in the series.
 * {@link com.assylias.jbloomberg.api.History#missing(com.assylias.jbloomberg.api.Missing)} concerns a date on which
 * the record's other fields have a value:
 * <pre>{@code
 * Field<Double> pxLast = Field.of("PX_LAST", Double.class);
 * History options = History.between(LocalDate.of(2026, 1, 1), LocalDate.of(2026, 6, 30))
 *         .monthly()
 *         .adjusted();
 * NavigableMap<LocalDate, Double> closes = session.history("IBM US Equity", pxLast, options);
 *
 * record DailyBar(double pxOpen, double pxHigh, double pxLow, double pxLast, long pxVolume) {}
 * History daily = History.between(LocalDate.of(2026, 8, 24), LocalDate.of(2026, 8, 30)).adjusted();
 * NavigableMap<LocalDate, DailyBar> series = session.history("IBM US Equity", DailyBar.class, daily);
 *
 * // Streaming multi-security historical data
 * try (ResponseStream<Dated<DailyBar>> stream = session.historyStream(List.of("IBM US Equity", "SIE GY Equity"), DailyBar.class, daily)) {
 *     for (Dated<DailyBar> point : stream) {
 *         System.out.println(point.security() + " " + point.date() + " -> " + point.value().pxLast());
 *     }
 * }
 * }</pre>
 *
 * <h2>5. Intraday bars ({@code session.bars})</h2>
 * {@link com.assylias.jbloomberg.api.BloombergSession#bars(String, com.assylias.jbloomberg.api.Bars)} returns the
 * bars of a security: the open, high, low and close prices and the volume (OHLCV) of each interval. The interval is a
 * whole number of minutes, from 1 minute to 1 day:
 * <pre>{@code
 * Bars options = Bars.between(from, to, Duration.ofMinutes(5))
 *         .adjusted()
 *         .fillInitialBar(true);
 * List<Bar> bars = session.bars("SPX Index", options);
 * for (Bar bar : bars) {
 *     System.out.println(bar.time() + " O=" + bar.open() + " H=" + bar.high()
 *             + " L=" + bar.low() + " C=" + bar.close() + " V=" + bar.volume());
 * }
 * }</pre>
 *
 * <h2>6. Intraday ticks ({@code session.ticks})</h2>
 * {@link com.assylias.jbloomberg.api.BloombergSession#ticks(String, com.assylias.jbloomberg.api.Ticks)} streams the
 * ticks of a security, each trade, bid or ask event, through a {@link com.assylias.jbloomberg.api.ResponseStream}. The
 * stream holds only what the reader has not reached yet, up to
 * {@link com.assylias.jbloomberg.api.Connection#backlogLimit()}. Read a stream to its end or close it.
 * <p>
 * {@link com.assylias.jbloomberg.api.BloombergSession#ticks(String, Class, com.assylias.jbloomberg.api.Ticks)} reads
 * each tick into a record of your own, one component per element of the tick. Use it for the elements that request
 * options, such as those set with {@link com.assylias.jbloomberg.api.Ticks#with(String, Object)}, add:
 * <pre>{@code
 * Ticks options = Ticks.between(from, to, TickType.TRADE, TickType.BID, TickType.ASK)
 *         .conditionCodes(true)
 *         .exchangeCodes(true);
 * try (ResponseStream<Tick> ticks = session.ticks("IBM US Equity", options)) {
 *     for (Tick tick : ticks) {
 *         System.out.println(tick.time() + " " + tick.type() + " " + tick.value() + " x " + tick.size());
 *     }
 * }
 *
 * // A record of one's own: each component reads the element of its name
 * record Trade(Instant time, double value, long size, @Nullable String exchangeCode) {}
 * try (ResponseStream<Trade> trades = session.ticks("IBM US Equity", Trade.class,
 *         Ticks.between(from, to, TickType.TRADE).exchangeCodes(true))) {
 *     trades.forEach(System.out::println);
 * }
 * }</pre>
 *
 * <h2>7. Real-time subscriptions ({@code session.subscribe})</h2>
 * {@link com.assylias.jbloomberg.api.BloombergSession#subscribe} delivers the live updates of securities to a consumer.
 * Each update carries a snapshot: every field received so far for the security. Each subscription delivers its events
 * in order, on a virtual thread of its own. {@link com.assylias.jbloomberg.api.Subscription#latest(String)} returns the
 * current snapshot at any time; to poll only, pass a consumer that does nothing ({@code e -> {}}).
 * <p>
 * Every component of a subscription record must be boxed or {@code @Nullable}; a primitive one is refused. The
 * security's first message gives its first snapshot, and a field that message lacks reads null until Bloomberg sends
 * it. Before the market opens, for example, an equity's initial summary (the first message, with the current value of
 * each field) may carry no bid or ask. Until that first message, {@code latest} is null and the status is
 * {@link com.assylias.jbloomberg.api.Status.Pending}:
 * <pre>{@code
 * record LiveQuote(@Nullable Double lastPrice, @Nullable Double bid, @Nullable Double ask) {}
 *
 * SubscriptionOptions options = SubscriptionOptions.defaults().conflation(Conflation.LATEST);
 * Subscription<LiveQuote> sub = session.subscribe(List.of("ESA Index"), LiveQuote.class, options, event -> {
 *     if (event instanceof SubscriptionEvent.Update<LiveQuote> update) {
 *         System.out.println(update.security() + " @ " + update.received()
 *                 + ": " + update.snapshot() + " (changed: " + update.changed() + ")");
 *     } else if (event instanceof SubscriptionEvent.Failed<LiveQuote> failed) {
 *         System.out.println(failed.security() + " failed: " + failed.error().message());
 *     }
 * });
 *
 * // later, from any thread: null until the security's first message has arrived
 * LiveQuote latest = sub.latest("ESA Index");
 * sub.close();
 * }</pre>
 * A subscription asks Bloomberg for the fields of its record and for no other. Bloomberg's time of an event is a field
 * to declare like any other, such as {@code TRADE_UPDATE_STAMP_RT}; each field asked for draws the messages of the
 * events that change it, and on one session every subscription of a security receives the messages any of them asks
 * for (see {@link com.assylias.jbloomberg.api.SubscriptionEvent.Update}).
 *
 * <h2>8. Policies, overrides, threading, and terminal-free testing</h2>
 * <ul>
 *   <li><b>Primitive and reference components ({@link com.assylias.jbloomberg.api.Missing}):</b> A record component
 *       of a reference type ({@code Double}, {@code String}, {@code LocalDate}, an enum), annotated {@code @Nullable}
 *       or not, receives {@code null} when Bloomberg returns no value. A constructor that rejects {@code null}
 *       therefore rejects that security, which a call for several securities reports and leaves out. A primitive
 *       component requires a value, and a subscription refuses it. Under
 *       {@link com.assylias.jbloomberg.api.Missing#FAIL}, the default, a missing primitive value fails that security,
 *       or those dates of a historical series, which the error lists.
 *       {@link com.assylias.jbloomberg.api.Missing#NAN} puts {@code NaN} in a floating-point primitive instead. The
 *       policy covers a value Bloomberg did not send, and a field it says does not apply to the security. A field
 *       Bloomberg does not know, and a value the library cannot read, are always reported as such.</li>
 *   <li><b>Overrides:</b> Bloomberg applies overrides to a whole request, not to one field. So the session groups the
 *       fields by their overrides, sends one request per group, and merges the answers.
 *       {@link com.assylias.jbloomberg.api.BloombergSession#historyStream} sends one request, and refuses a record that
 *       would need several.</li>
 *   <li><b>Threading:</b> Every session method blocks the calling thread until Bloomberg has answered, except those
 *       that return a {@link com.assylias.jbloomberg.api.ResponseStream}. A blocking method throws a
 *       {@link com.assylias.jbloomberg.api.RequestTimeoutException} when Bloomberg has been silent for
 *       {@link com.assylias.jbloomberg.api.Connection#requestTimeout()}. It can be interrupted, and is safe to call
 *       from several threads at once, virtual threads included. The timeout bounds each wait for Bloomberg's next
 *       event, not the call: a call with several groups of overrides sends one request after another, each with its
 *       own wait. A {@code ResponseStream} returns once its request is sent. It is read on one thread, which is the
 *       thread an interrupt must reach, and can be closed from any thread.</li>
 *   <li><b>Testing without a terminal:</b> This package exposes no type of Bloomberg's own API
 *       ({@code com.bloomberglp.blpapi}). Unit tests of code that uses it can run against
 *       {@code com.assylias.jbloomberg.api.testing.FakeBloombergSession}, published in the library's
 *       {@code test-fixtures} artifact.</li>
 * </ul>
 *
 * <h2>9. Java types of fields and record components</h2>
 * A record component, or a {@link com.assylias.jbloomberg.api.Field}, declares the Java type its value is read as. A
 * value the type cannot hold exactly is never turned into another value. Instead, the field fails with a
 * {@code BAD_RESPONSE} {@link com.assylias.jbloomberg.api.FieldError} saying why. A boxed or {@code @Nullable}
 * component then has no value. A primitive component, which only a request accepts, costs the whole record. A
 * {@link com.assylias.jbloomberg.api.Field.Scale} or
 * {@link com.assylias.jbloomberg.api.Field#scaled(double)} factor is applied first, so the checks below concern the
 * scaled value.
 * <table class="striped">
 *   <caption>What each declared type reads</caption>
 *   <thead>
 *     <tr><th scope="col">Declared type</th><th scope="col">Reads</th></tr>
 *   </thead>
 *   <tbody>
 *     <tr><td>{@code double}, {@code Double}</td><td>any number; a 32-bit float through the decimal it prints as
 *         ({@code 1.23f} reads {@code 1.23})</td></tr>
 *     <tr><td>{@code float}, {@code Float}</td><td>any number that fits in a float</td></tr>
 *     <tr><td>{@code long}, {@code int}, {@code short}, {@code byte} and their boxed types</td><td>a whole number
 *         within the type's range; a fraction or {@code NaN} fails, the message suggesting {@code double}</td></tr>
 *     <tr><td>{@code BigDecimal}</td><td>any number. An integer is exact. Bloomberg sends other numbers as binary
 *         doubles, so the value is the shortest decimal that reads back as that double: {@code 0.52}, not
 *         {@code 0.520000000000000017763568394002504646778106689453125}. That gives a price exactly, but adds no
 *         precision to a computed value. There is no zero after the point ({@code 100}, not {@code 100.0}).
 *         {@code NaN} and text fail. A missing value is {@code null} under either
 *         {@link com.assylias.jbloomberg.api.Missing} policy</td></tr>
 *     <tr><td>{@code Number} ({@link com.assylias.jbloomberg.api.Field#of(String, Class)} only)</td><td>the number as
 *         Bloomberg sent it</td></tr>
 *     <tr><td>{@code boolean}, {@code Boolean}</td><td>a boolean, or Bloomberg's spellings of yes and no:
 *         {@code Y}, {@code N}, {@code YES}, {@code NO}, {@code T}, {@code F}, {@code TRUE}, {@code FALSE}, in any
 *         case</td></tr>
 *     <tr><td>{@code char}, {@code Character}</td><td>a character, or a string of one</td></tr>
 *     <tr><td>{@code String}</td><td>any single value, as text; not a list or a bulk row</td></tr>
 *     <tr><td>{@link com.assylias.jbloomberg.api.Ccy}</td><td>a currency code as Bloomberg writes it, minor units
 *         ({@code GBp}) and codes outside ISO 4217 ({@code CNH}) kept; {@link java.util.Currency} is refused, since it
 *         would read pence as pounds</td></tr>
 *     <tr><td>an enum</td><td>a string naming one of its constants, in any case; a value with a space
 *         ({@code "Common Stock"}) names none: read it as a {@code String}</td></tr>
 *     <tr><td>{@code LocalDate}</td><td>a date, the date of a date and time, or a string {@code yyyy-mm-dd}; a time of
 *         day is no value (see {@link com.assylias.jbloomberg.api.Field})</td></tr>
 *     <tr><td>{@code LocalTime}</td><td>a time of day, or the time of a date and time, any offset dropped; a date is
 *         no value</td></tr>
 *     <tr><td>{@code LocalDateTime}</td><td>a date and time; a date alone fails</td></tr>
 *     <tr><td>{@code Instant}, {@code OffsetDateTime}, {@code OffsetTime}</td><td>a time with an offset, as a
 *         subscription, a tick or a bar has (UTC), where a date alone, or a string {@code yyyy-mm-dd}, is midnight UTC
 *         for {@code Instant} and {@code OffsetDateTime}, and no value for {@code OffsetTime}. Refused for a date or a
 *         time Bloomberg sends without an offset, as it sends reference and historical ones, which are the
 *         terminal's</td></tr>
 *     <tr><td>{@code Temporal}</td><td>any date or time, of the shape Bloomberg sent</td></tr>
 *     <tr><td>{@code Object}</td><td>the value as Bloomberg sent it: a number, a string, a date or time, a list, or a
 *         map for a bulk row</td></tr>
 *     <tr><td>{@code List<SomeRecord>}, {@link com.assylias.jbloomberg.api.Field#bulk(String, Class)}</td><td>the
 *         rows of a bulk field, one record per row (section 3)</td></tr>
 *     <tr><td>{@code List<Map<String, Object>>},
 *         {@link com.assylias.jbloomberg.api.Field#bulkRows(String)}</td><td>the rows of a bulk field, one map per
 *         row, holding each value as Bloomberg sent it; a map of another value type is refused</td></tr>
 *   </tbody>
 * </table>
 * Times: a reference or historical time is in the terminal's time zone (its {@code TZDF} setting) and comes without an
 * offset, so it reads as a {@code LocalTime} or {@code LocalDateTime}; the times of subscriptions, ticks and bars are
 * UTC. No type reads a {@code ZonedDateTime}.
 */
@NullMarked
package com.assylias.jbloomberg.api;

import org.jspecify.annotations.NullMarked;
