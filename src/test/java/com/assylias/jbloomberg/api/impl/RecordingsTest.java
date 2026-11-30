package com.assylias.jbloomberg.api.impl;

import com.bloomberglp.blpapi.CorrelationID;
import com.bloomberglp.blpapi.Datetime;
import com.bloomberglp.blpapi.Element;
import com.bloomberglp.blpapi.Event;
import com.bloomberglp.blpapi.Message;
import com.bloomberglp.blpapi.Name;
import com.bloomberglp.blpapi.Schema;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.OffsetTime;
import java.time.ZoneOffset;
import java.util.Iterator;
import java.util.List;
import java.util.function.Function;
import java.util.stream.Stream;

import static com.assylias.jbloomberg.api.impl.RecordedElement.array;
import static com.assylias.jbloomberg.api.impl.RecordedElement.character;
import static com.assylias.jbloomberg.api.impl.RecordedElement.choice;
import static com.assylias.jbloomberg.api.impl.RecordedElement.datetime;
import static com.assylias.jbloomberg.api.impl.RecordedElement.float32;
import static com.assylias.jbloomberg.api.impl.RecordedElement.float64;
import static com.assylias.jbloomberg.api.impl.RecordedElement.int32;
import static com.assylias.jbloomberg.api.impl.RecordedElement.int64;
import static com.assylias.jbloomberg.api.impl.RecordedElement.nullValue;
import static com.assylias.jbloomberg.api.impl.RecordedElement.sequence;
import static com.assylias.jbloomberg.api.impl.RecordedElement.string;
import static com.assylias.jbloomberg.api.impl.RecordedElement.time;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link Recordings} against its contract: a tree written to JSON and read back answers every read as the original
 * does, the same tree gives the same bytes, a time stays a time, and what the format cannot hold fails saying what.
 */
@Tag("unit")
@SuppressWarnings("deprecation")
public class RecordingsTest {

    private static final String KEY_HEX = "3f9a1c0b7e21";

    private static String slotOf(CorrelationID unusedId) {
        return "request";
    }

    private static CorrelationID idOf(String unusedSlot) {
        return new CorrelationID(7);
    }

    @TempDir
    Path folder;

    // ---- writing and reading back ---------------------------------------------------------------------------------

    @Test
    public void tree_readBack_answersEveryReadAsTheOriginalDoes() {
        Element original = everyShape();

        Element readBack = roundTrip(original);

        assertSameReads(original, readBack);

        Element fieldData = readBack.getElement("securityData").getValueAsElement(0).getElement("fieldData");
        assertTrue(fieldData.hasElement("PX_VOLUME"));
        assertFalse(fieldData.hasElement("PX_VOLUME", true));
        assertTrue(fieldData.getElement("NAME").isNull());
        assertEquals(Schema.Datatype.STRING, fieldData.getElement("NAME").datatype());
        Datetime stamp = fieldData.getElement("LAST_UPDATE").getValueAsDatetime();
        assertEquals(Datetime.DATE | Datetime.TIMEMILLI | Datetime.TIME_ZONE_OFFSET, stamp.parts());
        assertEquals(250_000_000, stamp.nanosecond());
        assertEquals(60, stamp.timezoneOffsetMinutes());
    }

    /**
     * The body of a response is a choice and not a sequence: of the children the schema allows, Bloomberg sent one.
     * It is recorded as the choice it is, and read back as one.
     */
    @Test
    public void choice_isRecordedAsAChoice_andReadBackAsOne() {
        RecordedElement response = choice("ReferenceDataResponse")
                .with(array("securityData").add(sequence("securityData")
                        .with(string("security", "IBM US Equity"))));

        Element readBack = roundTrip(response);

        assertEquals(Schema.Datatype.CHOICE, readBack.datatype());
        assertFalse(readBack.isArray());
        assertFalse(readBack.isNull());
        assertEquals(1, readBack.numElements());
        assertTrue(readBack.hasElement("securityData"));
        assertEquals("IBM US Equity",
                readBack.getElement("securityData").getValueAsElement(0).getElementAsString("security"));
        assertTrue(json(response).contains("\"datatype\": \"CHOICE\""));
    }

