package com.assylias.jbloomberg.api.impl;

import com.bloomberglp.blpapi.Datetime;
import com.bloomberglp.blpapi.Element;
import com.bloomberglp.blpapi.InvalidConversionException;
import com.bloomberglp.blpapi.Name;
import com.bloomberglp.blpapi.NotFoundException;
import com.bloomberglp.blpapi.Schema;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.StringWriter;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static com.assylias.jbloomberg.api.impl.RecordedElement.array;
import static com.assylias.jbloomberg.api.impl.RecordedElement.bool;
import static com.assylias.jbloomberg.api.impl.RecordedElement.character;
import static com.assylias.jbloomberg.api.impl.RecordedElement.date;
import static com.assylias.jbloomberg.api.impl.RecordedElement.datetime;
import static com.assylias.jbloomberg.api.impl.RecordedElement.enumeration;
import static com.assylias.jbloomberg.api.impl.RecordedElement.float32;
import static com.assylias.jbloomberg.api.impl.RecordedElement.float64;
import static com.assylias.jbloomberg.api.impl.RecordedElement.int32;
import static com.assylias.jbloomberg.api.impl.RecordedElement.int64;
import static com.assylias.jbloomberg.api.impl.RecordedElement.nullArray;
import static com.assylias.jbloomberg.api.impl.RecordedElement.nullSequence;
import static com.assylias.jbloomberg.api.impl.RecordedElement.nullValue;
import static com.assylias.jbloomberg.api.impl.RecordedElement.sequence;
import static com.assylias.jbloomberg.api.impl.RecordedElement.string;
import static com.assylias.jbloomberg.api.impl.RecordedElement.time;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link RecordedElement} against blpapi's accessor contract: the reads, conversions, errors and printing of the real
 * element, on trees built in code.
 */
@Tag("unit")
@SuppressWarnings("deprecation")
public class RecordedElementTest {

    // ---- scalars --------------------------------------------------------------------------------------------------

    @Test
    public void scalar_answersItsAccessorWithAndWithoutAnIndex() {
        RecordedElement e = float64("PX_LAST", 150.5);

        assertEquals(Name.getName("PX_LAST"), e.name());
        assertEquals(Schema.Datatype.FLOAT64, e.datatype());
        assertFalse(e.isArray());
        assertFalse(e.isNull());
        assertEquals(1, e.numValues());
        assertEquals(0, e.numElements());
        assertEquals(150.5, e.getValueAsFloat64());
        assertEquals(150.5, e.getValueAsFloat64(0));
        assertEquals("150.5", e.getValueAsString());

        IndexOutOfBoundsException x = assertThrows(IndexOutOfBoundsException.class, () -> e.getValueAsFloat64(1));
        assertEquals("Invalid index: 1 numValues = 1", x.getMessage());
    }

    @Test
    public void scalar_ofEachDatatype() {
        assertTrue(bool("b", true).getValueAsBool());
        assertEquals('c', character("c", 'c').getValueAsChar());
        assertEquals(7, int32("i", 7).getValueAsInt32());
        assertEquals(7L, int64("l", 7L).getValueAsInt64());
        assertEquals(1.5f, float32("f", 1.5f).getValueAsFloat32());
        assertEquals(1.5, float64("d", 1.5).getValueAsFloat64());
        assertEquals("IBM", string("s", "IBM").getValueAsString());

        assertEquals(Schema.Datatype.BOOL, bool("b", true).datatype());
        assertEquals(Schema.Datatype.CHAR, character("c", 'c').datatype());
        assertEquals(Schema.Datatype.INT32, int32("i", 7).datatype());
        assertEquals(Schema.Datatype.INT64, int64("l", 7L).datatype());
        assertEquals(Schema.Datatype.FLOAT32, float32("f", 1.5f).datatype());
        assertEquals(Schema.Datatype.STRING, string("s", "IBM").datatype());
    }

