package com.assylias.jbloomberg.api;

/**
 * What happens when a primitive record component has no value: the record fails, or a floating-point component reads
 * {@code NaN}. The policy applies when a reference, historical or intraday response is read into a record. Set it per
 * request with {@link Ref#missing(Missing)}, {@link History#missing(Missing)}, {@link Ticks#missing(Missing)} or
 * {@link Bars#missing(Missing)}.
 * <p>
 * A component of a reference type ({@code Double}, {@code BigDecimal}, {@code String}...) needs no policy: it is set to
 * {@code null} when its value is absent (see {@link Field}).
 * <p>
 * A value is missing in two cases: Bloomberg sent none, or Bloomberg reported that the field does not apply to the
 * security. The second case is a {@code BAD_FLD} error whose subcategory starts with {@code NOT_APPLICABLE}, such as a
 * bond field asked of an equity. Two other errors are never a missing value, whatever the policy: a field Bloomberg
 * does not know in reference data ({@code BAD_FLD} with subcategory {@code INVALID_FIELD}, typically a misspelt
 * name), and a value the library cannot read ({@code BAD_RESPONSE}). With them the record is not built. A collection
 * call reports the error and leaves the security (or the date) out. A single-security call throws a
 * {@link BloombergDataException} carrying the error, not a {@link MissingValueException}.
 * <p>
 * A history is the exception: there Bloomberg refuses a field it does not know with the subcategory
 * {@code NOT_APPLICABLE_TO_HIST_DATA}, as it refuses a field that has no history, and only its message, "Invalid
 * field", tells them apart. So in a history a misspelt field reads as missing, and the policy applies to it.
 * <p>
 * The policy does not apply in two places:
 * <ul>
 *   <li>The rows of a bulk field: a row missing a primitive value is left out and reported as a
 *       {@code MISSING_VALUE} {@link FieldError}.</li>
 *   <li>Subscriptions, which always fail as under {@link #FAIL}.</li>
 * </ul>
 * {@link BloombergSession#historyStream} reports the dates it leaves out in {@link ResponseStream#errors()} once the
 * stream has ended.
 * <p>
 * A tick or a bar read into a record ({@link BloombergSession#ticks(String, Class, Ticks)},
 * {@link BloombergSession#bars(String, Class, Bars)}) is missing a value when it lacks the component's element.
 * Bloomberg sends many elements only when the request sets the option that adds them, and some only for some event
 * types. A component that only some ticks carry must therefore have a reference type, which reads null where the
 * element is absent. On such a stream, {@link #FAIL} throws a {@link MissingValueException} at the first tick or bar
 * that lacks the element of a primitive component, which ends the stream.
 */
public enum Missing {
    /**
     * Fails the record whose primitive component has no value (the default).
     * <ul>
     *   <li>Reference request for several securities: the security is left out of {@link Result#value()} and reported
     *       in {@link Result#errors()}; the other securities are not affected. The error is Bloomberg's own when it gave
     *       one, otherwise a {@link FieldError} with category {@code MISSING_VALUE}.</li>
     *   <li>Reference request for one security: a {@link MissingValueException} is thrown, naming every missing
     *       field.</li>
     *   <li>Historical request for several securities, read into records (one record per date): the dates missing a
     *       primitive value are left out of the security's series and reported the same way, one error per field
     *       listing the dates ({@link FieldError#dates()}). The other dates are kept.</li>
     *   <li>Historical request for one security: the exception names the earliest such date
     *       ({@link MissingValueException#date()}).</li>
     * </ul>
     */
    FAIL,
    /**
     * Puts {@code NaN} in a missing floating-point component ({@code double} or {@code float}). A missing integral,
     * {@code char} or {@code boolean} component still fails as under {@link #FAIL}: {@code 0} and {@code false} are
     * valid values, which could not be told apart from missing data.
     */
    NAN
}