    /**
     * Bloomberg sends a complex element with nothing in it: the market data service describes a part it has none of
     * with a sequence that says it is null. The format records that; blpapi's {@code TestUtil} cannot set such a
     * sequence or an array to null, so the replay leaves them out, which the reader sees as having no value.
     */
    @Test
    public void nullSequenceAndNullArray_areKeptInTheFile_andReadBackWithoutAValue() {
        RecordedElement down = sequence("ServiceDown")
                .with(string("serviceName", "//blp/mktdata"))
                .with(RecordedElement.nullSequence("publishing", Schema.Datatype.SEQUENCE))
                .with(RecordedElement.nullArray("subscriberResolution", Schema.Datatype.SEQUENCE));

        Recording.Element recorded = Recordings.of(down);
        assertTrue(recorded.children().get(1).isNull());
        assertTrue(recorded.children().get(2).isNull());

        Element readBack = roundTrip(down);
        assertEquals("//blp/mktdata", readBack.getElementAsString("serviceName"));
        assertFalse(readBack.hasElement("publishing", true));
        assertEquals(0, readBack.getElement("subscriberResolution").numValues());
    }

    @Test
    public void writingTheSameTreeTwice_givesTheSameBytes() throws IOException {
        Recording recording = recording(Recording.Kind.REQUEST, everyShape());
        Path first = folder.resolve("first");
        Path second = folder.resolve("second");

        Recorder.write(first.resolve("raw"), first, recording, "IBM", KEY_HEX);
        Path firstRaw = Recordings.file(first.resolve("raw"), recording, "IBM", KEY_HEX);
        Recorder.write(second.resolve("raw"), second, Recordings.read(firstRaw), "IBM", KEY_HEX);
        Path secondRaw = Recordings.file(second.resolve("raw"), recording, "IBM", KEY_HEX);

        byte[] bytes = Files.readAllBytes(firstRaw);
        assertArrayEquals(bytes, Files.readAllBytes(secondRaw));
        String text = new String(bytes, StandardCharsets.UTF_8);
        assertEquals(Recordings.toJson(recording), text);
        assertFalse(text.contains("\r"));
        assertTrue(text.endsWith("}\n"));
    }

    @Test
    public void write_putsTheRawFileUnderTheRawRoot_andItsSanitisedCopyUnderTheRecordedRoot() throws IOException {
        Recording raw = recording(Recording.Kind.REQUEST, everyShape());
        Path rawRoot = folder.resolve("recorded-raw");
        Path recordedRoot = folder.resolve("recorded");

        Recording sanitised = Recorder.write(rawRoot, recordedRoot, raw, "IBM+XXX-PX_LAST", KEY_HEX);

        Path relative = Path.of("ReferenceDataRequest", "IBM+XXX-PX_LAST-3f9a1c0b7e21.json");
        assertEquals(Recordings.toJson(raw), Files.readString(rawRoot.resolve(relative), StandardCharsets.UTF_8));
        assertEquals(Recordings.toJson(sanitised),
                Files.readString(recordedRoot.resolve(relative), StandardCharsets.UTF_8));
        assertFalse(raw.sanitised());
        assertTrue(sanitised.sanitised());
        assertEquals(Sanitiser.sanitise(raw), sanitised);
        assertNotEquals(Recordings.toJson(raw), Recordings.toJson(sanitised));
    }

    @Test
    public void json_isPrettyPrintedWithKeysInAFixedOrder() {
        Datetime at = new Datetime(2017, 1, 3, 13, 5, 7, 250);
        at.setTimezoneOffsetMinutes(60);
        RecordedElement connected = sequence("SessionConnectionUp")
                .with(string("server", "localhost:8194"))
                .with(datetime("at", at))
                .with(nullValue("encryptionStatus", Schema.Datatype.STRING))
                .with(array("eidData", Schema.Datatype.INT32).add(int32("eidData", 14005)))
                .with(array("empty"));
        Recording.Message message = new Recording.Message("SessionConnectionUp", null, null, Recordings.of(connected));
        Recording recording = new Recording(Recording.Kind.SESSION, null, null, null, null, "2026-09-06T10:00:00Z",
                "3.16.1-2", false, Recording.Source.MANUAL, "Logged out of the terminal",
                List.of(new Recording.Event("SESSION_STATUS", List.of(message))));

        assertEquals("""
                {
                  "kind": "session",
                  "recordedAt": "2026-09-06T10:00:00Z",
                  "blpapiVersion": "3.16.1-2",
                  "sanitised": false,
                  "source": "manual",
                  "note": "Logged out of the terminal",
                  "events": [
                    {
                      "type": "SESSION_STATUS",
                      "messages": [
                        {
                          "messageType": "SessionConnectionUp",
                          "element": {
                            "name": "SessionConnectionUp",
                            "datatype": "SEQUENCE",
                            "array": false,
                            "null": false,
                            "children": [
                              {
                                "name": "server",
                                "datatype": "STRING",
                                "array": false,
                                "null": false,
                                "value": "localhost:8194"
                              },
                              {
                                "name": "at",
                                "datatype": "DATETIME",
                                "array": false,
                                "null": false,
                                "value": {
                                  "year": 2017,
                                  "month": 1,
                                  "day": 3,
                                  "hour": 13,
                                  "minute": 5,
                                  "second": 7,
                                  "nanosecond": 250000000,
                                  "offsetMinutes": 60,
                                  "parts": [
                                    "YEAR",
                                    "MONTH",
                                    "DAY_OF_MONTH",
                                    "HOUR",
                                    "MINUTE",
                                    "SECOND",
                                    "MILLISECOND",
                                    "TIME_ZONE_OFFSET"
                                  ]
                                }
                              },
                              {
                                "name": "encryptionStatus",
                                "datatype": "STRING",
                                "array": false,
                                "null": true
                              },
                              {
                                "name": "eidData",
                                "datatype": "INT32",
                                "array": true,
                                "null": false,
                                "values": [
                                  {
                                    "name": "eidData",
                                    "datatype": "INT32",
                                    "array": false,
                                    "null": false,
                                    "value": 14005
                                  }
                                ]
                              },
                              {
                                "name": "empty",
                                "datatype": "SEQUENCE",
                                "array": true,
                                "null": false,
                                "values": []
                              }
                            ]
                          }
                        }
                      ]
                    }
                  ]
                }
                """, Recordings.toJson(recording));
        assertEquals(recording, Recordings.fromJson(Recordings.toJson(recording)));
    }