    /**
     * The conversions the real element allows, and those it refuses: an INT32 widens to every larger type, a
     * FLOAT64 narrows to an INT32 if it fits, an INT64 never does, and every scalar reads as a string.
     */
    @Test
    public void scalar_convertsAsTheRealElementDoes() {
        RecordedElement i = int32("i", 7);
        assertEquals(7L, i.getValueAsInt64());
        assertEquals(7f, i.getValueAsFloat32());
        assertEquals(7d, i.getValueAsFloat64());
        assertEquals("7", i.getValueAsString());

        RecordedElement d = float64("d", 7.9);
        assertEquals(7, d.getValueAsInt32());
        assertEquals(7L, d.getValueAsInt64());
        assertThrows(InvalidConversionException.class, () -> float64("d", 1e10).getValueAsInt32());
        assertThrows(InvalidConversionException.class, () -> int64("l", 7L).getValueAsInt32());

        assertTrue(character("c", 'Y').getValueAsBool());
        assertEquals('T', bool("b", true).getValueAsChar());
        assertEquals("true", bool("b", true).getValueAsString());
        assertEquals("c", character("c", 'c').getValueAsString());

        RecordedElement s = string("s", "7");
        InvalidConversionException x = assertThrows(InvalidConversionException.class, s::getValueAsInt32);
        assertEquals("Cannot convert STRING to Int32", x.getMessage());
        assertThrows(InvalidConversionException.class, s::getValueAsInt64);
        assertThrows(InvalidConversionException.class, s::getValueAsFloat32);
        assertThrows(InvalidConversionException.class, s::getValueAsFloat64);
        assertThrows(InvalidConversionException.class, s::getValueAsBool);
        assertThrows(InvalidConversionException.class, s::getValueAsChar);
        assertThrows(InvalidConversionException.class, s::getValueAsDatetime);
        assertThrows(InvalidConversionException.class, s::getValueAsName);
        assertThrows(InvalidConversionException.class, s::getValueAsElement);
    }

    @Test
    public void enumeration_isReadAsItsConstant_andNeverPrintsAsTheBareValue() {
        RecordedElement type = enumeration("type", "TRADE");

        assertEquals(Schema.Datatype.ENUMERATION, type.datatype());
        assertEquals("TRADE", type.getValueAsString());
        assertEquals(Name.getName("TRADE"), type.getValueAsName());
        assertEquals("TRADE", Values.GMT.of(type));

        assertEquals("type = TRADE\n", type.toString());
        assertNotEquals("TRADE", type.toString());
    }

    @Test
    public void dates_keepTheirParts() {
        Datetime dateOnly = new Datetime(2017, 1, 3);
        Datetime timeOnly = new Datetime(13, 5, 7, 0);
        Datetime both = new Datetime(2017, 1, 3, 13, 5, 7, 0);
        both.setTimezoneOffsetMinutes(60);
        RecordedElement d = date("d", dateOnly);
        RecordedElement t = time("t", timeOnly);
        RecordedElement dt = datetime("dt", both);

        assertEquals(Schema.Datatype.DATE, d.datatype());
        assertEquals(Schema.Datatype.TIME, t.datatype());
        assertEquals(Schema.Datatype.DATETIME, dt.datatype());
        assertEquals(dateOnly, d.getValueAsDatetime());
        assertEquals(timeOnly, t.getValueAsDatetime(0));
        assertEquals(both, dt.getValueAsDatetime());
        assertTrue(d.getValueAsDatetime().hasParts(Datetime.DATE));
        assertFalse(d.getValueAsDatetime().hasParts(Datetime.TIME));
        assertFalse(t.getValueAsDatetime().hasParts(Datetime.DATE));
        assertTrue(t.getValueAsDatetime().hasParts(Datetime.TIME));
        assertTrue(dt.getValueAsDatetime().hasParts(Datetime.DATE | Datetime.TIME | Datetime.TIME_ZONE_OFFSET));
        assertEquals(60, dt.getValueAsDatetime().timezoneOffsetMinutes());

        assertEquals(LocalDate.of(2017, 1, 3), Values.GMT.of(d));
        assertEquals(OffsetTime.of(13, 5, 7, 0, ZoneOffset.UTC), Values.GMT.of(t));
        assertEquals(OffsetDateTime.of(2017, 1, 3, 13, 5, 7, 0, ZoneOffset.ofHours(1)), Values.GMT.of(dt));

        assertEquals("d = 2017-01-03\n", d.toString());
        assertEquals("t = 13:05:07.000\n", t.toString());
        assertEquals("dt = 2017-01-03T13:05:07.000+01:00\n", dt.toString());
    }

    /**
     * What the element hands out is a copy: a caller cannot change a recording through it.
     */
    @Test
    public void dates_areHandedOutAsCopies() {
        Datetime value = new Datetime(2017, 1, 3);
        RecordedElement d = date("d", value);

        value.setYear(2000);
        d.getValueAsDatetime().setYear(1999);

        assertEquals(2017, d.getValueAsDatetime().year());
    }

