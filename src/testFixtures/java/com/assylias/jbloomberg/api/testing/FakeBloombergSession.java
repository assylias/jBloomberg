package com.assylias.jbloomberg.api.testing;

import com.assylias.jbloomberg.api.Adjustment;
import com.assylias.jbloomberg.api.Authorisation;
import com.assylias.jbloomberg.api.Bar;
import com.assylias.jbloomberg.api.Bars;
import com.assylias.jbloomberg.api.BloombergSession;
import com.assylias.jbloomberg.api.Dated;
import com.assylias.jbloomberg.api.Field;
import com.assylias.jbloomberg.api.FieldData;
import com.assylias.jbloomberg.api.FieldError;
import com.assylias.jbloomberg.api.History;
import com.assylias.jbloomberg.api.Identity;
import com.assylias.jbloomberg.api.Overriding;
import com.assylias.jbloomberg.api.Ref;
import com.assylias.jbloomberg.api.ResponseStream;
import com.assylias.jbloomberg.api.Result;
import com.assylias.jbloomberg.api.SessionChange;
import com.assylias.jbloomberg.api.SessionState;
import com.assylias.jbloomberg.api.Status;
import com.assylias.jbloomberg.api.Subscription;
import com.assylias.jbloomberg.api.SubscriptionEvent;
import com.assylias.jbloomberg.api.SubscriptionOptions;
import com.assylias.jbloomberg.api.Tick;
import com.assylias.jbloomberg.api.Ticks;
import com.assylias.jbloomberg.api.Timed;
import com.assylias.jbloomberg.api.impl.RecordedTerminal;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.function.Consumer;

/**
 * A {@link BloombergSession} that answers with data a test scripted, so that code using the library can be unit
 * tested without a Bloomberg terminal.
 * <p>
 * Script the data first, then hand the session to the code under test:
 * <pre>{@code
 * Field<Double> pxLast = Field.of("PX_LAST", Double.class);
 * FakeBloombergSession session = new FakeBloombergSession()
 *         .reference("IBM US Equity", pxLast, 123.5)
 *         .history("IBM US Equity", pxLast, Map.of(LocalDate.of(2021, 6, 15), 120.0))
 *         .securityError("XXX", "BAD_SEC", "Unknown/Invalid Security");
 * }</pre>
 * <p>
 * The fake is the library's own session, fed with Bloomberg answers recorded on a real terminal into which the
 * scripted values are written. Parsing, override grouping, error reporting and status handling therefore run the same
 * code as against a terminal. A test either sees an answer shaped as Bloomberg shapes it, or fails with a message that
 * says why:
 * <ul>
 *   <li>A security nothing was scripted for is one Bloomberg does not know: it fails with {@code BAD_SEC}. A field
 *       nothing was scripted for, of a security something was scripted for, is a valid field with no value.</li>
 *   <li>A scripted value is written into the recorded element of its own datatype. A value of a datatype that
 *       Bloomberg does not send for that kind of answer fails, and the message lists the datatypes it does send.</li>
 *   <li>Some options change what Bloomberg answers, and the fake does not apply them: a periodicity other than daily,
 *       a period adjustment other than actual, a maximum number of points, a currency, a price adjustment, a bar type
 *       other than trades, an initial bar to fill, bars scripted closer together than the interval asked for, and
 *       request elements set with {@code with}. A call with such an option throws
 *       {@link UnsupportedOperationException}. Call {@link #servingAsScripted()} to be answered with the rows
 *       scripted instead.</li>
 *   <li>Overrides are recorded, not applied: a call with overrides gets the value scripted for the security and
 *       field. Script the value the code under test expects for that call.</li>
 *   <li>Every call is recorded once, with its options and overrides, those of each field included: see
 *       {@link #requests()}.</li>
 * </ul>
 * <p>
 * The test pushes real-time data itself. {@link #publish(String, Map)} hands a recorded message carrying the given
 * fields to the session. The calling thread plays the part of Bloomberg's event thread. Each subscription's consumer
 * runs on the subscription's own thread, as with a terminal. {@code publish} returns once every consumer has received
 * the message, so a test can assert right after publishing. An exception thrown by a consumer is logged by the
 * session, as with a terminal, and not thrown to the test. The session handles one message at a time, whichever
 * thread publishes it. Messages published from several threads arrive in whatever order those threads reach the
 * session, so publish from one thread.
 * <p>
 * The fake cannot reproduce:
 * <ul>
 *   <li>a request that times out, is interrupted, fails as a whole, or is answered in several partial
 *       responses;</li>
 *   <li>the authorisation of an identity, and so its revocation;</li>
 *   <li>a consumer falling behind ({@link SubscriptionEvent.Overflow}), since {@code publish} waits for every
 *       consumer.</li>
 * </ul>
 * Subscription options are recorded. The throttle that Bloomberg would apply is replaced by the pace at which the test
 * publishes.
 */
