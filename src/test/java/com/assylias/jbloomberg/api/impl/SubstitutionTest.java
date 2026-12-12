package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.Bar;
import com.assylias.jbloomberg.api.BloombergSession;
import com.assylias.jbloomberg.api.Field;
import com.assylias.jbloomberg.api.FieldData;
import com.assylias.jbloomberg.api.Fields;
import com.assylias.jbloomberg.api.MissingValueException;
import com.assylias.jbloomberg.api.Result;
import com.assylias.jbloomberg.api.Tick;
import com.assylias.jbloomberg.api.TickType;
import com.bloomberglp.blpapi.Datetime;
import com.bloomberglp.blpapi.Element;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The values a test chooses on a recorded response: what each edit does, and what each failure says.
 * <p>
 * Reference data is exercised through the double on a committed recording, which is replay from end to end. The
 * other response kinds have their trees built here, on shapes chosen to cover every edit and every refusal, and the
 * substitution is applied to them directly. Those trees say nothing about what Bloomberg sends: they carry the shape
 * the parsers read, and what is asserted on them is the addressing, not the shape.
 */
@SuppressWarnings("deprecation")
public class SubstitutionTest {

    private static final String IBM = "IBM US Equity";
    private static final String MSFT = "MSFT US Equity";

    /**
     * The tree the double would deliver for a response, after the edits.
     */
    private static Element after(Element response, Consumer<Substitution> edits) {
        Recording recording = new Recording(Recording.Kind.REQUEST, "Operation", "//blp/refdata", null, null,
                "2026-09-06T12:00:00Z", "3.16.1-2", true, Recording.Source.AUTOMATIC, null,
                List.of(new Recording.Event("RESPONSE", List.of(new Recording.Message(
                        response.name().toString(), null, "request", Recordings.of(response))))));
        Recording substituted = Substitution.apply(recording, edits);
        return Recordings.element(substituted.events().get(0).messages().get(0).element());
    }

    private static AssertionError failureOf(Element response, Consumer<Substitution> edits) {
        return assertThrows(AssertionError.class, () -> after(response, edits));
    }

    @Nested
    @Tag("unit")
    class Reference {

        @Test
        public void aTestChoosesItsOwnValueOnTheRecordedShape() {
            FakeTerminal terminal = new FakeTerminal().answers(RequestName.REFERENCE_DATA,
                    r -> r.set(IBM, "PX_LAST", 123.5));

            try (BloombergSession session = terminal.connect()) {
                assertEquals(123.5, session.get(IBM, Fields.PX_LAST));
            }
        }

        @Test
        public void theRecordingItselfIsNotChanged() {
            try (BloombergSession session = new FakeTerminal()
                    .answers(RequestName.REFERENCE_DATA, r -> r.set(IBM, "PX_LAST", 123.5)).connect()) {
                assertEquals(123.5, session.get(IBM, Fields.PX_LAST));
            }
            try (BloombergSession session = new FakeTerminal().connect()) {
                assertEquals(1.1, session.get(IBM, Fields.PX_LAST), "the recording the next test replays");
            }
        }

        @Test
        public void aFieldIsRemoved() {
            FakeTerminal terminal = new FakeTerminal().answers(RequestName.REFERENCE_DATA,
                    r -> r.remove(IBM, "PX_LAST"));

            try (BloombergSession session = terminal.connect()) {
                assertThrows(MissingValueException.class, () -> session.get(IBM, Fields.PX_LAST));
            }
        }

        @Test
        public void aWholeSecurityBlockIsRemoved() {
            FakeTerminal terminal = new FakeTerminal().answers(RequestName.REFERENCE_DATA, r -> r.remove(IBM));

            try (BloombergSession session = terminal.connect()) {
                assertTrue(session.get(List.of(IBM), List.of(Fields.PX_LAST)).value().isEmpty());
            }
        }

