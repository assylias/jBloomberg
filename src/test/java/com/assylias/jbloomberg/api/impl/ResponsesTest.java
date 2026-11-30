package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.Bar;
import com.assylias.jbloomberg.api.BloombergException;
import com.assylias.jbloomberg.api.DataError;
import com.assylias.jbloomberg.api.Field;
import com.assylias.jbloomberg.api.FieldError;
import com.assylias.jbloomberg.api.Missing;
import com.assylias.jbloomberg.api.RequestException;
import com.assylias.jbloomberg.api.Result;
import com.bloomberglp.blpapi.Datetime;
import com.bloomberglp.blpapi.Element;
import com.bloomberglp.blpapi.Name;
import com.bloomberglp.blpapi.Schema;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * What the response readers do with an element no recording holds and the test double cannot carry: a null element,
 * a date time that is not one, a bar value that is not a number. The elements are stand-ins built with Mockito, as in
 * {@link ValuesTest}, because blpapi's schemas refuse such values.
 */
@Tag("unit")
public class ResponsesTest {

    private static final Field<Double> PX_LAST = Field.of("PX_LAST", Double.class);
    private static final Field<LocalDate> LAST_UPDATE = Field.of("LAST_UPDATE", LocalDate.class);

    private static Element element(String name, Schema.Datatype datatype) {
        Element e = mock(Element.class);
        when(e.name()).thenReturn(Name.getName(name));
        when(e.datatype()).thenReturn(datatype);
        return e;
    }

    private static Element price(double value) {
        Element e = element("PX_LAST", Schema.Datatype.FLOAT64);
        when(e.getValueAsFloat64()).thenReturn(value);
        return e;
    }

    private static Element date(String name, Datetime value) {
        Element e = element(name, Schema.Datatype.DATE);
        when(e.getValueAsDatetime()).thenReturn(value);
        return e;
    }

    private static Element fieldData(Element... elements) {
        Element fieldData = mock(Element.class);
        when(fieldData.numElements()).thenReturn(elements.length);
        for (int i = 0; i < elements.length; i++) when(fieldData.getElement(i)).thenReturn(elements[i]);
        return fieldData;
    }

    @Test
    public void aNullElementIsNoValue() {
        Element nullPrice = element("PX_LAST", Schema.Datatype.FLOAT64);
        when(nullPrice.isNull()).thenReturn(true);
        List<DataError> errors = new ArrayList<>();

        Map<Field<?>, Object> values = Responses.values(fieldData(nullPrice), List.of(PX_LAST), "X", Set.of(), errors);

        assertEquals(Map.of(), values);
        assertEquals(List.of(), errors);
    }

    /**
     * A date time with month 0 is an error on its field; the other fields of the security are read.
     */
    @Test
    public void aValueTheLibraryCannotReadCostsOnlyItsField() {
        List<DataError> errors = new ArrayList<>();

        Map<Field<?>, Object> values = Responses.values(fieldData(price(1.5), date("LAST_UPDATE", new Datetime(2022, 0, 0))),
                List.of(PX_LAST, LAST_UPDATE), "X", Set.of(), errors);

        assertEquals(Map.of(PX_LAST, 1.5), values);
        assertEquals(1, errors.size(), errors.toString());
        FieldError error = (FieldError) errors.get(0);
        assertEquals(LAST_UPDATE, error.field());
        assertEquals("BAD_RESPONSE", error.category());
    }

    private static Element historicalResponse(Element... rows) {
        Element array = mock(Element.class);
        when(array.numValues()).thenReturn(rows.length);
        for (int i = 0; i < rows.length; i++) when(array.getValueAsElement(i)).thenReturn(rows[i]);
        Element securityData = mock(Element.class);
        when(securityData.getElementAsString(Responses.SECURITY)).thenReturn("X");
        when(securityData.hasElement(Responses.FIELD_DATA, true)).thenReturn(true);
        when(securityData.getElement(Responses.FIELD_DATA)).thenReturn(array);
        Element response = mock(Element.class);
        when(response.hasElement(Responses.SECURITY_DATA, true)).thenReturn(true);
        when(response.getElement(Responses.SECURITY_DATA)).thenReturn(securityData);
        return response;
    }

    private static Element row(Datetime date, String spelling, Element... values) {
        Element dateElement = date("date", date);
        Element[] elements = new Element[values.length + 1];
        elements[0] = dateElement;
        System.arraycopy(values, 0, elements, 1, values.length);
        Element row = fieldData(elements);
        when(row.hasElement(Responses.DATE, true)).thenReturn(true);
        when(row.getElement(Responses.DATE)).thenReturn(dateElement);
        when(row.getElementAsString(Responses.DATE)).thenReturn(spelling);
        return row;
    }