public final class FakeBloombergSession implements BloombergSession {

    /**
     * One call that the code under test made, which a test reads from {@link #requests()} to check what was asked.
     *
     * @param operation      what was called: {@code reference} for a {@code get}; {@code history} for a
     *                       {@code history} or a {@code historyStream}; {@code bars}; {@code ticks};
     *                       {@code subscribe}; {@code add}, {@code remove}, {@code throttle} and {@code close} on a
     *                       subscription; {@code fieldInfo}; {@code fieldSearch}; {@code authorise}; or the operation
     *                       name of a {@link #request raw request}
     * @param securities     the securities asked for; for a subscription call, those added, removed, or in the
     *                       subscription when its throttle changes or it closes
     * @param fields         the names of the fields asked for, those of the record type for a call that takes one;
     *                       empty when the call names none
     * @param fieldOverrides the overrides of each field, in the order of {@code fields}: those set with
     *                       {@link Field#override Field.override} or {@link Overriding @Overriding}; an empty map for
     *                       a field with none
     * @param overrides      the overrides of the call as a whole, set with {@link Ref#override Ref.override} or
     *                       {@link History#override History.override}; empty when it has none
     * @param options        what the call took besides securities and fields: its {@link Ref}, {@link History},
     *                       {@link Bars}, {@link Ticks} or {@link SubscriptionOptions}; the {@link Duration} of a new
     *                       throttle; the {@link Raw} service and body of a raw request; the text of a field search;
     *                       the {@link Authorisation}. Null when there is none.
     */
    public record Request(String operation, List<String> securities, List<String> fields,
                          List<Map<String, String>> fieldOverrides, Map<String, String> overrides,
                          @Nullable Object options) {

        /**
         * Creates a call, copying the lists and the maps into unmodifiable ones.
         *
         * @param operation      what was called
         * @param securities     the securities asked for
         * @param fields         the names of the fields asked for
         * @param fieldOverrides the overrides of each field, in the order of {@code fields}
         * @param overrides      the overrides of the call as a whole
         * @param options        what the call took besides securities and fields, or null
         * @throws IllegalArgumentException if {@code fieldOverrides} does not hold one map per field
         */
        public Request {
            if (fieldOverrides.size() != fields.size()) {
                throw new IllegalArgumentException("One map of overrides per field: " + fields.size() + " fields and "
                        + fieldOverrides.size() + " maps");
            }
            securities = Collections.unmodifiableList(new ArrayList<>(securities));
            fields = Collections.unmodifiableList(new ArrayList<>(fields));
            List<Map<String, String>> copies = new ArrayList<>(fieldOverrides.size());
            for (Map<String, String> each : fieldOverrides) {
                copies.add(Collections.unmodifiableMap(new LinkedHashMap<>(each)));
            }
            fieldOverrides = Collections.unmodifiableList(copies);
            overrides = Collections.unmodifiableMap(new LinkedHashMap<>(overrides));
        }

        /**
         * Returns the call's options as the given type, so a test can read them without a cast.
         *
         * @param <O>  the type of options
         * @param type the class of options, e.g. {@code History.class}
         * @return the options, or null when the call took no options of that type
         */
        public <O> @Nullable O options(Class<O> type) {
            return type.isInstance(options) ? type.cast(options) : null;
        }
    }

    /**
     * What a {@link #request raw request} sent besides its operation name. It is the
     * {@link Request#options() options} of such a call.
     *
     * @param service the service the request was sent to, e.g. {@code "//blp/instruments"}
     * @param body    the elements of the request, by name
     */
    public record Raw(String service, Map<String, ?> body) {