        @Test
        public void aSecondSecurityComesFromDuplicatingAndRenamingTheBlock() {
            FakeTerminal terminal = new FakeTerminal().answers(RequestName.REFERENCE_DATA, r -> r
                    .duplicate(IBM, 1)
                    .set(IBM, "security", MSFT)
                    .set(MSFT, "PX_LAST", 2.5));

            try (BloombergSession session = terminal.connect()) {
                Result<Map<String, FieldData>> result = session.get(List.of(IBM), List.of(Fields.PX_LAST));
                assertEquals(2.5, result.value().get(MSFT).get(Fields.PX_LAST));
                assertEquals(1.1, result.value().get(IBM).get(Fields.PX_LAST), "the copy keeps the recorded name");
            }
        }

        @Test
        public void aValueOfAnotherTypeIsRefused() {
            FakeTerminal terminal = new FakeTerminal().answers(RequestName.REFERENCE_DATA,
                    r -> r.set(IBM, "PX_LAST", "cheap"));

            try (BloombergSession session = terminal.connect()) {
                AssertionError e = assertThrows(AssertionError.class, () -> session.get(IBM, Fields.PX_LAST));
                assertEquals("Cannot set PX_LAST of IBM US Equity: a String cannot replace a FLOAT64", e.getMessage());
            }
        }

        @Test
        public void anUnknownSecurityNamesTheSecuritiesTheRecordingHas() {
            FakeTerminal terminal = new FakeTerminal().answers(RequestName.REFERENCE_DATA,
                    r -> r.set("XXX", "PX_LAST", 1.0));

            try (BloombergSession session = terminal.connect()) {
                AssertionError e = assertThrows(AssertionError.class, () -> session.get(IBM, Fields.PX_LAST));
                assertEquals("No security XXX in the recording; it has: IBM US Equity", e.getMessage());
            }
        }

        @Test
        public void anUnknownFieldNamesTheFieldsTheSecurityHas() {
            FakeTerminal terminal = new FakeTerminal().answers(RequestName.REFERENCE_DATA,
                    r -> r.set(IBM, "PX_BID", 1.0));

            try (BloombergSession session = terminal.connect()) {
                AssertionError e = assertThrows(AssertionError.class, () -> session.get(IBM, Fields.PX_LAST));
                assertEquals("No field PX_BID for IBM US Equity in the recording; it has: PX_LAST; the security block "
                        + "itself has: security, eidData, fieldExceptions, fieldData, sequenceNumber", e.getMessage());
            }
        }

        @Test
        public void anInventedAnswerAndASubstitutionReplaceOneAnother() {
            Element invented = Invented.seq("ReferenceDataResponse")
                    .with(Invented.arr("securityData").add(Invented.securityData(IBM)
                            .with(Invented.seq("fieldData").with(Invented.number("PX_LAST", 9.5)))))
                    .build();

            FakeTerminal substituting = new FakeTerminal()
                    .answersInvented(RequestName.REFERENCE_DATA, invented)
                    .answers(RequestName.REFERENCE_DATA, r -> r.set(IBM, "PX_LAST", 123.5));
            try (BloombergSession session = substituting.connect()) {
                assertEquals(123.5, session.get(IBM, Fields.PX_LAST));
            }

            FakeTerminal inventing = new FakeTerminal()
                    .answers(RequestName.REFERENCE_DATA, r -> r.set(IBM, "PX_LAST", 123.5))
                    .answersInvented(RequestName.REFERENCE_DATA, invented);
            try (BloombergSession session = inventing.connect()) {
                assertEquals(9.5, session.get(IBM, Fields.PX_LAST));
            }
        }
    }

    /**
     * A bulk field's rows are addressed by index under the field, as bar and tick rows are.
     */
    @Nested
    @Tag("unit")
    class BulkField {

        private Element response() {
            return Invented.seq("ReferenceDataResponse")
                    .with(Invented.arr("securityData").add(Invented.securityData(IBM).with(Invented.seq("fieldData")
                            .with(Invented.arr("DVD_HIST")
                                    .add(Invented.seq("DVD_HIST").with(Invented.string("declaredDate", "2021-01-04"))
                                            .with(Invented.number("amount", 1.5)))
                                    .add(Invented.seq("DVD_HIST").with(Invented.string("declaredDate", "2021-04-04"))
                                            .with(Invented.number("amount", 1.6)))))))
                    .build();
        }

