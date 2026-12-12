package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.Bars;
import com.assylias.jbloomberg.api.Fields;
import com.assylias.jbloomberg.api.History;
import com.assylias.jbloomberg.api.TickType;
import com.assylias.jbloomberg.api.Ticks;
import com.bloomberglp.blpapi.Datetime;
import com.bloomberglp.blpapi.Element;
import com.bloomberglp.blpapi.Name;
import com.bloomberglp.blpapi.Request;
import com.bloomberglp.blpapi.Service;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link Requests#fill} against requests built from Bloomberg's definitions of its services, so that each value meets
 * the element type a terminal would give it: the shipped extract of {@code //blp/refdata}, and a service of this
 * test's own with one element of each type a request can hold.
 */
@Tag("unit")
public class RequestFillTest {

    private static final LocalDate DATE = LocalDate.of(2021, 6, 15);
    private static final Instant TIME = Instant.parse("2021-06-15T12:34:56Z");

    private static final Service EVERY_TYPE = SchemaXml.deserialise("""
            <?xml version="1.0" encoding="UTF-8" ?>
            <ServiceDefinition name="test.types" version="1.0.0.0">
                <service name="//test/types" version="1.0.0.0">
                    <operation name="TypesRequest" serviceId="1">
                        <request>TypesRequest</request>
                    </operation>
                </service>
                <schema>
                    <enumerationType name="Colour" type="String">
                        <enumerator name="RED"><value><String>RED</String></value></enumerator>
                        <enumerator name="GREEN"><value><String>GREEN</String></value></enumerator>
                    </enumerationType>
                    <sequenceType name="Pair">
                        <element name="key" type="String" minOccurs="1" maxOccurs="1"/>
                        <element name="count" type="Int32" minOccurs="0" maxOccurs="1"/>
                    </sequenceType>
                    <choiceType name="Either">
                        <element name="label" type="String" minOccurs="1" maxOccurs="1"/>
                        <element name="pair" type="Pair" minOccurs="1" maxOccurs="1"/>
                    </choiceType>
                    <sequenceType name="TypesRequest">
                        <element name="flag" type="Boolean" minOccurs="0" maxOccurs="1"/>
                        <element name="letter" type="Char" minOccurs="0" maxOccurs="1"/>
                        <element name="int32" type="Int32" minOccurs="0" maxOccurs="1"/>
                        <element name="int64" type="Int64" minOccurs="0" maxOccurs="1"/>
                        <element name="float32" type="Float32" minOccurs="0" maxOccurs="1"/>
                        <element name="float64" type="Float64" minOccurs="0" maxOccurs="1"/>
                        <element name="text" type="String" minOccurs="0" maxOccurs="1"/>
                        <element name="date" type="Date" minOccurs="0" maxOccurs="1"/>
                        <element name="time" type="Time" minOccurs="0" maxOccurs="1"/>
                        <element name="datetime" type="Datetime" minOccurs="0" maxOccurs="1"/>
                        <element name="colour" type="Colour" minOccurs="0" maxOccurs="1"/>
                        <element name="pair" type="Pair" minOccurs="0" maxOccurs="1"/>
                        <element name="int32s" type="Int32" minOccurs="0" maxOccurs="unbounded"/>
                        <element name="flags" type="Boolean" minOccurs="0" maxOccurs="unbounded"/>
                        <element name="letters" type="Char" minOccurs="0" maxOccurs="unbounded"/>
                        <element name="int64s" type="Int64" minOccurs="0" maxOccurs="unbounded"/>
                        <element name="float32s" type="Float32" minOccurs="0" maxOccurs="unbounded"/>
                        <element name="float64s" type="Float64" minOccurs="0" maxOccurs="unbounded"/>
                        <element name="texts" type="String" minOccurs="0" maxOccurs="unbounded"/>
                        <element name="datetimes" type="Datetime" minOccurs="0" maxOccurs="unbounded"/>
                        <element name="pairs" type="Pair" minOccurs="0" maxOccurs="unbounded"/>
                        <element name="either" type="Either" minOccurs="0" maxOccurs="1"/>
                    </sequenceType>
                </schema>
            </ServiceDefinition>
            """, "a service with every element type");

    private static Request types() {
        return EVERY_TYPE.createRequest("TypesRequest");
    }

    private static Request refdata(String operation) {
        return Schemas.service("//blp/refdata").createRequest(operation);
    }

    private static Element filled(Request request, String element, Object value) {
        Requests.fill(request.asElement(), Map.of(element, value));
        return request.asElement().getElement(Name.getName(element));
    }

    private static IllegalArgumentException refused(Request request, String element, Object value) {
        Map<String, Object> body = new HashMap<>();
        body.put(element, value);
        return assertThrows(IllegalArgumentException.class, () -> Requests.fill(request.asElement(), body),
                element + " <- " + value);
    }

    private static void assertNames(IllegalArgumentException e, String element) {
        assertTrue(e.getMessage().contains("'" + element + "'"), e.getMessage());
    }

    // ---- by the element's type ------------------------------------------------------------------------------------

    @Test
    public void aDateIsWrittenAsTheElementTakesIt() {
        assertEquals("20210615", filled(refdata("HistoricalDataRequest"), "startDate", DATE).getValueAsString());
        Datetime bar = filled(refdata("IntradayBarRequest"), "startDateTime", DATE).getValueAsDatetime();
        assertEquals(DATE, LocalDate.of(bar.year(), bar.month(), bar.dayOfMonth()));
        Datetime date = filled(types(), "date", DATE).getValueAsDate();
        assertEquals(DATE, LocalDate.of(date.year(), date.month(), date.dayOfMonth()));
    }

    @Test
    public void aDateAndTimeIsWrittenToADateTimeElement() {
        Datetime instant = filled(refdata("IntradayBarRequest"), "startDateTime", TIME).getValueAsDatetime();
        assertEquals(TIME, BbDates.toOffsetDateTime(instant).toInstant());
        OffsetDateTime paris = OffsetDateTime.of(2021, 6, 15, 14, 34, 56, 0, ZoneOffset.ofHours(2));
        Datetime offset = filled(types(), "datetime", paris).getValueAsDatetime();
        assertEquals(paris.toInstant(), BbDates.toOffsetDateTime(offset).toInstant());
    }

    /**
     * A string element dated {@code yyyyMMdd} has no form for a time of day, and a date element none for one either.
     */
    @Test
    public void aDateAndTimeIsRefusedWhereOnlyADateOrAStringGoes() {
        assertNames(refused(refdata("HistoricalDataRequest"), "startDate", TIME), "startDate");
        assertNames(refused(types(), "text", TIME.atOffset(ZoneOffset.UTC)), "text");
        assertNames(refused(types(), "date", TIME), "date");
        assertNames(refused(types(), "time", DATE), "time");
    }

    @Test
    public void anIntegerIsWrittenAtTheElementsWidth() {
        assertEquals(5, filled(refdata("HistoricalDataRequest"), "maxDataPoints", 5L).getValueAsInt32());
        assertEquals(60, filled(refdata("IntradayBarRequest"), "interval", (short) 60).getValueAsInt32());
        assertEquals(7L, filled(types(), "int64", 7).getValueAsInt64());
        Element ints = filled(types(), "int32s", List.of(1L, (byte) 2));
        assertEquals(1, ints.getValueAsInt32(0));
        assertEquals(2, ints.getValueAsInt32(1));
    }

    @Test
    public void everyKindOfScalarIsAppendedToAnArrayAsItsElementTakesIt() {
        Element flags = filled(types(), "flags", List.of(true, false));
        assertTrue(flags.getValueAsBool(0));
        assertFalse(flags.getValueAsBool(1));
        assertEquals('z', filled(types(), "letters", List.of('z')).getValueAsChar(0));
        assertEquals(1L << 40, filled(types(), "int64s", List.of(1L << 40)).getValueAsInt64(0));
        assertEquals(0.1f, filled(types(), "float32s", List.of(0.1f)).getValueAsFloat32(0));
        assertEquals(0.1, filled(types(), "float64s", List.of(0.1)).getValueAsFloat64(0));
        assertEquals("IBM", filled(types(), "texts", List.of("IBM")).getValueAsString(0));
        Datetime time = filled(types(), "datetimes", List.of(TIME)).getValueAsDatetime(0);
        assertEquals(List.of(2021, 6, 15, 12, 34, 56), List.of(time.year(), time.month(), time.dayOfMonth(), time.hour(),
                time.minute(), time.second()));
    }

    @Test
    public void anIntegerTooWideForTheElementIsRefused() {
        IllegalArgumentException e = refused(refdata("HistoricalDataRequest"), "maxDataPoints", 5_000_000_000L);
        assertNames(e, "maxDataPoints");
        assertTrue(e.getMessage().contains("5000000000"), e.getMessage());
    }

    @Test
    public void aFractionIsRefusedByAnIntegerElement() {
        assertNames(refused(refdata("IntradayBarRequest"), "interval", 1.5), "interval");
        assertNames(refused(types(), "int64", 2.0f), "int64");
    }

    @Test
    public void aNumberIsWrittenToAFloatingPointElement() {
        assertEquals(1.5, filled(types(), "float64", 1.5f).getValueAsFloat64());
        assertEquals(3.0, filled(types(), "float64", 3).getValueAsFloat64());
        assertEquals(2.5f, filled(types(), "float32", 2.5).getValueAsFloat32());
        assertEquals(4f, filled(types(), "float32", 4L).getValueAsFloat32());
    }

    @Test
    public void aNumberThatIsNotFiniteIsRefused() {
        assertNames(refused(types(), "float64", Double.NaN), "float64");
        assertNames(refused(types(), "text", Double.POSITIVE_INFINITY), "text");
    }

    /**
     * A string element takes text: a number as its plain decimal digits, never in scientific notation.
     */
    @Test
    public void aStringElementTakesTheTextOfAScalar() {
        assertEquals("IBM", filled(types(), "text", "IBM").getValueAsString());
        assertEquals("x", filled(types(), "text", 'x').getValueAsString());
        assertEquals("true", filled(types(), "text", true).getValueAsString());
        assertEquals("5", filled(types(), "text", 5).getValueAsString());
        assertEquals("1.5", filled(types(), "text", 1.5f).getValueAsString());
        assertEquals("100000000000000000000", filled(types(), "text", 1e20).getValueAsString());
        assertEquals("0.0001", filled(types(), "text", 1e-4).getValueAsString());
        assertEquals("BID", filled(types(), "text", TickType.BID).getValueAsString());
        assertEquals("20210615", filled(types(), "text", DATE).getValueAsString());
    }

    @Test
    public void aBooleanOrACharacterElementTakesOnlyItsOwnKind() {
        assertTrue(filled(types(), "flag", true).getValueAsBool());
        assertEquals('y', filled(types(), "letter", 'y').getValueAsChar());
        assertNames(refused(refdata("HistoricalDataRequest"), "returnEids", 1), "returnEids");
        assertNames(refused(types(), "letter", 7), "letter");
    }

    @Test
    public void anEnumerationTakesOneOfItsValuesByName() {
        assertEquals("WEEKLY", filled(refdata("HistoricalDataRequest"), "periodicitySelection", "WEEKLY").getValueAsString());
        assertEquals("GREEN", filled(types(), "colour", Colour.GREEN).getValueAsString());
    }

    private enum Colour { GREEN, BLUE }

    @Test
    public void aValueOutsideAnEnumerationIsRefusedWithTheValuesItTakes() {
        IllegalArgumentException e = refused(types(), "colour", Colour.BLUE);
        assertNames(e, "colour");
        assertTrue(e.getMessage().contains("BLUE") && e.getMessage().contains("RED, GREEN"), e.getMessage());
        assertNames(refused(refdata("HistoricalDataRequest"), "periodicitySelection", 3), "periodicitySelection");
    }

    // ---- shape ----------------------------------------------------------------------------------------------------

    @Test
    public void aMapFillsASequenceAndAListOfMapsAnArrayOfSequences() {
        Request request = refdata("HistoricalDataRequest");
        Requests.fill(request.asElement(), Map.of(
                "calendarOverridesInfo", Map.of("calendarOverrides", List.of("US", "GB"), "calendarOverridesOperation", "CDR_AND"),
                "overrides", List.of(Map.of("fieldId", "BEST_FPERIOD_OVERRIDE", "value", "1FY"))));
        Element info = request.asElement().getElement(Name.getName("calendarOverridesInfo"));
        assertEquals("GB", info.getElement(Name.getName("calendarOverrides")).getValueAsString(1));
        assertEquals("CDR_AND", info.getElement(Name.getName("calendarOverridesOperation")).getValueAsString());
        Element override = request.asElement().getElement(Name.getName("overrides")).getValueAsElement(0);
        assertEquals("1FY", override.getElementAsString(Name.getName("value")));
    }

    @Test
    public void aMapOfOneNameChoosesTheAlternativeOfAChoice() {
        Element label = filled(types(), "either", Map.of("label", 7)).getChoice();
        assertEquals("label", label.name().toString());
        assertEquals("7", label.getValueAsString());
        Element pair = filled(types(), "either", Map.of("pair", Map.of("key", "k", "count", 3L))).getChoice();
        assertEquals(3, pair.getElementAsInt32(Name.getName("count")));
    }

    @Test
    public void aShapeTheElementDoesNotHaveIsRefusedNamingIt() {
        assertNames(refused(refdata("HistoricalDataRequest"), "securities", "IBM US Equity"), "securities");
        assertNames(refused(refdata("HistoricalDataRequest"), "returnEids", List.of(true)), "returnEids");
        assertNames(refused(refdata("HistoricalDataRequest"), "calendarOverridesInfo", "US"), "calendarOverridesInfo");
        assertNames(refused(refdata("HistoricalDataRequest"), "currency", Map.of("code", "EUR")), "currency");
        assertNames(refused(types(), "pairs", List.of("a")), "pairs[0]");
        assertNames(refused(types(), "int32s", List.of(Map.of("key", "a"))), "int32s[0]");
    }

    @Test
    public void anElementTheRequestDoesNotHaveIsRefusedNamingIt() {
        IllegalArgumentException e = refused(refdata("HistoricalDataRequest"), "maxPoints", 5);
        assertNames(e, "maxPoints");
        assertTrue(e.getMessage().contains("HistoricalDataRequest"), e.getMessage());
        assertNames(refused(types(), "pair", Map.of("kee", "a")), "pair.kee");
    }

    /**
     * A value no element can be written from is refused, naming the element, instead of going out as its
     * {@code toString()}: an array, a list inside a list, an {@code Optional}, a date and time with no zone, a
     * duration, and a null value or item.
     */
    @Test
    public void aValueNoElementTakesIsRefusedNamingTheElement() {
        List<Object> refused = new ArrayList<>(List.of(new String[] {"a"}, new int[] {1}, Optional.of("a"),
                LocalDateTime.of(2026, 1, 2, 3, 4), Duration.ZERO));
        refused.add(null);
        for (Object value : refused) assertNames(refused(types(), "text", value), "text");
        assertNames(refused(refdata("HistoricalDataRequest"), "securities", List.of(List.of("a"))), "securities[0]");
        assertNames(refused(refdata("HistoricalDataRequest"), "securities", Arrays.asList("a", null)), "securities[1]");
    }

    // ---- the option types' own values -----------------------------------------------------------------------------

    /**
     * Every constant of every option enum is a value Bloomberg's definition of the request takes.
     */
    @Test
    public void everyOptionConstantIsAValueOfItsElement() {
        History history = History.between(DATE, DATE);
        List<History> histories = new ArrayList<>();
        for (History.Periodicity p : History.Periodicity.values()) histories.add(history.periodicity(p));
        for (History.PeriodAdjustment a : History.PeriodAdjustment.values()) histories.add(history.periodAdjustment(a));
        for (History.Fill f : History.Fill.values()) histories.add(history.fill(f));
        for (History.Days d : History.Days.values()) histories.add(history.days(d));
        for (History h : histories) {
            Request request = refdata("HistoricalDataRequest");
            Requests.history(request, List.of("IBM US Equity"), List.of(Fields.PX_LAST), h, Map.of());
            assertEquals(h.periodicity().name(), request.asElement().getElementAsString(Name.getName("periodicitySelection")));
            assertEquals(h.periodAdjustment().name(), request.asElement().getElementAsString(Name.getName("periodicityAdjustment")));
            assertEquals(h.fill().name(), request.asElement().getElementAsString(Name.getName("nonTradingDayFillMethod")));
            assertEquals(h.days().name(), request.asElement().getElementAsString(Name.getName("nonTradingDayFillOption")));
        }
        for (Bars.EventType type : Bars.EventType.values()) {
            Request request = refdata("IntradayBarRequest");
            Requests.bars(request, "IBM US Equity", Bars.between(TIME, TIME, Duration.ofMinutes(1)).eventType(type));
            assertEquals(type.name(), request.asElement().getElementAsString(Name.getName("eventType")));
        }
        List<TickType> requestable = Arrays.stream(TickType.values()).filter(t -> t != TickType.OTHER).toList();
        Request request = refdata("IntradayTickRequest");
        Requests.ticks(request, "IBM US Equity", Ticks.between(TIME, TIME, requestable));
        Element types = request.asElement().getElement(Name.getName("eventTypes"));
        List<String> sent = new ArrayList<>();
        for (int i = 0; i < types.numValues(); i++) sent.add(types.getValueAsString(i));
        assertEquals(requestable.stream().map(Enum::name).toList(), sent);
    }

    /**
     * The check above can fail: a request built from Bloomberg's definition refuses a value its enumeration lacks.
     */
    @Test
    public void aRequestFromTheDefinitionRefusesAnUnknownEnumerationValue() {
        Request request = refdata("IntradayBarRequest");
        assertThrows(RuntimeException.class, () -> request.set(Name.getName("eventType"), "MID"));
    }

    /**
     * A finite number too large for a 32-bit float would be sent as infinity.
     */
    @Test
    public void aNumberTooLargeForAFloat32ElementIsRefused() {
        IllegalArgumentException e = refused(types(), "float32", 1e39);
        assertNames(e, "float32");
        assertNames(refused(types(), "float32s", List.of(1e39)), "float32s[0]");
        assertEquals(Float.MAX_VALUE, filled(types(), "float32", (double) Float.MAX_VALUE).getValueAsFloat32());
    }

    /**
     * A choice holds one of its alternatives: a map naming several would send only the last.
     */
    @Test
    public void aChoiceGivenSeveralAlternativesIsRefused() {
        Map<String, Object> both = new java.util.LinkedHashMap<>();
        both.put("label", "a");
        both.put("pair", Map.of("key", "k"));
        IllegalArgumentException e = refused(types(), "either", both);
        assertNames(e, "either");
        assertTrue(e.getMessage().contains("label") && e.getMessage().contains("pair"), e.getMessage());
    }

    /**
     * Bloomberg's dates run from year 1 to year 9999, as the typed options check; a date outside them is refused
     * naming the element, rather than sent as another date or failing outside the library.
     */
    @Test
    public void aDateOutsideTheYearsBloombergTakesIsRefused() {
        OffsetDateTime beforeOurEra = OffsetDateTime.of(-5, 6, 15, 12, 0, 0, 0, ZoneOffset.UTC);
        assertNames(refused(types(), "datetime", beforeOurEra), "datetime");
        assertNames(refused(refdata("IntradayBarRequest"), "startDateTime", Instant.MAX), "startDateTime");
        assertNames(refused(refdata("IntradayBarRequest"), "startDateTime", Instant.parse("+10000-01-01T00:00:00Z")),
                "startDateTime");
        assertNames(refused(types(), "date", LocalDate.of(0, 1, 1)), "date");
        assertNames(refused(types(), "datetimes", List.of(LocalDate.of(10_000, 1, 1))), "datetimes[0]");
        assertNames(refused(refdata("HistoricalDataRequest"), "startDate", LocalDate.of(-1, 1, 1)), "startDate");
        Datetime first = filled(types(), "datetime", Instant.parse("0001-01-01T00:00:00Z")).getValueAsDatetime();
        assertEquals(1, first.year());
    }
}