        /**
         * Creates the content of a raw request, copying the body into an unmodifiable map.
         *
         * @param service the service the request was sent to
         * @param body    the elements of the request, by name
         */
        public Raw {
            body = Collections.unmodifiableMap(new LinkedHashMap<>(body));
        }
    }

    private final RecordedTerminal terminal;
    private final BloombergSession session;
    private final List<Request> requests = new CopyOnWriteArrayList<>();
    private volatile boolean servingAsScripted;

    /**
     * Creates a started session, as {@link com.assylias.jbloomberg.api.Bloomberg#connect} returns one.
     */
    public FakeBloombergSession() {
        this(change -> { });
    }

    /**
     * Creates a started session that tells the given listener of its state changes. Use it to test code that reacts to
     * a lost or restored connection, with {@link #state(SessionState)}.
     * <p>
     * The listener is told as {@code Connection.onStateChange} tells it: on a thread of the session's own, one change at
     * a time and in order, starting with the start of the session. Each change names this session.
     *
     * @param onStateChange the listener of the session's state changes
     */
    public FakeBloombergSession(Consumer<SessionChange> onStateChange) {
        Objects.requireNonNull(onStateChange, "The state listener must not be null");
        CountDownLatch constructed = new CountDownLatch(1);
        this.terminal = new RecordedTerminal();
        try {
            this.session = terminal.connect(change -> {
                awaitUninterruptibly(constructed);
                onStateChange.accept(new SessionChange(this, change.state(), change.reason()));
            });
        } finally {
            constructed.countDown();
        }
    }

