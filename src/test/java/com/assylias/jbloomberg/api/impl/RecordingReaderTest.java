package com.assylias.jbloomberg.api.impl;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the reader of the recording format accepts and refuses. That it reads every committed recording as Jackson
 * wrote it is {@link CommittedRecordingsTest}'s concern.
 */
@Tag("unit")
public class RecordingReaderTest {

    private static final Recording.Datetime DATE = new Recording.Datetime(2026, 9, 7, null, null, null, null, null,
            null, List.of(Recording.Datetime.Part.YEAR, Recording.Datetime.Part.MONTH,
            Recording.Datetime.Part.DAY_OF_MONTH));

    private static Recording recording(Recording.Value value) {
        Recording.Element element = new Recording.Element("PX_LAST", "FLOAT64", false, false, value, null, null);
        Recording.Element response = new Recording.Element("Response", "SEQUENCE", false, false, null,
                List.of(element), null);
        return new Recording(Recording.Kind.REQUEST, "ReferenceDataRequest", "//blp/refdata", null, null,
                "2026-09-06T10:00:00Z", "3.26.10.1", true, Recording.Source.AUTOMATIC, null,
                List.of(new Recording.Event("RESPONSE",
                        List.of(new Recording.Message("Response", null, "request", response)))));
    }

    private static final String JSON = RecordingWriter.toJson(recording(Recording.Numeral.of(1.5)));

    private static String refusal(String json) {
        return assertThrows(IllegalArgumentException.class, () -> RecordingReader.read(json)).getMessage();
    }

    private static Recording.Value valueOf(Recording recording) {
        return recording.events().get(0).messages().get(0).element().children().get(0).value();
    }

    // ---- what it accepts --------------------------------------------------------------------------------------------

    @Test
    public void whatTheWriterWrites_readsBackEqual() {
        for (Recording.Value value : List.of(Recording.Numeral.of(1.5), Recording.Numeral.of(-0.0),
                Recording.Numeral.of(1e300), Recording.Numeral.of(Long.MIN_VALUE), Recording.Numeral.of(1.1f),
                new Recording.Bool(true), new Recording.Text("NaN"), new Recording.Text("a \"b\" \\ c\n\t\u0001é€"),
                DATE)) {
            Recording recording = recording(value);
            assertEquals(recording, RecordingReader.read(RecordingWriter.toJson(recording)), value.toString());
        }
    }

    @Test
    public void anyJson_isRead_notOnlyWhatTheWriterWrites() {
        String json = " \n" + JSON.replace("\"value\": 1.5", "\"value\" :\r\n\t1.5E+2")
                .replace("\"name\": \"PX_LAST\"", "\"name\": \"PX\\u005fLAST\\/\\u005F\\uD83D\\uDE00\"");

        Recording recording = RecordingReader.read(json);

        assertEquals(new Recording.Numeral("1.5E+2"), valueOf(recording));
        assertEquals(150.0, ((Recording.Numeral) valueOf(recording)).doubleValue());
        assertEquals("PX_LAST/_\uD83D\uDE00", recording.events().get(0).messages().get(0).element().children().get(0).name());
    }

    // ---- what it refuses --------------------------------------------------------------------------------------------

    @Test
    public void malformedJson_isRefused_sayingWhere() {
        assertEquals("malformed JSON at line 1, column 1: unexpected character 'n'", refusal("not a recording"));
        assertEquals("malformed JSON at line 1, column 1: the text ends where a value is expected", refusal(""));
        assertEquals("malformed JSON at line 2, column 9: expected ':', found ','",
                refusal(JSON.replace("\"kind\": ", "\"kind\",")));
        assertTrue(refusal(JSON + "{}").endsWith("text after the end of the recording"));
        assertTrue(refusal(JSON.substring(0, JSON.length() - 3)).contains("the text ends"));
        assertTrue(refusal(JSON.replace("\"value\": 1.5", "\"value\": 01.5")).contains("found '1'"));
        assertTrue(refusal(JSON.replace("\"value\": 1.5", "\"value\": 1.")).contains("no digit after its point"));
        assertTrue(refusal(JSON.replace("\"value\": 1.5", "\"value\": 1e")).contains("no digit in its exponent"));
        assertTrue(refusal(JSON.replace("\"value\": 1.5", "\"value\": +1")).contains("unexpected character '+'"));
        assertTrue(refusal(JSON.replace("\"value\": 1.5", "\"value\": tru")).contains("unexpected character 't'"));
        assertTrue(refusal(JSON.replace("PX_LAST", "PX\tLAST")).contains("control character"));
        assertTrue(refusal(JSON.replace("PX_LAST", "PX\\xLAST")).contains("unknown escape \\x"));
        assertTrue(refusal(JSON.replace("PX_LAST", "PX\\u00g1")).contains("not hexadecimal"));
        assertTrue(refusal(JSON.replace("PX_LAST", "PX\\u\uFF10\uFF10\uFF15\uFF26")).contains("not hexadecimal"));
    }

    @Test
    public void null_isRefused_sinceAFieldThatDoesNotApplyIsAbsent() {
        String refusal = refusal(JSON.replace("\"value\": 1.5", "\"value\": null"));
        assertTrue(refusal.matches("JSON a recording does not allow at line \\d+, column \\d+: null, which a recording "
                + "does not use: a field that does not apply is absent"), refusal);
    }