    @Test
    public void requestHeader_isWrittenWithItsKey() {
        Recording recording = new Recording(Recording.Kind.REQUEST, "ReferenceDataRequest", "//blp/refdata", null,
                new Recording.Key("ReferenceDataRequest\n  securities: IBM US Equity", "3f9a1c0b7e21aa"),
                "2026-09-06T10:00:00Z", "3.16.1-2", true, Recording.Source.AUTOMATIC, null, List.of());

        String json = Recordings.toJson(recording);

        assertTrue(json.startsWith("""
                {
                  "kind": "request",
                  "operation": "ReferenceDataRequest",
                  "service": "//blp/refdata",
                  "key": {
                    "text": "ReferenceDataRequest\\n  securities: IBM US Equity",
                    "hash": "3f9a1c0b7e21aa"
                  },
                  "recordedAt": "2026-09-06T10:00:00Z",
                  "blpapiVersion": "3.16.1-2",
                  "sanitised": true,
                  "source": "automatic",
                  "events": []
                """), json);
        assertEquals(recording, Recordings.fromJson(json));
    }

    // ---- values ---------------------------------------------------------------------------------------------------

    @Test
    public void floatingPoint_survivesBitForBit() {
        double[] doubles = {-0.0, 0.0, 0.1, 1.0 / 3, 1e300, 4.9e-324, Double.MAX_VALUE, Double.NaN,
                Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY};
        for (double d : doubles) {
            assertEquals(bits(d), bits(roundTrip(float64("d", d)).getValueAsFloat64()), () -> String.valueOf(d));
        }
        float[] floats = {-0.0f, 0.1f, 1.1f, 16_777_216f, Float.MIN_VALUE, Float.MAX_VALUE, Float.NaN,
                Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY};
        for (float f : floats) {
            assertEquals(bits(f), bits(roundTrip(float32("f", f)).getValueAsFloat32()), () -> String.valueOf(f));
        }

        assertTrue(json(float64("d", -0.0)).contains("\"value\": -0.0\n"));
        assertTrue(json(float64("d", 0.1)).contains("\"value\": 0.1\n"));
        assertTrue(json(float32("f", 0.1f)).contains("\"value\": 0.1\n"));
        assertTrue(json(float64("d", Double.NaN)).contains("\"value\": \"NaN\"\n"));
        assertTrue(json(float64("d", Double.NEGATIVE_INFINITY)).contains("\"value\": \"-Infinity\"\n"));
        assertTrue(json(float32("f", Float.POSITIVE_INFINITY)).contains("\"value\": \"Infinity\"\n"));
    }

    @Test
    public void timeOnly_staysATime_andADateTypedAsATimeKeepsItsDate() {
        Element time = roundTrip(time("t", new Datetime(13, 5, 7, 0)));
        Element dateAsTime = roundTrip(time("d", new Datetime(2017, 1, 3)));

        assertEquals(Schema.Datatype.TIME, time.datatype());
        assertFalse(time.getValueAsDatetime().hasParts(Datetime.DATE));
        assertTrue(time.getValueAsDatetime().hasParts(Datetime.TIME));
        assertEquals(Datetime.TIMEMILLI, time.getValueAsDatetime().parts());
        assertEquals(OffsetTime.of(13, 5, 7, 0, ZoneOffset.UTC), Values.GMT.of(time));
        assertEquals("t = 13:05:07.000" + System.lineSeparator(), time.toString());

        assertEquals(Schema.Datatype.TIME, dateAsTime.datatype());
        assertEquals(Datetime.DATE, dateAsTime.getValueAsDatetime().parts());
        assertEquals(LocalDate.of(2017, 1, 3), Values.GMT.of(dateAsTime));
    }