        private Element rows(Element response) {
            return response.getElement("securityData").getValueAsElement(0)
                    .getElement("fieldData").getElement("DVD_HIST");
        }

        @Test
        public void aValueOfARowIsChosen() {
            Element rows = rows(after(response(), r -> r.set(IBM, "DVD_HIST", 1, "amount", 2.5)));

            assertEquals(2.5, rows.getValueAsElement(1).getElement("amount").getValueAsFloat64());
        }

        @Test
        public void aRowIsRemoved() {
            Element rows = rows(after(response(), r -> r.remove(IBM, "DVD_HIST", 0)));

            assertEquals(1, rows.numValues());
            assertEquals(1.6, rows.getValueAsElement(0).getElement("amount").getValueAsFloat64());
        }

        @Test
        public void aRowIsDuplicated() {
            Element rows = rows(after(response(), r -> r.duplicate(IBM, "DVD_HIST", 0, 2)
                    .set(IBM, "DVD_HIST", 1, "amount", 9.5)));

            assertEquals(4, rows.numValues());
            assertEquals(9.5, rows.getValueAsElement(1).getElement("amount").getValueAsFloat64());
            assertEquals(1.5, rows.getValueAsElement(2).getElement("amount").getValueAsFloat64(),
                    "the copies follow the original");
        }

        @Test
        public void anUnknownRowSaysHowManyRowsTheFieldHas() {
            AssertionError e = failureOf(response(), r -> r.remove(IBM, "DVD_HIST", 2));

            assertEquals("No row 2 in DVD_HIST of IBM US Equity in the recording; it has 2 rows", e.getMessage());
        }
    }

    @Nested
    @Tag("unit")
    class Historical {

        private static final LocalDate FIRST = LocalDate.of(2021, 1, 4);
        private static final LocalDate SECOND = LocalDate.of(2021, 1, 5);

        private Element response() {
            return Invented.seq("HistoricalDataResponse")
                    .with(Invented.securityData(IBM).with(Invented.arr("fieldData")
                            .add(Invented.seq("row").with(Invented.date("date", new Datetime(2021, 1, 4)))
                                    .with(Invented.number("PX_LAST", 123.5)))
                            .add(Invented.seq("row").with(Invented.date("date", new Datetime(2021, 1, 5)))
                                    .with(Invented.number("PX_LAST", 125.5)))))
                    .build();
        }

        private NavigableMap<LocalDate, Double> series(Element response) {
            Parsers.Historical parser = new Parsers.Historical(List.of(Fields.PX_LAST));
            parser.add(response);
            return parser.result(Fields.PX_LAST).value().get(IBM);
        }

        @Test
        public void aValueOnOneDateIsChosen() {
            NavigableMap<LocalDate, Double> series = series(after(response(), r -> r.set(IBM, SECOND, "PX_LAST", 200.0)));

            assertEquals(List.of(123.5, 200.0), List.copyOf(series.values()));
        }

        @Test
        public void aFieldOfOneRowIsRemoved() {
            NavigableMap<LocalDate, Double> series = series(after(response(), r -> r.remove(IBM, FIRST, "PX_LAST")));

            assertEquals(List.of(SECOND), List.copyOf(series.keySet()));
        }

        @Test
        public void aRowIsRemoved() {
            NavigableMap<LocalDate, Double> series = series(after(response(), r -> r.remove(IBM, FIRST)));

            assertEquals(List.of(SECOND), List.copyOf(series.keySet()));
        }

        @Test
        public void aRowIsDuplicatedAndOneOfTheTwoIsGivenAnotherDate() {
            NavigableMap<LocalDate, Double> series = series(after(response(), r -> r.duplicate(IBM, SECOND, 1)
                    .set(IBM, SECOND, "date", new Datetime(2021, 1, 6))
                    .set(IBM, SECOND, "PX_LAST", 130.0)));

            assertEquals(List.of(FIRST, SECOND, LocalDate.of(2021, 1, 6)), List.copyOf(series.keySet()),
                    "a NavigableMap orders its dates chronologically");
            assertEquals(List.of(123.5, 130.0, 125.5), List.copyOf(series.values()));
        }

