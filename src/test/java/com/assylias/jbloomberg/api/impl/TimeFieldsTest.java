package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.BloombergSession;
import com.assylias.jbloomberg.api.Field;
import com.assylias.jbloomberg.api.FieldData;
import com.assylias.jbloomberg.api.FieldError;
import com.assylias.jbloomberg.api.ResponseStream;
import com.assylias.jbloomberg.api.Ref;
import com.assylias.jbloomberg.api.Result;
import com.assylias.jbloomberg.api.Status;
import com.assylias.jbloomberg.api.Subscription;
import com.assylias.jbloomberg.api.SubscriptionEvent;
import com.assylias.jbloomberg.api.SubscriptionOptions;
import com.bloomberglp.blpapi.CorrelationID;
import com.bloomberglp.blpapi.Datetime;
import com.bloomberglp.blpapi.Element;
import com.bloomberglp.blpapi.Event;
import com.bloomberglp.blpapi.Message;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.temporal.Temporal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Times and dates as Bloomberg sends them. A reference time has no offset and is in the terminal's time zone (its TZDF
 * setting), so it is read as a local time; a subscription asks for GMT, so its times are UTC. Some time fields arrive
 * as a time of day when the value is from today and as a date otherwise.
 */
@Tag("unit")
public class TimeFieldsTest {

    private static final String SECURITY = "SIE GY Equity";

    /**
     * The fields of the recorded reference request whose answer has {@code LAST_UPDATE} as a time of day (17:48:15)
     * and {@code TRADING_DAY_START_TIME_EOD} as a time (14:30).
     */
    private static final List<String> RECORDED_FIELDS = List.of("PX_LAST", "NAME", "CIE_DES_NUM_LINES",
            "NUM_OF_EMPLOYEES", "ID_BB_PRIM_SECURITY_FLAG", "LAST_UPDATE_DT", "LAST_UPDATE",
            "TRADING_DAY_START_TIME_EOD", "DVD_HIST");

    private static final Field<Temporal> AS_TEMPORAL = Field.of("LAST_UPDATE", Temporal.class);
    private static final Field<LocalTime> AS_TIME = Field.of("LAST_UPDATE", LocalTime.class);
    private static final Field<LocalDate> AS_DATE = Field.of("LAST_UPDATE", LocalDate.class);
    private static final Field<Instant> AS_INSTANT = Field.of("LAST_UPDATE", Instant.class);
    private static final Field<Object> TRADING_START = Field.of("TRADING_DAY_START_TIME_EOD", Object.class);

    private static Ref recordedOptions() {
        return Ref.defaults().override("DVD_START_DT", "20260101").override("DVD_END_DT", "20260630");
    }

    private static Result<Map<String, FieldData>> lastUpdate(Consumer<Substitution> values) {
        List<Field<?>> fields = new ArrayList<>();
        for (String name : RECORDED_FIELDS) {
            fields.add(name.equals("LAST_UPDATE") ? AS_TEMPORAL
                    : name.equals("TRADING_DAY_START_TIME_EOD") ? TRADING_START : Field.of(name, Object.class));
        }
        fields.addAll(List.of(AS_TIME, AS_DATE, AS_INSTANT));
        FakeTerminal terminal = new FakeTerminal().answers(RequestName.REFERENCE_DATA, values);
        try (BloombergSession session = terminal.connect()) {
            return session.get(List.of(SECURITY), fields, recordedOptions());
        }
    }

    private static @Nullable FieldError errorOn(Result<?> result, Field<?> field) {
        return result.fieldErrors().stream().filter(e -> e.field().equals(field)).findFirst().orElse(null);
    }