    @Test
    public void nullValue_hasADatatypeAndNoValue() {
        RecordedElement e = nullValue("PX_VOLUME", Schema.Datatype.FLOAT64);

        assertTrue(e.isNull());
        assertEquals(Schema.Datatype.FLOAT64, e.datatype());
        assertEquals(0, e.numValues());
        IndexOutOfBoundsException x = assertThrows(IndexOutOfBoundsException.class, e::getValueAsFloat64);
        assertEquals("Invalid index: 0 numValues = 0", x.getMessage());
        assertThrows(IndexOutOfBoundsException.class, e::getValueAsString);
        assertEquals("PX_VOLUME = \n", e.toString());

        RecordedElement fieldData = sequence("fieldData").with(e);
        assertTrue(fieldData.hasElement("PX_VOLUME"));
        assertTrue(fieldData.hasElement(Name.getName("PX_VOLUME")));
        assertFalse(fieldData.hasElement("PX_VOLUME", true));
        assertFalse(fieldData.hasElement(Name.getName("PX_VOLUME"), true));
        assertSame(e, fieldData.getElement("PX_VOLUME"));

        assertThrows(IllegalArgumentException.class, () -> nullValue("x", Schema.Datatype.SEQUENCE));
    }

    /**
     * Bloomberg sends a complex element with nothing in it, as the market data service does for a part it has none
     * of: a sequence that is null, has no children and holds no value.
     */
    @Test
    public void nullSequence_hasADatatypeAndNothingInIt() {
        RecordedElement publishing = nullSequence("publishing", Schema.Datatype.SEQUENCE);

        assertTrue(publishing.isNull());
        assertFalse(publishing.isArray());
        assertEquals(Schema.Datatype.SEQUENCE, publishing.datatype());
        assertEquals(0, publishing.numElements());
        assertEquals(0, publishing.numValues());
        assertFalse(publishing.hasElement("operations"));
        assertThrows(NotFoundException.class, () -> publishing.getElement(0));
        assertThrows(NotFoundException.class, () -> publishing.getElement("operations"));
        assertThrows(IndexOutOfBoundsException.class, publishing::getValueAsElement);
        assertThrows(IllegalStateException.class, () -> publishing.with(string("operations", "x")));
        assertEquals("publishing = {\n}\n", publishing.toString());

        RecordedElement servicePart = sequence("servicePart").with(publishing);
        assertTrue(servicePart.hasElement("publishing"));
        assertTrue(servicePart.hasElement(Name.getName("publishing")));
        assertFalse(servicePart.hasElement("publishing", true));
        assertFalse(servicePart.hasElement(Name.getName("publishing"), true));
        assertSame(publishing, servicePart.getElement("publishing"));

        assertTrue(nullSequence("body", Schema.Datatype.CHOICE).isNull());
        assertThrows(IllegalArgumentException.class, () -> nullSequence("x", Schema.Datatype.STRING));
    }

    /**
     * An array Bloomberg sends as null: the datatype its values would have, and no values.
     */
    @Test
    public void nullArray_hasADatatypeAndNoValues() {
        RecordedElement rows = nullArray("securityData", Schema.Datatype.SEQUENCE);

        assertTrue(rows.isNull());
        assertTrue(rows.isArray());
        assertEquals(Schema.Datatype.SEQUENCE, rows.datatype());
        assertEquals(0, rows.numValues());
        assertEquals(0, rows.numElements());
        assertThrows(IndexOutOfBoundsException.class, () -> rows.getValueAsElement(0));
        assertThrows(IllegalStateException.class, () -> rows.add(sequence("securityData")));
        assertEquals("securityData[] = {\n}\n", rows.toString());

        RecordedElement eids = nullArray("eidData", Schema.Datatype.INT32);
        assertTrue(eids.isNull());
        assertEquals(0, eids.numValues());
        assertThrows(IllegalStateException.class, () -> eids.appendValue("x"));
    }

    // ---- sequences ------------------------------------------------------------------------------------------------