        @Test
        public void aDateSentAsADateIsAddressedTheSameWay() {
            Datetime date = new Datetime();
            date.setYear(2021);
            date.setMonth(1);
            date.setDayOfMonth(4);
            Element response = Invented.seq("HistoricalDataResponse")
                    .with(Invented.securityData(IBM).with(Invented.arr("fieldData")
                            .add(Invented.seq("row").with(Invented.date("date", date)).with(Invented.number("PX_LAST", 123.5)))))
                    .build();

            Element rows = after(response, r -> r.set(IBM, FIRST, "PX_LAST", 200.0))
                    .getElement("securityData").getElement("fieldData");

            assertEquals(200.0, rows.getValueAsElement(0).getElement("PX_LAST").getValueAsFloat64());
        }

        @Test
        public void anUnknownDateNamesTheDatesTheSecurityHas() {
            AssertionError e = failureOf(response(), r -> r.set(IBM, LocalDate.of(2021, 1, 6), "PX_LAST", 1.0));

            assertEquals("No date 2021-01-06 for IBM US Equity in the recording; it has: 2021-01-04, 2021-01-05",
                    e.getMessage());
        }

        @Test
        public void anUnknownFieldOnADateNamesTheFieldsTheRowHas() {
            AssertionError e = failureOf(response(), r -> r.set(IBM, FIRST, "PX_BID", 1.0));

            assertEquals("No field PX_BID for IBM US Equity on 2021-01-04 in the recording; it has: date, PX_LAST",
                    e.getMessage());
        }
    }

    @Nested
    @Tag("unit")
    class Bars {

        private Element response() {
            return Invented.seq("IntradayBarResponse")
                    .with(Invented.seq("barData").with(Invented.arr("barTickData")
                            .add(bar(13, 30, 100.0))
                            .add(bar(13, 31, 101.0))))
                    .build();
        }

        private Invented.Seq bar(int hour, int minute, double open) {
            return Invented.seq("barTickData")
                    .with(Invented.datetime("time", new Datetime(2021, 6, 15, hour, minute, 0, 0)))
                    .with(Invented.number("open", open))
                    .with(Invented.number("high", open))
                    .with(Invented.number("low", open))
                    .with(Invented.number("close", open))
                    .with(Invented.integer("volume", 1000))
                    .with(Invented.integer("numEvents", 42))
                    .with(Invented.number("value", 1234.5));
        }

        private List<Bar> bars(Element response) {
            Parsers.Bars parser = new Parsers.Bars(IBM);
            parser.add(response);
            return parser.result().value();
        }

        @Test
        public void aValueOfARowIsChosen() {
            List<Bar> bars = bars(after(response(), r -> r.set(1, "open", 999.0).set(1, "volume", 7)));

            assertEquals(999.0, bars.get(1).open());
            assertEquals(7, bars.get(1).volume());
        }

        @Test
        public void aRowIsRemoved() {
            List<Bar> bars = bars(after(response(), r -> r.remove(0)));

            assertEquals(1, bars.size());
            assertEquals(101.0, bars.get(0).open());
        }

        @Test
        public void aFieldOfARowIsRemoved() {
            List<Bar> bars = bars(after(response(), r -> r.remove(0, "value")));

            assertTrue(Double.isNaN(bars.get(0).value()));
        }

        @Test
        public void aRowIsDuplicated() {
            List<Bar> bars = bars(after(response(), r -> r.duplicate(0, 1).set(1, "open", 999.0)));

            assertEquals(3, bars.size());
            assertEquals(List.of(100.0, 999.0, 101.0), bars.stream().map(Bar::open).toList());
        }

