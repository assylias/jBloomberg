package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.BloombergException;
import com.assylias.jbloomberg.api.DataError;
import com.assylias.jbloomberg.api.Field;
import com.assylias.jbloomberg.api.FieldError;
import com.assylias.jbloomberg.api.RequestException;
import com.bloomberglp.blpapi.Element;
import com.bloomberglp.blpapi.Name;
import com.bloomberglp.blpapi.Schema;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * The parts of a Bloomberg response every request type shares: the response error that kills the whole request, and
 * the per-security block with its security error, its field exceptions and its data.
 * <p>
 * Each message is read on its own, as it arrives. Nothing is accumulated here, so what is held is one message rather
 * than the response so far.
 */
final class Responses {

    private static final Logger logger = LoggerFactory.getLogger(Responses.class);

    static final Name RESPONSE_ERROR = Name.getName("responseError");
    static final Name SECURITY_DATA = Name.getName("securityData");
    static final Name SECURITY = Name.getName("security");
    static final Name SECURITY_ERROR = Name.getName("securityError");
    static final Name FIELD_EXCEPTIONS = Name.getName("fieldExceptions");
    static final Name FIELD_DATA = Name.getName("fieldData");
    static final Name FIELD_ID = Name.getName("fieldId");
    static final Name ERROR_INFO = Name.getName("errorInfo");
    static final Name DATE = Name.getName("date");
    static final Name EID_DATA = Name.getName("eidData");

    /**
     * The category of a field error the library reports itself, for a value Bloomberg sent that the field's type
     * cannot hold. Every other category on a field error is Bloomberg's own.
     */
    static final String BAD_RESPONSE = "BAD_RESPONSE";

    private Responses() {
    }

    /**
     * Reads the response error, if any.
     * <p>
     * Bloomberg reports an unknown security as a response error for intraday requests (they carry one security) and as
     * a security error for the others. Both end up as a security error here; anything else, a malformed request, a
     * service that is down, fails the request, because no part of the answer is usable.
     *
     * @param security the security the request was for, when it has exactly one
     * @return true if the message carried a response error and holds no data
     * @throws RequestException if Bloomberg rejected the request itself
     */
    static boolean responseError(Element response, @Nullable String security, List<DataError> errors) {
        if (!response.hasElement(RESPONSE_ERROR, true)) return false;
        ErrorInfo info = Errors.of(response.getElement(RESPONSE_ERROR));
        logger.info("Response error: {}", info);
        if ("BAD_SEC".equals(info.category()) && security != null) {
            errors.add(info.forSecurity(security));
            return true;
        }
        // An override whose field id Bloomberg does not know is a response error BAD_ARGS whose message names it
        // ("Invalid override field: ..."), never a field exception, so the request of that override group fails as a
        // whole: seen with the Desktop API, blpapi 3.26.10.1, November 2026.
        // ReferenceDataFactsTest.anUnknownOverrideFieldFailsTheWholeRequest checks it again.
        throw info.refusal();
    }

    /**
     * The security of a request for one, such as an intraday request, or null when it has none.
     */
    static @Nullable String security(Element request) {
        if (!request.hasElement(SECURITY, true)) return null;
        Element security = request.getElement(SECURITY);
        return security.isArray() || security.datatype() != Schema.Datatype.STRING ? null : security.getValueAsString();
    }

    /**
     * The security and field errors of an answer of any shape that carries {@code securityData} blocks, as a
     * reference or historical answer does: what the typed requests report, for a request the library did not build.
     * A field is named as Bloomberg names it.
     */
    static void securityErrors(Element response, List<DataError> errors) {
        if (!response.hasElement(SECURITY_DATA, true)) return;
        Element securityData = response.getElement(SECURITY_DATA);
        int count = securityData.isArray() ? securityData.numValues() : 1;
        for (int i = 0; i < count; i++) {
            Element block = securityData.isArray() ? securityData.getValueAsElement(i) : securityData;
            if (!block.hasElement(SECURITY, true)) continue;
            String security = block.getElementAsString(SECURITY);
            if (block.hasElement(SECURITY_ERROR, true)) {
                errors.add(Errors.of(block.getElement(SECURITY_ERROR)).forSecurity(security));
            }
            if (!block.hasElement(FIELD_EXCEPTIONS, true)) continue;
            Element exceptions = block.getElement(FIELD_EXCEPTIONS);
            for (int j = 0; j < exceptions.numValues(); j++) {
                Element exception = exceptions.getValueAsElement(j);
                String fieldId = exception.getElementAsString(FIELD_ID);
                errors.add(Errors.of(exception.getElement(ERROR_INFO)).forField(security, Field.of(fieldId, Object.class)));
            }
        }
    }