    @Test
    public void sequence_answersItsChildrenByIndexAndByName() {
        RecordedElement error = sequence("securityError")
                .with(string("category", "BAD_SEC"))
                .with(int32("code", 15))
                .with(string("message", "Unknown/Invalid Security"));
        Name code = Name.getName("code");

        assertEquals(Schema.Datatype.SEQUENCE, error.datatype());
        assertFalse(error.isArray());
        assertFalse(error.isNull());
        assertEquals(3, error.numElements());
        assertEquals(1, error.numValues());

        assertEquals("code", error.getElement(1).name().toString());
        assertSame(error.getElement("code"), error.getElement(code));
        assertSame(error.getElement("code"), error.getElement(1));
        assertTrue(error.hasElement("code"));
        assertTrue(error.hasElement(code));
        assertTrue(error.hasElement("code", true));
        assertTrue(error.hasElement(code, true));
        assertFalse(error.hasElement("subcategory"));
        assertFalse(error.hasElement(Name.getName("subcategory"), false));

        assertEquals("BAD_SEC", error.getElementAsString("category"));
        assertEquals("BAD_SEC", error.getElementAsString(Name.getName("category")));
        assertEquals(15, error.getElementAsInt32("code"));
        assertEquals(15, error.getElementAsInt32(code));
        assertEquals("15", error.getElementAsString("code"));

        assertEquals(Map.of("category", "BAD_SEC", "code", 15, "message", "Unknown/Invalid Security"), Values.GMT.of(error));
    }

    @Test
    public void sequence_replacesAChildOfTheSameNameInPlace() {
        RecordedElement error = sequence("securityError").with(string("category", "BAD_SEC")).with(int32("code", 15));

        error.with(int32("code", 16));

        assertEquals(2, error.numElements());
        assertEquals(16, error.getElementAsInt32("code"));
        assertEquals("code", error.getElement(1).name().toString());
    }

    @Test
    public void sequence_missingChildIsNotFound() {
        RecordedElement error = sequence("securityError").with(string("category", "BAD_SEC"));

        NotFoundException x = assertThrows(NotFoundException.class, () -> error.getElement("subcategory"));
        assertEquals("subcategory not found in: securityError", x.getMessage());
        assertThrows(NotFoundException.class, () -> error.getElement(Name.getName("subcategory")));
        assertThrows(NotFoundException.class, () -> error.getElementAsString("subcategory"));
        assertThrows(NotFoundException.class, () -> error.getElementAsInt32(Name.getName("subcategory")));
        assertThrows(NotFoundException.class, () -> error.getElement(1));
        assertThrows(NotFoundException.class, () -> error.getElement(-1));
    }

    @Test
    public void sequence_isNotAValue() {
        RecordedElement error = sequence("securityError").with(string("category", "BAD_SEC"));

        InvalidConversionException x = assertThrows(InvalidConversionException.class, error::getValueAsString);
        assertEquals("Cannot convert SEQUENCE to String", x.getMessage());
        assertThrows(InvalidConversionException.class, error::getValueAsInt32);
    }

    @Test
    public void scalar_hasNoChildren() {
        RecordedElement e = string("security", "IBM US Equity");

        assertEquals(0, e.numElements());
        assertFalse(e.hasElement("x"));
        assertFalse(e.hasElement(Name.getName("x"), true));
        assertThrows(NotFoundException.class, () -> e.getElement("x"));
        assertThrows(UnsupportedOperationException.class, () -> e.getElement(0));
        assertThrows(IllegalStateException.class, () -> e.with(string("x", "y")));
    }

    // ---- arrays ---------------------------------------------------------------------------------------------------

    @Test
    public void array_ofSequences() {
        RecordedElement rows = array("securityData")
                .add(sequence("securityData").with(string("security", "IBM US Equity")))
                .add(sequence("securityData").with(string("security", "MSFT US Equity")));

        assertTrue(rows.isArray());
        assertEquals(Schema.Datatype.SEQUENCE, rows.datatype());
        assertFalse(rows.isNull());
        assertEquals(2, rows.numValues());
        assertEquals(0, rows.numElements());
        assertEquals("MSFT US Equity", rows.getValueAsElement(1).getElementAsString("security"));
        assertSame(rows.getValueAsElement(0), rows.getValueAsElement());

        IndexOutOfBoundsException x = assertThrows(IndexOutOfBoundsException.class, () -> rows.getValueAsElement(2));
        assertEquals("Invalid index: 2 numValues = 2", x.getMessage());
        assertThrows(InvalidConversionException.class, () -> rows.getValueAsString(0));
        assertFalse(rows.hasElement("securityData"));
        assertThrows(NotFoundException.class, () -> rows.getElement("securityData"));
        assertThrows(IllegalArgumentException.class, () -> rows.add(string("securityData", "x")));

        assertEquals(List.of(Map.of("security", "IBM US Equity"), Map.of("security", "MSFT US Equity")), Values.GMT.of(rows));
    }