        @Test
        public void anUnknownRowSaysHowManyRowsTheRecordingHas() {
            AssertionError e = failureOf(response(), r -> r.set(2, "open", 1.0));

            assertEquals("No row 2 in the recording; it has 2 rows", e.getMessage());
        }

        @Test
        public void anUnknownFieldOfARowNamesTheFieldsTheRowHas() {
            AssertionError e = failureOf(response(), r -> r.set(0, "vwap", 1.0));

            assertEquals("No vwap in row 0 of the recording; it has: time, open, high, low, close, volume, numEvents, "
                    + "value", e.getMessage());
        }
    }

    @Nested
    @Tag("unit")
    class Ticks {

        private Element response() {
            return Invented.seq("IntradayTickResponse")
                    .with(Invented.seq("tickData").with("tickData", Invented.arr("tickData")
                            .add(tick("TRADE", 4200.5))
                            .add(tick("BID", 4200.0))
                            .build()))
                    .build();
        }

        private Invented.Seq tick(String type, double value) {
            return Invented.seq("tickData")
                    .with(Invented.datetime("time", new Datetime(2021, 6, 15, 13, 30, 0, 0)))
                    .with(Invented.enumeration("type", type))
                    .with(Invented.number("value", value))
                    .with(Invented.integer("size", 100));
        }

        private List<Tick> ticks(Element response) {
            List<Tick> ticks = new ArrayList<>();
            new Parsers.Ticks(IBM).stream(response).forEachRemaining(ticks::add);
            return ticks;
        }

        @Test
        public void aValueOfARowIsChosen() {
            List<Tick> ticks = ticks(after(response(), r -> r.set(0, "value", 1.0).set(0, "type", "ASK")));

            assertEquals(1.0, ticks.get(0).value());
            assertEquals(TickType.ASK, ticks.get(0).type());
        }

        /**
         * The only way to build a value Bloomberg has never sent: a constant the enumeration does not have.
         */
        @Test
        public void anEnumerationTakesAConstantBloombergNeverSends() {
            Element response = after(response(), r -> r.set(0, "type", "SOMETHING_NEW"));

            Element type = response.getElement("tickData").getElement("tickData")
                    .getValueAsElement(0).getElement("type");
            assertEquals("SOMETHING_NEW", type.getValueAsString());
            assertEquals("SOMETHING_NEW", type.getValueAsName().toString());
            assertEquals(TickType.OTHER, ticks(response).get(0).type(), "the library reads what it cannot name as OTHER");
        }

        @Test
        public void aRowIsRemoved() {
            List<Tick> ticks = ticks(after(response(), r -> r.remove(1)));

            assertEquals(List.of(TickType.TRADE), ticks.stream().map(Tick::type).toList());
        }

        @Test
        public void aRowIsDuplicated() {
            List<Tick> ticks = ticks(after(response(), r -> r.duplicate(1, 2)));

            assertEquals(List.of(TickType.TRADE, TickType.BID, TickType.BID, TickType.BID),
                    ticks.stream().map(Tick::type).toList());
        }
    }

    @Nested
    @Tag("unit")
    class FieldInformation {

        private Element response() {
            return Invented.seq("fieldResponse").with(Invented.arr("fieldData")
                    .add(entry("PX_LAST", "Double"))
                    .add(entry("PX_BID", "Double")))
                    .build();
        }

        private Invented.Seq entry(String id, String datatype) {
            return Invented.seq("fieldData")
                    .with(Invented.string("id", id))
                    .with(Invented.seq("fieldInfo")
                            .with(Invented.string("mnemonic", id))
                            .with(Invented.string("description", "Description of " + id))
                            .with(Invented.string("datatype", datatype))
                            .with(Invented.string("ftype", "Price")));
        }

        private List<Field.Info> infos(Element response) {
            Parsers.FieldInfos parser = new Parsers.FieldInfos();
            parser.add(response);
            return parser.result();
        }

        @Test
        public void anElementOfAFieldIsChosen() {
            List<Field.Info> infos = infos(after(response(), r -> r.set("PX_LAST", "datatype", "Sequence")));

            assertTrue(infos.get(0).bulk());
            assertFalse(infos.get(1).bulk());
        }

