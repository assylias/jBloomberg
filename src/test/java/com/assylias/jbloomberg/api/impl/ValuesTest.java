package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.BloombergException;
import com.assylias.jbloomberg.api.Ccy;
import com.bloomberglp.blpapi.Datetime;
import com.bloomberglp.blpapi.Element;
import com.bloomberglp.blpapi.Schema;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.ZoneOffset;
import java.util.Currency;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Ported from {@code BloombergUtilsTest}, which covered {@code getSpecificObjectOf}. The wire-reading half is the same
 * behaviour; the tests for {@link Values#convert} are new, because 3.x had nowhere to convert to — everything became a
 * {@code TypedObject} and the cast happened at the call site.
 */
public class ValuesTest {

    private static Element element(Schema.Datatype datatype) {
        Element e = mock(Element.class);
        when(e.datatype()).thenReturn(datatype);
        return e;
    }

    // ---- reading the wire -----------------------------------------------------------------------------------------

    @Test @Tag("unit")
    public void of_primitives() {
        Element e;

        e = element(Schema.Datatype.BOOL);
        when(e.getValueAsBool()).thenReturn(true);
        assertEquals(true, Values.GMT.of(e));

        e = element(Schema.Datatype.CHAR);
        when(e.getValueAsChar()).thenReturn('a');
        assertEquals('a', Values.GMT.of(e));

        e = element(Schema.Datatype.FLOAT32);
        when(e.getValueAsFloat32()).thenReturn(1f);
        assertEquals(1f, Values.GMT.of(e));

        e = element(Schema.Datatype.FLOAT64);
        when(e.getValueAsFloat64()).thenReturn(1d);
        assertEquals(1d, Values.GMT.of(e));

        e = element(Schema.Datatype.INT32);
        when(e.getValueAsInt32()).thenReturn(1);
        assertEquals(1, Values.GMT.of(e));

        e = element(Schema.Datatype.INT64);
        when(e.getValueAsInt64()).thenReturn(1L);
        assertEquals(1L, Values.GMT.of(e));

        e = element(Schema.Datatype.STRING);
        when(e.getValueAsString()).thenReturn("a");
        assertEquals("a", Values.GMT.of(e));

        e = element(Schema.Datatype.ENUMERATION);
        when(e.getValueAsString()).thenReturn("BID");
        when(e.toString()).thenReturn("type = BID\n");
        assertEquals("BID", Values.GMT.of(e));
    }

    static Object[][] datatypes() {
        return new Object[][] {{Schema.Datatype.DATE}, {Schema.Datatype.TIME}, {Schema.Datatype.DATETIME}};
    }

    /**
     * The declared datatype is ignored: what the {@code Datetime} actually holds decides. Bloomberg has sent dates
     * typed as times since January 2017 (issue 18).
     */
    @ParameterizedTest @MethodSource("datatypes") @Tag("unit")
    public void of_datesIgnoreTheDeclaredType(Schema.Datatype datatype) {
        Element e = element(datatype);

        when(e.getValueAsDatetime()).thenReturn(new Datetime(2017, 1, 1));
        assertEquals(LocalDate.of(2017, 1, 1), Values.GMT.of(e));

        when(e.getValueAsDatetime()).thenReturn(new Datetime(2017, 1, 1, 13, 0, 0, 0));
        assertEquals(OffsetDateTime.of(2017, 1, 1, 13, 0, 0, 0, ZoneOffset.UTC), Values.GMT.of(e));

        Datetime withOffset = new Datetime(2017, 1, 1, 13, 0, 0, 0);
        withOffset.setTimezoneOffsetMinutes(60);
        when(e.getValueAsDatetime()).thenReturn(withOffset);
        assertEquals(OffsetDateTime.of(2017, 1, 1, 13, 0, 0, 0, ZoneOffset.ofHours(1)), Values.GMT.of(e));

        when(e.getValueAsDatetime()).thenReturn(new Datetime(13, 0, 0, 0));
        assertEquals(OffsetTime.of(13, 0, 0, 0, ZoneOffset.UTC), Values.GMT.of(e));

        Datetime timeWithOffset = new Datetime(13, 0, 0, 0);
        timeWithOffset.setTimezoneOffsetMinutes(60);
        when(e.getValueAsDatetime()).thenReturn(timeWithOffset);
        assertEquals(OffsetTime.of(13, 0, 0, 0, ZoneOffset.ofHours(1)), Values.GMT.of(e));
    }

    /**
     * A reference time without an offset is the terminal's own: read as a local time, never given an offset Bloomberg
     * did not send. One Bloomberg sent an offset with keeps it.
     */
    @ParameterizedTest @MethodSource("datatypes") @Tag("unit")
    public void of_aReferenceTimeWithoutAnOffsetIsLocal(Schema.Datatype datatype) {
        Element e = element(datatype);

        when(e.getValueAsDatetime()).thenReturn(new Datetime(2017, 1, 1));
        assertEquals(LocalDate.of(2017, 1, 1), Values.REFERENCE.of(e));

        when(e.getValueAsDatetime()).thenReturn(new Datetime(2017, 1, 1, 13, 0, 0, 0));
        assertEquals(LocalDateTime.of(2017, 1, 1, 13, 0), Values.REFERENCE.of(e));

        when(e.getValueAsDatetime()).thenReturn(new Datetime(13, 0, 0, 0));
        assertEquals(LocalTime.of(13, 0), Values.REFERENCE.of(e));

        Datetime withOffset = new Datetime(2017, 1, 1, 13, 0, 0, 0);
        withOffset.setTimezoneOffsetMinutes(60);
        when(e.getValueAsDatetime()).thenReturn(withOffset);
        assertEquals(OffsetDateTime.of(2017, 1, 1, 13, 0, 0, 0, ZoneOffset.ofHours(1)), Values.REFERENCE.of(e));
    }

    /**
     * blpapi accepts an hour of 24 with a date: it is the next day at midnight.
     */
    @Test @Tag("unit")
    public void of_hour24WithADateIsTheNextDay() {
        Element e = element(Schema.Datatype.DATETIME);
        when(e.getValueAsDatetime()).thenReturn(new Datetime(2022, 3, 31, 24, 0, 0, 0));
        assertEquals(OffsetDateTime.of(2022, 4, 1, 0, 0, 0, 0, ZoneOffset.UTC), Values.GMT.of(e));
    }

    @Test @Tag("unit")
    public void of_anInvalidDateIsAnError() {
        Element e = element(Schema.Datatype.DATE);
        when(e.getValueAsDatetime()).thenReturn(new Datetime(2022, 0, 0));
        assertThrows(BloombergException.class, () -> Values.GMT.of(e));
    }

    /**
     * A time is an hour and a minute; seconds are optional.
     */
    @Test @Tag("unit")
    public void of_aTimeWithoutSecondsKeepsItsTime() {
        Datetime withDate = new Datetime();
        withDate.setYear(2022);
        withDate.setMonth(3);
        withDate.setDayOfMonth(30);
        withDate.setHour(10);
        withDate.setMinute(5);
        Element e = element(Schema.Datatype.DATETIME);
        when(e.getValueAsDatetime()).thenReturn(withDate);
        assertEquals(OffsetDateTime.of(2022, 3, 30, 10, 5, 0, 0, ZoneOffset.UTC), Values.GMT.of(e));

        Datetime timeOnly = new Datetime();
        timeOnly.setHour(10);
        timeOnly.setMinute(5);
        when(e.getValueAsDatetime()).thenReturn(timeOnly);
        assertEquals(OffsetTime.of(10, 5, 0, 0, ZoneOffset.UTC), Values.GMT.of(e));
    }

    /**
     * A date time with neither a whole date nor a time is not a value to guess from; one with no part at all is no
     * value.
     */
    @Test @Tag("unit")
    public void of_aPartialDateIsAnErrorAndAnEmptyOneIsNoValue() {
        Datetime yearOnly = new Datetime();
        yearOnly.setYear(2022);
        Element e = element(Schema.Datatype.DATE);
        when(e.getValueAsDatetime()).thenReturn(yearOnly);
        assertThrows(BloombergException.class, () -> Values.GMT.of(e));

        when(e.getValueAsDatetime()).thenReturn(new Datetime());
        assertNull(Values.GMT.of(e));
    }

    /**
     * A datatype the library does not read is an error naming it, not blpapi's printed form of the element.
     */
    static Object[][] unreadDatatypes() {
        return new Object[][] {{Schema.Datatype.BYTEARRAY}, {Schema.Datatype.DECIMAL}};
    }

    @ParameterizedTest @MethodSource("unreadDatatypes") @Tag("unit")
    public void of_anUnreadDatatypeIsAnError(Schema.Datatype datatype) {
        Element e = element(datatype);
        when(e.toString()).thenReturn("X = 1\n");
        BloombergException error = assertThrows(BloombergException.class, () -> Values.GMT.of(e));
        assertTrue(error.getMessage().contains(datatype.toString()), error.getMessage());
    }

    @Test @Tag("unit")
    public void of_arraysOfEveryScalarDatatype() {
        Element e = element(Schema.Datatype.FLOAT32);
        when(e.isArray()).thenReturn(true);
        when(e.numValues()).thenReturn(2);
        when(e.getValueAsFloat32(0)).thenReturn(1.23f);
        when(e.getValueAsFloat32(1)).thenReturn(2f);
        assertEquals(List.of(1.23f, 2f), Values.GMT.of(e));
        assertEquals(List.of(1.23, 2.0), Values.GMT.convert(Values.GMT.of(e), List.class, 1d, Double.class));

        when(e.datatype()).thenReturn(Schema.Datatype.INT32);
        when(e.getValueAsInt32(0)).thenReturn(1);
        when(e.getValueAsInt32(1)).thenReturn(2);
        assertEquals(List.of(1, 2), Values.GMT.of(e));

        when(e.datatype()).thenReturn(Schema.Datatype.INT64);
        when(e.getValueAsInt64(0)).thenReturn(1L);
        when(e.getValueAsInt64(1)).thenReturn(2L);
        assertEquals(List.of(1L, 2L), Values.GMT.of(e));

        when(e.datatype()).thenReturn(Schema.Datatype.STRING);
        when(e.getValueAsString(0)).thenReturn("a");
        when(e.getValueAsString(1)).thenReturn("b");
        assertEquals(List.of("a", "b"), Values.GMT.of(e));

        when(e.datatype()).thenReturn(Schema.Datatype.CHAR);
        when(e.getValueAsChar(0)).thenReturn('y');
        when(e.getValueAsChar(1)).thenReturn('n');
        assertEquals(List.of('y', 'n'), Values.GMT.of(e));
        assertEquals(List.of(true, false), Values.GMT.convert(Values.GMT.of(e), List.class, 1d, Boolean.class));

        when(e.datatype()).thenReturn(Schema.Datatype.BOOL);
        when(e.getValueAsBool(0)).thenReturn(true);
        when(e.getValueAsBool(1)).thenReturn(false);
        assertEquals(List.of(true, false), Values.GMT.of(e));

        when(e.datatype()).thenReturn(Schema.Datatype.DATE);
        when(e.getValueAsDatetime(0)).thenReturn(new Datetime(2021, 1, 1));
        when(e.getValueAsDatetime(1)).thenReturn(new Datetime(2021, 1, 2));
        assertEquals(List.of(LocalDate.of(2021, 1, 1), LocalDate.of(2021, 1, 2)), Values.GMT.of(e));
    }

    @Test @Tag("unit")
    public void of_arrayBecomesAList() {
        Element value = Invented.number("value", 1.5);
        Element array = Invented.arr("bulk").add(value).add(Invented.number("value", 2.5)).build();
        assertEquals(List.of(1.5, 2.5), Values.GMT.of(array));
    }

    @Test @Tag("unit")
    public void of_sequenceBecomesAMap() {
        Element sequence = Invented.seq("row").with(Invented.string("Index Member", "IBM UN")).with(Invented.number("Percent Weight", 3.5)).build();
        assertEquals(Map.of("Index Member", "IBM UN", "Percent Weight", 3.5), Values.GMT.of(sequence));
    }

    /**
     * An element sent without a value, inside a sequence, reads null, as it does at the top of a message.
     */
    @Test @Tag("unit")
    public void of_anEmptyChildOfASequenceIsNoValue() {
        Element row = Recordings.element(new Recording.Element("row", "SEQUENCE", false, false, null, List.of(
                new Recording.Element("PX_LAST", "FLOAT64", false, true, null, null, null),
                new Recording.Element("NAME", "STRING", false, false, JsonNodeFactory.instance.textNode("IBM"), null,
                        null)), null));
        Map<String, Object> expected = new LinkedHashMap<>();
        expected.put("PX_LAST", null);
        expected.put("NAME", "IBM");
        assertEquals(expected, Values.REFERENCE.of(row));
    }

    // ---- converting to the field's type ---------------------------------------------------------------------------

    private static BloombergException fails(Object value, Class<?> target, double scale) {
        return assertThrows(BloombergException.class, () -> Values.GMT.convert(value, target, scale, null),
                value + " converted to " + target.getSimpleName());
    }

    private static BloombergException fails(Object value, Class<?> target) {
        return fails(value, target, 1d);
    }

    @Test @Tag("unit")
    public void convert_numbers() {
        assertEquals(123d, Values.GMT.convert(123, Double.class, 1d, null));
        assertEquals(123L, Values.GMT.convert(123.0d, Long.class, 1d, null));
        assertEquals(123, Values.GMT.convert(123.0d, Integer.class, 1d, null));
        assertEquals(123, Values.GMT.convert(123L, Integer.class, 1d, null));
        assertEquals(BigDecimal.TEN, Values.GMT.convert(BigDecimal.TEN, BigDecimal.class, 1d, null));
        assertEquals(new BigDecimal("1.5"), Values.GMT.convert(1.5, BigDecimal.class, 1d, null));
    }

    /**
     * A double reads as the shortest decimal that is that double, not its binary expansion, and with no zero after the
     * point, so that a whole double reads as the integer of the same value does. {@code BigDecimal.equals} compares the
     * scale too: these are equal as written.
     */
    @Test @Tag("unit")
    public void convert_aDoubleIntoADecimalIsItsShortestDecimal() {
        assertEquals(new BigDecimal("0.52"), Values.GMT.convert(0.52, BigDecimal.class, 1d, null));
        assertEquals(new BigDecimal("100"), Values.GMT.convert(100.0, BigDecimal.class, 1d, null));
        assertEquals(new BigDecimal("10000000"), Values.GMT.convert(1e7, BigDecimal.class, 1d, null));
        assertEquals(new BigDecimal("0"), Values.GMT.convert(-0.0, BigDecimal.class, 1d, null));
        assertEquals(new BigDecimal("520000"), Values.GMT.convert(0.52, BigDecimal.class, 1e6, null));
        assertEquals(new BigDecimal("15000000"), Values.GMT.convert(15L, BigDecimal.class, 1e6, null));
        assertEquals(new BigDecimal("0.0052"), Values.GMT.convert(0.52, BigDecimal.class, 0.01, null));
    }

    @Test @Tag("unit")
    public void convert_appliesTheScale() {
        assertEquals(1_500_000d, Values.GMT.convert(1.5, Double.class, 1e6, null));
        assertEquals(1_500_000L, Values.GMT.convert(1.5, Long.class, 1e6, null));
    }

    /**
     * Bloomberg sends counts such as VOLUME as decimals: a whole number in range goes into any integer type.
     */
    @Test @Tag("unit")
    public void convert_aWholeDecimalFitsEveryIntegerType() {
        assertEquals(12345L, Values.GMT.convert(12345.0, Long.class, 1d, null));
        assertEquals(12345, Values.GMT.convert(12345.0, int.class, 1d, null));
        assertEquals((short) -12345, Values.GMT.convert(-12345.0, Short.class, 1d, null));
        assertEquals((byte) 127, Values.GMT.convert(127, Byte.class, 1d, null));
        assertEquals((byte) -128, Values.GMT.convert(-128L, byte.class, 1d, null));
    }

    @Test @Tag("unit")
    public void convert_aNumberOutOfRangeFails() {
        assertTrue(fails(3_000_000_000L, Integer.class).getMessage().contains("3000000000"));
        fails(3_000_000_000L, int.class);
        fails(1e20, Long.class);
        fails(70_000, Short.class);
        fails(300, Byte.class);
        fails(-129, Byte.class);
        fails(1e300, Float.class);
    }

    /**
     * The advice for a number too large for a long names the component types that hold it, a {@code BigDecimal}
     * exactly.
     */
    @Test @Tag("unit")
    public void convert_aNumberTooLargeForALongSuggestsATypeThatCanBeDeclared() {
        String message = fails(1e20, Long.class).getMessage();
        assertTrue(message.contains("declare the component double or BigDecimal"), message);
        assertEquals(new BigDecimal("100000000000000000000"), Values.GMT.convert(1e20, BigDecimal.class, 1d, null));
    }

    /**
     * 15,550 million shares do not fit in an {@code int} once scaled.
     */
    @Test @Tag("unit")
    public void convert_aScaledNumberOutOfRangeFails() {
        fails(15_550d, Integer.class, 1e6);
        assertEquals(15_550_000_000L, Values.GMT.convert(15_550d, Long.class, 1e6, null));
    }

    @Test @Tag("unit")
    public void convert_aFractionIntoAnIntegerTypeFailsSuggestingDouble() {
        BloombergException e = fails(123.5, Integer.class);
        assertTrue(e.getMessage().contains("123.5") && e.getMessage().contains("double"), e.getMessage());
        fails(-1.9, Long.class);
        fails(2.7, Short.class);
        fails(0.5, Byte.class);
        BloombergException scaled = fails(61.75, Integer.class, 2d);
        assertTrue(scaled.getMessage().contains("123.5") && scaled.getMessage().contains("double"), scaled.getMessage());
    }

    /**
     * Scaling is decimal, so a scaled value carries no binary noise into the whole-number check.
     */
    @Test @Tag("unit")
    public void convert_scalingIsExact() {
        assertEquals(15_550_123_000L, Values.GMT.convert(15_550.123, Long.class, 1e6, null));
        assertEquals(29L, Values.GMT.convert(0.29, Long.class, 100d, null));
    }

    @Test @Tag("unit")
    public void convert_notANumberIntoAnIntegerTypeOrADecimalFails() {
        for (Class<?> target : List.of(Long.class, Integer.class, Short.class, Byte.class, BigDecimal.class)) {
            fails(Double.NaN, target);
            fails(Double.POSITIVE_INFINITY, target);
            fails(Float.NaN, target);
        }
        assertEquals(Double.NaN, Values.GMT.convert(Double.NaN, Double.class, 1d, null));
        assertEquals(Float.NaN, Values.GMT.convert(Double.NaN, Float.class, 1d, null));
    }

    @Test @Tag("unit")
    public void convert_aLongIntoADecimalKeepsEveryDigit() {
        long big = (1L << 53) + 1;
        assertEquals(new BigDecimal(big), Values.GMT.convert(big, BigDecimal.class, 1d, null));
        assertEquals(2 * big, Values.GMT.convert(big, Long.class, 2d, null));
    }

    /**
     * A 32-bit float is read as the decimal it prints as, so 1.23f equals the 64-bit 1.23 of the same price.
     */
    @Test @Tag("unit")
    public void convert_aFloat32IsWidenedThroughItsDecimalForm() {
        assertEquals(1.23, Values.GMT.convert(1.23f, Double.class, 1d, null));
        assertEquals(1.23, Values.GMT.convert(1.23f, double.class, 1d, null));
        assertEquals(new BigDecimal("1.23"), Values.GMT.convert(1.23f, BigDecimal.class, 1d, null));
        assertEquals(123.0, Values.GMT.convert(1.23f, Double.class, 100d, null));
        assertEquals(1.23f, Values.GMT.convert(1.23f, Float.class, 1d, null));
    }

    @Test @Tag("unit")
    public void convert_narrowingToFloatAndNumber() {
        assertEquals(1.5f, Values.GMT.convert(1.5, Float.class, 1d, null));
        assertEquals(3f, Values.GMT.convert(3L, float.class, 1d, null));
        assertEquals(1.5, Values.GMT.convert(1.5, Number.class, 1d, null));
        assertEquals(3L, Values.GMT.convert(3L, Number.class, 1d, null));
        assertEquals(3e6, Values.GMT.convert(3L, Number.class, 1e6, null));
    }

    @Test @Tag("unit")
    public void convert_strings() {
        assertEquals("123", Values.GMT.convert(123, String.class, 1d, null));
        assertEquals("2021-01-01", Values.GMT.convert(LocalDate.of(2021, 1, 1), String.class, 1d, null));
    }

    /**
     * Bloomberg's code is kept as it is: {@code GBp} is pence, not pounds.
     */
    @Test @Tag("unit")
    public void convert_currencyCodesKeepTheirMinorUnit() {
        assertEquals(Ccy.of("GBp"), Values.GMT.convert("GBp", Ccy.class, 1d, null));
        assertEquals(Ccy.of("USD"), Values.GMT.convert("USD", Ccy.class, 1d, null));
        assertEquals(Ccy.of("USD"), Values.GMT.convert(" USD ", Ccy.class, 1d, null));
        assertEquals(Ccy.of("CNH"), Values.GMT.convert("CNH", Ccy.class, 1d, null));
        fails("N.A.", Ccy.class);
        fails(1.5, Ccy.class);
    }

    /**
     * {@code java.util.Currency} would turn {@code GBp} into {@code GBP}, a price in pence labelled pounds, so it is
     * not a type a field can be read as.
     */
    @Test @Tag("unit")
    public void convert_aJavaCurrencyIsRefusedPointingToCcy() {
        BloombergException e = fails("GBp", Currency.class);
        assertTrue(e.getMessage().contains(Ccy.class.getSimpleName()), e.getMessage());
        fails("USD", Currency.class);
    }

    @Test @Tag("unit")
    public void convert_booleans() {
        for (Object yes : List.of('Y', 'y', 'T', 't', "Y", "y", " Y ", "T", "YES", "Yes", "yes", "TRUE", "true", " True ")) {
            assertEquals(true, Values.GMT.convert(yes, Boolean.class, 1d, null), "'" + yes + "'");
        }
        for (Object no : List.of('N', 'n', 'F', 'f', "N", "n", "F", "NO", "No", "FALSE", "false", " n")) {
            assertEquals(false, Values.GMT.convert(no, boolean.class, 1d, null), "'" + no + "'");
        }
        assertEquals(true, Values.GMT.convert(true, Boolean.class, 1d, null));
    }

    @Test @Tag("unit")
    public void convert_aStringThatIsNotABooleanFails() {
        for (Object value : List.of("", " ", "N/A", "1", "0", "x", "Yess", "Nope", "t r u e", 'x', '1', 1, 1.0)) {
            fails(value, Boolean.class);
        }
    }

    @Test @Tag("unit")
    public void convert_characters() {
        assertEquals('a', Values.GMT.convert("a", Character.class, 1d, null));
        assertEquals('a', Values.GMT.convert('a', char.class, 1d, null));
        fails("ab", Character.class);
    }

    @Test @Tag("unit")
    public void convert_enums() {
        assertEquals(Thread.State.RUNNABLE, Values.GMT.convert("RUNNABLE", Thread.State.class, 1d, null));
        assertEquals(Thread.State.RUNNABLE, Values.GMT.convert("runnable", Thread.State.class, 1d, null));
        fails("zzz", Thread.State.class);
        fails(1, Thread.State.class);
    }

    @Test @Tag("unit")
    public void convert_temporals() {
        OffsetDateTime odt = OffsetDateTime.of(2021, 1, 1, 12, 0, 0, 0, ZoneOffset.ofHours(2));
        assertEquals(LocalDate.of(2021, 1, 1), Values.GMT.convert(odt, LocalDate.class, 1d, null));
        assertEquals(Instant.parse("2021-01-01T10:00:00Z"), Values.GMT.convert(odt, Instant.class, 1d, null));
        assertEquals(OffsetDateTime.of(2021, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC),
                Values.GMT.convert(LocalDate.of(2021, 1, 1), OffsetDateTime.class, 1d, null));
        assertEquals(Instant.parse("2021-01-01T00:00:00Z"), Values.GMT.convert(LocalDate.of(2021, 1, 1), Instant.class, 1d, null));
        assertEquals(LocalDateTime.of(2021, 1, 1, 12, 0), Values.GMT.convert(odt, LocalDateTime.class, 1d, null));
        assertEquals(LocalTime.of(12, 0), Values.GMT.convert(odt, LocalTime.class, 1d, null));
        assertEquals(LocalTime.of(13, 0), Values.GMT.convert(OffsetTime.of(13, 0, 0, 0, ZoneOffset.UTC), LocalTime.class, 1d, null));
        assertEquals(OffsetTime.of(12, 0, 0, 0, ZoneOffset.ofHours(2)), Values.GMT.convert(odt, OffsetTime.class, 1d, null));
        fails(OffsetTime.of(13, 0, 0, 0, ZoneOffset.UTC), Instant.class);
        fails(LocalDate.of(2021, 1, 1), LocalDateTime.class);
        fails(odt, java.time.ZonedDateTime.class);
    }

    /**
     * A reference date or time has no offset, so a type holding an instant refuses it, saying why, rather than guess
     * one; the local types take it.
     */
    @Test @Tag("unit")
    public void convert_aReferenceTimeIsRefusedByATypeHoldingAnInstant() {
        LocalDateTime local = LocalDateTime.of(2021, 1, 1, 12, 0);
        for (Object value : List.of(local, LocalTime.of(12, 0), LocalDate.of(2021, 1, 1))) {
            for (Class<?> target : List.of(Instant.class, OffsetDateTime.class, OffsetTime.class)) {
                BloombergException e = assertThrows(BloombergException.class,
                        () -> Values.REFERENCE.convert(value, target, 1d, null), value + " to " + target);
                assertTrue(e.getMessage().contains("TZDF"), e.getMessage());
            }
        }
        assertTrue(assertThrows(BloombergException.class, () -> Values.REFERENCE.convert("2021-01-01", OffsetDateTime.class,
                1d, null)).getMessage().contains("TZDF"));
        assertEquals(local, Values.REFERENCE.convert(local, LocalDateTime.class, 1d, null));
        assertEquals(LocalDate.of(2021, 1, 1), Values.REFERENCE.convert(local, LocalDate.class, 1d, null));
        assertEquals(LocalTime.of(12, 0), Values.REFERENCE.convert(local, LocalTime.class, 1d, null));
        assertEquals(local, Values.REFERENCE.convert(local, java.time.temporal.Temporal.class, 1d, null));
    }

    /**
     * A time field sent as a date, or the other way round, has no value of the shape a {@code LocalTime} or a
     * {@code LocalDate} holds: a missing value, which {@code Temporal} avoids.
     */
    @Test @Tag("unit")
    public void convert_aTimeOrADateOfTheOtherShapeIsMissing() {
        for (Values values : List.of(Values.REFERENCE, Values.GMT)) {
            assertThrows(Values.OtherShape.class, () -> values.convert(LocalDate.of(2021, 1, 1), LocalTime.class, 1d, null));
            assertThrows(Values.OtherShape.class, () -> values.convert(LocalTime.of(9, 0), LocalDate.class, 1d, null));
            assertEquals(LocalDate.of(2021, 1, 1),
                    values.convert(LocalDate.of(2021, 1, 1), java.time.temporal.Temporal.class, 1d, null));
        }
        assertThrows(Values.OtherShape.class,
                () -> Values.GMT.convert(OffsetTime.of(9, 0, 0, 0, ZoneOffset.UTC), LocalDate.class, 1d, null));
    }

    /**
     * On a subscription a time of day is an {@code OffsetTime}, so a time field sent as a date has no value of that
     * shape either.
     */
    @Test @Tag("unit")
    public void convert_aDateGivenToAnOffsetTimeOfASubscriptionIsMissing() {
        assertThrows(Values.OtherShape.class,
                () -> Values.GMT.convert(LocalDate.of(2021, 1, 1), OffsetTime.class, 1d, null));
    }

    /**
     * A date written as text is midnight UTC in an {@code Instant}, as it is in an {@code OffsetDateTime}; a reference
     * one is the terminal's, which neither holds.
     */
    @Test @Tag("unit")
    public void convert_aDateWrittenAsTextReadsAsAnInstant() {
        Instant midnight = Instant.parse("2021-01-01T00:00:00Z");
        assertEquals(midnight, Values.GMT.convert("2021-01-01", Instant.class, 1d, null));
        assertEquals(midnight, Values.GMT.convert("2021-01-01+00:00", Instant.class, 1d, null));
        assertEquals(midnight.atOffset(ZoneOffset.UTC), Values.GMT.convert("2021-01-01", OffsetDateTime.class, 1d, null));
        assertTrue(assertThrows(BloombergException.class, () -> Values.REFERENCE.convert("2021-01-01", Instant.class,
                1d, null)).getMessage().contains("TZDF"));
    }

    /**
     * A scalar is not a list, and the rows of a bulk field are not strings.
     */
    @Test @Tag("unit")
    public void convert_aScalarOrABulkRowIsNotAListOfValues() {
        assertThrows(BloombergException.class, () -> Values.GMT.convert(1.5, List.class, 1d, null));
        assertThrows(BloombergException.class, () -> Values.GMT.convert("IBM", List.class, 1d, null));
        assertThrows(BloombergException.class,
                () -> Values.GMT.convert(List.of(Map.of("Member Ticker and Exchange Code", "AAPL UW")), List.class, 1d, String.class));
        assertThrows(BloombergException.class, () -> Values.GMT.convert(Map.of("a", "b"), List.class, 1d, String.class));
        assertEquals(List.of("a", "b"), Values.GMT.convert(List.of("a", "b"), List.class, 1d, String.class));
        assertEquals(List.of(1L, 2L), Values.GMT.convert(List.of(1, 2), List.class, 1d, Long.class));
        assertEquals(List.of(Map.of("a", "b")), Values.GMT.convert(Map.of("a", "b"), List.class, 1d, null));
    }

    /**
     * Bloomberg started adding an offset to response dates in 2022 (issue 56).
     */
    @Test @Tag("unit")
    public void convert_parsesBothDateSpellings() {
        assertEquals(LocalDate.of(2021, 1, 1), Values.GMT.convert("2021-01-01", LocalDate.class, 1d, null));
        assertEquals(LocalDate.of(2021, 1, 1), Values.GMT.convert("2021-01-01+00:00", LocalDate.class, 1d, null));
        assertNull(Values.parseDate("not a date"));
    }

    @Test @Tag("unit")
    public void convert_nullStaysNull() {
        assertNull(Values.GMT.convert(null, Double.class, 1d, null));
    }

    @Test @Tag("unit")
    public void convert_impossibleConversionIsAnError() {
        BloombergException e = assertThrows(BloombergException.class,
                () -> Values.GMT.convert("not a number", Integer.class, 1d, null));
        assertEquals(true, e.getMessage().contains("Integer"));
    }

    record Member(String indexMember, double percentWeight) {}

    @Test @Tag("unit")
    public void convert_bulkRowsBecomeRecords() {
        List<?> rows = Values.GMT.convert(List.of(Map.of("Index Member", "IBM UN", "Percent Weight", 3.5)),
                List.class, 1d, Member.class);
        assertEquals(List.of(new Member("IBM UN", 3.5)), rows);
    }

    /**
     * A bulk field with a single row arrives as that row, not as a one-element array.
     */
    @Test @Tag("unit")
    public void convert_aSingleBulkRowIsStillAList() {
        List<?> rows = Values.GMT.convert(Map.of("Index Member", "IBM UN", "Percent Weight", 3.5), List.class, 1d, Member.class);
        assertEquals(List.of(new Member("IBM UN", 3.5)), rows);
    }

    @Test @Tag("unit")
    public void convert_objectPassesThrough() {
        Object value = new Object();
        assertEquals(value, Values.GMT.convert(value, Object.class, 1d, null));
        assertInstanceOf(String.class, Values.GMT.convert(value, String.class, 1d, null));
    }
}