    @Test
    public void datetime_keepsItsPrecisionItsOffsetAndWhicheverPartsItHas() {
        Datetime micros = new Datetime(13, 5, 7, 0);
        micros.setMicrosecond(250_500);
        Datetime nanos = new Datetime(2017, 1, 3, 13, 5, 7, 0);
        nanos.setNanosecond(250_500_750);
        nanos.setTimezoneOffsetMinutes(-330);
        Datetime seconds = new Datetime();
        seconds.setHour(13);
        seconds.setMinute(5);
        seconds.setSecond(7);
        Datetime yearOnly = new Datetime();
        yearOnly.setYear(2017);
        Datetime offsetOnly = new Datetime();
        offsetOnly.setTimezoneOffsetMinutes(60);

        // Bloomberg stamps the time fields of a subscription message to the picosecond, so a fraction finer than a
        // nanosecond is part of the format rather than an error.
        Datetime picos = new Datetime(13, 5, 7, 0);
        picos.setPicosecond(250_500_750_123L);

        for (Datetime value : List.of(new Datetime(13, 5, 7, 250), micros, nanos, seconds, yearOnly, offsetOnly, picos)) {
            assertSameDatetime(value, roundTrip(datetime("dt", value)).getValueAsDatetime(), value.toString());
        }
        assertEquals(Datetime.TIME | Datetime.MICROSECOND, roundTrip(time("t", micros)).getValueAsDatetime().parts());
        assertEquals(Datetime.TIME | Datetime.PICOSECOND, roundTrip(time("t", picos)).getValueAsDatetime().parts());
        assertTrue(json(datetime("dt", micros)).contains("\"nanosecond\": 250500000,\n"));
        assertTrue(json(datetime("dt", seconds)).contains("\"second\": 7,\n"));
        assertFalse(json(datetime("dt", seconds)).contains("nanosecond"));
        assertTrue(json(datetime("dt", picos)).contains("\"picosecond\": 250500750123,\n"));
        assertFalse(json(datetime("dt", picos)).contains("nanosecond"), "one fraction, the one the parts name");
    }

    // ---- messages and events --------------------------------------------------------------------------------------

    @Test
    public void correlationSlot_isSymbolicInTheFile_andResolvedOnReplay() {
        CorrelationID recordedId = new CorrelationID(42);
        Event event = Recordings.event(Event.EventType.RESPONSE, List.of(
                Recordings.message(new Recording.Message("ReferenceDataResponse", null, "answer",
                        Recordings.of(sequence("ReferenceDataResponse"))), slot -> recordedId),
                Recordings.message(new Recording.Message("SessionStarted", null, null,
                        Recordings.of(sequence("SessionStarted"))), slot -> null)));
        Message answer = event.iterator().next();

        Recording.Event recorded = Recordings.of(event, id -> id.equals(recordedId) ? "request" : null);
        assertEquals("RESPONSE", recorded.type());
        assertEquals("request", recorded.messages().get(0).correlationSlot());
        assertNull(recorded.messages().get(1).correlationSlot());
        String json = Recordings.toJson(recording(Recording.Kind.REQUEST, recorded));
        assertTrue(json.contains("\"correlationSlot\": \"request\",\n"));

        CorrelationID replayId = new CorrelationID(99);
        Event replayed = Recordings.event(Recordings.fromJson(json).events().get(0), slot -> replayId);
        assertEquals(Event.EventType.RESPONSE, replayed.eventType());
        Iterator<Message> messages = replayed.iterator();
        Message first = messages.next();
        assertEquals(Name.getName("ReferenceDataResponse"), first.messageType());
        assertSame(replayId, first.correlationID());
        assertNull(messages.next().correlationID());
        assertFalse(messages.hasNext());

        IllegalArgumentException x = assertThrows(IllegalArgumentException.class,
                () -> Recordings.of(answer, id -> null));
        assertTrue(x.getMessage().contains("ReferenceDataResponse"), x.getMessage());
        x = assertThrows(IllegalArgumentException.class,
                () -> Recordings.message(recorded.messages().get(0), slot -> null));
        assertEquals("No correlation id for slot request on message ReferenceDataResponse", x.getMessage());
    }