        @Test
        public void aFieldAnswersToItsMnemonicAsWellAsToItsId() {
            Element response = Invented.seq("fieldResponse").with(Invented.arr("fieldData")
                    .add(Invented.seq("fieldData").with(Invented.seq("fieldInfo").with(Invented.string("mnemonic", "PX_LAST"))
                            .with(Invented.string("description", "Last price"))))).build();

            Element after = after(response, r -> r.set("PX_LAST", "description", "Chosen"));

            assertEquals("Chosen", after.getElement("fieldData").getValueAsElement(0)
                    .getElement("fieldInfo").getElementAsString("description"));
        }

        @Test
        public void anElementOfAFieldIsRemoved() {
            List<Field.Info> infos = infos(after(response(), r -> r.remove("PX_BID", "description")));

            assertEquals("", infos.get(1).description());
        }

        @Test
        public void aWholeFieldIsRemoved() {
            List<Field.Info> infos = infos(after(response(), r -> r.remove("PX_LAST")));

            assertEquals(List.of("PX_BID"), infos.stream().map(Field.Info::mnemonic).toList());
        }

        @Test
        public void anUnknownFieldNamesTheFieldsTheRecordingHas() {
            AssertionError e = failureOf(response(), r -> r.set("XXX", "datatype", "Double"));

            assertEquals("No field XXX in the recording; it has: PX_LAST, PX_BID", e.getMessage());
        }

        @Test
        public void anUnknownElementOfAFieldNamesTheElementsItHas() {
            AssertionError e = failureOf(response(), r -> r.set("PX_LAST", "unit", "USD"));

            assertEquals("No unit of field PX_LAST in the recording; it has: mnemonic, description, datatype, ftype; "
                    + "the field entry itself has: id, fieldInfo", e.getMessage());
        }
    }

    /**
     * A value may only replace a value of the kind Bloomberg sent, so that no test asserts on a shape the terminal
     * never produced.
     */
    @Nested
    @Tag("unit")
    class Types {

        private Element response() {
            Datetime date = new Datetime();
            date.setYear(2021);
            date.setMonth(1);
            date.setDayOfMonth(4);
            return Invented.seq("ReferenceDataResponse")
                    .with(Invented.arr("securityData").add(Invented.securityData(IBM).with(Invented.seq("fieldData")
                            .with(Invented.number("PX_LAST", 1.5))
                            .with(Invented.integer("VOLUME", 1000))
                            .with(Invented.string("NAME", "International Business Machines"))
                            .with(Invented.enumeration("STATE", "ACTIVE"))
                            .with(Invented.bool("IS_TRADEABLE", true))
                            .with(Invented.date("LAST_UPDATE_DT", date))
                            .with(Invented.datetime("LAST_UPDATE", new Datetime(2021, 6, 15, 13, 30, 0, 0))))))
                    .build();
        }

        private Element fieldData(Element response) {
            return response.getElement("securityData").getValueAsElement(0).getElement("fieldData");
        }

        @Test
        public void eachTypeGoesWhereItBelongs() {
            Datetime date = new Datetime();
            date.setYear(2022);
            date.setMonth(3);
            date.setDayOfMonth(30);
            Element after = fieldData(after(response(), r -> r
                    .set(IBM, "PX_LAST", 2.5)
                    .set(IBM, "VOLUME", 2000)
                    .set(IBM, "NAME", "Chosen")
                    .set(IBM, "STATE", "SUSPENDED")
                    .set(IBM, "IS_TRADEABLE", false)
                    .set(IBM, "LAST_UPDATE_DT", LocalDate.of(2022, 3, 30))
                    .set(IBM, "LAST_UPDATE", new Datetime(2022, 3, 30, 9, 0, 0, 0))));

            assertEquals(2.5, after.getElement("PX_LAST").getValueAsFloat64());
            assertEquals(2000, after.getElement("VOLUME").getValueAsInt32());
            assertEquals("Chosen", after.getElementAsString("NAME"));
            assertEquals("SUSPENDED", after.getElementAsString("STATE"));
            assertFalse(after.getElement("IS_TRADEABLE").getValueAsBool());
            assertEquals(date, after.getElement("LAST_UPDATE_DT").getValueAsDatetime());
            assertEquals(new Datetime(2022, 3, 30, 9, 0, 0, 0), after.getElement("LAST_UPDATE").getValueAsDatetime());
        }