    /**
     * Adds the entitlement ids of one {@code securityData} block to those of its security, which gets an entry even
     * when the block has none. A security Bloomberg refused gets no entry.
     */
    static void eids(Element securityData, Map<String, Set<Integer>> eids) {
        if (securityData.hasElement(SECURITY_ERROR, true)) return;
        Set<Integer> ids = eids.computeIfAbsent(securityData.getElementAsString(SECURITY), s -> new TreeSet<>());
        if (!securityData.hasElement(EID_DATA, true)) return;
        Element array = securityData.getElement(EID_DATA);
        for (int i = 0; i < array.numValues(); i++) ids.add(array.getValueAsInt32(i));
    }

    /**
     * Reads one {@code securityData} block: its errors go to {@code errors}, its {@code fieldData} to the reader.
     */
    static void securityData(Element securityData, List<Field<?>> requested, List<DataError> errors,
                             FieldData fieldData) {
        String security = securityData.getElementAsString(SECURITY);
        if (securityData.hasElement(SECURITY_ERROR, true)) {
            ErrorInfo info = Errors.of(securityData.getElement(SECURITY_ERROR));
            logger.info("Security error on {}: {}", security, info);
            errors.add(info.forSecurity(security));
            return;
        }
        Set<String> refused = securityData.hasElement(FIELD_EXCEPTIONS, true)
                ? fieldExceptions(securityData.getElement(FIELD_EXCEPTIONS), security, requested, errors)
                : Set.of();
        fieldData.read(security, securityData.hasElement(FIELD_DATA, true) ? securityData.getElement(FIELD_DATA) : null,
                refused);
    }

    /**
     * What a parser makes of one security's {@code fieldData}.
     * <p>
     * It is told which fields Bloomberg refused for that security, because a refused field is also echoed in
     * {@code fieldData}, as an empty array, and that echo says nothing: the error does.
     * <p>
     * A security block without {@code fieldData} is a security Bloomberg answered with no value, not one it said nothing
     * about: an empty {@code fieldData} can be left out of the block, so it is read as an empty one, {@code null} here.
     */
    @FunctionalInterface
    interface FieldData {
        void read(String security, @Nullable Element fieldData, Set<String> refused);
    }

    /**
     * @return the names of the fields Bloomberg refused for this security
     */
    private static Set<String> fieldExceptions(Element fieldExceptions, String security, List<Field<?>> requested,
                                               List<DataError> errors) {
        Set<String> refused = new LinkedHashSet<>();
        for (int i = 0; i < fieldExceptions.numValues(); i++) {
            Element exception = fieldExceptions.getValueAsElement(i);
            String fieldId = exception.getElementAsString(FIELD_ID);
            ErrorInfo info = Errors.of(exception.getElement(ERROR_INFO));
            logger.info("Field exception on {} for {}: {}", fieldId, security, info);
            refused.add(fieldId);
            for (Field<?> field : fieldsNamed(requested, fieldId)) errors.add(info.forField(security, field));
        }
        return refused;
    }

    /**
     * The requested fields a name refers to: several when the same field was asked for with different scales, one
     * untyped placeholder when the request did not ask for it (which should not happen) so that nothing is dropped.
     * Bloomberg answers with the field's own spelling, which is the name the request used.
     */
    static List<Field<?>> fieldsNamed(List<Field<?>> requested, String name) {
        List<Field<?>> named = new ArrayList<>(1);
        for (Field<?> field : requested) {
            if (field.name().equals(name)) named.add(field);
        }
        if (named.isEmpty()) named.add(Field.of(name, Object.class));
        return named;
    }

