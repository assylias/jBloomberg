package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.Bar;
import com.assylias.jbloomberg.api.BloombergDataException;
import com.assylias.jbloomberg.api.BloombergSession;
import com.assylias.jbloomberg.api.Ccy;
import com.assylias.jbloomberg.api.Field;
import com.assylias.jbloomberg.api.FieldData;
import com.assylias.jbloomberg.api.FieldError;
import com.assylias.jbloomberg.api.Fields;
import com.assylias.jbloomberg.api.History;
import com.assylias.jbloomberg.api.Ref;
import com.assylias.jbloomberg.api.RequestException;
import com.assylias.jbloomberg.api.ResponseStream;
import com.assylias.jbloomberg.api.Result;
import com.assylias.jbloomberg.api.SecurityError;
import com.assylias.jbloomberg.api.Tick;
import com.assylias.jbloomberg.api.TickType;
import com.bloomberglp.blpapi.Datetime;
import com.bloomberglp.blpapi.Element;
import com.bloomberglp.blpapi.Event;
import com.bloomberglp.blpapi.Message;
import com.bloomberglp.blpapi.Request;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Ported from {@code ReferenceResultParserTest}, {@code HistoricalResultParserTest},
 * {@code IntradayBarResultParserTest}, {@code IntradayTickResultParserTest} and
 * {@code UserEntitlementsResultParserUnitTest}, plus the data-holder tests {@code IntradayBarDataTest} and
 * {@code IntradayTickDataTest}.
 * <p>
 * Most of those needed a live terminal: they submitted a request to a real session and asserted on what came back.
 * Every one of them is a unit test here, because a response is a tree of elements and the parsers read nothing else.
 * <p>
 * Every response a parser is fed is one Bloomberg really sent, found by the key of the request the library builds, so
 * each test asks for its answer through a session and then reads the messages the double delivered. A test that
 * asserts on a value puts that value into the recording first; the securities, fields, windows and date ranges are
 * pinned, in {@link RecordedWindows} for the ones a request carries as dates, so that the same request finds the same
 * file on every run.
 */
@SuppressWarnings("deprecation")
public class ParsersTest {

    private static final List<Field<?>> PX_LAST = List.of(Fields.PX_LAST);

    /**
     * The fields of the reference recording most tests read: a price, a name and a count, so that a scalar of each
     * kind is answered by one response.
     */
    private static final List<Field<?>> SEVERAL_FIELDS = List.of(Fields.PX_LAST, Fields.NAME, Fields.EQY_SH_OUT);

    /**
     * The securities the recordings are of: an index for bars, a currency for ticks and for a field an equity field
     * does not apply to, and three shares for the reference and historical responses.
     */
    private static final String INDEX = "SPX Index";
    private static final String CURRENCY = "EUR Curncy";
    private static final String EQUITY = "IBM US Equity";
    private static final String OTHER_EQUITY = "SIE GY Equity";
    private static final String THIRD_EQUITY = "VOD LN Equity";

    /**
     * A ticker Bloomberg does not know.
     */
    private static final String UNKNOWN_SECURITY = "XXX";

    /**
     * A field Bloomberg does not know.
     */
    private static final Field<Double> UNKNOWN_FIELD = Field.of("XXX", Double.class);

    /**
     * A field Bloomberg knows and refuses for a share, and echoes as an empty array all the same: the members of an
     * index are not a field of one of its constituents.
     */
    private static final String INDEX_MEMBERS = "INDX_MWEIGHT_HIST";

    /**
     * The override the recordings carry, which says the currency a price is converted to and is what
     * {@link Fields#CRNCY_ADJ_PX_LAST} answers.
     */
    private static final String CURRENCY_OVERRIDE = "EQY_FUND_CRNCY";

    /**
     * What the field search asks for. Bloomberg answers a phrase such as "last price" with every field whose
     * description holds either word, which is a thousand fields and four megabytes of recording; a mnemonic is
     * answered with the fields spelled after it, which is a few hundred.
     */
    private static final String SEARCH = "PX_LAST";

    private static History week() {
        return History.between(RecordedWindows.HISTORY.from(), RecordedWindows.HISTORY.to());
    }

    /**
     * Hourly bars over a window, which is the request every bar recording answers.
     */
    private static com.assylias.jbloomberg.api.Bars hourly(RecordedWindows.Window window) {
        return com.assylias.jbloomberg.api.Bars.between(window.from(), window.to(), Duration.ofHours(1));
    }

    /**
     * The messages the double delivered, which are the recordings the requests found with the test's own values in
     * them. A parser reads nothing else, so this is how a parser is exercised on its own on a real response.
     */
    private static List<Element> delivered(FakeTerminal terminal) {
        List<Element> messages = new ArrayList<>();
        for (Event event : terminal.answered()) {
            for (Message message : event) messages.add(message.asElement());
        }
        return messages;
    }

    /**
     * Runs a query with the values the test chose substituted into whatever answers it, and hands back the double, so
     * that a test can read the request that went out as well as the messages that came back.
     */
    private static FakeTerminal ask(RequestName request, Consumer<Substitution> values,
                                    Consumer<BloombergSession> query) {
        FakeTerminal terminal = new FakeTerminal().answers(request, values);
        try (BloombergSession session = terminal.connect()) {
            query.accept(session);
        }
        return terminal;
    }

    /**
     * What Bloomberg answered a reference request for those securities and fields, with the test's values in it.
     */
    private static List<Element> reference(Consumer<Substitution> values, List<String> securities,
                                           List<Field<?>> fields) {
        return reference(values, securities, Ref.defaults(), fields);
    }

    private static List<Element> reference(Consumer<Substitution> values, List<String> securities, Ref options,
                                           List<Field<?>> fields) {
        return delivered(ask(RequestName.REFERENCE_DATA, values,
                session -> session.get(securities, fields, options)));
    }

    /**
     * What Bloomberg answered a historical request for those securities, field and options, with the test's values in
     * it.
     */
    private static List<Element> history(Consumer<Substitution> values, List<String> securities, Field<?> field,
                                         History options) {
        return delivered(ask(RequestName.HISTORICAL_DATA, values,
                session -> session.history(securities, field, options)));
    }

    /**
     * What Bloomberg answered for an operation the typed API does not build, which is how a request the library
     * refuses to make reaches the terminal. The body is written in order, since the order of the elements is part of
     * the key the recording is found by.
     */
    private static List<Element> anyRequest(String service, String operation, Map<String, ?> body) {
        FakeTerminal terminal = new FakeTerminal();
        try (BloombergSession session = terminal.connect();
             ResponseStream<Map<String, Object>> rows = session.request(service, operation, body)) {
            rows.forEach(row -> { });
        } catch (RequestException e) {
            // Bloomberg refused the request; the message it refused it with is what the test reads
        }
        return delivered(terminal);
    }