        @Test
        public void aLongGoesIntoAnInteger() {
            Element after = fieldData(after(response(), r -> r.set(IBM, "VOLUME", 2000L)));

            assertEquals(2000, after.getElement("VOLUME").getValueAsInt32());
        }

        @Test
        public void eachMismatchNamesBothTypes() {
            assertEquals("Cannot set PX_LAST of IBM US Equity: an Integer cannot replace a FLOAT64",
                    failureOf(response(), r -> r.set(IBM, "PX_LAST", 2)).getMessage());
            assertEquals("Cannot set VOLUME of IBM US Equity: a Double cannot replace an INT32",
                    failureOf(response(), r -> r.set(IBM, "VOLUME", 2.5)).getMessage());
            assertEquals("Cannot set NAME of IBM US Equity: a Boolean cannot replace a STRING",
                    failureOf(response(), r -> r.set(IBM, "NAME", true)).getMessage());
            assertEquals("Cannot set STATE of IBM US Equity: a Double cannot replace an ENUMERATION",
                    failureOf(response(), r -> r.set(IBM, "STATE", 1.0)).getMessage());
            assertEquals("Cannot set IS_TRADEABLE of IBM US Equity: a String cannot replace a BOOL",
                    failureOf(response(), r -> r.set(IBM, "IS_TRADEABLE", "true")).getMessage());
            assertEquals("Cannot set LAST_UPDATE_DT of IBM US Equity: a String cannot replace a DATE",
                    failureOf(response(), r -> r.set(IBM, "LAST_UPDATE_DT", "2022-03-30")).getMessage());
            assertEquals("Cannot set fieldData of IBM US Equity: a Double cannot replace a SEQUENCE",
                    failureOf(response(), r -> r.set(IBM, "fieldData", 1.0)).getMessage());
        }

        @Test
        public void aTypeTheRulesSayNothingAboutIsRefused() {
            AssertionError e = failureOf(response(), r -> r.set(IBM, "PX_LAST", List.of(1.5)));

            assertTrue(e.getMessage().startsWith("Cannot set PX_LAST of IBM US Equity: "), e.getMessage());
        }
    }

    @Nested
    @Tag("unit")
    class Copies {

        @Test
        public void aDuplicateMakesAtLeastOneCopy() {
            Element response = Invented.seq("ReferenceDataResponse")
                    .with(Invented.arr("securityData").add(Invented.securityData(IBM)
                            .with(Invented.seq("fieldData").with(Invented.number("PX_LAST", 1.5)))))
                    .build();

            AssertionError e = failureOf(response, r -> r.duplicate(IBM, 0));

            assertEquals("A duplicate makes at least one copy, not 0", e.getMessage());
        }

        @Test
        public void aCopyIsItsOwnTree() {
            Element response = Invented.seq("ReferenceDataResponse")
                    .with(Invented.arr("securityData").add(Invented.securityData(IBM)
                            .with(Invented.seq("fieldData").with(Invented.number("PX_LAST", 1.5)))))
                    .build();

            Element securityData = after(response, r -> r.duplicate(IBM, 1)
                    .set(IBM, "security", MSFT)
                    .set(MSFT, "PX_LAST", 2.5)).getElement("securityData");

            assertEquals(2.5, securityData.getValueAsElement(0).getElement("fieldData")
                    .getElement("PX_LAST").getValueAsFloat64());
            assertEquals(1.5, securityData.getValueAsElement(1).getElement("fieldData")
                    .getElement("PX_LAST").getValueAsFloat64());
        }
    }
}