    private static void awaitUninterruptibly(CountDownLatch latch) {
        boolean interrupted = false;
        while (true) {
            try {
                latch.await();
                break;
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    // ---- scripting ------------------------------------------------------------------------------------------------

    /**
     * Scripts the current value of a field for a security, which reference data requests then return.
     * <p>
     * The value is written into the recorded element of its datatype, and converted to the type of whatever field
     * asks for it. A number scripted as {@code 123.5} therefore answers a {@code Double}, a {@code String} and a
     * scaled handle alike. A bulk field's value is a list of rows, each a record or a map of column name to value. A
     * null value scripts a valid field with no value. For a given security and field, the latest script wins, whether
     * a value or a refusal.
     *
     * @param <T>      the Java type of the field's value
     * @param security the security, e.g. {@code "IBM US Equity"}
     * @param field    the field; only its name counts, so every handle of that name answers
     * @param value    the value, or null for a field with no value
     * @return this session, to chain further scripts
     */
    public <T> FakeBloombergSession reference(String security, Field<T> field, @Nullable T value) {
        return reference(security, field.name(), value);
    }

    /**
     * Scripts the current value of a field, named by its mnemonic, for a security. It works as
     * {@link #reference(String, Field, Object)} does. The name may be spelt in any way Bloomberg accepts, e.g.
     * {@code "px last"} for {@code PX_LAST}.
     *
     * @param security the security, e.g. {@code "IBM US Equity"}
     * @param field    the field's name
     * @param value    the value, or null for a field with no value
     * @return this session, to chain further scripts
     */
    public FakeBloombergSession reference(String security, String field, @Nullable Object value) {
        terminal.reference(security, Field.normalise(field), value);
        return this;
    }

    /**
     * Scripts the current values of several fields for a security at once. It works as
     * {@link #reference(String, String, Object)} does for each entry.
     *
     * @param security      the security, e.g. {@code "IBM US Equity"}
     * @param valuesByField the values, by field name
     * @return this session, to chain further scripts
     */
    public FakeBloombergSession reference(String security, Map<String, ?> valuesByField) {
        valuesByField.forEach((field, value) -> reference(security, field, value));
        return this;
    }

    /**
     * Scripts a security that Bloomberg rejects as a whole, such as an unknown one. It stays rejected until something
     * else is scripted for it.
     *
     * @param security the security, as the code under test names it
     * @param category the error category, e.g. {@code "BAD_SEC"}
     * @param message  the error message, e.g. {@code "Unknown/Invalid Security"}
     * @return this session, to chain further scripts
     */
    public FakeBloombergSession securityError(String security, String category, String message) {
        terminal.securityError(security, category, message);
        return this;
    }

    /**
     * Scripts a field that does not apply to a security, such as the shares outstanding of a currency. The library
     * reads it as a missing value, as {@link com.assylias.jbloomberg.api.Missing} describes.
     * <p>
     * Bloomberg refuses such a field with the category {@code BAD_FLD} and a subcategory starting with
     * {@code NOT_APPLICABLE}: {@code NOT_APPLICABLE_TO_REF_DATA} and "Field not applicable to security" in reference
     * data, {@code NOT_APPLICABLE_TO_HIST_DATA} and "Not valid historical field" in a history. The fake answers with
     * these recorded refusals.
     * <p>
     * Historical requests are refused only when no history is scripted for the field: Bloomberg can refuse a field in
     * reference data and still keep its history. The refusal replaces the value scripted for that field, not its
     * history.
     * <p>
     * A request that names the field as an override is answered as if the override were not there, since Bloomberg
     * ignores an override that does not apply to the security, with no error.
     *
     * @param security the security, as the code under test names it
     * @param field    the field; only its name counts, so every handle of that name answers
     * @return this session, to chain further scripts
     */
    public FakeBloombergSession notApplicable(String security, Field<?> field) {
        return notApplicable(security, field.name());
    }

    /**
     * Scripts a field, named by its mnemonic, that does not apply to a security. It works as
     * {@link #notApplicable(String, Field)} does.
     *
     * @param security the security, as the code under test names it
     * @param field    the field's name
     * @return this session, to chain further scripts
     */
    public FakeBloombergSession notApplicable(String security, String field) {
        terminal.notApplicable(security, Field.normalise(field));
        return this;
    }

    /**
     * Scripts a field that Bloomberg does not know, such as a misspelt mnemonic, for requests about a security. The
     * fake answers with Bloomberg's recorded refusals, which differ between reference data and a history.
     * <p>
     * In reference data, Bloomberg refuses such a field with the category {@code BAD_FLD}, the subcategory
     * {@code INVALID_FIELD} and the message "Field not valid". The library reports it as an error of its own, never as
     * a missing value: a call that needs its value throws a
     * {@link com.assylias.jbloomberg.api.BloombergDataException}.
     * <p>
     * In a history, Bloomberg refuses it as it refuses a field that has no history: {@code BAD_FLD},
     * {@code NOT_APPLICABLE_TO_HIST_DATA}, code 1, and only the message differs, "Invalid field". So the library reads
     * it as a missing value there, as {@link #notApplicable(String, Field)} describes. Historical requests are refused
     * only when no history is scripted for the field. The refusal replaces the value scripted for that field, not its
     * history.
     * <p>
     * A request about that security that names the field as an override fails as a whole with a
     * {@link com.assylias.jbloomberg.api.RequestException}, as Bloomberg fails a request whose override it does not
     * know, and no security gets any data. The category is {@code BAD_ARGS} in both cases. A reference request gets
     * the message "Invalid override field: " followed by the field. A history gets the subcategory
     * {@code INVALID_OVERRIDE_FIELD}, code 27, and the message "Invalid override field id specified", which does not
     * name the field.
     *
     * @param security the security, as the code under test names it
     * @param field    the field; only its name counts, so every handle of that name answers
     * @return this session, to chain further scripts
     */
    public FakeBloombergSession invalidField(String security, Field<?> field) {
        return invalidField(security, field.name());
    }

    /**
     * Scripts a field, named by its mnemonic, that Bloomberg does not know. It works as
     * {@link #invalidField(String, Field)} does.
     *
     * @param security the security, as the code under test names it
     * @param field    the field's name
     * @return this session, to chain further scripts
     */
    public FakeBloombergSession invalidField(String security, String field) {
        terminal.invalidField(security, Field.normalise(field));
        return this;
    }

    /**
     * Scripts the history of a field for a security. The values are merged, date by date, into those scripted before
     * for that security and field. Historical requests return them even when a refusal is scripted for that field,
     * which reference requests still report.
     * <p>
     * A request returns the values whose dates are in its range. With {@link History.Fill#PREVIOUS_VALUE}, the last
     * value at or before a date fills every day that the request's {@link History.Days} asks for, as Bloomberg does.
     * With {@link History.Days#ACTIVE_DAYS_ONLY}, the active days are the scripted dates.
     *
     * @param <T>      the Java type of the field's values
     * @param security the security, as the code under test names it
     * @param field    the field; only its name counts, so every handle of that name answers
     * @param values   the values, by date
     * @return this session, to chain further scripts
     */
    public <T> FakeBloombergSession history(String security, Field<T> field, Map<LocalDate, T> values) {
        terminal.history(security, field.name(), values);
        return this;
    }

    /**
     * Scripts the intraday bars of a security, replacing those scripted before.
     * <p>
     * A request returns the bars in its time range, as scripted: the fake does not merge bars into longer intervals.
     * A request whose interval is longer than the gap between two scripted bars throws, unless the test called
     * {@link #servingAsScripted()}.
     *
     * @param security the security, as the code under test names it
     * @param bars     the bars, which requests return in this order
     * @return this session, to chain further scripts
     */
    public FakeBloombergSession bars(String security, List<Bar> bars) {
        terminal.bars(security, bars);
        return this;
    }

    /**
     * Scripts the intraday ticks of a security, replacing those scripted before. A request returns the ticks in its
     * time range and of its event types. Their condition and exchange codes are included when the request asks for
     * them.
     *
     * @param security the security, as the code under test names it
     * @param ticks    the ticks, which requests return in this order
     * @return this session, to chain further scripts
     */
    public FakeBloombergSession ticks(String security, List<Tick> ticks) {
        terminal.ticks(security, ticks);
        return this;
    }

    /**
     * Scripts the description of a field in Bloomberg's field catalogue, which {@link #fieldInfo(String)} and
     * {@link #fieldSearch(String)} then return.
     *
     * @param info the field's description
     * @return this session, to chain further scripts
     * @throws IllegalArgumentException if no recorded description of a field reads back as the type the info names,
     *                                  as for {@code OffsetDateTime}: Bloomberg describes its date-times as
     *                                  {@code Temporal}
     */
    public FakeBloombergSession fieldInfo(Field.Info info) {
        terminal.fieldInfo(info);
        return this;
    }

    /**
     * Scripts the messages with which {@link #request} answers an operation. Each map gives one recorded message: each
     * value is written into the first element of the same name, and the elements not named keep their recorded
     * values. A list that holds a written value keeps only the entry the value went into. To give a list several
     * entries, map the list's name to a list of maps, one per entry, e.g.
     * {@code Map.of("results", List.of(Map.of("security", "IBM US<equity>"), Map.of("security", "IBM UN<equity>")))}.
     *
     * @param operation the request operation name, e.g. {@code "instrumentListRequest"}
     * @param messages  the messages, one map of element values each
     * @return this session, to chain further scripts
     * @throws UnsupportedOperationException if the fake holds no recorded answer to that operation to build them from
     */
    public FakeBloombergSession responds(String operation, List<Map<String, Object>> messages) {
        terminal.responds(operation, messages);
        return this;
    }

    /**
     * Makes the fake accept the options it does not apply: from then on, a call with such an option is answered with
     * what the test scripted, as though Bloomberg had applied the option. Without it, such a call throws
     * {@link UnsupportedOperationException}.
     *
     * @return this session, to chain further scripts
     */
    public FakeBloombergSession servingAsScripted() {
        servingAsScripted = true;
        return this;
    }

    /**
     * Pushes a real-time message to every subscription of the security, and returns once each consumer has received
     * it.
     *
     * @param security the security, spelt as the subscription spelt it
     * @param fields   the values of the message, by field name
     * @throws IllegalArgumentException if no subscription was made to that security, spelt that way; if a field is one
     *                                  no open subscription of it asked for, has no value, or is not in the definition
     *                                  of {@code //blp/mktdata} that the fixtures hold (as {@code EID} is not); or if a
     *                                  value is not one Bloomberg sends for its field
     * @throws IllegalStateException    if the session has terminated, or a consumer has not been told within 10
     *                                  seconds
     */
    public void publish(String security, Map<String, ?> fields) {
        terminal.publish(security, fields);
    }

    /**
     * Fails a security on every subscription of it, as Bloomberg does for an unknown security.
     *
     * @param security the security, spelt as the subscription spelt it
     * @param category the error category, e.g. {@code "BAD_SEC"}
     * @param message  the error message
     * @throws IllegalArgumentException if no subscription was made to that security, spelt that way
     * @throws IllegalStateException    if the session has terminated
     */
    public void fail(String security, String category, String message) {
        terminal.fail(security, category, message);
    }

    /**
     * Changes the session's state, as a lost or restored connection would.
     * <p>
     * The recorded status message that reports the change is delivered to the session, and the listener is told,
     * before this method returns. A started session can go to {@code CONNECTION_DOWN}, {@code CONNECTION_UP} and
     * {@code TERMINATED}. {@code TERMINATED} is the last state.
     *
     * @param newState the new state
     * @throws IllegalArgumentException if the state is {@code STARTING} or {@code STARTED}, which Bloomberg reports
     *                                  only while a session starts
     * @throws IllegalStateException    if the session has terminated, or was closed
     */
    public void state(SessionState newState) {
        terminal.state(newState);
    }

    /**
     * Returns every call that the code under test made, so a test can check what was asked.
     *
     * @return the calls, in the order they were made, each once
     */
    public List<Request> requests() {
        return List.copyOf(requests);
    }

    // ---- the session ----------------------------------------------------------------------------------------------

    @Override
    public <T extends Record> T get(String security, Class<T> type) {
        return get(security, type, Ref.defaults());
    }

    @Override
    public <T extends Record> T get(String security, Class<T> type, Ref options) {
        asked("reference", List.of(security), RecordedTerminal.fieldsOf(type), options.overrides(), options);
        checkApplied(options);
        return session.get(security, type, options);
    }

    @Override
    public <T> T get(String security, Field<T> field) {
        asked("reference", List.of(security), List.of(field), Map.of(), Ref.defaults());
        return session.get(security, field);
    }

    @Override
    public FieldData get(String security, Collection<? extends Field<?>> fields) {
        return get(security, fields, Ref.defaults());
    }

    @Override
    public FieldData get(String security, Collection<? extends Field<?>> fields, Ref options) {
        asked("reference", List.of(security), fields, options.overrides(), options);
        checkApplied(options);
        return session.get(security, fields, options);
    }

    @Override
    public <T extends Record> Result<Map<String, T>> get(Collection<String> securities, Class<T> type) {
        return get(securities, type, Ref.defaults());
    }

    @Override
    public <T extends Record> Result<Map<String, T>> get(Collection<String> securities, Class<T> type, Ref options) {
        asked("reference", securities, RecordedTerminal.fieldsOf(type), options.overrides(), options);
        checkApplied(options);
        return session.get(securities, type, options);
    }

    @Override
    public Result<Map<String, FieldData>> get(Collection<String> securities, Collection<? extends Field<?>> fields) {
        return get(securities, fields, Ref.defaults());
    }

    @Override
    public Result<Map<String, FieldData>> get(Collection<String> securities, Collection<? extends Field<?>> fields, Ref options) {
        asked("reference", securities, fields, options.overrides(), options);
        checkApplied(options);
        return session.get(securities, fields, options);
    }

    @Override
    public <T extends Record> NavigableMap<LocalDate, T> history(String security, Class<T> type, History options) {
        asked("history", List.of(security), RecordedTerminal.fieldsOf(type), options.overrides(), options);
        checkApplied(options);
        return session.history(security, type, options);
    }

    @Override
    public <T> NavigableMap<LocalDate, T> history(String security, Field<T> field, History options) {
        asked("history", List.of(security), List.of(field), options.overrides(), options);
        checkApplied(options);
        return session.history(security, field, options);
    }

    @Override
    public <T extends Record> Result<Map<String, NavigableMap<LocalDate, T>>> history(Collection<String> securities, Class<T> type,
                                                                       History options) {
        asked("history", securities, RecordedTerminal.fieldsOf(type), options.overrides(), options);
        checkApplied(options);
        return session.history(securities, type, options);
    }

    @Override
    public <T> Result<Map<String, NavigableMap<LocalDate, T>>> history(Collection<String> securities, Field<T> field,
                                                                       History options) {
        asked("history", securities, List.of(field), options.overrides(), options);
        checkApplied(options);
        return session.history(securities, field, options);
    }

    @Override
    public <T extends Record> ResponseStream<Dated<T>> historyStream(Collection<String> securities, Class<T> type, History options) {
        asked("history", securities, RecordedTerminal.fieldsOf(type), options.overrides(), options);
        checkApplied(options);
        return session.historyStream(securities, type, options);
    }

    @Override
    public List<Bar> bars(String security, Bars options) {
        asked("bars", List.of(security), List.of(), Map.of(), options);
        checkApplied(security, options);
        return session.bars(security, options);
    }

    @Override
    public <T extends Record> ResponseStream<T> bars(String security, Class<T> type, Bars options) {
        asked("bars", List.of(security), List.of(), Map.of(), options);
        checkApplied(security, options);
        return session.bars(security, type, options);
    }

    @Override
    public ResponseStream<Tick> ticks(String security, Ticks options) {
        asked("ticks", List.of(security), List.of(), Map.of(), options);
        checkApplied(options.elements());
        return session.ticks(security, options);
    }

    @Override
    public <T extends Record> ResponseStream<T> ticks(String security, Class<T> type, Ticks options) {
        asked("ticks", List.of(security), List.of(), Map.of(), options);
        checkApplied(options.elements());
        return session.ticks(security, type, options);
    }

    @Override
    public <T extends Record> Subscription<T> subscribe(Collection<String> securities, Class<T> type, SubscriptionOptions options,
                                         Consumer<SubscriptionEvent<T>> consumer) {
        asked("subscribe", securities, RecordedTerminal.fieldsOf(type), Map.of(), options);
        return new Recorded<>(session.subscribe(securities, type, options, consumer));
    }

    @Override
    public Subscription<FieldData> subscribe(Collection<String> securities, Collection<? extends Field<?>> fields,
                                             SubscriptionOptions options, Consumer<SubscriptionEvent<FieldData>> consumer) {
        asked("subscribe", securities, fields, Map.of(), options);
        return new Recorded<>(session.subscribe(securities, fields, options, consumer));
    }

    @Override
    public Optional<Field.Info> fieldInfo(String nameOrMnemonic) {
        requests.add(new Request("fieldInfo", List.of(), List.of(nameOrMnemonic), List.of(Map.of()), Map.of(), null));
        return session.fieldInfo(nameOrMnemonic);
    }

    @Override
    public List<Field.Info> fieldSearch(String text) {
        asked("fieldSearch", List.of(), List.of(), Map.of(), text);
        return session.fieldSearch(text);
    }

    /**
     * {@inheritDoc}
     * <p>
     * The fake answers with the messages scripted for the operation with {@link #responds}.
     *
     * @throws IllegalStateException if nothing was scripted for the operation with {@link #responds}
     */
    @Override
    public ResponseStream<Map<String, @Nullable Object>> request(String service, String operation,
                                                             Map<String, ?> body) {
        asked(operation, List.of(), List.of(), Map.of(), new Raw(service, body));
        if (!terminal.responds(operation)) {
            throw new IllegalStateException("Nothing was scripted for " + operation + ": say what it answers with "
                    + "responds(operation, messages)");
        }
        return session.request(service, operation, body);
    }

    /**
     * Records the call and throws: the fake authorises no identity.
     *
     * @throws UnsupportedOperationException always: no recording says what Bloomberg answers when an identity is
     *                                       authorised, so the fake authorises none
     */
    @Override
    public Identity authorise(Authorisation authorisation) {
        asked("authorise", List.of(), List.of(), Map.of(), authorisation);
        throw new UnsupportedOperationException("The fake answers from recordings made on a desktop terminal, which "
                + "authorises no identity: there is no recording of an authorisation to answer with");
    }

    @Override
    public BloombergSession as(Identity identity) {
        return session.as(identity);
    }

    @Override
    public SessionState state() {
        return session.state();
    }

    @Override
    public void close() {
        session.close();
    }

    // ---- what was asked -------------------------------------------------------------------------------------------

    private void asked(String operation, Collection<String> securities, Collection<? extends Field<?>> fields,
                       Map<String, String> overrides, @Nullable Object options) {
        List<String> names = new ArrayList<>(fields.size());
        List<Map<String, String>> fieldOverrides = new ArrayList<>(fields.size());
        for (Field<?> field : fields) {
            names.add(field.name());
            fieldOverrides.add(field.overrides());
        }
        requests.add(new Request(operation, new ArrayList<>(securities), names, fieldOverrides, overrides, options));
    }

    // ---- what the fake does not apply -----------------------------------------------------------------------------

    private void checkApplied(Ref options) {
        checkApplied(options.elements());
    }

    private void checkApplied(History options) {
        List<String> ignored = new ArrayList<>();
        if (options.periodicity() != History.Periodicity.DAILY) ignored.add("periodicity " + options.periodicity());
        if (options.periodAdjustment() != History.PeriodAdjustment.ACTUAL) {
            ignored.add("period adjustment " + options.periodAdjustment());
        }
        if (!options.adjustment().equals(Adjustment.terminalDefaults())) ignored.add("price adjustment " + options.adjustment());
        if (options.maxPoints().isPresent()) ignored.add("maxPoints " + options.maxPoints().getAsInt());
        if (options.currency() != null) ignored.add("currency " + options.currency());
        if (!options.elements().isEmpty()) ignored.add("elements " + options.elements().keySet());
        refuse(ignored);
    }

    private void checkApplied(String security, Bars options) {
        List<String> ignored = new ArrayList<>();
        if (options.eventType() != Bars.EventType.TRADE) ignored.add("bars of " + options.eventType());
        if (!options.adjustment().equals(Adjustment.terminalDefaults())) ignored.add("price adjustment " + options.adjustment());
        if (options.fillInitialBar()) ignored.add("fillInitialBar");
        if (!options.elements().isEmpty()) ignored.add("elements " + options.elements().keySet());
        Instant previous = null;
        for (Bar bar : terminal.bars(security, options.from(), options.to())) {
            if (previous != null && bar.time().isBefore(previous.plus(options.interval()))) {
                ignored.add("an interval of " + options.interval() + " (the bars scripted at " + previous + " and "
                        + bar.time() + " are closer together: the fake does not aggregate bars)");
                break;
            }
            previous = bar.time();
        }
        refuse(ignored);
    }

    private void checkApplied(Map<String, Object> elements) {
        refuse(elements.isEmpty() ? List.of() : List.of("elements " + elements.keySet()));
    }

    private void refuse(List<String> ignored) {
        if (ignored.isEmpty() || servingAsScripted) return;
        throw new UnsupportedOperationException("The fake does not apply " + String.join(", ", ignored)
                + ": script the answer Bloomberg would give and call servingAsScripted() to be answered with it");
    }

    // ---- subscriptions --------------------------------------------------------------------------------------------

    /**
     * A subscription of the session, whose changes are recorded as calls.
     */
    private final class Recorded<T> implements Subscription<T> {

        private final Subscription<T> subscription;

        Recorded(Subscription<T> subscription) {
            this.subscription = subscription;
        }

        @Override
        public Set<String> securities() {
            return subscription.securities();
        }

        @Override
        public Status status(String security) {
            return subscription.status(security);
        }

        @Override
        public @Nullable T latest(String security) {
            return subscription.latest(security);
        }

        @Override
        public @Nullable Timed<T> latestTimed(String security) {
            return subscription.latestTimed(security);
        }

        @Override
        public List<FieldError> rejectedFields() {
            return subscription.rejectedFields();
        }

        @Override
        public void add(String... securities) {
            add(List.of(securities));
        }

        @Override
        public void add(Collection<String> securities) {
            asked("add", securities, List.of(), Map.of(), null);
            subscription.add(securities);
        }

        @Override
        public void remove(String... securities) {
            remove(List.of(securities));
        }

        @Override
        public void remove(Collection<String> securities) {
            asked("remove", securities, List.of(), Map.of(), null);
            subscription.remove(securities);
        }

        @Override
        public void throttle(Duration interval) {
            asked("throttle", subscription.securities(), List.of(), Map.of(), interval);
            subscription.throttle(interval);
        }

        @Override
        public void close() {
            asked("close", subscription.securities(), List.of(), Map.of(), null);
            subscription.close();
        }

        @Override
        public String toString() {
            return subscription.toString();
        }
    }
}