    /**
     * A reference time is the terminal's local time: no offset is attached that Bloomberg did not send. An
     * {@code Instant} cannot be had from it without guessing the zone, so that component fails saying why; a date
     * component given a time of day is a missing value, saying what Bloomberg sent.
     */
    @Test
    public void aReferenceTimeOfDayIsALocalTime() {
        Result<Map<String, FieldData>> result = lastUpdate(values -> { });
        FieldData data = result.value().get(SECURITY);

        assertEquals(LocalTime.of(8, 17, 25), data.get(AS_TEMPORAL));
        assertEquals(LocalTime.of(8, 17, 25), data.get(AS_TIME));
        assertEquals(LocalTime.of(8, 0), data.get(TRADING_START));

        assertNull(data.get(AS_DATE));
        FieldError notADate = errorOn(result, AS_DATE);
        assertEquals("MISSING_VALUE", notADate == null ? null : notADate.category(), String.valueOf(notADate));
        assertTrue(notADate.message().contains("time of day"), notADate.message());

        assertNull(data.get(AS_INSTANT));
        FieldError notAnInstant = errorOn(result, AS_INSTANT);
        assertEquals("BAD_RESPONSE", notAnInstant == null ? null : notAnInstant.category(), String.valueOf(notAnInstant));
        assertTrue(notAnInstant.message().contains("TZDF"), notAnInstant.message());
    }

    /**
     * The same field when the last update was not today: a date, which a time component reports as missing.
     */
    @Test
    public void aReferenceTimeFieldSentAsADateIsADate() {
        Result<Map<String, FieldData>> result = lastUpdate(values ->
                values.set(SECURITY, "LAST_UPDATE", new Datetime(2026, 11, 24)));
        FieldData data = result.value().get(SECURITY);

        assertEquals(LocalDate.of(2026, 11, 24), data.get(AS_TEMPORAL));
        assertEquals(LocalDate.of(2026, 11, 24), data.get(AS_DATE));

        assertNull(data.get(AS_TIME));
        FieldError notATime = errorOn(result, AS_TIME);
        assertEquals("MISSING_VALUE", notATime == null ? null : notATime.category(), String.valueOf(notATime));
        assertTrue(notATime.message().contains("date"), notATime.message());

        assertNull(data.get(AS_INSTANT));
        FieldError notAnInstant = errorOn(result, AS_INSTANT);
        assertEquals("BAD_RESPONSE", notAnInstant == null ? null : notAnInstant.category(), String.valueOf(notAnInstant));
        assertTrue(notAnInstant.message().contains("TZDF"), notAnInstant.message());
    }

    /**
     * A raw request reads its answer as a reference answer: a time Bloomberg sent without an offset gets none.
     */
    @Test
    @SuppressWarnings("unchecked")
    public void aRawRequestAddsNoOffset() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("securities", List.of(SECURITY));
        body.put("fields", RECORDED_FIELDS);
        Map<String, Object> end = new LinkedHashMap<>();
        end.put("fieldId", "DVD_END_DT");
        end.put("value", "20260630");
        Map<String, Object> start = new LinkedHashMap<>();
        start.put("fieldId", "DVD_START_DT");
        start.put("value", "20260101");
        body.put("overrides", List.of(end, start));

        List<Map<String, @Nullable Object>> rows = new ArrayList<>();
        try (BloombergSession session = new FakeTerminal().connect();
             ResponseStream<Map<String, @Nullable Object>> stream = session.request("//blp/refdata",
                     "ReferenceDataRequest", body)) {
            stream.forEach(rows::add);
        }