    @Test
    public void array_ofScalars() {
        RecordedElement eids = array("eidData", Schema.Datatype.INT32)
                .add(int32("eidData", 14005))
                .add(int32("eidData", 14006));

        assertTrue(eids.isArray());
        assertEquals(Schema.Datatype.INT32, eids.datatype());
        assertEquals(2, eids.numValues());
        assertEquals(14005, eids.getValueAsInt32());
        assertEquals(14006, eids.getValueAsInt32(1));
        assertEquals(14006L, eids.getValueAsInt64(1));
        assertEquals("14005", eids.getValueAsString(0));

        InvalidConversionException x = assertThrows(InvalidConversionException.class, () -> eids.getValueAsElement(0));
        assertEquals("Cannot convert INT32 to Element", x.getMessage());
        assertThrows(IllegalArgumentException.class, () -> eids.add(float64("eidData", 1.5)));
        assertThrows(IllegalArgumentException.class, () -> eids.add(nullValue("eidData", Schema.Datatype.INT32)));
        assertThrows(IllegalArgumentException.class, () -> eids.add(array("eidData", Schema.Datatype.INT32)));
        assertThrows(IllegalStateException.class, () -> string("s", "x").add(string("s", "y")));

        assertEquals(0, array("empty").numValues());
    }

    // ---- printing -------------------------------------------------------------------------------------------------

    @Test
    public void toString_printsTheTreeAsTheRealElementDoes() {
        RecordedElement response = sequence("ReferenceDataResponse")
                .with(array("securityData")
                        .add(sequence("securityData")
                                .with(string("security", "IBM US Equity"))
                                .with(array("eidData", Schema.Datatype.INT32))
                                .with(int32("sequenceNumber", 0))
                                .with(sequence("fieldData")
                                        .with(float64("PX_LAST", 150.5))
                                        .with(character("MARKET_STATUS", 'T'))
                                        .with(nullValue("PX_VOLUME", Schema.Datatype.FLOAT64))
                                        .with(enumeration("MARKET_SECTOR_DES", "Equity")))))
                .with(array("fields", Schema.Datatype.STRING)
                        .add(string("fields", "PX_LAST"))
                        .add(string("fields", "NAME")));

        assertEquals("""
                ReferenceDataResponse = {
                    securityData[] = {
                        securityData = {
                            security = "IBM US Equity"
                            eidData[] = {
                            }
                            sequenceNumber = 0
                            fieldData = {
                                PX_LAST = 150.5
                                MARKET_STATUS = 'T'
                                PX_VOLUME =\s
                                MARKET_SECTOR_DES = Equity
                            }
                        }
                    }
                    fields[] = {
                        PX_LAST, NAME
                    }
                }
                """, response.toString());
        assertEquals("security = \"IBM US Equity\"\n", string("security", "IBM US Equity").toString());
    }

    // ---- writing, as a request is written ---------------------------------------------------------------------------

    @Test
    public void setElement_writesAChildOfTheValueType() {
        RecordedElement request = sequence("HistoricalDataRequest");

        request.setElement("adjustmentNormal", true);
        request.setElement("maxDataPoints", 100);
        request.setElement("bigNumber", 60L);
        request.setElement("periodicitySelection", "DAILY");
        request.setElement("scale", 1.5);
        request.setElement("ratio", 0.5f);
        request.setElement("flag", 'Y');
        request.setElement("startDateTime", new Datetime(2021, 6, 15, 12, 0, 0, 0));
        request.setElement("startDate", new Datetime(2021, 6, 15));
        request.setElement("startTime", new Datetime(12, 0, 0, 0));
        request.setElement(Name.getName("uuid"), 123);

        assertEquals(11, request.numElements());
        assertEquals(Schema.Datatype.BOOL, request.getElement("adjustmentNormal").datatype());
        assertTrue(request.getElement("adjustmentNormal").getValueAsBool());
        assertEquals(Schema.Datatype.INT32, request.getElement("maxDataPoints").datatype());
        assertEquals(100, request.getElementAsInt32("maxDataPoints"));
        assertEquals(Schema.Datatype.INT64, request.getElement("bigNumber").datatype());
        assertEquals(60L, request.getElement("bigNumber").getValueAsInt64());
        assertEquals(Schema.Datatype.STRING, request.getElement("periodicitySelection").datatype());
        assertEquals("DAILY", request.getElementAsString("periodicitySelection"));
        assertEquals(Schema.Datatype.FLOAT64, request.getElement("scale").datatype());
        assertEquals(1.5, request.getElement("scale").getValueAsFloat64());
        assertEquals(Schema.Datatype.FLOAT32, request.getElement("ratio").datatype());
        assertEquals(0.5f, request.getElement("ratio").getValueAsFloat32());
        assertEquals(Schema.Datatype.CHAR, request.getElement("flag").datatype());
        assertEquals('Y', request.getElement("flag").getValueAsChar());
        assertEquals(Schema.Datatype.DATETIME, request.getElement("startDateTime").datatype());
        assertEquals(new Datetime(2021, 6, 15, 12, 0, 0, 0), request.getElement("startDateTime").getValueAsDatetime());
        assertEquals(Schema.Datatype.DATE, request.getElement("startDate").datatype());
        assertEquals(Schema.Datatype.TIME, request.getElement("startTime").datatype());
        assertEquals(123, request.getElementAsInt32("uuid"));
    }