    @Test
    public void aKeyTwice_isRefused() {
        String refusal = refusal(JSON.replace("\"value\": 1.5", "\"value\": 1.5, \"value\": 2.5"));
        assertTrue(refusal.contains("the key \"value\" appears twice"), refusal);
    }

    @Test
    public void anIntegerBeyondALong_isRefused() {
        String refusal = refusal(JSON.replace("\"value\": 1.5", "\"value\": 9223372036854775808"));
        assertTrue(refusal.endsWith("an integer beyond a long: 9223372036854775808"), refusal);
        assertEquals(new Recording.Numeral("-9223372036854775808"),
                valueOf(RecordingReader.read(JSON.replace("\"value\": 1.5", "\"value\": -9223372036854775808"))));
    }

    @Test
    public void anUnknownField_isRefused_namingItsPath() {
        assertEquals("the recording: unknown field sanitized",
                refusal(JSON.replace("\"sanitised\"", "\"sanitized\"")));
        assertEquals("the recording.events[0].messages[0].element.children[0]: unknown field colour",
                refusal(JSON.replace("\"value\": 1.5", "\"value\": 1.5, \"colour\": \"red\"")));
    }

    @Test
    public void aMissingField_isRefused_namingIt() {
        assertEquals("the recording: no kind", refusal(JSON.replace("\"kind\": \"request\",\n", "")));
        assertEquals("the recording.events[0].messages[0].element.children[0]: no array",
                refusal(JSON.replace("\"array\": false,\n                \"null\"", "\"null\"")));
    }

    @Test
    public void aValueOfTheWrongType_isRefused() {
        assertEquals("the recording.sanitised: expected a boolean, found \"true\"",
                refusal(JSON.replace("\"sanitised\": true", "\"sanitised\": \"true\"")));
        assertEquals("the recording.events: expected an array, found an object",
                refusal(JSON.replace("\"events\": [", "\"events\": {\"x\": [").replace("\n}\n", "}\n}\n")));
        assertEquals("the recording.events[0].messages[0].element.children[0].value: expected a string, a boolean, "
                        + "a number or an object, found an array",
                refusal(JSON.replace("\"value\": 1.5", "\"value\": [1.5]")));
    }

    @Test
    public void aConstantNotWrittenInLowerCase_isRefused() {
        assertEquals("the recording.kind: unknown value \"REQUEST\"",
                refusal(JSON.replace("\"kind\": \"request\"", "\"kind\": \"REQUEST\"")));
        assertEquals("the recording.source: unknown value \"robot\"",
                refusal(JSON.replace("\"source\": \"automatic\"", "\"source\": \"robot\"")));
    }

    @Test
    public void aDatetime_isReadStrictly() {
        String json = RecordingWriter.toJson(recording(DATE));
        String value = "the recording.events[0].messages[0].element.children[0].value";

        assertEquals(value + ".month: expected an integer, found 9.0", refusal(json.replace("9,", "9.0,")));
        assertEquals(value + ".year: beyond an int, 3000000000", refusal(json.replace("2026", "3000000000")));
        assertEquals(value + ".parts[1]: unknown value \"MONTHS\"", refusal(json.replace("\"MONTH\"", "\"MONTHS\"")));
        assertEquals(value + ": unknown field week", refusal(json.replace("\"day\": 7,", "\"day\": 7, \"week\": 1,")));
        assertEquals(value + ": no parts", refusal(json.replaceAll(",\n *\"parts\": \\[[^\\]]*\\]", "")));
    }

    @Test
    public void whatTheModelRefuses_isRefused_namingWhere() {
        String refusal = refusal(JSON.replace("\"value\": 1.5", "\"value\": 1.5, \"children\": []"));
        assertEquals("the recording.events[0].messages[0].element.children[0]: PX_LAST must have one of value, "
                + "children or values, not several", refusal);
    }

    // ---- numerals ---------------------------------------------------------------------------------------------------

    @Test
    public void aNumeral_isWrittenAsJavaWritesItsType_andEqualWhenWrittenTheSame() {
        assertEquals("1.1", Recording.Numeral.of(1.1f).literal());
        assertEquals("1.100000023841858", Recording.Numeral.of((double) 1.1f).literal());
        assertEquals("1.0E10", Recording.Numeral.of(1e10).literal());
        assertEquals("-0.0", Recording.Numeral.of(-0.0).literal());
        assertEquals(Recording.Numeral.of(5), Recording.Numeral.of(5L));
        assertTrue(Recording.Numeral.of(5).integral());
        assertFalse(Recording.Numeral.of(5.0).integral());
        assertFalse(new Recording.Numeral("5e0").integral());
        assertThrows(IllegalStateException.class, () -> Recording.Numeral.of(5.0).longValue());
        assertThrows(IllegalArgumentException.class, () -> Recording.Numeral.of(Double.NaN));
        assertThrows(IllegalArgumentException.class, () -> Recording.Numeral.of(Float.POSITIVE_INFINITY));
        assertThrows(IllegalArgumentException.class, () -> new Recording.Numeral("NaN"));
        assertThrows(IllegalArgumentException.class, () -> new Recording.Numeral("01"));
    }
}