        List<?> securities = (List<?>) rows.get(0).get("securityData");
        Map<String, Object> fieldData = (Map<String, Object>) ((Map<String, Object>) securities.get(0)).get("fieldData");
        assertEquals(LocalTime.of(8, 17, 25), fieldData.get("LAST_UPDATE"));
    }

    record Stamped(@Nullable Double lastPrice, @Nullable Double ask, @Nullable Integer askSize,
                   @Nullable Object tradeUpdateStampRt, @Nullable Object bidUpdateStampRt,
                   @Nullable Instant askUpdateStampRt) {}

    /**
     * A subscription asks for GMT, so a date and time it sends without an offset is UTC and an {@code Instant} reads
     * it.
     */
    @Test
    @SuppressWarnings("unchecked")
    public void aSubscriptionDateAndTimeIsUtc() {
        String security = "ESA Index";
        FakeTerminal terminal = new FakeTerminal();
        List<SubscriptionEvent<Stamped>> events = new CopyOnWriteArrayList<>();
        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of(security), Stamped.class, SubscriptionOptions.defaults(), e -> {
                if (!(e instanceof SubscriptionEvent.StatusChanged<Stamped>)) events.add(e);
            });
            terminal.push(terminal.correlationIdOf(security), values -> values
                    .set("ASK_UPDATE_STAMP_RT", new Datetime(2026, 9, 4, 14, 30, 5, 0)));
            ((DefaultSession) session).awaitDelivery();
        }

        assertInstanceOf(SubscriptionEvent.Update.class, events.get(0));
        SubscriptionEvent.Update<Stamped> update = (SubscriptionEvent.Update<Stamped>) events.get(0);
        assertEquals(Instant.parse("2026-09-04T14:30:05Z"), update.snapshot().askUpdateStampRt());
    }

    record StampedInShapes(@Nullable Double lastPrice, @Nullable Double ask, @Nullable Integer askSize,
                           @Nullable Instant tradeUpdateStampRt, @Nullable LocalDate bidUpdateStampRt,
                           @Nullable LocalTime askUpdateStampRt) {}

    /**
     * A time field a subscription sends in the shape its component does not hold has no value of that shape: the
     * component reads null, the field is listed as a missing value saying what Bloomberg sent, and the security keeps
     * updating.
     */
    @Test
    @SuppressWarnings("unchecked")
    public void aSubscriptionTimeFieldOfTheOtherShapeIsAMissingValue() {
        String security = "ESA Index";
        FakeTerminal terminal = new FakeTerminal();
        List<SubscriptionEvent<StampedInShapes>> events = new CopyOnWriteArrayList<>();
        try (BloombergSession session = terminal.connect()) {
            Subscription<StampedInShapes> subscription = session.subscribe(List.of(security), StampedInShapes.class,
                    SubscriptionOptions.defaults(), e -> {
                        if (!(e instanceof SubscriptionEvent.StatusChanged<StampedInShapes>)) events.add(e);
                    });
            CorrelationID id = terminal.correlationIdOf(security);
            terminal.push(id, bid -> bid.set("BID_UPDATE_STAMP_RT", new Datetime(14, 30, 5, 0)));
            terminal.push(id, ask -> ask.set("ASK_UPDATE_STAMP_RT", new Datetime(2026, 9, 4)));
            ((DefaultSession) session).awaitDelivery();

            assertTrue(!events.isEmpty() && events.stream().allMatch(SubscriptionEvent.Update.class::isInstance),
                    events.toString());
            SubscriptionEvent<StampedInShapes> last = events.get(events.size() - 1);
            StampedInShapes snapshot = ((SubscriptionEvent.Update<StampedInShapes>) last).snapshot();
            assertNull(snapshot.askUpdateStampRt());
            assertNull(snapshot.bidUpdateStampRt());
            assertInstanceOf(Status.Live.class, subscription.status(security));
            List<FieldError> rejected = subscription.rejectedFields();
            assertEquals(2, rejected.size(), rejected.toString());
            for (FieldError error : rejected) {
                assertEquals(Records.MISSING_VALUE, error.category(), error.toString());
                assertTrue(error.message().contains("Bloomberg sent"), error.message());
            }
        }
    }

    /**
     * The field service says a date field is a {@code Datetime} whose {@code ftype} is {@code Date}; its values arrive
     * as dates.
     */
    @Test
    public void aDateFieldOfTheCatalogueIsALocalDate() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", List.of("END_DATE_OVERRIDE", "REFERENCE_DATE"));
        body.put("returnFieldDocumentation", false);
        FakeTerminal terminal = new FakeTerminal();
        try (BloombergSession session = terminal.connect();
             ResponseStream<Map<String, @Nullable Object>> stream = session.request("//blp/apiflds",
                     "FieldInfoRequest", body)) {
            stream.forEach(row -> { });
        }
        Parsers.FieldInfos parser = new Parsers.FieldInfos();
        for (Event event : terminal.answered()) {
            for (Message message : event) {
                Element element = message.asElement();
                parser.add(element);
            }
        }

        List<Field.Info> infos = parser.result();
        assertEquals(2, infos.size(), infos.toString());
        for (Field.Info info : infos) assertEquals(LocalDate.class, info.type(), info.toString());
    }
}