    @Test
    @SuppressWarnings("deprecation")
    public void topic_isKeptForAMessageThatHasOne() {
        Message status = Recordings.message(new Recording.Message("SessionStarted", null, null,
                Recordings.of(sequence("SessionStarted"))), slot -> null);
        Message data = mock(Message.class);
        when(data.messageType()).thenReturn(Name.getName("MarketDataEvents"));
        when(data.topicName()).thenReturn("ESA Index");
        when(data.asElement()).thenReturn(Recordings.element(Recordings.of(sequence("MarketDataEvents"))));

        assertEquals("ESA Index", Recordings.of(data, RecordingsTest::slotOf).topic());
        assertNull(Recordings.of(status, RecordingsTest::slotOf).topic());
    }

    @Test
    public void everyCommittedRecording_isBuiltByBlpapi_oneEventPerRecordedEvent() throws IOException {
        int recordings = 0;
        try (Stream<Path> files = Files.walk(Recordings.RECORDED)) {
            for (Path file : files.filter(f -> f.toString().endsWith(".json")).sorted().toList()) {
                Recording recording = Recordings.read(file);
                List<Event> events = Recordings.events(recording, slot -> new CorrelationID());
                assertEquals(recording.events().size(), events.size(), file.toString());
                for (int i = 0; i < events.size(); i++) {
                    int messages = 0;
                    for (Message ignored : events.get(i)) messages++;
                    assertEquals(recording.events().get(i).messages().size(), messages, file + " event " + i);
                }
                recordings++;
            }
        }
        assertTrue(recordings > 50, recordings + " recordings");
    }

    // ---- any blpapi implementation --------------------------------------------------------------------------------

    @Test
    public void anyElement_isReadThroughTheAccessorForItsDatatype_neverThroughItsText() {
        Element real = mock(Element.class);
        when(real.name()).thenReturn(Name.getName("PX_LAST"));
        when(real.datatype()).thenReturn(Schema.Datatype.FLOAT64);
        when(real.getValueAsFloat64(0)).thenReturn(150.5);
        when(real.getValueAsString(0)).thenReturn("150.500000");

        Recording.Element recorded = Recordings.of(real);

        assertEquals(150.5, recorded.value().doubleValue());
        verify(real, never()).getValueAsString(anyInt());
        verify(real, never()).getValueAsString();
    }

    @Test
    @SuppressWarnings("deprecation")
    public void anyMessageAndEvent_areReadThroughTheirAccessors() {
        Message real = mock(Message.class);
        when(real.messageType()).thenReturn(Name.getName("SubscriptionStarted"));
        when(real.correlationID()).thenReturn(new CorrelationID(3));
        when(real.topicName()).thenReturn("ESA Index");
        when(real.asElement()).thenReturn(sequence("SubscriptionStarted"));
        Event event = mock(Event.class);
        when(event.eventType()).thenReturn(Event.EventType.SUBSCRIPTION_STATUS);
        when(event.iterator()).thenReturn(List.of(real).iterator());

        Recording.Event recorded = Recordings.of(event, id -> "subscription:ESA Index");

        assertEquals("SUBSCRIPTION_STATUS", recorded.type());
        Recording.Message message = recorded.messages().get(0);
        assertEquals("SubscriptionStarted", message.messageType());
        assertEquals("ESA Index", message.topic());
        assertEquals("subscription:ESA Index", message.correlationSlot());
        assertEquals("SubscriptionStarted", message.element().name());
    }

    @Test
    public void unhandledDatatype_failsSayingWhich() {
        Element bytes = mock(Element.class);
        when(bytes.name()).thenReturn(Name.getName("payload"));
        when(bytes.datatype()).thenReturn(Schema.Datatype.BYTEARRAY);

        IllegalArgumentException x = assertThrows(IllegalArgumentException.class, () -> Recordings.of(bytes));
        assertEquals("Cannot record payload: the recording format does not handle BYTEARRAY", x.getMessage());

        Element nullBytes = roundTrip(nullValue("payload", Schema.Datatype.BYTEARRAY));
        assertTrue(nullBytes.isNull());
        assertEquals(Schema.Datatype.BYTEARRAY, nullBytes.datatype());
    }

    // ---- what the reader refuses ----------------------------------------------------------------------------------

