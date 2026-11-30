package com.assylias.jbloomberg.api;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;

/**
 * The answer to a request for several securities: the data of the securities that succeeded, and the errors Bloomberg
 * reported for the others.
 * <p>
 * A request for several securities does not fail as a whole when some of them fail, for example one invalid ticker in
 * a batch of a hundred. {@link #value()} holds the data of every security that succeeded. {@link #errors()} lists the
 * {@link SecurityError} and {@link FieldError} entries, with Bloomberg's category, code and message.
 * <p>
 * A security that was requested and for which Bloomberg returns neither data nor an error is reported as a
 * {@code NO_DATA} {@link SecurityError}; it is never left out without trace. This is rare (see {@link SecurityError}).
 * A {@link ResponseStream} cannot report such a security, because it delivers elements as messages arrive.
 * <p>
 * Under {@link Missing#FAIL}, a security for which a primitive component of the record has no value is left out of
 * {@link #value()}. It is reported in {@link #errors()} by Bloomberg's error for the field when Bloomberg gave one,
 * and otherwise as a {@code MISSING_VALUE} {@link FieldError}. The other securities are not affected. A security whose
 * values the record's constructor refuses is left out too, and reported as a {@code BAD_RESPONSE}
 * {@link SecurityError} carrying the constructor's message.
 * <p>
 * In a history, a misspelt field is listed with Bloomberg's subcategory for a field that has no history,
 * {@code NOT_APPLICABLE_TO_HIST_DATA}, and its message "Invalid field": only the message tells the two apart (see
 * {@link FieldError}).
 * <p>
 * Every map is unmodifiable and lists the securities in the order they were requested. Every historical series is
 * unmodifiable and in chronological order.
 *
 * @param <T>    the type of the data
 * @param value  the data; never {@code null}, and empty when all securities fail
 * @param errors the errors reported for the request; empty when {@link #isComplete()} is {@code true}
 * @param eids   the entitlement ids Bloomberg attached to the data of each security, when the request asked for them
 */
public record Result<T>(T value, List<DataError> errors, Map<String, Set<Integer>> eids) {

    /**
     * Creates a result, copying the errors and the entitlement ids.
     *
     * @param value  the data
     * @param errors the errors reported for the request
     * @param eids   the entitlement ids of each security's data, empty when the request did not ask for them
     */
    public Result {
        errors = List.copyOf(errors);
        eids = copy(eids);
    }

    /**
     * Creates a result with no entitlement id, copying the errors.
     *
     * @param value  the data
     * @param errors the errors reported for the request
     */
    public Result(T value, List<DataError> errors) {
        this(value, errors, Map.of());
    }

    /**
     * Returns the data of the securities that succeeded.
     * <p>
     * It ignores {@link #errors()}: a security that failed is absent from it without trace. Use
     * {@link #valueReporting(Consumer)} to hand the errors to a logger in the same call, or {@link #orThrow()} to fail
     * if there is any error.
     *
     * @return the data
     */
    @Override
    public T value() {
        return value;
    }

    /**
     * Returns the entitlement ids Bloomberg attached to the data of each security, when the request set
     * {@code returnEids}.
     * <p>
     * The request sets it with {@code Ref.defaults().with("returnEids", true)}, or {@code with("returnEids", true)} on
     * {@link History}. The ids are those a user must be entitled to, which
     * {@link Identity#hasEntitlements(String, Collection)} checks before an application that fetched the data once
     * hands it to that user. A security Bloomberg answered with no id maps to an empty set; one it refused or did not
     * answer has no entry. A call that sends several requests, one per set of overrides, joins the ids of all of them.
     * <p>
     * On the Desktop API, Bloomberg attaches an id to an equity's data ({@code IBM US Equity}, {@code VOD LN Equity})
     * and none to an index future's ({@code ESA Index}), whose set is then empty. The same was observed on a Server API
     * host, for a request made as a user (blpapi 3.26.10.1, November 2026).
     * <p>
     * The map is empty when the request did not set {@code returnEids}, rather than holding an empty set for every
     * security, which would read as data that needs no entitlement.
     *
     * @return the entitlement ids by security, in the order the securities were requested
     */
    @Override
    public Map<String, Set<Integer>> eids() {
        return eids;
    }

    /**
     * Creates a result without errors.
     *
     * @param <T>   the type of the data
     * @param value the data
     * @return a complete result holding the value
     */
    public static <T> Result<T> of(T value) {
        return new Result<>(value, List.of());
    }

    /**
     * Tells whether the request succeeded for every security and field.
     *
     * @return {@code true} if there is no error
     */
    public boolean isComplete() {
        return errors.isEmpty();
    }

    /**
     * Returns the data if there is no error, and throws otherwise.
     *
     * @return the value if the answer is complete
     * @throws BloombergDataException listing every error otherwise
     */
    public T orThrow() {
        if (!errors.isEmpty()) throw new BloombergDataException(errors);
        return value;
    }

    /**
     * Returns the data, after handing the errors, if there are any, to the consumer (typically a logger).
     *
     * @param onErrors receives the errors; not called when there is none
     * @return the data, which may lack the securities that failed
     * @throws NullPointerException if the consumer is null, even when there is no error
     */
    public T valueReporting(Consumer<List<DataError>> onErrors) {
        Objects.requireNonNull(onErrors, "The consumer of the errors must not be null");
        if (!errors.isEmpty()) onErrors.accept(errors);
        return value;
    }

    /**
     * Returns the errors that concern a whole security.
     *
     * @return the {@link SecurityError}s among the errors, in order
     */
    public List<SecurityError> securityErrors() {
        return errors.stream().filter(SecurityError.class::isInstance).map(SecurityError.class::cast).toList();
    }

    /**
     * Returns the errors that concern one field of a security.
     *
     * @return the {@link FieldError}s among the errors, in order
     */
    public List<FieldError> fieldErrors() {
        return errors.stream().filter(FieldError.class::isInstance).map(FieldError.class::cast).toList();
    }

    private static Map<String, Set<Integer>> copy(Map<String, Set<Integer>> eids) {
        if (eids.isEmpty()) return Map.of();
        Map<String, Set<Integer>> copy = new LinkedHashMap<>();
        eids.forEach((security, ids) -> copy.put(Objects.requireNonNull(security, "A security must not be null"),
                Collections.unmodifiableSet(new TreeSet<>(ids))));
        return Collections.unmodifiableMap(copy);
    }
}
