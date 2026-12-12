package com.assylias.jbloomberg.api;

import org.jspecify.annotations.Nullable;

import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * A started session with Bloomberg, through which requests are sent and subscriptions opened.
 * {@link Bloomberg#connect()} returns one.
 *
 * <h2>Threads and timeouts</h2>
 * A session is thread-safe and can be shared across threads. A request method blocks the calling thread until
 * Bloomberg has answered, except the methods that return a {@link ResponseStream}: those return once the request is
 * sent. To run several requests at once, call from several threads; virtual threads suit this.
 * <p>
 * A blocking call throws {@link RequestTimeoutException} when Bloomberg has been silent for
 * {@link Connection#requestTimeout()}. The timeout bounds each wait for Bloomberg's next event, not the whole call. A
 * call whose fields carry several sets of overrides sends one request after another, each with its own wait.
 * <p>
 * Blocking calls can be interrupted. Interrupting the calling thread cancels the request in flight, sets the thread's
 * interrupt flag again and throws a {@link BloombergException} caused by {@link InterruptedException}. A call made on
 * a thread already interrupted sends nothing and throws the same way. A {@link ResponseStream} is interrupted through
 * the thread that reads it (see {@link ResponseStream}).
 *
 * <h2>Two forms of each request</h2>
 * Every request comes in two forms, and the form decides how errors reach the caller:
 * <ul>
 *   <li>One security ({@code get("IBM US Equity", Quote.class)}) returns the value or throws. It throws a
 *       {@link BloombergDataException} when Bloomberg rejects the security, or the field of a primitive component or
 *       the one {@link Field} asked for. It throws the subclass {@link MissingValueException} when a primitive
 *       component, or the one {@link Field} asked for, has no value or a field Bloomberg says does not apply.</li>
 *   <li>A collection of securities ({@code get(List.of("IBM US Equity"), Quote.class)}) returns a {@link Result}. The
 *       result holds the data of every security that succeeded and the errors of the others. This form never throws
 *       for a security or field error.</li>
 * </ul>
 * To query one security without exceptions, use the collection form with a one-element list.
 * <p>
 * In either form, a field Bloomberg cannot deliver reads {@code null} in a boxed or {@code @Nullable} component, with
 * no exception. The collection form lists the field's error in {@link Result#errors()}; the single form drops it. To
 * see the error of one security, use {@link FieldData} and {@link FieldData#require(Field)}. With {@link Missing#NAN},
 * a {@code double} component reads {@code NaN} instead.
 * <p>
 * Every request method throws {@link RequestException} when the request fails as a whole: Bloomberg refused it (an
 * override field it does not know, for example), Bloomberg failed it (the connection was lost while it ran), or the
 * library could not read the answer. A {@link ResponseStream} throws it while it is read.
 * <p>
 * The fields of a query are given either as a record class whose components name the fields (see the package
 * documentation), or as a collection of {@link Field} handles, which returns an untyped {@link FieldData}.
 *
 * <h2>End of a session</h2>
 * A session ends when it is closed or when Bloomberg ends it. With {@link Connection#autoRestart()} off, a lost
 * connection ends it. Either way, its subscriptions and those of its views receive a
 * {@link SubscriptionEvent.Terminated} with {@code bySession} set, and its listener is told
 * {@link SessionState#TERMINATED}. Closing the session cancels all its requests, streams and subscriptions.
 * <p>
 * Once the session has ended, every method but {@link #state()} and {@link #close()} throws. It throws a
 * {@link ConnectionException} giving Bloomberg's reason when Bloomberg ended the session. It throws an
 * {@link IllegalStateException} when the session, or the session it is a view of, was closed.
 * <p>
 * Methods may be added to this interface in any 4.x release.
 */
public interface BloombergSession extends AutoCloseable {

    // ---- reference data ------------------------------------------------------------------------------------------

    /**
     * Fetches the current values of a record's fields for one security, with the default options
     * ({@link Ref#defaults()}). A component may be a scalar or a bulk field, a table read as a
     * {@code List<SomeRecord>}.
     * <pre>{@code
     * record Quote(double pxLast, @Nullable String name, @Field.Scale(1e6) @Nullable Double eqyShOut) {}
     * Quote ibm = session.get("IBM US Equity", Quote.class);
     * }</pre>
     *
     * @param <T>      the record type
     * @param security the security, as Bloomberg names it, e.g. {@code "IBM US Equity"}
     * @param type     the record class, whose components name the fields (see the package documentation)
     * @return the record built from Bloomberg's values
     * @throws BloombergDataException if Bloomberg rejects the security
     * @throws MissingValueException  if a primitive component has no value under {@link Missing#FAIL}; a boxed or
     *                                {@code @Nullable} component whose field failed is set to {@code null}
     */
    <T extends Record> T get(String security, Class<T> type);

    /**
     * Fetches the current values of a record's fields for one security, with the given options. Use it instead of
     * {@link #get(String, Class)} to set overrides, the {@link Missing} policy or other request elements.
     *
     * @param <T>      the record type
     * @param security the security, as Bloomberg names it, e.g. {@code "IBM US Equity"}
     * @param type     the record class, whose components name the fields (see the package documentation)
     * @param options  the request options
     * @return the record built from Bloomberg's values
     * @throws BloombergDataException if Bloomberg rejects the security
     * @throws MissingValueException  if a primitive component has no value under {@link Missing#FAIL}; a boxed or
     *                                {@code @Nullable} component whose field failed is set to {@code null}
     */
    <T extends Record> T get(String security, Class<T> type, Ref options);

    /**
     * Fetches the current value of one field, scalar or bulk, for one security.
     * <pre>{@code
     * Field<Double> priceInYen = Field.of("CRNCY_ADJ_PX_LAST", Double.class).override("EQY_FUND_CRNCY", "JPY");
     * double spxInYen = session.get("SPX Index", priceInYen);
     *
     * record Dividend(LocalDate declaredDate, LocalDate exDate, double dividendAmount, String dividendType) {}
     * Field<List<Dividend>> dvdHist = Field.bulk("DVD_HIST", Dividend.class);
     * List<Dividend> dividends = session.get("IBM US Equity", dvdHist);
     * }</pre>
     *
     * @param <T>      the Java type of the field's value
     * @param security the security, as Bloomberg names it, e.g. {@code "IBM US Equity"}
     * @param field    the field, as a handle that carries the Java type of its value
     * @return the field's value, never {@code null}
     * @throws MissingValueException  if Bloomberg returns no value for the field, or says that it does not apply to
     *                                the security; Bloomberg's error, if any, is attached as the reason
     * @throws BloombergDataException if Bloomberg rejects the security or the field, answers nothing for the security,
     *                                or sends a value the field's type cannot hold; it carries the error
     */
    <T> T get(String security, Field<T> field);

    /**
     * Fetches the current values of a set of fields for one security, with the default options
     * ({@link Ref#defaults()}). Use it instead of a record when the fields are known only at run time.
     *
     * @param security the security, as Bloomberg names it, e.g. {@code "IBM US Equity"}
     * @param fields   the fields, as handles that carry the Java type of each value
     * @return the values, a field Bloomberg cannot deliver reading {@code null}
     * @throws BloombergDataException if Bloomberg rejects the security. A field Bloomberg cannot deliver does not
     *                                throw: it is {@code null} in the returned {@link FieldData}, and
     *                                {@link FieldData#require(Field)} says why
     */
    FieldData get(String security, Collection<? extends Field<?>> fields);

    /**
     * Fetches the current values of a set of fields for one security, with the given options. Use it instead of
     * {@link #get(String, Collection)} to set overrides for every field or other request elements.
     *
     * @param security the security, as Bloomberg names it, e.g. {@code "IBM US Equity"}
     * @param fields   the fields, as handles that carry the Java type of each value
     * @param options  the request options
     * @return the values, a field Bloomberg cannot deliver reading {@code null}
     * @throws BloombergDataException if Bloomberg rejects the security. A field Bloomberg cannot deliver does not
     *                                throw: it is {@code null} in the returned {@link FieldData}, and
     *                                {@link FieldData#require(Field)} says why
     */
    FieldData get(String security, Collection<? extends Field<?>> fields, Ref options);

    /**
     * Fetches the current values of a record's fields for several securities, with the default options
     * ({@link Ref#defaults()}).
     * <p>
     * Under {@link Missing#FAIL}, a security for which a primitive component has no value is left out of the map. It is
     * reported as a {@code MISSING_VALUE} {@link FieldError} in {@link Result#errors()}. The other securities are not
     * affected.
     *
     * @param <T>        the record type
     * @param securities the securities, as Bloomberg names them
     * @param type       the record class, whose components name the fields (see the package documentation)
     * @return a record per security that succeeded, in the order requested, and the errors of the others
     */
    <T extends Record> Result<Map<String, T>> get(Collection<String> securities, Class<T> type);

    /**
     * Fetches the current values of a record's fields for several securities, with the given options. It reports
     * errors as {@link #get(Collection, Class)} does.
     *
     * @param <T>        the record type
     * @param securities the securities, as Bloomberg names them
     * @param type       the record class, whose components name the fields (see the package documentation)
     * @param options    the request options
     * @return a record per security that succeeded, in the order requested, and the errors of the others
     */
    <T extends Record> Result<Map<String, T>> get(Collection<String> securities, Class<T> type, Ref options);

    /**
     * Fetches the current values of a set of fields for several securities, with the default options
     * ({@link Ref#defaults()}).
     *
     * @param securities the securities, as Bloomberg names them
     * @param fields     the fields, as handles that carry the Java type of each value
     * @return the values of each security that succeeded, in the order requested, and the errors of the others
     */
    Result<Map<String, FieldData>> get(Collection<String> securities, Collection<? extends Field<?>> fields);

    /**
     * Fetches the current values of a set of fields for several securities, with the given options.
     *
     * @param securities the securities, as Bloomberg names them
     * @param fields     the fields, as handles that carry the Java type of each value
     * @param options    the request options
     * @return the values of each security that succeeded, in the order requested, and the errors of the others
     */
    Result<Map<String, FieldData>> get(Collection<String> securities, Collection<? extends Field<?>> fields, Ref options);

    // ---- history -------------------------------------------------------------------------------------------------

    /**
     * Fetches the history of a record's fields for one security: one record per date.
     * <pre>{@code
     * record DailyBar(double pxOpen, double pxHigh, double pxLow, double pxLast, long pxVolume) {}
     * NavigableMap<LocalDate, DailyBar> series = session.history("IBM US Equity", DailyBar.class,
     *         History.between(from, to).adjusted());
     * }</pre>
     * A date on which Bloomberg sends no value for any field of the record, a weekend or a holiday, is not in the
     * series. The policy set with {@link History#missing(Missing)} concerns a date on which other fields have a value.
     * <p>
     * In a history, Bloomberg refuses a field it does not know, such as a misspelt name, as it refuses a field that has
     * no history: both get the subcategory {@code NOT_APPLICABLE_TO_HIST_DATA}, and only the message differs,
     * "Invalid field" for the first and "Not valid historical field" for the second. So the library reads a misspelt
     * field as missing, and the error it reports carries Bloomberg's message. A reference request tells the two
     * apart: there, a field Bloomberg does not know gets the subcategory {@code INVALID_FIELD}.
     *
     * @param <T>      the record type
     * @param security the security, as Bloomberg names it, e.g. {@code "IBM US Equity"}
     * @param type     the record class, whose components name the fields (see the package documentation)
     * @param options  the dates and other request options
     * @return the records by date, in chronological order
     * @throws BloombergDataException if Bloomberg rejects the security, a value cannot be read, or a field error leaves
     *                                the series empty
     * @throws MissingValueException  if, under {@link Missing#FAIL}, a primitive component has no value on a date on
     *                                which other fields have one; the exception names the earliest such date
     */
    <T extends Record> NavigableMap<LocalDate, T> history(String security, Class<T> type, History options);

    /**
     * Fetches the history of one field for one security.
     * <pre>{@code
     * Field<Double> pxLast = Field.of("PX_LAST", Double.class);
     * NavigableMap<LocalDate, Double> closes = session.history("IBM US Equity", pxLast,
     *         History.between(from, to).monthly().adjusted());
     * }</pre>
     * A misspelt field is refused as a field with no history is, with the message "Invalid field" (see
     * {@link #history(String, Class, History)}).
     *
     * @param <T>      the Java type of the field's values
     * @param security the security, as Bloomberg names it, e.g. {@code "IBM US Equity"}
     * @param field    the field, as a handle that carries the Java type of its value
     * @param options  the dates and other request options
     * @return the values by date, in chronological order
     * @throws BloombergDataException if Bloomberg rejects the security or the field
     */
    <T> NavigableMap<LocalDate, T> history(String security, Field<T> field, History options);

    /**
     * Fetches the history of a record's fields for several securities: one record per date for each security.
     * <p>
     * Under {@link Missing#FAIL}, a date on which a primitive component has no value is left out of that security's
     * series. It is reported as a {@code MISSING_VALUE} {@link FieldError} in {@link Result#errors()}. The other dates
     * and securities are kept.
     * <p>
     * A misspelt field reads as missing, as a field with no history does, and is listed in {@link Result#errors()}
     * with Bloomberg's message "Invalid field" (see {@link #history(String, Class, History)}).
     *
     * @param <T>        the record type
     * @param securities the securities, as Bloomberg names them
     * @param type       the record class, whose components name the fields (see the package documentation)
     * @param options    the dates and other request options
     * @return the records by date of each security that succeeded, and the errors
     */
    <T extends Record> Result<Map<String, NavigableMap<LocalDate, T>>> history(Collection<String> securities, Class<T> type, History options);

    /**
     * Fetches the history of one field for several securities.
     * <p>
     * A misspelt field is listed in {@link Result#errors()} as a field with no history is, with Bloomberg's message
     * "Invalid field" (see {@link #history(String, Class, History)}).
     *
     * @param <T>        the Java type of the field's values
     * @param securities the securities, as Bloomberg names them
     * @param field      the field, as a handle that carries the Java type of its value
     * @param options    the dates and other request options
     * @return the values by date of each security that succeeded, and the errors
     */
    <T> Result<Map<String, NavigableMap<LocalDate, T>>> history(Collection<String> securities, Field<T> field, History options);

    /**
     * Streams the history of a record's fields for several securities: one {@link Dated} record per security and date,
     * as Bloomberg sends them. Use it instead of {@link #history(Collection, Class, History)} for a large history that
     * should not be held in memory at once.
     * <p>
     * The one request is sent before this method returns. Memory stays small for a reader that keeps up. What a slower
     * reader has not reached yet is held, up to {@link Connection#backlogLimit()}.
     * <pre>{@code
     * try (ResponseStream<Dated<DailyBar>> stream = session.historyStream(tickers, DailyBar.class, History.between(from, to))) {
     *     for (Dated<DailyBar> point : stream) {
     *         System.out.println(point.security() + " " + point.date() + ": " + point.value());
     *     }
     * }
     * }</pre>
     * Records are delivered as messages arrive, so a security for which Bloomberg returns neither data nor an error
     * cannot be detected, and is not reported in {@link ResponseStream#errors()}. Use
     * {@link #history(Collection, Class, History)} when such a security must be reported as a {@code NO_DATA} error.
     * A misspelt field reads as missing, as a field with no history does, and is listed in
     * {@link ResponseStream#errors()} with Bloomberg's message "Invalid field".
     *
     * @param <T>        the record type
     * @param securities the securities, as Bloomberg names them
     * @param type       the record class, whose components name the fields (see the package documentation)
     * @param options    the dates and other request options
     * @return the stream of records, to read to its end or close
     * @throws IllegalArgumentException if the record has no component, or if its fields need several requests, one per
     *                                  set of overrides: their answers could only be joined once all had arrived, which
     *                                  {@link #history(Collection, Class, History)} does
     */
    <T extends Record> ResponseStream<Dated<T>> historyStream(Collection<String> securities, Class<T> type, History options);

    // ---- intraday ------------------------------------------------------------------------------------------------

    /**
     * Fetches the intraday bars of one security: the open, high, low, close and volume of each interval.
     * <pre>{@code
     * List<Bar> bars = session.bars("SPX Index",
     *         Bars.between(from, to, Duration.ofMinutes(5)).adjusted().fillInitialBar(true));
     * }</pre>
     *
     * @param security the security, as Bloomberg names it, e.g. {@code "IBM US Equity"}
     * @param options  the time range, the interval and other request options
     * @return the bars, in chronological order
     * @throws BloombergDataException if Bloomberg rejects the security
     */
    List<Bar> bars(String security, Bars options);

    /**
     * Streams the intraday bars of one security as records of the given type. Use it instead of
     * {@link #bars(String, Bars)} when you need elements that {@link Bar} has no field for, which some request options
     * add.
     * <p>
     * Each component reads the element of the bar that has its name ({@code time}, {@code open}, {@code high},
     * {@code low}, {@code close}, {@code volume}, {@code numEvents}, {@code value}...), or the element that
     * {@link Element} names. Values are converted as {@link #ticks(String, Class, Ticks)} converts them. A primitive
     * component whose element a bar lacks fails as {@link Bars#missing(Missing)} says.
     * <p>
     * The request is sent before this method returns. The stream decodes one message at a time, on the thread that
     * reads it, and builds one record at a time.
     *
     * @param <T>      the record type
     * @param security the security, as Bloomberg names it, e.g. {@code "IBM US Equity"}
     * @param type     the record class, whose components name the elements of a bar
     * @param options  the time range, the interval and other request options
     * @return the stream of records, to read to its end or close
     * @throws IllegalArgumentException if the type is not a record, has no component, or has a component no element of
     *                                  a bar converts to: a {@code List}, or one annotated with {@link Field.Name},
     *                                  {@link Field.Scale} or {@link Overriding}
     * @throws BloombergDataException   while the stream is read, if Bloomberg rejects the security
     * @throws MissingValueException    while the stream is read, under {@link Missing#FAIL}, at the first bar lacking
     *                                  the element of a primitive component, which ends the stream
     */
    <T extends Record> ResponseStream<T> bars(String security, Class<T> type, Bars options);

    /**
     * Streams the intraday ticks of one security: each trade, bid or ask event in the time range.
     * <p>
     * The request is sent before this method returns. The stream decodes one message at a time, on the thread that
     * reads it, and never builds a list of all the ticks. Bloomberg splits a large answer into partial responses of at
     * most 5,000 ticks each, so a window of several days needs no splitting by the caller. Memory stays small for a
     * reader that keeps up. What a slower reader has not reached yet is held, up to {@link Connection#backlogLimit()}.
     * <pre>{@code
     * Ticks options = Ticks.between(from, to, TickType.TRADE).conditionCodes(true).exchangeCodes(true);
     * try (ResponseStream<Tick> ticks = session.ticks("IBM US Equity", options)) {
     *     for (Tick tick : ticks) {
     *         System.out.println(tick.time() + " " + tick.value() + " x " + tick.size());
     *     }
     * }
     * }</pre>
     *
     * @param security the security, as Bloomberg names it, e.g. {@code "IBM US Equity"}
     * @param options  the time range, the event types and other request options
     * @return the stream of ticks, to read to its end or close
     * @throws BloombergDataException while the stream is read, if Bloomberg rejects the security
     */
    ResponseStream<Tick> ticks(String security, Ticks options);

    /**
     * Streams the intraday ticks of one security as records of the given type. Use it instead of
     * {@link #ticks(String, Ticks)} when you need elements that {@link Tick} has no field for, which some request
     * options add. It streams as {@link #ticks(String, Ticks)} does.
     * <p>
     * Each component reads the element of the tick that has its name ({@code time}, {@code type}, {@code value},
     * {@code size}, {@code conditionCodes}...), or the element that {@link Element} names. The value is converted as a
     * reference data value is; a time without an offset is UTC. A {@link TickType} component reads an event type the
     * enum does not name as {@link TickType#OTHER}. A {@code String} component reading {@code type} gets Bloomberg's
     * name for it.
     * <p>
     * The library sets no request option for a component: ask for the elements with {@link Ticks#with(String, Object)}
     * or the other methods of {@link Ticks}. Bloomberg sends an element only when the request sets the option that adds
     * it, and some elements only for some event types. A component that not every tick carries must therefore have a
     * reference type; it is null where the element is absent. A primitive component whose element a tick lacks fails
     * as {@link Ticks#missing(Missing)} says.
     * <pre>{@code
     * record Trade(Instant time, double value, long size, @Nullable String exchangeCode) {}
     *
     * Ticks options = Ticks.between(from, to, TickType.TRADE).exchangeCodes(true);
     * try (ResponseStream<Trade> trades = session.ticks("IBM US Equity", Trade.class, options)) {
     *     trades.forEach(System.out::println);
     * }
     * }</pre>
     *
     * @param <T>      the record type
     * @param security the security, as Bloomberg names it, e.g. {@code "IBM US Equity"}
     * @param type     the record class, whose components name the elements of a tick
     * @param options  the time range, the event types and other request options
     * @return the stream of records, to read to its end or close
     * @throws IllegalArgumentException if the type is not a record, has no component, or has a component no element of
     *                                  a tick converts to: a {@code List}, or one annotated with {@link Field.Name},
     *                                  {@link Field.Scale} or {@link Overriding}
     * @throws BloombergDataException   while the stream is read, if Bloomberg rejects the security
     * @throws MissingValueException    while the stream is read, under {@link Missing#FAIL}, at the first tick lacking
     *                                  the element of a primitive component, which ends the stream
     */
    <T extends Record> ResponseStream<T> ticks(String security, Class<T> type, Ticks options);

    // ---- real time -----------------------------------------------------------------------------------------------

    /**
     * Subscribes to live market data for several securities, read into records of the given type. Events reach the
     * consumer in order, on a virtual thread that belongs to this subscription.
     * <pre>{@code
     * record LiveQuote(@Nullable Double lastPrice, @Nullable Double bid, @Nullable Double ask) {}
     * Subscription<LiveQuote> sub = session.subscribe(List.of("ESA Index"), LiveQuote.class,
     *         SubscriptionOptions.defaults().conflation(Conflation.LATEST), event -> {
     *             if (event instanceof SubscriptionEvent.Update<LiveQuote> update) {
     *                 System.out.println(update.received() + " " + update.snapshot());
     *             }
     *         });
     * // later, from any thread: null until the security's first message has arrived
     * LiveQuote latest = sub.latest("ESA Index");
     * }</pre>
     * Every component of the record must accept null: boxed or {@code @Nullable}. The first message of a security gives
     * its first snapshot, and a field that message lacks reads null until Bloomberg sends it. Before the market opens,
     * for example, an equity's initial summary may carry no bid or ask. (The initial summary is the message in which
     * Bloomberg sends the current value of the fields of a new subscription.) A field that Bloomberg refuses, or sends
     * a value for that the component cannot hold, reads null too; {@link Subscription#rejectedFields()} lists it.
     * <p>
     * Two kinds of options apply. {@link SubscriptionOptions#throttle()}, sent as the {@code interval} subscription
     * option, and the options set with {@link SubscriptionOptions#with(String, Object)} are sent to Bloomberg.
     * {@link SubscriptionOptions#conflation()} and {@link SubscriptionOptions#bufferSize()} control the delivery to the
     * consumer. Bloomberg's market data service ignores field overrides on subscriptions without saying so, so the
     * library supports overrides on requests only ({@link #get} and {@link #history}).
     * <p>
     * Subscriptions of a session to the same security with the same options share one Bloomberg subscription, which
     * asks for the fields of all of them. A subscription that joins one already open starts from the last value held
     * for each field, as it would from an initial summary. A subscription that needs a field not asked for yet makes
     * Bloomberg send the initial summary again, to every subscription sharing it. When a subscription that needed a
     * field closes, the field is still asked for: Bloomberg keeps sending it while the security is subscribed, and the
     * subscriptions that do not declare it ignore it.
     * <p>
     * On a Server API host that serves users only, subscribe through the user's identity view. Observed on such a host
     * (blpapi 3.26.10.1, November 2026), a subscription as the session itself received no data and no error: nothing
     * in {@code rejectedFields()}, and the securities stayed pending. A request as the session is refused there with
     * NO_AUTH, "Server mode not allowed".
     *
     * @param <T>        the record type
     * @param securities the securities, as Bloomberg names them
     * @param type       the record class, whose components name the fields (see the package documentation)
     * @param options    the subscription options
     * @param consumer   receives the events of every security, one at a time
     * @return the subscription, to close when done
     * @throws IllegalArgumentException if a component of the record is primitive or carries an override
     */
    <T extends Record> Subscription<T> subscribe(Collection<String> securities, Class<T> type, SubscriptionOptions options, Consumer<SubscriptionEvent<T>> consumer);

    /**
     * Subscribes to live market data for several securities, read into an untyped {@link FieldData}. It works as
     * {@link #subscribe(Collection, Class, SubscriptionOptions, Consumer)} does, with the fields given as handles.
     *
     * @param securities the securities, as Bloomberg names them
     * @param fields     the fields, as handles that carry the Java type of each value
     * @param options    the subscription options
     * @param consumer   receives the events of every security, one at a time
     * @return the subscription, to close when done
     * @throws IllegalArgumentException if a field carries an override
     */
    Subscription<FieldData> subscribe(Collection<String> securities, Collection<? extends Field<?>> fields, SubscriptionOptions options, Consumer<SubscriptionEvent<FieldData>> consumer);

    // ---- field catalogue -----------------------------------------------------------------------------------------

    /**
     * Looks up the description of a field in Bloomberg's field service ({@code //blp/apiflds}): its name, mnemonic,
     * type and the overrides it accepts.
     * <p>
     * The answer is fetched on first use and kept for the lifetime of the session. A name Bloomberg does not know
     * returns an empty value. It is asked for again on the next call, since Bloomberg may add the field.
     *
     * @param nameOrMnemonic the field's id or mnemonic, e.g. {@code "PX_LAST"}
     * @return the field's description, or empty if Bloomberg does not know the field
     * @throws IllegalArgumentException if the name has no letter or digit
     * @throws RequestException         if the field service answers with an error other than an unknown field
     */
    Optional<Field.Info> fieldInfo(String nameOrMnemonic);

    /**
     * Searches Bloomberg's field catalogue for a text, in field ids, mnemonics and descriptions. It is the search that
     * the terminal's {@code FLDS} function runs.
     *
     * @param text the text to search for
     * @return the fields found
     */
    List<Field.Info> fieldSearch(String text);

    // ---- any request ---------------------------------------------------------------------------------------------

    /**
     * Sends any request to any Bloomberg service and streams the response messages as maps. Use it for operations
     * that the typed methods do not cover, such as screening, security lookup or BQL (Bloomberg Query Language).
     * <p>
     * The {@code body} map gives the elements of the request: scalars, nested maps and lists. Each response message is
     * returned as a map of converted values. Field names are not checked against the field catalogue.
     * <p>
     * A time that Bloomberg sends without an offset is a {@link java.time.LocalTime} or
     * {@link java.time.LocalDateTime}: the library adds no offset. Its time zone depends on the service and the
     * request. Reference data is in the terminal's time zone (its {@code TZDF} setting); intraday ticks and bars are
     * in GMT.
     * <p>
     * The errors Bloomberg puts in an answer stay in its messages. {@link ResponseStream#errors()} also reports some
     * of them: the security and field errors of an answer made of {@code securityData} blocks (a reference or
     * historical answer), each field named as Bloomberg names it, and the unknown security of a request for one
     * security (an intraday request). Any other response error fails the request with a {@link RequestException}.
     *
     * @param service   the service URI, e.g. {@code "//blp/instruments"}
     * @param operation the request operation name, e.g. {@code "instrumentListRequest"}
     * @param body      the elements of the request, by name
     * @return the stream of response messages, to read to its end or close
     * @throws IllegalArgumentException if the service has no such operation; naming the element, if a value is null or
     *                                  of a kind no element is written from (a scalar is a boolean, a character, an
     *                                  integral or floating-point number, a string, an enum constant, a
     *                                  {@link java.time.LocalDate}, an {@link java.time.Instant} or an
     *                                  {@link java.time.OffsetDateTime}), or if Bloomberg's definition of the
     *                                  operation refuses the element or its value
     */
    ResponseStream<Map<String, @Nullable Object>> request(String service, String operation, Map<String, ?> body);

    // ---- identity and lifecycle ----------------------------------------------------------------------------------

    /**
     * Authorises a user or an application on a Server API or B-PIPE connection, and returns its identity. Pass the
     * identity to {@link #as(Identity)} to send requests on its behalf.
     * <p>
     * Server API is Bloomberg's service for applications on a server; B-PIPE is its market data feed for
     * enterprises. A terminal's Desktop API needs no authorisation. The identity belongs to the session this view is
     * of, and lives as long as that session (see {@link Identity}).
     *
     * @param authorisation the user or application to authorise
     * @return the authorised identity
     * @throws AuthorisationException  if Bloomberg refuses the identity, or revokes it before it is returned
     * @throws RequestTimeoutException if Bloomberg does not answer within the request timeout; the authorisation is
     *                                 then cancelled
     * @throws IllegalStateException   if the session is closed meanwhile
     */
    Identity authorise(Authorisation authorisation);

    /**
     * Returns a view of this session that sends requests and opens subscriptions under the given identity.
     * <p>
     * Closing the view closes the requests, streams and subscriptions opened through it, but not the session. A view
     * needs no closing once what it opened is closed: a view used for one call and dropped costs the session nothing.
     *
     * @param identity an identity authorised by this session
     * @return the view; closing it closes what was opened through it
     * @throws IllegalArgumentException if the identity was not returned by {@link #authorise(Authorisation)} on this
     *                                  session or a view of it
     */
    BloombergSession as(Identity identity);

    /**
     * Returns the session's current state.
     *
     * @return the state; {@link SessionState#TERMINATED} from the moment the session starts closing
     */
    SessionState state();

    /**
     * Closes the session: ends its requests, streams and subscriptions, then disconnects from Bloomberg.
     * <p>
     * The steps, in order:
     * <ol>
     *   <li>The requests and streams still running end; their readers get an {@link IllegalStateException} at
     *       once.</li>
     *   <li>The subscriptions and views close. Each subscription's consumer is told as {@link Subscription#close()}
     *       tells it, with {@link SubscriptionEvent.Terminated#bySession()} true. The consumers of all the
     *       subscriptions are given one second, together, to be told.</li>
     *   <li>The session stops. The listener is given one second to be told {@link SessionState#TERMINATED}: this
     *       method returns once it has been, or when the second is up, with a warning in the log that the listener
     *       has not returned. When the listener itself calls this method, it returns at once and the listener is told
     *       after it returns.</li>
     * </ol>
     * A view closes what it opened, not the session. Closing again, from any thread, returns once the first close has
     * ended. The caller's interrupt flag is kept.
     */
    @Override
    void close();
}