    @Test
    public void whatTheFormatCannotHold_failsSayingWhat() {
        String json = Recordings.toJson(recording(Recording.Kind.REQUEST,
                sequence("ReferenceDataResponse").with(float64("PX_LAST", 1.5))));

        IllegalArgumentException x = assertThrows(IllegalArgumentException.class,
                () -> replay(json.replace("\"FLOAT64\"", "\"FLOAT65\"")));
        assertEquals("Unknown datatype FLOAT65 on PX_LAST", x.getMessage());
        x = assertThrows(IllegalArgumentException.class, () -> replay(json.replace("\"RESPONSE\"", "\"REPLY\"")));
        assertEquals("Unknown event type REPLY", x.getMessage());
        x = assertThrows(IllegalArgumentException.class,
                () -> replay(json.replace("\"value\": 1.5", "\"value\": \"1.5\"")));
        assertTrue(x.getMessage().endsWith("Cannot replay PX_LAST: FLOAT64 with value \"1.5\""), x.getMessage());
        x = assertThrows(IllegalArgumentException.class,
                () -> replay(json.replace("\"messageType\": \"ReferenceDataResponse\"", "\"messageType\": \"Other\"")));
        assertEquals("Message type Other does not match its element ReferenceDataResponse", x.getMessage());
        x = assertThrows(IllegalArgumentException.class, () -> new Recording.Element("PX_LAST", "FLOAT64", false,
                false, JsonNodeFactory.instance.numberNode(1.5), List.of(), null));
        assertEquals("PX_LAST must have one of value, children or values, not several", x.getMessage());

        x = assertThrows(IllegalArgumentException.class,
                () -> Recordings.fromJson(json.replace("\"kind\": \"request\",\n", "")));
        assertTrue(x.getMessage().contains("kind"), x.getMessage());
        x = assertThrows(IllegalArgumentException.class,
                () -> Recordings.fromJson(json.replace("\"sanitised\"", "\"sanitized\"")));
        assertTrue(x.getMessage().contains("sanitized"), x.getMessage());
        x = assertThrows(IllegalArgumentException.class, () -> Recordings.fromJson("not a recording"));
        assertTrue(x.getMessage().startsWith("Not a recording: "), x.getMessage());
    }

    @Test
    public void read_failsNamingTheFile() throws IOException {
        Path missing = folder.resolve("missing.json");
        Path broken = folder.resolve("broken.json");
        Files.writeString(broken, "{\"kind\": \"request\"}");

        UncheckedIOException io = assertThrows(UncheckedIOException.class, () -> Recordings.read(missing));
        assertTrue(io.getMessage().contains("missing.json"), io.getMessage());
        IllegalArgumentException x = assertThrows(IllegalArgumentException.class, () -> Recordings.read(broken));
        assertTrue(x.getMessage().contains("broken.json"), x.getMessage());
    }

    // ---- folders and files ----------------------------------------------------------------------------------------

    @Test
    public void file_isNamedAfterItsDescriptionAndKey_underItsOperationOrKind() {
        Path root = Path.of("recorded");

        assertEquals("IBM+XXX-PX_LAST-3f9a1c0b7e21.json", Recordings.fileName("IBM+XXX-PX_LAST", KEY_HEX));
        assertEquals("IBM_US_Equity_PX_LAST-3f9a1c0b7e21.json",
                Recordings.fileName("IBM US Equity/PX_LAST", KEY_HEX));
        assertEquals("x".repeat(60) + "-3f9a1c0b7e21.json", Recordings.fileName("x".repeat(70), KEY_HEX));

        assertEquals(root.resolve("ReferenceDataRequest").resolve("IBM-PX_LAST-3f9a1c0b7e21.json"),
                Recordings.file(root, recording(Recording.Kind.REQUEST), "IBM-PX_LAST", KEY_HEX));
        assertEquals(root.resolve("subscription").resolve("ESA-3f9a1c0b7e21.json"),
                Recordings.file(root, recording(Recording.Kind.SUBSCRIPTION), "ESA", KEY_HEX));
        assertEquals(root.resolve("session").resolve("started-3f9a1c0b7e21.json"),
                Recordings.file(root, recording(Recording.Kind.SESSION), "started", KEY_HEX));
        assertEquals(Path.of("src", "testFixtures", "resources", "com", "assylias", "jbloomberg", "api", "impl",
                "recorded"), Recordings.RECORDED_SOURCE);
        assertEquals(Path.of("src", "test", "resources", "recorded-raw"), Recordings.RECORDED_RAW);

        assertThrows(IllegalArgumentException.class, () -> Recordings.fileName("IBM", "3F9A1C0B7E21"));
        assertThrows(IllegalArgumentException.class, () -> Recordings.fileName("IBM", "3f9a1c0b7e2"));
        assertThrows(IllegalArgumentException.class, () -> Recordings.fileName("", KEY_HEX));
        Recording noOperation = new Recording(Recording.Kind.REQUEST, null, null, null, null, "2026-09-06T10:00:00Z",
                "3.16.1-2", false, Recording.Source.AUTOMATIC, null, List.of());
        assertThrows(IllegalArgumentException.class, () -> Recordings.file(root, noOperation, "IBM", KEY_HEX));
    }

