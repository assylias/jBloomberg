package com.assylias.jbloomberg.api;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("unit")
class ExceptionsTest {

    record Dividend(LocalDate exDate, double amount) {}

    private static final FieldError FIELD_ERROR = new FieldError("IBM US Equity",
            Field.bulk("DVD_HIST", Dividend.class).override("DVD_START_DT", "20200101"), "BAD_FLD", "NOT_APPLICABLE", 9,
            "Field not applicable to security");
    private static final SecurityError SECURITY_ERROR = new SecurityError("XXX", "BAD_SEC", "INVALID_SECURITY", 15,
            "Unknown/Invalid Security");

    @SuppressWarnings("unchecked")
    private static <T> T roundTrip(T value) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(value);
        }
        try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            return (T) in.readObject();
        }
    }

    @Test
    void aDataExceptionIsSerialisedWithItsErrors() throws Exception {
        BloombergDataException e = roundTrip(new BloombergDataException(List.of(SECURITY_ERROR, FIELD_ERROR)));

        assertEquals(List.of(SECURITY_ERROR, FIELD_ERROR), e.errors());
    }

    @Test
    void aMissingValueIsSerialisedWithItsFieldAndReason() throws Exception {
        MissingValueException e = roundTrip(new MissingValueException("IBM US Equity", FIELD_ERROR.field(), FIELD_ERROR));

        assertEquals(FIELD_ERROR.field(), e.field());
        assertEquals(FIELD_ERROR, e.reason());
    }

    @Test
    void aRequestExceptionIsSerialisedWithBloombergsError() throws Exception {
        RequestException e = roundTrip(new RequestException("BAD_ARGS", "INVALID_OVERRIDE", 9, "Invalid override field"));

        assertEquals("BAD_ARGS", e.category());
        assertEquals("INVALID_OVERRIDE", e.subcategory());
        assertEquals(9, e.code());
        assertEquals("BAD_ARGS - INVALID_OVERRIDE - Invalid override field", e.getMessage());
    }

    @Test
    void aRequestExceptionWithoutSubcategoryLeavesItOut() {
        RequestException e = new RequestException("BAD_ARGS", "", 5, "No securities specified");

        assertNull(e.subcategory());
        assertEquals("BAD_ARGS - No securities specified", e.getMessage());
    }

    @Test
    void theMessageOfManyErrorsNamesTheFirstAndCountsTheRest() {
        List<DataError> errors = new ArrayList<>();
        for (int i = 0; i < 5_000; i++) {
            errors.add(new SecurityError("TICKER" + i + " Equity", "BAD_SEC", null, 15, "Unknown/Invalid Security"));
        }

        BloombergDataException e = new BloombergDataException(errors);

        assertEquals(5_000, e.errors().size());
        assertTrue(e.getMessage().length() < 1_000, e.getMessage().length() + " characters");
        assertTrue(e.getMessage().startsWith("5000 errors: "), e.getMessage());
        assertTrue(e.getMessage().contains("TICKER0 Equity"), e.getMessage());
        assertTrue(e.getMessage().endsWith("and 4997 more"), e.getMessage());
    }

    @Test
    void theMessageOfOneErrorIsThatError() {
        BloombergDataException e = new BloombergDataException(List.of(SECURITY_ERROR));

        assertEquals("1 error: " + SECURITY_ERROR, e.getMessage());
    }
}
