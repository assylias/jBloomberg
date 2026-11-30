package com.assylias.jbloomberg.api;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Ported from {@code AbstractRequestResultTest}, which checked {@code hasErrors()}, {@code addSecurityError} and
 * {@code addFieldError} on a mutable result whose errors were bare strings.
 * <p>
 * The tests that survive are the ones about what a caller can learn: whether the answer is complete, which securities
 * failed, which fields failed. What is new is that an error says why (category, code, message) and that a caller has
 * to choose between the partial value and an exception.
 */
@Tag("unit")
public class ResultTest {

    private static final SecurityError BAD_SECURITY =
            new SecurityError("XXX", "BAD_SEC", "INVALID_SECURITY", 15, "Unknown/Invalid Security");
    private static final FieldError BAD_FIELD =
            new FieldError("IBM US Equity", Fields.PX_LAST, "BAD_FLD", "NOT_APPLICABLE_TO_REF_DATA", 9, "Field not applicable");

    @Test
    public void noErrorsIsComplete() {
        Result<Map<String, Double>> result = Result.of(Map.of("IBM US Equity", 123.5));
        assertTrue(result.isComplete());
        assertTrue(result.errors().isEmpty());
        assertEquals(Map.of("IBM US Equity", 123.5), result.orThrow());
    }

    @Test
    public void securityErrorsAndFieldErrorsAreSeparable() {
        Result<Map<String, Double>> result = new Result<>(Map.of(), List.of(BAD_SECURITY, BAD_FIELD));

        assertFalse(result.isComplete());
        assertEquals(List.of(BAD_SECURITY), result.securityErrors());
        assertEquals(List.of(BAD_FIELD), result.fieldErrors());
    }

    @Test
    public void anErrorSaysWhy() {
        assertEquals("XXX", BAD_SECURITY.security());
        assertEquals("BAD_SEC", BAD_SECURITY.category());
        assertEquals("INVALID_SECURITY", BAD_SECURITY.subcategory());
        assertEquals(15, BAD_SECURITY.code());
        assertEquals("Unknown/Invalid Security", BAD_SECURITY.message());

        assertEquals("IBM US Equity", BAD_FIELD.security());
        assertEquals(Fields.PX_LAST, BAD_FIELD.field());
        assertEquals("BAD_FLD", BAD_FIELD.category());
    }

    @Test
    public void aPartialAnswerKeepsWhatSucceeded() {
        Result<Map<String, Double>> result = new Result<>(Map.of("IBM US Equity", 123.5), List.of(BAD_SECURITY));

        assertFalse(result.isComplete());
        assertEquals(123.5, result.value().get("IBM US Equity"));
    }

    @Test
    public void orThrowIsTheStrictOptIn() {
        Result<Map<String, Double>> result = new Result<>(Map.of(), List.of(BAD_SECURITY));
        BloombergDataException e = assertThrows(BloombergDataException.class, result::orThrow);
        assertEquals(List.of(BAD_SECURITY), e.errors());
        assertTrue(e.getMessage().contains("BAD_SEC"), e.getMessage());
    }

    @Test
    public void valueReportingHandsTheErrorsOverAndReturnsTheValue() {
        AtomicReference<List<DataError>> reported = new AtomicReference<>();
        Result<Map<String, Double>> result = new Result<>(Map.of("IBM US Equity", 123.5), List.of(BAD_SECURITY));

        assertEquals(Map.of("IBM US Equity", 123.5), result.valueReporting(reported::set));
        assertEquals(List.of(BAD_SECURITY), reported.get());
    }

    @Test
    public void valueReportingIsNotCalledWhenThereIsNothingToReport() {
        AtomicReference<List<DataError>> reported = new AtomicReference<>();
        assertEquals(Map.of(), Result.of(Map.<String, Double>of()).valueReporting(reported::set));
        assertSame(null, reported.get());
    }

    @Test
    public void valueReportingRefusesNoConsumerEvenWithNothingToReport() {
        assertThrows(NullPointerException.class, () -> Result.of(Map.<String, Double>of()).valueReporting(null));
        assertThrows(NullPointerException.class,
                () -> new Result<>(Map.of(), List.of(BAD_SECURITY)).valueReporting(null));
    }

    @Test
    public void errorsAreCopiedAndUnmodifiable() {
        List<DataError> errors = new ArrayList<>(List.of(BAD_SECURITY));
        Result<String> result = new Result<>("value", errors);
        errors.clear();

        assertEquals(1, result.errors().size());
        assertThrows(UnsupportedOperationException.class, () -> result.errors().add(BAD_FIELD));
    }
}