    /**
     * What Bloomberg answered a reference request that named no security, which is the refusal of a request rather
     * than of a security.
     */
    private static List<Element> noSecurities() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("fields", List.of(Fields.PX_LAST.name()));
        return anyRequest(ServiceUri.REFERENCE_DATA.uri(), RequestName.REFERENCE_DATA.toString(), body);
    }

    private static List<Element> recordedBars() {
        FakeTerminal terminal = new FakeTerminal();
        try (BloombergSession session = terminal.connect()) {
            session.bars(INDEX, hourly(RecordedWindows.BARS));
        }
        return delivered(terminal);
    }

    private static List<Element> recordedTicks() {
        FakeTerminal terminal = new FakeTerminal();
        try (BloombergSession session = terminal.connect();
             ResponseStream<Tick> rows = session.ticks(CURRENCY, com.assylias.jbloomberg.api.Ticks.between(
                     RecordedWindows.TICKS.from(), RecordedWindows.TICKS.to(), TickType.TRADE))) {
            rows.forEach(tick -> { });
        }
        return delivered(terminal);
    }

    @Nested
    @Tag("unit")
    class Reference {

        @Test
        public void oneSecuritySeveralFields() {
            Parsers.Reference parser = new Parsers.Reference(SEVERAL_FIELDS);
            for (Element message : reference(values -> values
                    .set(EQUITY, "PX_LAST", 123.5)
                    .set(EQUITY, "NAME", "Big Blue")
                    .set(EQUITY, "EQY_SH_OUT", 900.5), List.of(EQUITY), SEVERAL_FIELDS)) {
                parser.add(message);
            }
            Result<Map<String, FieldData>> result = parser.result();

            assertTrue(result.isComplete());
            FieldData row = result.value().get(EQUITY);
            assertEquals(123.5, row.get(Fields.PX_LAST));
            assertEquals("Big Blue", row.get(Fields.NAME));
            assertEquals(900.5, row.get(Fields.EQY_SH_OUT));
        }

        /**
         * A second security is the recorded block copied and renamed: renaming resolves to the first block of that
         * name, so the copy keeps the name the original had.
         */
        @Test
        @Unrecorded("The second security is a copy of the recorded block under another name, so that both carry the "
                + "same fields")
        public void twoSecuritiesTwoFields() {
            Parsers.Reference parser = new Parsers.Reference(SEVERAL_FIELDS);
            for (Element message : reference(values -> values
                    .duplicate(EQUITY, 1)
                    .set(EQUITY, "security", OTHER_EQUITY)
                    .set(OTHER_EQUITY, "PX_LAST", 99.5)
                    .set(OTHER_EQUITY, "NAME", "Siemens")
                    .set(EQUITY, "PX_LAST", 123.5)
                    .set(EQUITY, "NAME", "Big Blue"), List.of(EQUITY), SEVERAL_FIELDS)) {
                parser.add(message);
            }
            Map<String, FieldData> rows = parser.result().value();

            assertEquals(Set.of(EQUITY, OTHER_EQUITY), rows.keySet());
            assertEquals(123.5, rows.get(EQUITY).get(Fields.PX_LAST));
            assertEquals("Siemens", rows.get(OTHER_EQUITY).get(Fields.NAME));
        }

        @Test
        public void anInvalidSecurityIsAnError() {
            Parsers.Reference parser = new Parsers.Reference(PX_LAST);
            for (Element message : reference(values -> { },
                    List.of(EQUITY, OTHER_EQUITY, UNKNOWN_SECURITY), PX_LAST)) {
                parser.add(message);
            }
            Result<Map<String, FieldData>> result = parser.result();

            assertFalse(result.isComplete());
            assertEquals(Set.of(EQUITY, OTHER_EQUITY), result.value().keySet());
            SecurityError error = result.securityErrors().get(0);
            assertEquals(UNKNOWN_SECURITY, error.security());
            assertEquals("BAD_SEC", error.category());
            assertEquals("INVALID_SECURITY", error.subcategory());
            assertEquals(43, error.code());
            assertTrue(error.message().startsWith("Unknown/Invalid Security"), error.message());
        }

        @Test
        public void anInvalidFieldIsAnErrorOnThatFieldOnly() {
            List<Field<?>> fields = List.of(Fields.PX_LAST, UNKNOWN_FIELD);
            Parsers.Reference parser = new Parsers.Reference(fields);
            for (Element message : reference(values -> values.set(EQUITY, "PX_LAST", 123.5),
                    List.of(EQUITY), fields)) {
                parser.add(message);
            }
            Result<Map<String, FieldData>> result = parser.result();

            FieldError error = result.fieldErrors().get(0);
            assertEquals(EQUITY, error.security());
            assertEquals(UNKNOWN_FIELD, error.field());
            assertEquals("BAD_FLD", error.category());
            assertEquals("INVALID_FIELD", error.subcategory());
            assertEquals(123.5, result.value().get(EQUITY).get(Fields.PX_LAST));
        }

        /**
         * A field Bloomberg knows but does not answer for this kind of security: a currency has no shares.
         */
        @Test
        public void aFieldThatDoesNotApplyToTheSecurityIsAnError() {
            List<Field<?>> fields = List.of(Fields.EQY_SH_OUT);
            Parsers.Reference parser = new Parsers.Reference(fields);
            for (Element message : reference(values -> { }, List.of(CURRENCY), fields)) parser.add(message);

            FieldError error = parser.result().fieldErrors().get(0);
            assertEquals(CURRENCY, error.security());
            assertEquals(Fields.EQY_SH_OUT, error.field());
            assertEquals("BAD_FLD", error.category());
            assertEquals("NOT_APPLICABLE_TO_REF_DATA", error.subcategory());
        }

        /**
         * A field Bloomberg refuses for a security comes back twice: as a field exception, and as an empty array
         * under the field's own name in {@code fieldData}. The exception is what the caller hears; the echo is not
         * read at all, since an empty array is no more a price than it is anything else.
         */
        @Test
        public void aRefusedFieldIsAnErrorAndItsEchoIsNotRead() {
            Field<Double> asAPrice = Field.of(INDEX_MEMBERS, Double.class);
            Parsers.Reference parser = new Parsers.Reference(List.of(asAPrice));
            for (Element message : reference(values -> { }, List.of(EQUITY), onTheRecordedDate(),
                    List.of(asAPrice))) {
                parser.add(message);
            }
            Result<Map<String, FieldData>> result = parser.result();

            FieldError error = result.fieldErrors().get(0);
            assertEquals(EQUITY, error.security());
            assertEquals(asAPrice, error.field());
            assertEquals("BAD_FLD", error.category());
            assertEquals("NOT_APPLICABLE_TO_REF_DATA", error.subcategory());
            assertEquals(Set.of(EQUITY), result.value().keySet(), "the security answered; the field did not");
            assertNull(result.value().get(EQUITY).get(asAPrice));
        }

        /**
         * The same refusal, with the field asked for as the bulk field it is: the answer is the same error and no
         * rows, since what Bloomberg echoed says nothing about the members of an index either.
         */
        @Test
        public void aRefusedBulkFieldIsTheSameError() {
            List<Field<?>> fields = List.of(Fields.INDX_MWEIGHT_HIST);
            Parsers.Reference parser = new Parsers.Reference(fields);
            for (Element message : reference(values -> { }, List.of(EQUITY), onTheRecordedDate(), fields)) {
                parser.add(message);
            }
            Result<Map<String, FieldData>> result = parser.result();

            assertEquals("BAD_FLD", result.fieldErrors().get(0).category());
            assertNull(result.value().get(EQUITY).get(Fields.INDX_MWEIGHT_HIST));
        }

        /**
         * The date overrides a request for a past date carries, on the date the recordings were made for.
         */
        private Ref onTheRecordedDate() {
            String date = RecordedWindows.AS_OF.format(Requests.REQUEST_DATE);
            return Ref.defaults().override("END_DATE_OVERRIDE", date).override("REFERENCE_DATE", date);
        }

        /**
         * A value the type a handle declares cannot hold is an error on that field and nothing more: the fields of
         * the same security that did convert are answered.
         */
        @Test
        public void aValueTheFieldsTypeCannotHoldIsAnErrorOnThatFieldOnly() {
            Field<Double> nameAsAPrice = Field.of(Fields.NAME.name(), Double.class);
            List<Field<?>> fields = List.of(Fields.PX_LAST, nameAsAPrice, Fields.EQY_SH_OUT);
            Parsers.Reference parser = new Parsers.Reference(fields);
            for (Element message : reference(values -> values
                    .set(EQUITY, "PX_LAST", 123.5)
                    .set(EQUITY, "NAME", "Big Blue")
                    .set(EQUITY, "EQY_SH_OUT", 900.5), List.of(EQUITY), fields)) {
                parser.add(message);
            }
            Result<Map<String, FieldData>> result = parser.result();

            FieldError error = result.fieldErrors().get(0);
            assertEquals(EQUITY, error.security());
            assertEquals(nameAsAPrice, error.field());
            assertEquals("BAD_RESPONSE", error.category());
            assertTrue(error.message().contains("Big Blue"), error.message());
            FieldData row = result.value().get(EQUITY);
            assertNull(row.get(nameAsAPrice));
            assertEquals(123.5, row.get(Fields.PX_LAST));
            assertEquals(900.5, row.get(Fields.EQY_SH_OUT));
        }

        @Test
        public void bulkFieldsBecomeRecords() {
            List<Field<?>> fields = List.of(Fields.DVD_HIST);
            Parsers.Reference parser = new Parsers.Reference(fields);
            for (Element message : reference(values -> values
                    .set(EQUITY, "DVD_HIST", 0, "Dividend Amount", 1.25)
                    .set(EQUITY, "DVD_HIST", 0, "Dividend Type", "Regular Cash"),
                    List.of(EQUITY), dividendWindow(), fields)) {
                parser.add(message);
            }

            List<Fields.Dividend> dividends = parser.result().value().get(EQUITY).get(Fields.DVD_HIST);
            assertFalse(dividends.isEmpty());
            assertEquals(1.25, dividends.get(0).dividendAmount());
            assertEquals("Regular Cash", dividends.get(0).dividendType());
            assertNotNull(dividends.get(0).exDate());
        }

        record PositiveDividend(@Field.Name("Ex-Date") LocalDate exDate,
                                @Field.Name("Dividend Amount") double dividendAmount) {
            PositiveDividend {
                if (dividendAmount < 0) throw new IllegalStateException("a negative dividend");
            }
        }

        /**
         * A row its record refuses is left out of the field, which keeps its other rows, and the error names the row.
         */
        @Test
        public void aBulkRowItsRecordRefusesIsLeftOutAndReported() {
            Field<List<PositiveDividend>> dividends = Field.bulk("DVD_HIST", PositiveDividend.class);
            List<Field<?>> fields = List.of(dividends);
            Parsers.Reference parser = new Parsers.Reference(fields);
            for (Element message : reference(values -> values
                    .set(EQUITY, "DVD_HIST", 0, "Dividend Amount", 1.25)
                    .set(EQUITY, "DVD_HIST", 1, "Dividend Amount", -1.0),
                    List.of(EQUITY), dividendWindow(), List.of(Fields.DVD_HIST))) {
                parser.add(message);
            }
            Result<Map<String, FieldData>> result = parser.result();

            List<PositiveDividend> kept = result.value().get(EQUITY).get(dividends);
            assertEquals(1.25, kept.get(0).dividendAmount());
            assertTrue(kept.stream().noneMatch(d -> d.dividendAmount() < 0), kept.toString());
            FieldError error = result.fieldErrors().get(0);
            assertEquals("BAD_RESPONSE", error.category());
            assertTrue(error.message().contains("row 2") && error.message().contains("a negative dividend"),
                    error.message());
        }

        @Test
        public void bulkRowsAreMapsOfBloombergsColumns() {
            Field<List<Map<String, Object>>> dividends = Field.bulkRows("DVD_HIST");
            Parsers.Reference parser = new Parsers.Reference(List.of(dividends));
            for (Element message : reference(values -> values
                    .set(EQUITY, "DVD_HIST", 0, "Dividend Amount", 1.25)
                    .set(EQUITY, "DVD_HIST", 0, "Dividend Type", "Regular Cash"),
                    List.of(EQUITY), dividendWindow(), List.of(dividends))) {
                parser.add(message);
            }

            List<Map<String, Object>> rows = parser.result().value().get(EQUITY).get(dividends);
            assertFalse(rows.isEmpty());
            assertEquals(1.25, rows.get(0).get("Dividend Amount"));
            assertEquals("Regular Cash", rows.get(0).get("Dividend Type"));
            assertTrue(rows.get(0).get("Ex-Date") instanceof LocalDate, String.valueOf(rows.get(0)));
        }

        /**
         * The dates a bulk field of dividends is asked for, as Bloomberg's own two overrides.
         */
        private Ref dividendWindow() {
            return Ref.defaults()
                    .override("DVD_START_DT", RecordedWindows.DIVIDENDS.from().format(Requests.REQUEST_DATE))
                    .override("DVD_END_DT", RecordedWindows.DIVIDENDS.to().format(Requests.REQUEST_DATE));
        }

        /**
         * Two responses of two requests, each answering for a security the other does not: the parser holds both.
         */
        @Test
        public void severalMessagesAreMerged() {
            Parsers.Reference parser = new Parsers.Reference(SEVERAL_FIELDS);
            for (Element message : reference(values -> values.set(EQUITY, "NAME", "Big Blue"),
                    List.of(EQUITY), SEVERAL_FIELDS)) {
                parser.add(message);
            }
            for (Element message : reference(values -> values.set(OTHER_EQUITY, "PX_LAST", 99.5),
                    List.of(EQUITY, OTHER_EQUITY, UNKNOWN_SECURITY), PX_LAST)) {
                parser.add(message, PX_LAST);
            }
            Map<String, FieldData> rows = parser.result().value();

            assertEquals(Set.of(EQUITY, OTHER_EQUITY), rows.keySet());
            assertEquals("Big Blue", rows.get(EQUITY).get(Fields.NAME), "what only the first response carried");
            assertEquals(99.5, rows.get(OTHER_EQUITY).get(Fields.PX_LAST), "what only the second one carried");
        }

        @Test
        public void scaledFieldsAreScaledOnTheWayIn() {
            Field<Double> shares = Fields.EQY_SH_OUT.scaled(1e6);
            Parsers.Reference parser = new Parsers.Reference(List.of(shares));
            for (Element message : reference(values -> values.set(EQUITY, "EQY_SH_OUT", 900.5),
                    List.of(EQUITY), SEVERAL_FIELDS)) {
                parser.add(message);
            }

            assertEquals(900_500_000d, parser.result().value().get(EQUITY).get(shares));
        }

        /**
         * Two handles for the same field with different scales are both answered by the one element.
         */
        @Test
        public void everyHandleOfAFieldGetsTheValue() {
            Field<Double> millions = Fields.EQY_SH_OUT;
            Field<Double> shares = Fields.EQY_SH_OUT.scaled(1e6);
            Parsers.Reference parser = new Parsers.Reference(List.of(millions, shares));
            for (Element message : reference(values -> values.set(EQUITY, "EQY_SH_OUT", 900.5),
                    List.of(EQUITY), SEVERAL_FIELDS)) {
                parser.add(message);
            }

            FieldData row = parser.result().value().get(EQUITY);
            assertEquals(900.5, row.get(millions));
            assertEquals(900_500_000d, row.get(shares));
        }

        /**
         * The responses of several requests, one per override group, merge into one answer: each response names the
         * handles it answers, so two handles of the same field with different overrides get their own values.
         */
        @Test
        public void responsesOfSeveralOverrideGroupsAreMerged() {
            Field<Double> inDollars = Fields.CRNCY_ADJ_PX_LAST.override(CURRENCY_OVERRIDE, "USD");
            Field<Double> inEuros = Fields.CRNCY_ADJ_PX_LAST.override(CURRENCY_OVERRIDE, "EUR");
            Parsers.Reference parser = new Parsers.Reference(List.of(inDollars, inEuros));
            for (Element message : reference(values -> values.set(EQUITY, "CRNCY_ADJ_PX_LAST", 5.0),
                    List.of(EQUITY), List.of(inDollars))) {
                parser.add(message, List.of(inDollars));
            }
            for (Element message : reference(values -> values.set(EQUITY, "CRNCY_ADJ_PX_LAST", 6.0),
                    List.of(EQUITY), List.of(inEuros))) {
                parser.add(message, List.of(inEuros));
            }

            FieldData row = parser.result().value().get(EQUITY);
            assertEquals(5.0, row.get(inDollars));
            assertEquals(6.0, row.get(inEuros));
        }

        /**
         * An override value Bloomberg does not know is not reported at all: the security block comes back with an
         * empty {@code fieldData} and no error anywhere, so the field simply has no value.
         */
        @Test
        public void anInvalidOverrideValueLeavesTheFieldWithoutAValue() {
            List<Field<?>> fields = List.of(Fields.CRNCY_ADJ_PX_LAST);
            Parsers.Reference parser = new Parsers.Reference(fields);
            for (Element message : reference(values -> { }, List.of(EQUITY),
                    Ref.defaults().override(CURRENCY_OVERRIDE, "ZZZ"), fields)) {
                parser.add(message);
            }
            Result<Map<String, FieldData>> result = parser.result();

            assertTrue(result.isComplete());
            assertTrue(result.errors().isEmpty());
            assertNull(result.value().get(EQUITY).get(Fields.CRNCY_ADJ_PX_LAST));
        }
    }

    @Nested
    @Tag("unit")
    class Historical {

        @Test
        public void oneSecurityOneField() {
            Parsers.Historical parser = new Parsers.Historical(PX_LAST);
            for (Element message : history(values -> values
                    .set(EQUITY, RecordedWindows.HISTORY.from(), "PX_LAST", 123.5)
                    .set(EQUITY, RecordedWindows.HISTORY.from().plusDays(1), "PX_LAST", 125.5),
                    List.of(EQUITY), Fields.PX_LAST, week())) {
                parser.add(message);
            }

            NavigableMap<LocalDate, Double> series = parser.result(Fields.PX_LAST).value().get(EQUITY);
            assertEquals(5, series.size(), "the trading days of the week asked for");
            assertEquals(List.of(RecordedWindows.HISTORY.from(), RecordedWindows.HISTORY.from().plusDays(1)),
                    List.copyOf(series.keySet()).subList(0, 2));
            assertEquals(123.5, series.get(RecordedWindows.HISTORY.from()));
            assertEquals(125.5, series.get(RecordedWindows.HISTORY.from().plusDays(1)));
        }

        /**
         * Bloomberg answers a request for several securities with one message per security, in the order asked for,
         * and the parser merges them.
         */
        @Test
        public void aMessagePerSecurityIsMerged() {
            List<String> securities = List.of(EQUITY, OTHER_EQUITY, THIRD_EQUITY);
            Parsers.Historical parser = new Parsers.Historical(PX_LAST);
            List<Element> messages = history(values -> values
                    .set(THIRD_EQUITY, RecordedWindows.HISTORY.from(), "PX_LAST", 99.5),
                    securities, Fields.PX_LAST, week());
            for (Element message : messages) parser.add(message);

            assertEquals(securities, messages.stream().map(Historical::securityOf).toList());
            assertEquals(Set.copyOf(securities), parser.result(Fields.PX_LAST).value().keySet());
            assertEquals(99.5, parser.result(Fields.PX_LAST).value().get(THIRD_EQUITY)
                    .get(RecordedWindows.HISTORY.from()));
        }

        private static String securityOf(Element message) {
            return message.getElement("securityData").getElementAsString("security");
        }

        /**
         * A date with no value is a row Bloomberg sends with nothing but the date, which is what a request for every
         * calendar day answers a weekend with.
         */
        @Test
        public void aDateWithoutAValueIsKept() {
            History everyDay = week().days(History.Days.ALL_CALENDAR_DAYS).fill(History.Fill.NIL_VALUE);
            Parsers.Historical parser = new Parsers.Historical(PX_LAST);
            List<Element> messages = history(values -> values
                    .set(EQUITY, RecordedWindows.HISTORY.from(), "PX_LAST", 123.5),
                    List.of(EQUITY), Fields.PX_LAST, everyDay);
            for (Element message : messages) parser.add(message);

            NavigableMap<LocalDate, Double> series = parser.result(Fields.PX_LAST).value().get(EQUITY);
            assertEquals(7, rowsOf(messages.get(0)), "a row per calendar day of the week asked for");
            assertEquals(5, series.size(), "a value only on the days the share traded");
            assertEquals(123.5, series.get(RecordedWindows.HISTORY.from()));
        }

        private static int rowsOf(Element message) {
            return message.getElement("securityData").getElement("fieldData").numValues();
        }

        @Test
        public void aMonthlySeriesHasOnePointPerMonth() {
            History monthly = History.between(RecordedWindows.MONTHS.from(), RecordedWindows.MONTHS.to()).monthly();
            Parsers.Historical parser = new Parsers.Historical(PX_LAST);
            for (Element message : history(values -> { }, List.of(EQUITY), Fields.PX_LAST, monthly)) {
                parser.add(message);
            }

            NavigableMap<LocalDate, Double> series = parser.result(Fields.PX_LAST).value().get(EQUITY);
            assertEquals(6, series.size());
            assertEquals(RecordedWindows.MONTHS.to(), series.lastKey());
        }

        @Test
        public void aWeeklySeriesHasOnePointPerWeekEndingOnTheLastDay() {
            NavigableMap<LocalDate, Double> series = seriesOf(over(RecordedWindows.WEEKS).weekly());

            assertEquals(4, series.size());
            assertEquals(RecordedWindows.WEEKS.to(), series.lastKey());
        }

        /**
         * The quarters of the actual dates are counted back from the last day of the range, three months at a time,
         * so they fall on the day of the month the range ends on rather than on the quarter ends.
         */
        @Test
        public void aQuarterlySeriesHasOnePointPerQuarterCountedBackFromTheLastDay() {
            NavigableMap<LocalDate, Double> series = seriesOf(over(RecordedWindows.QUARTERS).quarterly());

            assertEquals(List.of(LocalDate.of(2025, 3, 30), LocalDate.of(2025, 6, 30), LocalDate.of(2025, 9, 30),
                    LocalDate.of(2025, 12, 30), LocalDate.of(2026, 3, 30), LocalDate.of(2026, 6, 30)),
                    List.copyOf(series.keySet()));
        }

        @Test
        public void aSemiAnnualSeriesHasOnePointPerHalfYear() {
            NavigableMap<LocalDate, Double> series = seriesOf(over(RecordedWindows.HALF_YEARS).semiAnnually());

            assertEquals(5, series.size());
            assertEquals(RecordedWindows.HALF_YEARS.to(), series.lastKey());
        }

        @Test
        public void aYearlySeriesHasOnePointPerYear() {
            NavigableMap<LocalDate, Double> series = seriesOf(over(RecordedWindows.YEARS).yearly());

            assertEquals(5, series.size());
            assertEquals(RecordedWindows.YEARS.to(), series.lastKey());
        }

        /**
         * Calendar quarters end on the quarter ends, and so do the fiscal quarters of a company whose fiscal year is
         * the calendar year.
         */
        @Test
        public void calendarAndFiscalQuartersEndOnTheQuarterEnds() {
            History quarterly = over(RecordedWindows.QUARTERS).quarterly();
            List<LocalDate> quarterEnds = List.of(LocalDate.of(2025, 3, 31), LocalDate.of(2025, 6, 30),
                    LocalDate.of(2025, 9, 30), LocalDate.of(2025, 12, 31), LocalDate.of(2026, 3, 31),
                    LocalDate.of(2026, 6, 30));

            for (History.PeriodAdjustment adjustment : List.of(History.PeriodAdjustment.CALENDAR,
                    History.PeriodAdjustment.FISCAL)) {
                NavigableMap<LocalDate, Double> series = seriesOf(quarterly.periodAdjustment(adjustment));
                assertEquals(quarterEnds, List.copyOf(series.keySet()), adjustment.toString());
            }
        }

        @Test
        public void nonTradingWeekdaysAreTheWeekdaysOfTheRange() {
            History weekdays = week().days(History.Days.NON_TRADING_WEEKDAYS);
            List<Element> messages = history(values -> { }, List.of(EQUITY), Fields.PX_LAST, weekdays);

            assertEquals(5, rowsOf(messages.get(0)), "a row per weekday of the week asked for");
        }

        private static History over(RecordedWindows.Range range) {
            return History.between(range.from(), range.to());
        }

        private static NavigableMap<LocalDate, Double> seriesOf(History options) {
            Parsers.Historical parser = new Parsers.Historical(PX_LAST);
            for (Element message : history(values -> { }, List.of(EQUITY), Fields.PX_LAST, options)) {
                parser.add(message);
            }
            return parser.result(Fields.PX_LAST).value().get(EQUITY);
        }

        @Test
        public void aCurrencyIsAskedForAndTheSeriesIsRead() {
            History inEuros = week().currency(Ccy.of("EUR"));
            FakeTerminal terminal = ask(RequestName.HISTORICAL_DATA,
                    values -> values.set(EQUITY, RecordedWindows.HISTORY.from(), "PX_LAST", 123.5),
                    session -> session.history(List.of(EQUITY), Fields.PX_LAST, inEuros));

            Parsers.Historical parser = new Parsers.Historical(PX_LAST);
            for (Element message : delivered(terminal)) parser.add(message);

            assertEquals("EUR", terminal.sent().get(0).asElement().getElementAsString("currency"));
            assertEquals(123.5, parser.result(Fields.PX_LAST).value().get(EQUITY)
                    .get(RecordedWindows.HISTORY.from()));
        }

        @Test
        public void maxPointsLimitsTheSeries() {
            Parsers.Historical parser = new Parsers.Historical(PX_LAST);
            for (Element message : history(values -> { }, List.of(EQUITY), Fields.PX_LAST, week().maxPoints(2))) {
                parser.add(message);
            }

            assertEquals(2, parser.result(Fields.PX_LAST).value().get(EQUITY).size());
        }

        /**
         * The three adjustments asked for explicitly, which turns the terminal's own defaults off.
         */
        @Test
        public void adjustedPricesAreAskedForWithExplicitFlags() {
            FakeTerminal terminal = ask(RequestName.HISTORICAL_DATA,
                    values -> values.set(EQUITY, RecordedWindows.HISTORY.from(), "PX_LAST", 123.5),
                    session -> session.history(List.of(EQUITY), Fields.PX_LAST, week().adjusted()));

            Element request = terminal.sent().get(0).asElement();
            assertTrue(request.getElement("adjustmentNormal").getValueAsBool());
            assertTrue(request.getElement("adjustmentAbnormal").getValueAsBool());
            assertTrue(request.getElement("adjustmentSplit").getValueAsBool());
            assertFalse(request.getElement("adjustmentFollowDPDF").getValueAsBool());

            Parsers.Historical parser = new Parsers.Historical(PX_LAST);
            for (Element message : delivered(terminal)) parser.add(message);
            assertEquals(123.5, parser.result(Fields.PX_LAST).value().get(EQUITY)
                    .get(RecordedWindows.HISTORY.from()));
        }

        @Test
        public void anInvalidSecurityIsAnError() {
            Parsers.Historical parser = new Parsers.Historical(PX_LAST);
            for (Element message : history(values -> { }, List.of(UNKNOWN_SECURITY), Fields.PX_LAST, week())) {
                parser.add(message);
            }
            Result<Map<String, NavigableMap<LocalDate, Double>>> result = parser.result(Fields.PX_LAST);

            assertFalse(result.isComplete());
            SecurityError error = result.securityErrors().get(0);
            assertEquals("BAD_SEC", error.category());
            assertEquals("INVALID_SECURITY", error.subcategory());
            assertEquals(15, error.code(), "the historical service numbers it differently from the reference one");
            assertTrue(error.message().startsWith("Unknown/Invalid security"), error.message());
        }

        /**
         * A field Bloomberg answers for a security but not over time.
         */
        @Test
        public void aFieldThatDoesNotApplyToHistoryIsAnError() {
            Parsers.Historical parser = new Parsers.Historical(List.of(Fields.NAME));
            for (Element message : history(values -> { }, List.of(EQUITY), Fields.NAME, week())) parser.add(message);

            FieldError error = parser.result(Fields.NAME).fieldErrors().get(0);
            assertEquals(Fields.NAME, error.field());
            assertEquals("BAD_FLD", error.category());
            assertEquals("NOT_APPLICABLE_TO_HIST_DATA", error.subcategory());
        }

        /**
         * A value the type a handle declares cannot hold is an error on that field, reported once for the security
         * however many dates carry such a value, and the handles that can hold it get their series.
         */
        @Test
        public void aValueTheFieldsTypeCannotHoldIsAFieldError() {
            Field<LocalDate> asADate = Field.of(Fields.PX_LAST.name(), LocalDate.class);
            Parsers.Historical parser = new Parsers.Historical(List.of(Fields.PX_LAST, asADate));
            for (Element message : history(values -> values
                    .set(EQUITY, RecordedWindows.HISTORY.from(), "PX_LAST", 123.5),
                    List.of(EQUITY), Fields.PX_LAST, week())) {
                parser.add(message);
            }
            Result<Map<String, NavigableMap<LocalDate, Double>>> result = parser.result(Fields.PX_LAST);

            assertEquals(1, result.fieldErrors().size(), "one error for the field, not one per date");
            FieldError error = result.fieldErrors().get(0);
            assertEquals(EQUITY, error.security());
            assertEquals(asADate, error.field());
            assertEquals("BAD_RESPONSE", error.category());
            assertEquals(5, result.value().get(EQUITY).size(), "the handle that can hold the values keeps its series");
            assertEquals(0, parser.result(asADate).value().get(EQUITY).size());
        }

        @Test
        public void aFieldWithNoDataIsAnEmptySeries() {
            Parsers.Historical parser = new Parsers.Historical(List.of(Fields.PX_LAST, Fields.PX_VOLUME));
            for (Element message : history(values -> { }, List.of(EQUITY), Fields.PX_LAST, week())) parser.add(message);

            assertEquals(0, parser.result(Fields.PX_VOLUME).value().get(EQUITY).size());
        }

        @Test
        public void rowsAreGroupedByDateForRecordMapping() {
            Parsers.Historical parser = new Parsers.Historical(PX_LAST);
            for (Element message : history(values -> values
                    .set(EQUITY, RecordedWindows.HISTORY.from(), "PX_LAST", 123.5),
                    List.of(EQUITY), Fields.PX_LAST, week())) {
                parser.add(message);
            }

            Map<LocalDate, Map<Field<?>, Object>> byDate = parser.byDate().get(EQUITY);
            assertEquals(5, byDate.size());
            assertEquals(123.5, byDate.get(RecordedWindows.HISTORY.from()).get(Fields.PX_LAST));
        }

        /**
         * A field asked for twice, once plain and once with an override, is two requests and two answers, which the
         * parser gives to the handle each of them answers.
         */
        @Test
        public void responsesOfSeveralOverrideGroupsAreMerged() {
            Field<Double> plain = Fields.PX_LAST;
            Field<Double> overridden = Fields.PX_LAST.override(CURRENCY_OVERRIDE, "EUR");
            Parsers.Historical parser = new Parsers.Historical(List.of(plain, overridden));
            for (Element message : history(values -> values
                    .set(EQUITY, RecordedWindows.HISTORY.from(), "PX_LAST", 1.0),
                    List.of(EQUITY), plain, week())) {
                parser.add(message, List.of(plain));
            }
            for (Element message : history(values -> values
                    .set(EQUITY, RecordedWindows.HISTORY.from(), "PX_LAST", 2.0),
                    List.of(EQUITY), overridden, week())) {
                parser.add(message, List.of(overridden));
            }

            assertEquals(1.0, parser.result(plain).value().get(EQUITY).get(RecordedWindows.HISTORY.from()));
            assertEquals(2.0, parser.result(overridden).value().get(EQUITY).get(RecordedWindows.HISTORY.from()));
        }

        /**
         * Bloomberg started adding an offset to some response dates in 2022 (issue 56). No recording carries one, so
         * the date of a recorded row is given an offset here, which is the one thing a recorded date's slot accepts
         * that Bloomberg has not sent.
         */
        @Test
        @Unrecorded("No recorded date carries an offset; issue 56 saw 2022-03-30+00:00 and it cannot be provoked")
        public void bothDateSpellingsAreRead() {
            Datetime withOffset = new Datetime();
            withOffset.setYear(RecordedWindows.HISTORY.from().getYear());
            withOffset.setMonth(RecordedWindows.HISTORY.from().getMonthValue());
            withOffset.setDayOfMonth(RecordedWindows.HISTORY.from().getDayOfMonth());
            withOffset.setTimezoneOffsetMinutes(0);

            List<Element> messages = history(values -> values
                    .set(EQUITY, RecordedWindows.HISTORY.from(), "date", withOffset)
                    .set(EQUITY, RecordedWindows.HISTORY.from(), "PX_LAST", 123.5),
                    List.of(EQUITY), Fields.PX_LAST, week());
            Parsers.Historical parser = new Parsers.Historical(PX_LAST);
            for (Element message : messages) parser.add(message);

            String date = messages.get(0).getElement("securityData").getElement("fieldData")
                    .getValueAsElement(0).getElementAsString("date");
            assertTrue(date.endsWith("+00:00"), date);
            assertEquals(123.5, parser.result(Fields.PX_LAST).value().get(EQUITY)
                    .get(RecordedWindows.HISTORY.from()));
        }

        /**
         * The date of a row is read as a date, so a spelling Bloomberg has not used yet, here a time part, does not
         * drop the row.
         */
        @Test
        @Unrecorded("No recorded date carries a time part; it stands for a spelling Bloomberg has not sent")
        public void aDateWithATimePartIsRead() {
            LocalDate first = RecordedWindows.HISTORY.from();
            Datetime withTime = new Datetime(first.getYear(), first.getMonthValue(), first.getDayOfMonth(), 0, 0, 0, 0);

            List<Element> messages = history(values -> values
                    .set(EQUITY, first, "date", withTime)
                    .set(EQUITY, first, "PX_LAST", 123.5),
                    List.of(EQUITY), Fields.PX_LAST, week());
            Parsers.Historical parser = new Parsers.Historical(PX_LAST);
            for (Element message : messages) parser.add(message);

            assertEquals(123.5, parser.result(Fields.PX_LAST).value().get(EQUITY).get(first));
            assertEquals(List.of(), parser.errors());
        }
    }

    /**
     * The bar parser, on the recording of a week of hourly bars of an index. A test that asserts on a number puts it
     * into the recorded bar first; the times are Bloomberg's own, since a recording keeps them.
     */
    @Nested
    @Tag("unit")
    class Bars {

        @Test
        public void aBarIsARecord() {
            FakeTerminal terminal = new FakeTerminal().answers(RequestName.INTRADAY_BAR, bars -> bars
                    .set(0, "open", 1.0)
                    .set(0, "high", 2.0)
                    .set(0, "low", 3.0)
                    .set(0, "close", 4.0)
                    .set(0, "volume", 1000)
                    .set(0, "numEvents", 42)
                    .set(0, "value", 1234.5));

            try (BloombergSession session = terminal.connect()) {
                Bar bar = session.bars(INDEX, hourly(RecordedWindows.BARS)).get(0);

                assertEquals(1.0, bar.open());
                assertEquals(2.0, bar.high());
                assertEquals(3.0, bar.low());
                assertEquals(4.0, bar.close());
                assertEquals(1000, bar.volume());
                assertEquals(42, bar.numEvents());
                assertEquals(1234.5, bar.value());
                assertFalse(bar.time().isBefore(RecordedWindows.BARS.from()), "the bar sits in the window asked for");
                assertFalse(bar.time().isAfter(RecordedWindows.BARS.to()));
            }
        }

        @Test
        public void aWindowWithNoBarsIsAnEmptyResult() {
            try (BloombergSession session = new FakeTerminal().connect()) {
                assertTrue(session.bars(INDEX, hourly(RecordedWindows.NO_BARS)).isEmpty());
            }
        }

        @Test
        public void anInvalidSecurityIsASecurityErrorNotAFailedRequest() {
            try (BloombergSession session = new FakeTerminal().connect()) {
                BloombergDataException e = assertThrows(BloombergDataException.class,
                        () -> session.bars(UNKNOWN_SECURITY, hourly(RecordedWindows.BARS)));

                assertEquals(1, e.errors().size());
                assertInstanceOf(SecurityError.class, e.errors().get(0));
                assertEquals(UNKNOWN_SECURITY, e.errors().get(0).security());
                assertEquals("BAD_SEC", e.errors().get(0).category());
            }
        }

        /**
         * Bloomberg keeps intraday bars for about a hundred and forty days and says nothing about a window further
         * back: no error, an empty answer.
         */
        @Test
        public void aWindowOlderThanTheArchiveIsAnEmptyResult() {
            try (BloombergSession session = new FakeTerminal().connect()) {
                assertTrue(session.bars(INDEX, hourly(RecordedWindows.BEYOND_THE_ARCHIVE)).isEmpty());
            }
        }

        /**
         * Every event type a bar can be made of is sent, one request each, so that a refusal of one does not hide
         * what Bloomberg answers for the others.
         */
        @Test
        public void everyEventTypeOfACurrencyIsAnsweredWithItsBars() {
            Map<com.assylias.jbloomberg.api.Bars.EventType, Object> answers = new LinkedHashMap<>();
            try (BloombergSession session = new FakeTerminal().connect()) {
                for (com.assylias.jbloomberg.api.Bars.EventType type : List.of(
                        com.assylias.jbloomberg.api.Bars.EventType.BID, com.assylias.jbloomberg.api.Bars.EventType.ASK,
                        com.assylias.jbloomberg.api.Bars.EventType.BID_BEST,
                        com.assylias.jbloomberg.api.Bars.EventType.ASK_BEST,
                        com.assylias.jbloomberg.api.Bars.EventType.BEST_BID,
                        com.assylias.jbloomberg.api.Bars.EventType.BEST_ASK)) {
                    answers.put(type, barsOrFailure(session, CURRENCY, hourly(RecordedWindows.TWO_HOURS).eventType(type)));
                }
            }

            answers.forEach((type, answer) -> assertEquals(2, ((List<?>) answer).size(), type + ": " + answer));
        }

        @Test
        public void minuteBarsOfAnIndexStartAtItsOpen() {
            try (BloombergSession session = new FakeTerminal().connect()) {
                List<Bar> bars = session.bars(INDEX, com.assylias.jbloomberg.api.Bars.between(
                        RecordedWindows.TWO_HOURS.from(), RecordedWindows.TWO_HOURS.to(), Duration.ofMinutes(1)));

                assertEquals(90, bars.size());
                assertEquals(RecordedWindows.TWO_HOURS.from().plus(Duration.ofMinutes(30)), bars.get(0).time());
            }
        }

        @Test
        public void aBarLongerThanTheWindowIsOneBarFromTheOpen() {
            try (BloombergSession session = new FakeTerminal().connect()) {
                List<Bar> bars = session.bars(INDEX, com.assylias.jbloomberg.api.Bars.between(
                        RecordedWindows.TWO_HOURS.from(), RecordedWindows.TWO_HOURS.to(), Duration.ofHours(4)));

                assertEquals(1, bars.size());
                assertEquals(RecordedWindows.TWO_HOURS.from().plus(Duration.ofMinutes(30)), bars.get(0).time());
            }
        }

        /**
         * The hourly bars of an index that opens half an hour into the window are counted from its first trade, at
         * the half hour; the initial bar asked for is put before them, at the start of the window.
         */
        @Test
        public void anInitialBarIsFilledAtTheStartOfTheWindowWhenAskedFor() {
            try (BloombergSession session = new FakeTerminal().connect()) {
                List<Bar> bars = session.bars(INDEX, hourly(RecordedWindows.TWO_HOURS).fillInitialBar(true));

                Instant from = RecordedWindows.TWO_HOURS.from();
                assertEquals(List.of(from, from.plus(Duration.ofMinutes(30)), from.plus(Duration.ofMinutes(90))),
                        bars.stream().map(Bar::time).toList());
            }
        }

        private static Object barsOrFailure(BloombergSession session, String security,
                                            com.assylias.jbloomberg.api.Bars options) {
            try {
                return session.bars(security, options);
            } catch (RuntimeException e) {
                return e;
            }
        }
    }

    /**
     * The tick parser, on the recordings of a few seconds of a currency. Condition and exchange codes are only in the
     * recording of the request that asked for them, which is what settles their element names.
     */
    @Nested
    @Tag("unit")
    class Ticks {

        @Test
        public void aTickIsARecord() {
            FakeTerminal terminal = new FakeTerminal().answers(RequestName.INTRADAY_TICK, ticks -> ticks
                    .set(0, "value", 4200.5)
                    .set(0, "size", 100));

            try (BloombergSession session = terminal.connect()) {
                Tick tick = trades(session, RecordedWindows.TICKS).get(0);

                assertEquals(TickType.TRADE, tick.type());
                assertEquals(4200.5, tick.value());
                assertEquals(100, tick.size());
                assertNull(tick.conditionCodes(), "the request did not ask for condition codes");
                assertNull(tick.exchangeCode(), "nor for exchange codes");
                assertFalse(tick.time().isBefore(RecordedWindows.TICKS.from()), "the tick sits in the window asked for");
                assertFalse(tick.time().isAfter(RecordedWindows.TICKS.to()));
            }
        }

        /**
         * A currency's trades carry an exchange code and no condition codes at all, so the codes are read from the
         * trades of a share, where Bloomberg sends both. Only some trades carry condition codes, which is why the
         * test looks for one rather than naming a row.
         */
        @Test
        public void conditionAndExchangeCodesAreReadWhenPresent() {
            FakeTerminal terminal = new FakeTerminal().answers(RequestName.INTRADAY_TICK,
                    ticks -> ticks.set(0, "exchangeCode", "UN"));

            try (BloombergSession session = terminal.connect()) {
                List<Tick> ticks = codedTrades(session);

                assertEquals("UN", ticks.get(0).exchangeCode());
                assertTrue(ticks.stream().anyMatch(tick -> tick.conditionCodes() != null),
                        "no recorded trade carries condition codes");
            }
        }

        @Test
        public void repeatedTradesAreNotConflated() {
            FakeTerminal terminal = new FakeTerminal().answers(RequestName.INTRADAY_TICK, ticks -> ticks
                    .set(0, "value", 4200.5)
                    .set(0, "size", 100)
                    .duplicate(0, 1));

            try (BloombergSession session = terminal.connect()) {
                List<Tick> ticks = trades(session, RecordedWindows.TICKS);

                assertEquals(ticks.get(0), ticks.get(1), "the same trade twice is two ticks");
            }
        }

        @Test
        public void everyTypeIsReadFromTheEnumeration() {
            try (BloombergSession session = new FakeTerminal().connect();
                 ResponseStream<Tick> ticks = session.ticks(CURRENCY, com.assylias.jbloomberg.api.Ticks.between(
                         RecordedWindows.TICKS.from(), RecordedWindows.TICKS.to(),
                         TickType.BID, TickType.ASK, TickType.TRADE))) {

                assertEquals(Set.of(TickType.BID, TickType.ASK, TickType.TRADE),
                        ticks.stream().map(Tick::type).collect(Collectors.toSet()));
            }
        }

        /**
         * An option such as {@code includeNonPlottableEvents} brings event types the enum does not name. No recording
         * holds one: the shape is the recorded one and only the constant is invented, which is the one thing an
         * ENUMERATION slot accepts.
         */
        @Test
        @Unrecorded("No recording holds a tick type the library does not know; the constant is put into a "
                + "recorded enumeration slot")
        public void anUnknownTypeIsOtherAndTheTicksAfterItAreRead() {
            FakeTerminal terminal = new FakeTerminal().answers(RequestName.INTRADAY_TICK,
                    ticks -> ticks.set(0, "type", "SOMETHING_NEW"));
            int recorded;
            try (BloombergSession session = new FakeTerminal().connect()) {
                recorded = trades(session, RecordedWindows.TICKS).size();
            }

            try (BloombergSession session = terminal.connect()) {
                List<Tick> ticks = trades(session, RecordedWindows.TICKS);

                assertEquals(TickType.OTHER, ticks.get(0).type());
                assertEquals(TickType.TRADE, ticks.get(1).type());
                assertEquals(recorded, ticks.size());
            }
        }

        @Test
        public void anInvalidSecurityIsASecurityError() {
            try (BloombergSession session = new FakeTerminal().connect();
                 ResponseStream<Tick> rows = session.ticks(UNKNOWN_SECURITY, com.assylias.jbloomberg.api.Ticks.between(
                         RecordedWindows.TICKS.from(), RecordedWindows.TICKS.to(), TickType.TRADE))) {
                BloombergDataException e = assertThrows(BloombergDataException.class,
                        () -> rows.forEach(tick -> { }));

                assertEquals(1, e.errors().size());
                assertInstanceOf(SecurityError.class, e.errors().get(0));
                assertEquals(UNKNOWN_SECURITY, e.errors().get(0).security());
                assertEquals("BAD_SEC", e.errors().get(0).category());
                assertEquals(e.errors(), rows.errors());
            }
        }

        @Test
        public void aWindowWithNoTicksIsAnEmptyResult() {
            try (BloombergSession session = new FakeTerminal().connect()) {
                assertTrue(trades(session, RecordedWindows.NO_TICKS).isEmpty());
            }
        }

        /**
         * Bloomberg keeps ticks for about a hundred and forty days and says nothing about a window further back: no
         * error, an empty answer.
         */
        @Test
        public void aWindowOlderThanTheArchiveIsAnEmptyResult() {
            try (BloombergSession session = new FakeTerminal().connect()) {
                assertTrue(trades(session, RecordedWindows.BEYOND_THE_ARCHIVE).isEmpty());
            }
        }

        @Test
        public void streamHandsOverTheTicksOfEveryMessage() {
            Parsers.Ticks parser = new Parsers.Ticks(CURRENCY);
            List<Tick> streamed = new ArrayList<>();
            for (Element message : recordedTicks()) {
                parser.stream(message).forEachRemaining(streamed::add);
            }

            assertFalse(streamed.isEmpty());
        }

        /**
         * Each of the other event types of a currency is sent on its own, so that a refusal of one does not hide what
         * Bloomberg answers for the others. None is refused; a currency has no mid price ticks, and its answer is
         * empty rather than an error; the ticks asked for as {@code AT_TRADE} come back typed {@code TRADE}.
         */
        @Test
        public void everyOtherEventTypeOfACurrencyIsAnsweredWithTicksOfThatType() {
            Map<TickType, Object> answers = new LinkedHashMap<>();
            try (BloombergSession session = new FakeTerminal().connect()) {
                for (TickType type : List.of(TickType.BID_BEST, TickType.ASK_BEST, TickType.MID_PRICE,
                        TickType.AT_TRADE, TickType.BEST_BID, TickType.BEST_ASK)) {
                    answers.put(type, ticksOrFailure(session, CURRENCY, RecordedWindows.OTHER_TICKS, type));
                }
            }

            answers.forEach((type, answer) -> {
                List<?> ticks = assertInstanceOf(List.class, answer, type + ": " + answer);
                assertEquals(type == TickType.MID_PRICE, ticks.isEmpty(), type.toString());
                TickType answered = type == TickType.AT_TRADE ? TickType.TRADE : type;
                assertTrue(ticks.stream().allMatch(tick -> ((Tick) tick).type() == answered), type + ": " + ticks);
            });
        }

        @Test
        public void aFutureSettlesOnceADay() {
            try (BloombergSession session = new FakeTerminal().connect()) {
                Object answer = ticksOrFailure(session, "ESA Index", RecordedWindows.DAY, TickType.SETTLE);

                List<?> ticks = assertInstanceOf(List.class, answer, String.valueOf(answer));
                assertFalse(ticks.isEmpty());
                assertTrue(ticks.stream().allMatch(tick -> ((Tick) tick).type() == TickType.SETTLE), ticks.toString());
            }
        }

        private static Object ticksOrFailure(BloombergSession session, String security, RecordedWindows.Window window,
                                             TickType type) {
            try (ResponseStream<Tick> rows = session.ticks(security, com.assylias.jbloomberg.api.Ticks.between(
                    window.from(), window.to(), type))) {
                return rows.stream().toList();
            } catch (RuntimeException e) {
                return e;
            }
        }

        private List<Tick> trades(BloombergSession session, RecordedWindows.Window window) {
            try (ResponseStream<Tick> rows = session.ticks(CURRENCY, com.assylias.jbloomberg.api.Ticks.between(
                    window.from(), window.to(), TickType.TRADE))) {
                return rows.stream().toList();
            }
        }

        private List<Tick> codedTrades(BloombergSession session) {
            try (ResponseStream<Tick> rows = session.ticks(EQUITY, com.assylias.jbloomberg.api.Ticks.between(
                            RecordedWindows.TICKS_WITH_CODES.from(), RecordedWindows.TICKS_WITH_CODES.to(), TickType.TRADE)
                    .conditionCodes(true)
                    .exchangeCodes(true))) {
                return rows.stream().toList();
            }
        }
    }

    @Nested
    @Tag("unit")
    class Entitlements {

        /**
         * The answer a Server API host gave for a user, recorded there since a desktop terminal answers none; it keeps
         * three of the user's ids, as stand-ins.
         */
        @Test
        public void entitlementsAreRead() {
            Request request = Schemas.service(RequestName.USER_ENTITLEMENTS.service().uri())
                    .createRequest(RequestName.USER_ENTITLEMENTS.toString());
            Requests.userEntitlements(request, 1234);
            Path file = Recordings.find(Recordings.RECORDED.resolve(RequestName.USER_ENTITLEMENTS.toString()),
                    Recordings.keyHex(RequestKey.key(request, false)));
            assertNotNull(file, "no recorded answer to the entitlements of a user");
            Element response = Recordings.element(Recordings.read(file).events().get(0).messages().get(0).element());

            Parsers.Entitlements parser = new Parsers.Entitlements();
            parser.add(response);

            assertEquals(Set.of(1, 2, 3), parser.result());
        }

        @Test
        @Unrecorded("A message other than the answer to the request is what is ignored here")
        public void anUnknownResponseIsIgnored() {
            Parsers.Entitlements parser = new Parsers.Entitlements();
            parser.add(Invented.seq("SomethingElse").build());
            assertTrue(parser.result().isEmpty());
        }

        @Test
        public void theResultIsUnmodifiable() {
            Parsers.Entitlements parser = new Parsers.Entitlements();
            Set<Integer> eids = parser.result();
            assertThrows(UnsupportedOperationException.class, () -> eids.add(1));
        }
    }

    /**
     * What the field service says about a field, read from a FieldInfoRequest or a FieldSearchRequest response.
     */
    @Nested
    @Tag("unit")
    class FieldInfos {

        /**
         * A field is asked for by mnemonic and answered under its id, which is what the mnemonic is a name for.
         * Bloomberg leaves the categories out of a field-information answer; a search carries them.
         */
        @Test
        public void aFieldIsRead() {
            Field.Info info = infos(values -> values.set("PX_LAST", "description", "The last price"),
                    "PX_LAST").get(0);

            assertEquals("PX_LAST", info.name());
            assertEquals("PX_LAST", info.mnemonic());
            assertEquals("The last price", info.description());
            assertEquals(Double.class, info.type());
            assertFalse(info.bulk());
            assertTrue(info.categories().isEmpty());
            assertFalse(info.overrides().isEmpty(), "the fields that override a price");
        }

        /**
         * A bulk field is the one whose {@code ftype} is {@code BulkFormat}; its {@code datatype} is {@code String}
         * like any other. Its overrides are named by field id, not by mnemonic.
         */
        @Test
        public void overridesAndBulkAreRead() {
            Field.Info info = infos(values -> { }, "DVD_HIST").get(0);

            assertTrue(info.bulk());
            assertEquals(List.class, info.type());
            assertEquals(List.of("DV003", "DV004"), info.overrides());
        }

        @Test
        public void anUnknownFieldIsLeftOut() {
            assertTrue(infos(values -> { }, UNKNOWN_FIELD.name()).isEmpty());
        }

        @Test
        public void aSearchAnswersEveryFieldItFinds() {
            Parsers.FieldInfos parser = new Parsers.FieldInfos();
            for (Element message : delivered(ask(RequestName.FIELD_SEARCH,
                    values -> values.set("PX_LAST", "description", "The last price"),
                    session -> session.fieldSearch(SEARCH)))) {
                parser.add(message);
            }

            List<Field.Info> found = parser.result();
            assertTrue(found.size() > 1, "a search answers with every field it matches");
            Field.Info last = found.stream().filter(info -> info.name().equals("PX_LAST")).findFirst().orElseThrow();
            assertEquals("The last price", last.description());
            assertFalse(last.categories().isEmpty(), "a search says which categories a field belongs to");
        }

        @Test
        public void datatypesBecomeJavaTypes() {
            assertEquals(Double.class, Parsers.FieldInfos.type("Double", ""));
            assertEquals(Integer.class, Parsers.FieldInfos.type("Int32", ""));
            assertEquals(Long.class, Parsers.FieldInfos.type("Int64", ""));
            assertEquals(String.class, Parsers.FieldInfos.type("String", ""));
            assertEquals(LocalDate.class, Parsers.FieldInfos.type("Date", ""));
            assertEquals(LocalDate.class, Parsers.FieldInfos.type("Datetime", "Date"));
            assertEquals(java.time.temporal.Temporal.class, Parsers.FieldInfos.type("Datetime", "Time"));
            assertEquals(java.time.temporal.Temporal.class, Parsers.FieldInfos.type("Time", ""));
            assertEquals(Boolean.class, Parsers.FieldInfos.type("Bool", ""));
            assertEquals(Object.class, Parsers.FieldInfos.type("Something", ""));
        }

        private List<Field.Info> infos(Consumer<Substitution> values, String field) {
            Parsers.FieldInfos parser = new Parsers.FieldInfos();
            for (Element message : delivered(ask(RequestName.FIELD_INFO, values,
                    session -> session.fieldInfo(field)))) {
                parser.add(message);
            }
            return parser.result();
        }
    }

    /**
     * What Bloomberg says when it refuses the request itself rather than a security or a field. The library rejects
     * each of these before they reach the wire, so they go out through the any-request path, which is also the only
     * way to ask for an operation the typed API does not name.
     */
    @Nested
    @Tag("unit")
    class Refusals {

        private static final String INSTRUMENTS = "//blp/instruments";
        private static final String INSTRUMENT_LIST = "instrumentListRequest";

        @Test
        public void aReferenceRequestWithNoSecuritiesIsRefused() {
            Parsers.Reference parser = new Parsers.Reference(PX_LAST);
            List<Element> messages = noSecurities();

            RequestException e = assertThrows(RequestException.class, () -> parser.add(messages.get(0)));
            assertEquals("BAD_ARGS", e.category());
            assertEquals(5, e.code());
            assertEquals("BAD_ARGS - No securities specified [nid:NODE] ", e.getMessage());
        }

        @Test
        public void aHistoricalRequestThatEndsBeforeItStartsIsRefused() {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("securities", List.of(EQUITY));
            body.put("fields", List.of(Fields.PX_LAST.name()));
            body.put("startDate", RecordedWindows.HISTORY.to().format(Requests.REQUEST_DATE));
            body.put("endDate", RecordedWindows.HISTORY.from().format(Requests.REQUEST_DATE));
            List<Element> messages = anyRequest(ServiceUri.REFERENCE_DATA.uri(),
                    RequestName.HISTORICAL_DATA.toString(), body);

            Parsers.Historical parser = new Parsers.Historical(PX_LAST);
            RequestException e = assertThrows(RequestException.class, () -> parser.add(messages.get(0)));
            assertEquals("BAD_ARGS", e.category());
            assertTrue(e.getMessage().contains("Invalid start date specified"), e.getMessage());
        }

        /**
         * The escape hatch, on a service the typed API does not name: the answer is read as trees of values, since
         * nothing knows the shape of an operation the library does not build.
         */
        @Test
        public void anInstrumentListRequestIsAnsweredAsTrees() {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("query", "IBM");
            body.put("maxResults", 10);
            List<Element> messages = anyRequest(INSTRUMENTS, INSTRUMENT_LIST, body);

            assertEquals(1, messages.size());
            Object results = Values.REFERENCE.of(messages.get(0));
            assertInstanceOf(Map.class, results);
            assertFalse(((List<?>) ((Map<?, ?>) results).get("results")).isEmpty());
        }

        /**
         * The field service reads a response error through the same code as the data services, and no request of it
         * has been refused, so the refusal of a reference request stands in.
         */
        @Test
        @Unrecorded("No response error of the field service was recorded: the refusal of a reference request is read "
                + "by the same code and stands in")
        public void aResponseErrorFailsAFieldRequest() {
            Parsers.FieldInfos parser = new Parsers.FieldInfos();
            List<Element> messages = noSecurities();

            assertThrows(RequestException.class, () -> parser.add(messages.get(0)));
        }
    }

    @Nested
    @Tag("unit")
    class NoLifecycle {

        @Test
        public void aParserIsAFoldOverMessages() {
            List<Element> messages = recordedBars();

            Parsers.Bars parser = new Parsers.Bars(INDEX);
            for (Element message : messages) parser.add(message);
            int once = parser.result().value().size();
            for (Element message : messages) parser.add(message);

            assertEquals(2 * once, parser.result().value().size());
        }

        /**
         * A recorded response with its security block taken out: the {@code securityData} array is there and holds
         * nothing, which is the shape of an answer with no data in it.
         */
        @Test
        @Unrecorded("No recording shows a response without any security: its only block is removed")
        public void anEmptyResponseIsAnEmptyResult() {
            Parsers.Reference parser = new Parsers.Reference(PX_LAST);
            for (Element message : reference(values -> values.remove(EQUITY), List.of(EQUITY), SEVERAL_FIELDS)) {
                parser.add(message);
            }

            assertTrue(parser.result().value().isEmpty());
            assertTrue(parser.result().isComplete());
        }
    }

    @Nested
    @Tag("unit")
    class Errors {

        /**
         * A subscription and a session status name an error's parts {@code errorCode} and {@code description}, where
         * a request names them {@code code} and {@code message}. Both are read, and the recording of a session
         * started against a port nothing listens on is where the second spelling comes from.
         */
        @Test
        public void bothSpellingsOfAnErrorAreRead() {
            ErrorInfo info = com.assylias.jbloomberg.api.impl.Errors.of(recordedStartupReason());

            assertEquals("IO_ERROR", info.category());
            assertEquals(-1, info.code());
            assertEquals("Failed to finish connect. Connection refused: getsockopt", info.message());
        }

        /**
         * Bloomberg leaves a subcategory out in two ways: the element with no value at all, which a session status
         * carries, and no element, which the refusal of a request carries. Both read as an error with a category, a
         * code and a message.
         */
        @Test
        public void anErrorWithoutASubcategoryIsStillAnError() {
            ErrorInfo empty = com.assylias.jbloomberg.api.impl.Errors.of(recordedStartupReason());
            assertNull(empty.subcategory(), "the element is there and holds nothing");
            assertEquals("IO_ERROR", empty.category());

            ErrorInfo absent = com.assylias.jbloomberg.api.impl.Errors.of(
                    noSecurities().get(0).getElement("responseError"));
            assertNull(absent.subcategory(), "there is no element at all");
            assertEquals("BAD_ARGS", absent.category());
            assertEquals(5, absent.code());
        }

        /**
         * The reason Bloomberg gave when a session was started against a port nothing listens on.
         */
        private Element recordedStartupReason() {
            Path file = Recordings.find(Recordings.folder(Recordings.RECORDED, Recording.Kind.SESSION),
                    Recordings.keyHex(Recordings.hash(Recorder.SESSION_STARTUP_FAILURE)));
            assertNotNull(file, "no recorded startup failure");
            Recording recording = Recordings.read(file);
            Element failure = Recordings.element(recording.events().get(0).messages().get(0).element());
            return failure.getElement("reason");
        }
    }
}