    /**
     * A consumer of the test fixtures has no checkout, only the artefact the recordings are packaged in, and reads
     * them from the classpath. That folder is checked here against the one this checkout replays from.
     */
    @Test
    public void everyRecordingIsOnTheClasspath_whichIsWhatAConsumerOfTheFixturesReadsThemFrom() throws IOException {
        Path classpath = Recordings.classpath();

        assertTrue(Files.isDirectory(classpath), classpath + " is a folder");
        assertTrue(String.join("/", classpath.toString().split("[/\\\\]"))
                .endsWith("com/assylias/jbloomberg/api/impl/recorded"), classpath + " is under the package path");
        assertEquals(names(Recordings.RECORDED_SOURCE), names(classpath));
        Path started = Recordings.find(Recordings.folder(classpath, Recording.Kind.SESSION),
                Recordings.keyHex(Recordings.hash(Recorder.SESSION_STARTED)));
        assertNotNull(started, "the session recording of a start, read from the classpath");
        assertEquals(Recording.Kind.SESSION, Recordings.read(started).kind());
    }

    /**
     * The names of the files under a root, relative to it and with {@code /} between the parts whatever file system
     * holds them, so a folder and a folder inside an artefact can be compared.
     */
    private static List<String> names(Path root) throws IOException {
        try (java.util.stream.Stream<Path> files = Files.walk(root)) {
            return files.filter(Files::isRegularFile)
                    .map(file -> String.join("/", root.relativize(file).toString().split("[/\\\\]")))
                    .sorted()
                    .toList();
        }
    }

    // ---- helpers --------------------------------------------------------------------------------------------------

    /**
     * Every kind of node the format holds: sequences, arrays of sequences and of scalars, empty ones, every scalar
     * datatype, null scalars.
     */
    private static Element everyShape() {
        Datetime stamp = new Datetime(2017, 1, 3, 13, 5, 7, 250);
        stamp.setTimezoneOffsetMinutes(60);
        return Invented.seq("ReferenceDataResponse")
                .with(Invented.arr("securityData")
                        .add(Invented.securityData("IBM US Equity")
                                .with(Invented.arr("eidData")
                                        .add(Invented.integer("eidData", 14005))
                                        .add(Invented.integer("eidData", 14006)))
                                .with(Invented.integer("sequenceNumber", 0))
                                .with(Invented.seq("fieldData")
                                        .with(Invented.number("PX_LAST", 150.5))
                                        .with(float32("PX_RATIO", 0.1f))
                                        .with(int64("VOLUME", 5_000_000_000L))
                                        .with(Invented.bool("IS_LISTED", true))
                                        .with(character("MARKET_STATUS", 'T'))
                                        .with(Invented.enumeration("MARKET_SECTOR_DES", "Equity"))
                                        .with(Invented.date("LAST_UPDATE_DT", new Datetime(2017, 1, 3)))
                                        .with(time("LAST_UPDATE_TM", new Datetime(13, 5, 7, 0)))
                                        .with(Invented.datetime("LAST_UPDATE", stamp))
                                        .with(nullValue("PX_VOLUME", Schema.Datatype.FLOAT64))
                                        .with(nullValue("NAME", Schema.Datatype.STRING))
                                        .with(Invented.seq("EMPTY"))))
                        .add(Invented.securityData("XXX")
                                .with(array("eidData", Schema.Datatype.INT32))
                                .with(Invented.errorInfo("securityError", "BAD_SEC", "INVALID_SECURITY", 15,
                                        "Unknown/Invalid Security [nid:12345]"))))
                .with(array("fields", Schema.Datatype.STRING)
                        .add(string("fields", "PX_LAST"))
                        .add(string("fields", "NAME")))
                .with(Invented.arr("responseError"))
                .build();
    }

    private static Element roundTrip(Element element) {
        return replayed(json(element));
    }

    /**
     * The element of the first message of that recording, read as the library reads it.
     */
    private static Element replayed(String json) {
        return Recordings.element(Recordings.fromJson(json).events().get(0).messages().get(0).element());
    }

    private static Event replay(String json) {
        return Recordings.event(Recordings.fromJson(json).events().get(0), RecordingsTest::idOf);
    }

    private static String json(Element element) {
        return Recordings.toJson(recording(Recording.Kind.REQUEST, element));
    }