    /**
     * The values of a {@code fieldData} element, converted to the types the requested fields declare. A field
     * Bloomberg refused for this security is left out, and so is a null element. A value the library cannot read, or
     * the handle's type cannot hold, is reported as an error on that field.
     */
    static Map<Field<?>, @Nullable Object> values(Element fieldData, List<Field<?>> requested, String security,
                                                  Set<String> refused, List<DataError> errors) {
        Map<Field<?>, @Nullable Object> values = new LinkedHashMap<>();
        for (int i = 0; i < fieldData.numElements(); i++) {
            Element element = fieldData.getElement(i);
            if (element.isNull() || refused.contains(element.name().toString())) continue;
            convert(element, requested, security, null, error -> merge(errors, error), values::put);
        }
        return values;
    }

    /**
     * Converts one element of a {@code fieldData} to the type of every requested field of its name, handing each value
     * to {@code values} and each field it cannot be read for to {@code errors}.
     *
     * @param date the date of the row the element is in, for a historical answer; null for a reference one
     */
    static void convert(Element element, List<Field<?>> requested, String security, @Nullable LocalDate date,
                        Consumer<FieldError> errors, BiConsumer<Field<?>, @Nullable Object> values) {
        List<Field<?>> fields = fieldsNamed(requested, element.name().toString());
        Object raw;
        try {
            raw = Values.REFERENCE.of(element);
        } catch (RuntimeException e) {
            for (Field<?> field : fields) badResponse(security, field, date, e, errors);
            return;
        }
        for (Field<?> field : fields) {
            try {
                values.accept(field, Values.REFERENCE.convert(raw, field.type(), field.scale(), field.rowType(),
                        dropped -> errors.accept(new FieldError(security, field, dropped.category(), null, 0,
                                field.name() + " of " + security + ": " + dropped.message(),
                                date == null ? List.of() : List.of(date)))));
            } catch (RuntimeException e) {
                badResponse(security, field, date, e, errors);
            }
        }
    }

    /**
     * Reports a value the field's type cannot hold as an error on that field of that security, so that the rest of the
     * response stands: a field the library cannot read costs the request nothing else.
     * <p>
     * A field is reported once for a security, with the dates of a historical answer its values could not be read on,
     * since a historical response carries one value per date and they all fail the same way.
     * <p>
     * A time field Bloomberg sent as a date, or a date field it sent as a time of day, is not unreadable: the field has
     * no value of the shape its type holds, which is reported as a missing value.
     *
     * @param date the date of the value, for a historical answer; null for a reference one
     */
    static void badResponse(String security, Field<?> field, @Nullable LocalDate date, RuntimeException cause,
                            Consumer<FieldError> errors) {
        boolean otherShape = cause instanceof Values.OtherShape;
        String message = otherShape
                ? "No " + field.name() + " of " + security + ": " + cause.getMessage()
                : "Cannot read " + field.name() + " of " + security + ": " + cause.getMessage();
        if (!otherShape && date == null) {
            logger.info("Cannot read {} of {}: {}", field.name(), security, cause.getMessage());
        }
        errors.accept(new FieldError(security, field, otherShape ? Records.MISSING_VALUE : BAD_RESPONSE, null, 0,
                message, date == null ? List.of() : List.of(date)));
    }

    /**
     * Adds an error, or adds its dates to the error already reported for the same security, field and category: one
     * error per cause, whatever the number of dates it concerns. Its cost grows with the dates of that error, so an
     * answer read date by date gathers its errors in {@link DatedErrors} and merges each once.
     */
    static void merge(List<DataError> errors, FieldError error) {
        for (DataError known : ofSecurity(errors, error.security())) {
            if (known instanceof FieldError reported && error.category().equals(reported.category())
                    && error.security().equals(reported.security()) && error.field().equals(reported.field())) {
                SortedSet<LocalDate> dates = new TreeSet<>(reported.dates());
                dates.addAll(error.dates());
                errors.set(errors.indexOf(reported), withDates(reported, dates));
                return;
            }
        }
        errors.add(error);
    }