    @Test
    public void setElement_replacesAnEarlierValue() {
        RecordedElement request = sequence("HistoricalDataRequest");

        request.setElement("maxDataPoints", 100);
        request.setElement("maxDataPoints", 200);

        assertEquals(1, request.numElements());
        assertEquals(200, request.getElementAsInt32("maxDataPoints"));
    }

    @Test
    public void setElement_needsASequence() {
        assertThrows(IllegalStateException.class, () -> string("s", "x").setElement("a", 1));
        assertThrows(IllegalStateException.class, () -> array("a").setElement("a", "b"));
    }

    @Test
    public void appendValue_writesAnArrayOfStrings() {
        RecordedElement fields = array("fields", Schema.Datatype.STRING);

        fields.appendValue("PX_LAST");
        fields.appendValue("NAME");

        assertEquals(2, fields.numValues());
        assertEquals("NAME", fields.getValueAsString(1));
        assertEquals("fields[] = {\n    PX_LAST, NAME\n}\n", fields.toString());
        assertThrows(IllegalArgumentException.class, () -> array("overrides").appendValue("x"));
        assertThrows(IllegalStateException.class, () -> sequence("s").appendValue("x"));
    }

    @Test
    public void appendElement_writesAnArrayOfSequences() {
        RecordedElement overrides = array("overrides");

        Element override = overrides.appendElement();
        override.setElement("fieldId", "EQY_FUND_CRNCY");
        override.setElement("value", "USD");

        assertEquals(1, overrides.numValues());
        assertSame(override, overrides.getValueAsElement(0));
        assertEquals(Name.getName("overrides"), override.name());
        assertEquals("USD", overrides.getValueAsElement(0).getElementAsString("value"));
        assertThrows(IllegalArgumentException.class, () -> array("fields", Schema.Datatype.STRING).appendElement());
        assertThrows(IllegalStateException.class, () -> string("s", "x").appendElement());
    }

    // ---- everything else ------------------------------------------------------------------------------------------

    @Test
    public void unimplementedMethod_throwsNamingIt() {
        RecordedElement e = string("security", "IBM US Equity");

        UnsupportedOperationException x = assertThrows(UnsupportedOperationException.class, e::getValueAsBytes);
        assertTrue(x.getMessage().contains("getValueAsBytes()"), x.getMessage());
        x = assertThrows(UnsupportedOperationException.class, () -> e.getElementAsFloat64("PX_LAST"));
        assertTrue(x.getMessage().contains("getElementAsFloat64(String)"), x.getMessage());
        x = assertThrows(UnsupportedOperationException.class, () -> e.setValue(1));
        assertTrue(x.getMessage().contains("setValue(int)"), x.getMessage());
        x = assertThrows(UnsupportedOperationException.class, () -> e.print(new StringWriter()));
        assertTrue(x.getMessage().contains("print(Writer)"), x.getMessage());
        x = assertThrows(UnsupportedOperationException.class, e::clone);
        assertTrue(x.getMessage().contains("clone()"), x.getMessage());
        x = assertThrows(UnsupportedOperationException.class, e::isComplexType);
        assertTrue(x.getMessage().contains("isComplexType()"), x.getMessage());
    }
}