    private static Recording recording(Recording.Kind kind, Element element) {
        Recording.Message message = new Recording.Message(element.name().toString(), null, "request",
                Recordings.of(element));
        return recording(kind, new Recording.Event("RESPONSE", List.of(message)));
    }

    private static Recording recording(Recording.Kind kind, Recording.Event... events) {
        boolean request = kind == Recording.Kind.REQUEST;
        return new Recording(kind, request ? "ReferenceDataRequest" : null, request ? "//blp/refdata" : null,
                kind == Recording.Kind.SUBSCRIPTION ? "ESA Index" : null, null, "2026-09-06T10:00:00Z", "3.16.1-2",
                false, Recording.Source.AUTOMATIC, null, List.of(events));
    }

    /**
     * Every read the library makes of an element, on every node of the tree.
     */
    private static void assertSameReads(Element expected, Element actual) {
        String where = expected.name().toString();
        assertEquals(expected.name(), actual.name());
        assertEquals(expected.datatype(), actual.datatype(), where);
        assertEquals(expected.isArray(), actual.isArray(), where);
        assertEquals(expected.isNull(), actual.isNull(), where);
        assertEquals(expected.numValues(), actual.numValues(), where);
        assertEquals(expected.numElements(), actual.numElements(), where);
        for (int i = 0; i < expected.numElements(); i++) {
            Element child = expected.getElement(i);
            Name name = child.name();
            assertSameReads(child, actual.getElement(i));
            assertSame(actual.getElement(i), actual.getElement(name));
            assertSame(actual.getElement(i), actual.getElement(name.toString()));
            assertEquals(expected.hasElement(name), actual.hasElement(name), where + "." + name);
            assertEquals(expected.hasElement(name, true), actual.hasElement(name, true), where + "." + name);
        }
        if (expected.isArray() && expected.datatype() == Schema.Datatype.SEQUENCE) {
            for (int i = 0; i < expected.numValues(); i++) {
                assertSameReads(expected.getValueAsElement(i), actual.getValueAsElement(i));
            }
        } else if (expected.datatype() != Schema.Datatype.SEQUENCE) {
            for (int i = 0; i < expected.numValues(); i++) assertSameValue(expected, actual, i);
        }
    }

    private static void assertSameValue(Element expected, Element actual, int i) {
        String where = expected.name() + "[" + i + "]";
        Schema.Datatype datatype = expected.datatype();
        assertEquals(expected.getValueAsString(i), actual.getValueAsString(i), where);
        if (datatype == Schema.Datatype.BOOL) {
            assertEquals(expected.getValueAsBool(i), actual.getValueAsBool(i), where);
        } else if (datatype == Schema.Datatype.CHAR) {
            assertEquals(expected.getValueAsChar(i), actual.getValueAsChar(i), where);
        } else if (datatype == Schema.Datatype.INT32) {
            assertEquals(expected.getValueAsInt32(i), actual.getValueAsInt32(i), where);
        } else if (datatype == Schema.Datatype.INT64) {
            assertEquals(expected.getValueAsInt64(i), actual.getValueAsInt64(i), where);
        } else if (datatype == Schema.Datatype.FLOAT32) {
            assertEquals(bits(expected.getValueAsFloat32(i)), bits(actual.getValueAsFloat32(i)), where);
        } else if (datatype == Schema.Datatype.FLOAT64) {
            assertEquals(bits(expected.getValueAsFloat64(i)), bits(actual.getValueAsFloat64(i)), where);
        } else if (datatype == Schema.Datatype.ENUMERATION) {
            assertEquals(expected.getValueAsName(i), actual.getValueAsName(i), where);
        } else if (datatype == Schema.Datatype.DATE || datatype == Schema.Datatype.TIME
                || datatype == Schema.Datatype.DATETIME) {
            assertSameDatetime(expected.getValueAsDatetime(i), actual.getValueAsDatetime(i), where);
        }
    }

    /**
     * {@code Datetime.equals} ignores the flags, so they are compared on their own.
     */
    private static void assertSameDatetime(Datetime expected, Datetime actual, String where) {
        assertEquals(expected, actual, where);
        assertEquals(expected.parts(), actual.parts(), where);
        assertEquals(expected.nanosecond(), actual.nanosecond(), where);
        assertEquals(expected.timezoneOffsetMinutes(), actual.timezoneOffsetMinutes(), where);
        assertEquals(expected.toString(), actual.toString(), where);
    }

    private static long bits(double value) {
        return Double.doubleToRawLongBits(value);
    }

    private static int bits(float value) {
        return Float.floatToRawIntBits(value);
    }
}