    private static FieldError withDates(FieldError error, SortedSet<LocalDate> dates) {
        return new FieldError(error.security(), error.field(), error.category(), error.subcategory(), error.code(),
                error.message(), List.copyOf(dates));
    }

    /**
     * The field errors of an answer read date by date, gathered by security, field and category until
     * {@link #flush(List)} merges each into the errors reported: one error per cause, built once with all its dates.
     */
    static final class DatedErrors implements Consumer<FieldError> {

        private record Cause(String security, Field<?> field, String category) {}

        private final Map<Cause, FieldError> first = new LinkedHashMap<>();
        private final Map<Cause, SortedSet<LocalDate>> dates = new HashMap<>();

        @Override
        public void accept(FieldError error) {
            Cause cause = new Cause(error.security(), error.field(), error.category());
            if (first.putIfAbsent(cause, error) == null && error.category().equals(BAD_RESPONSE)) {
                logger.info("{}", error.message());
            }
            dates.computeIfAbsent(cause, c -> new TreeSet<>()).addAll(error.dates());
        }

        /**
         * Merges the errors gathered into {@code errors} (see {@link #merge}), and forgets them.
         */
        void flush(List<DataError> errors) {
            first.forEach((cause, error) -> merge(errors, withDates(error, Objects.requireNonNull(dates.get(cause)))));
            first.clear();
            dates.clear();
        }
    }

    /**
     * The errors reported for one security, by the handle they concern, and its security error if it has one. An
     * error of a historical answer concerns the dates it lists, or every date when it lists none.
     */
    static final class ForSecurity {

        private record Reason(FieldError error, Set<LocalDate> dates) {

            boolean concerns(@Nullable LocalDate date) {
                return date == null || dates.isEmpty() || dates.contains(date);
            }
        }

        private final Map<Field<?>, List<Reason>> byHandle;
        private final @Nullable DataError securityError;

        private ForSecurity(Map<Field<?>, List<Reason>> byHandle, @Nullable DataError securityError) {
            this.byHandle = byHandle;
            this.securityError = securityError;
        }

        static ForSecurity of(String security, List<DataError> errors) {
            Map<Field<?>, List<Reason>> byHandle = new HashMap<>();
            DataError securityError = null;
            for (DataError error : ofSecurity(errors, security)) {
                if (!error.security().equals(security)) continue;
                if (error instanceof FieldError fieldError) {
                    byHandle.computeIfAbsent(fieldError.field(), f -> new ArrayList<>(1))
                            .add(new Reason(fieldError, new HashSet<>(fieldError.dates())));
                } else if (securityError == null) {
                    securityError = error;
                }
            }
            return new ForSecurity(byHandle, securityError);
        }

        /**
         * The values of a reference answer, with the errors that say why a value is missing.
         */
        FieldDataImpl data(String security, Map<Field<?>, @Nullable Object> values) {
            return data(security, values, null);
        }

        /**
         * The values of one date of a historical answer, or of a reference answer when the date is null, with the
         * errors that concern it.
         */
        FieldDataImpl data(String security, Map<Field<?>, @Nullable Object> values, @Nullable LocalDate date) {
            Map<Field<?>, DataError> reasons = new HashMap<>();
            byHandle.forEach((field, list) -> {
                for (Reason reason : list) {
                    if (reason.concerns(date)) {
                        reasons.put(field, reason.error());
                        break;
                    }
                }
            });
            return new FieldDataImpl(security, values, reasons, securityError);
        }
    }

    private static List<DataError> ofSecurity(List<DataError> errors, String security) {
        return errors instanceof ErrorList indexed ? indexed.of(security) : errors;
    }

    /**
     * A list for the errors of a response: each error once, indexed by security.
     */
    static List<DataError> newErrors() {
        return new ErrorList();
    }
}