    /**
     * A row whose date cannot be read is an error on the fields asked for, not a row dropped without a word.
     */
    @Test
    public void aHistoricalRowWithoutAReadableDateIsAnError() {
        Datetime yearOnly = new Datetime();
        yearOnly.setYear(2022);
        Parsers.Historical parser = new Parsers.Historical(List.of(PX_LAST));

        parser.add(historicalResponse(row(new Datetime(2022, 3, 29), "2022-03-29", price(1.0)),
                row(yearOnly, "2022", price(2.0))));

        Result<Map<String, NavigableMap<LocalDate, Double>>> result = parser.result(PX_LAST);
        assertEquals(Map.of(LocalDate.of(2022, 3, 29), 1.0), result.value().get("X"));
        assertEquals(1, result.fieldErrors().size(), result.errors().toString());
        assertEquals("BAD_RESPONSE", result.fieldErrors().get(0).category());
    }

    @Test
    public void aNullHistoricalValueIsNoValue() {
        Element nullPrice = element("PX_LAST", Schema.Datatype.FLOAT64);
        when(nullPrice.isNull()).thenReturn(true);
        Parsers.Historical parser = new Parsers.Historical(List.of(PX_LAST));

        parser.add(historicalResponse(row(new Datetime(2022, 3, 29), "2022-03-29", nullPrice)));

        Result<Map<String, NavigableMap<LocalDate, Double>>> result = parser.result(PX_LAST);
        assertEquals(Map.of(), result.value().get("X"));
        assertEquals(List.of(), result.errors());
    }

    private static Element barResponse(Element bar) {
        Element array = mock(Element.class);
        when(array.numValues()).thenReturn(1);
        when(array.getValueAsElement(0)).thenReturn(bar);
        Element barData = mock(Element.class);
        when(barData.hasElement(Name.getName("barTickData"), true)).thenReturn(true);
        when(barData.getElement(Name.getName("barTickData"))).thenReturn(array);
        Element response = mock(Element.class);
        when(response.hasElement(Name.getName("barData"), true)).thenReturn(true);
        when(response.getElement(Name.getName("barData"))).thenReturn(barData);
        return response;
    }

    private static Element bar(Map<String, Element> values) {
        Element bar = mock(Element.class);
        when(bar.name()).thenReturn(Name.getName("barTickData"));
        when(bar.hasElement(any(Name.class), anyBoolean())).thenReturn(false);
        values.forEach((name, value) -> {
            when(bar.hasElement(Name.getName(name), true)).thenReturn(true);
            when(bar.getElement(Name.getName(name))).thenReturn(value);
        });
        return bar;
    }

    private static Element time() {
        Element e = element("time", Schema.Datatype.DATETIME);
        when(e.getValueAsDatetime()).thenReturn(new Datetime(2022, 3, 29, 10, 0, 0, 0));
        return e;
    }

    @Test
    public void aBarValueLeftOutIsNotANumberOrZero() {
        Parsers.Bars parser = new Parsers.Bars("X");
        parser.add(barResponse(bar(Map.of("time", time()))));

        Bar bar = parser.result().value().get(0);
        assertTrue(Double.isNaN(bar.open()));
        assertEquals(0L, bar.volume());
        assertEquals(0, bar.numEvents());
    }

    @Test
    public void aBarValueThatIsNotANumberIsABadResponse() {
        Element open = element("open", Schema.Datatype.STRING);
        when(open.getValueAsString()).thenReturn("abc");
        Parsers.Bars parser = new Parsers.Bars("X");

        RequestException e = assertThrows(RequestException.class,
                () -> parser.add(barResponse(bar(Map.of("time", time(), "open", open)))));
        assertEquals("BAD_RESPONSE", e.category());
    }

    @Test
    public void aBarCountThatIsNotAWholeNumberIsABadResponse() {
        Element volume = element("volume", Schema.Datatype.FLOAT64);
        when(volume.getValueAsFloat64()).thenReturn(1.5);
        Parsers.Bars parser = new Parsers.Bars("X");

        RequestException e = assertThrows(RequestException.class,
                () -> parser.add(barResponse(bar(Map.of("time", time(), "volume", volume)))));
        assertEquals("BAD_RESPONSE", e.category());
        assertInstanceOf(BloombergException.class, e.getCause(), "why it could not be read");
    }

    record Volume(long volume) {}

    @Test
    public void aBarRecordValueThatIsNotAWholeNumberIsABadResponseThatSaysWhy() {
        Element volume = element("volume", Schema.Datatype.FLOAT64);
        when(volume.getValueAsFloat64()).thenReturn(1.5);

        RequestException e = assertThrows(RequestException.class, () -> Records.ByElement.of(Volume.class)
                .read(bar(Map.of("time", time(), "volume", volume)), "X", Missing.FAIL));
        assertEquals("BAD_RESPONSE", e.category());
        assertInstanceOf(BloombergException.class, e.getCause(), "why it could not be read");
    }

    @Test
    public void aBarTimeThatIsNotOneIsABadResponse() {
        Element time = element("time", Schema.Datatype.DATETIME);
        when(time.getValueAsDatetime()).thenReturn(new Datetime(2022, 0, 0, 10, 0, 0, 0));
        Parsers.Bars parser = new Parsers.Bars("X");

        RequestException e = assertThrows(RequestException.class,
                () -> parser.add(barResponse(bar(Map.of("time", time)))));
        assertEquals("BAD_RESPONSE", e.category());
        assertInstanceOf(DateTimeException.class, e.getCause(), "why it could not be read");
    }
}
