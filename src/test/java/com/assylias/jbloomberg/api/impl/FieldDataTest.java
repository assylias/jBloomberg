package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.BloombergDataException;
import com.assylias.jbloomberg.api.DataError;
import com.assylias.jbloomberg.api.Field;
import com.assylias.jbloomberg.api.FieldData;
import com.assylias.jbloomberg.api.FieldError;
import com.assylias.jbloomberg.api.Fields;
import com.assylias.jbloomberg.api.MissingValueException;
import com.assylias.jbloomberg.api.SecurityError;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Ported from {@code ReferenceDataTest}, which read values out of a Guava {@code Table} through
 * {@code forSecurity(...).forField(...)} and got a {@code TypedObject} back.
 * <p>
 * A {@link FieldData} is the same data with the types kept: {@code data.get(Fields.PX_LAST)} is a {@code Double}, not
 * something to call {@code asDouble()} on. The {@code forField}/{@code forSecurity} navigation is gone because the
 * result is already keyed by security, so it has no equivalent to port.
 */
@Tag("unit")
public class FieldDataTest {

    private static final Field<Double> PRICE = Fields.PX_LAST;
    private static final Field<String> NAME = Fields.NAME;

    private static FieldData fieldData(Map<Field<?>, Object> values, Map<Field<?>, DataError> fieldErrors, DataError securityError) {
        return new FieldDataImpl("IBM US Equity", new LinkedHashMap<>(values), fieldErrors, securityError);
    }

    private static FieldData fieldData(Map<Field<?>, Object> values) {
        return fieldData(values, Map.of(), null);
    }

    @Test
    public void valuesKeepTheirType() {
        FieldData data = fieldData(Map.of(PRICE, 123.5, NAME, "IBM Inc"));

        Double price = data.get(PRICE);
        String name = data.get(NAME);
        assertEquals(123.5, price);
        assertEquals("IBM Inc", name);
    }

    @Test
    public void anAbsentValueIsNull() {
        assertNull(fieldData(Map.of(NAME, "IBM Inc")).get(PRICE));
    }

    @Test
    public void fieldsAreTheOnesAskedFor() {
        assertEquals(Set.of(PRICE, NAME), fieldData(Map.of(PRICE, 123.5, NAME, "IBM Inc")).fields());
    }

    @Test
    public void asMapIsKeyedByFieldName() {
        assertEquals(Map.of("PX_LAST", 123.5, "NAME", "IBM Inc"), fieldData(Map.of(PRICE, 123.5, NAME, "IBM Inc")).asMap());
    }

    /**
     * The reason a required value is missing is attached, which is what a caller needs to decide what to do: 3.x threw
     * a bare {@code NullPointerException} at the call site instead.
     */
    @Test
    public void requireSaysWhyAValueIsMissing() {
        FieldError error = new FieldError("IBM US Equity", PRICE, "BAD_FLD", "NOT_APPLICABLE", 9, "Field not applicable");
        FieldData data = fieldData(Map.of(NAME, "IBM Inc"), Map.of(PRICE, error), null);

        MissingValueException e = assertThrows(MissingValueException.class, () -> data.require(PRICE));
        assertEquals("IBM US Equity", e.security());
        assertEquals(PRICE, e.field());
        assertSame(error, e.reason());
        assertEquals(true, e.getMessage().contains("PX_LAST"));
    }

    @Test
    public void requireFallsBackToTheSecurityError() {
        SecurityError error = new SecurityError("IBM US Equity", "BAD_SEC", null, 15, "Unknown/Invalid Security");
        FieldData data = fieldData(Map.of(), Map.of(), error);

        BloombergDataException e = assertThrows(BloombergDataException.class, () -> data.require(PRICE));
        assertFalse(e instanceof MissingValueException, e.toString());
        assertEquals(List.of(error), e.errors());
    }

    @Test
    public void requireWithNoReasonAtAllStillFails() {
        assertNull(assertThrows(MissingValueException.class, () -> fieldData(Map.of()).require(PRICE)).reason());
    }

    /**
     * Only a value Bloomberg did not send, or a field it says does not apply, is a missing value: a field it does not
     * know and a value the library cannot read are thrown as themselves, as a record's primitive component throws them.
     */
    @Test
    public void requireThrowsAnErrorThatIsNotAMissingValueAsItself() {
        for (FieldError error : List.of(
                new FieldError("IBM US Equity", PRICE, "BAD_FLD", "INVALID_FIELD", 1, "Unknown/Invalid field"),
                new FieldError("IBM US Equity", PRICE, "BAD_RESPONSE", null, 0, "Cannot read PX_LAST"))) {
            FieldData data = fieldData(Map.of(NAME, "IBM Inc"), Map.of(PRICE, error), null);

            BloombergDataException e = assertThrows(BloombergDataException.class, () -> data.require(PRICE));
            assertFalse(e instanceof MissingValueException, e.toString());
            assertEquals(List.of(error), e.errors());
        }
    }

    @Test
    public void requireReturnsThePresentValue() {
        assertEquals(123.5, fieldData(Map.of(PRICE, 123.5)).require(PRICE));
    }

    @Test
    public void theFieldsAndTheMapCannotBeModified() {
        FieldData data = fieldData(Map.of(PRICE, 123.5));

        assertThrows(UnsupportedOperationException.class, () -> data.asMap().put("X", 1));
        assertThrows(UnsupportedOperationException.class, () -> data.fields().remove(PRICE));
    }

    @Test
    public void theFieldsAndTheMapKeepTheOrderOfTheValues() {
        Map<Field<?>, Object> values = new LinkedHashMap<>();
        values.put(NAME, "IBM Inc");
        values.put(PRICE, 123.5);
        values.put(Fields.PX_VOLUME, 10L);
        FieldData data = fieldData(values);

        assertEquals(List.of(NAME, PRICE, Fields.PX_VOLUME), List.copyOf(data.fields()));
        assertEquals(List.of("NAME", "PX_LAST", "PX_VOLUME"), List.copyOf(data.asMap().keySet()));
    }

    @Test
    public void twoHandlesOfOneFieldShareTheFirstOnesEntryInTheMap() {
        Map<Field<?>, Object> values = new LinkedHashMap<>();
        values.put(PRICE, 123.5);
        values.put(PRICE.scaled(100), 12_350.0);
        FieldData data = fieldData(values);

        assertEquals(Map.of("PX_LAST", 123.5), data.asMap());
        assertEquals(12_350.0, data.get(PRICE.scaled(100)));
    }
}
