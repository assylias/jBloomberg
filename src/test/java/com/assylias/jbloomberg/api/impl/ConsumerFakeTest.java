package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.Bar;
import com.assylias.jbloomberg.api.Bars;
import com.assylias.jbloomberg.api.BloombergSession;
import com.assylias.jbloomberg.api.Field;
import com.assylias.jbloomberg.api.FieldData;
import com.assylias.jbloomberg.api.Fields;
import com.assylias.jbloomberg.api.History;
import com.assylias.jbloomberg.api.Ref;
import com.assylias.jbloomberg.api.ResponseStream;
import com.assylias.jbloomberg.api.Result;
import com.assylias.jbloomberg.api.SubscriptionEvent;
import com.assylias.jbloomberg.api.SubscriptionOptions;
import com.assylias.jbloomberg.api.Tick;
import com.assylias.jbloomberg.api.TickType;
import com.assylias.jbloomberg.api.Ticks;
import com.assylias.jbloomberg.api.testing.FakeBloombergSession;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The consumer fake against the session it is made of.
 * <p>
 * Each test here asks the same thing twice: once of a {@link DefaultSession} answering from a recording, and once of
 * a {@link FakeBloombergSession} scripted with what that recording holds. The two must answer the same, because the
 * fake is that session with the same recorded shapes behind it; a difference would be the fake inventing behaviour.
 */
@Tag("unit")
public class ConsumerFakeTest {

    private static final String SECURITY = "IBM US Equity";
    private static final String INDEX = "SPX Index";

    /**
     * The security the scripted reference shapes are recorded on, during its exchange's session so that its last
     * update is a time of day.
     */
    private static final String SHAPES = "SIE GY Equity";

    /**
     * The request whose answer carries a field of each datatype the fake can put a scripted value in. Running the
     * suite with {@code -Precord=missing} on a terminal is what makes the recording; what Bloomberg answered each of
     * these fields with is what a consumer can then script.
     */
    @Test
    public void theShapeAScriptedReferenceValueGoesIntoIsRecorded() {
        FakeTerminal terminal = new FakeTerminal();
        Ref options = Ref.defaults().override("DVD_START_DT", "20260101").override("DVD_END_DT", "20260630");

        try (BloombergSession session = terminal.connect()) {
            Result<Map<String, FieldData>> result = session.get(List.of(SHAPES), List.of(
                    Fields.PX_LAST,
                    Field.of("NAME", String.class),
                    Field.of("CIE_DES_NUM_LINES", Integer.class),
                    Field.of("NUM_OF_EMPLOYEES", Long.class),
                    Field.of("ID_BB_PRIM_SECURITY_FLAG", Boolean.class),
                    Field.of("LAST_UPDATE_DT", LocalDate.class),
                    Field.of("LAST_UPDATE", String.class),
                    Field.of("TRADING_DAY_START_TIME_EOD", String.class),
                    Field.of("DVD_HIST", List.class)), options);

            FieldData row = result.value().get(SHAPES);
            assertNotNull(row.get(Fields.PX_LAST), "a price, where a scripted Double goes");
            assertNotNull(row.get(Field.of("NAME", String.class)), "a name, where a scripted String goes");
            assertNotNull(row.get(Field.of("NUM_OF_EMPLOYEES", Long.class)),
                    "a count, where a scripted Integer goes");
            assertNotNull(row.get(Field.of("ID_BB_PRIM_SECURITY_FLAG", Boolean.class)),
                    "a flag, where a scripted Boolean goes");
            assertNotNull(row.get(Field.of("LAST_UPDATE_DT", LocalDate.class)),
                    "a date, where a scripted LocalDate goes");
            assertNotNull(row.get(Field.of("LAST_UPDATE", String.class)),
                    "a time stamp, where a scripted OffsetDateTime goes");
            assertNotNull(row.get(Field.of("TRADING_DAY_START_TIME_EOD", String.class)),
                    "a time of day, where a scripted OffsetTime goes");
            assertNotNull(row.get(Field.of("DVD_HIST", List.class)), "a bulk field, where a scripted table goes");
            assertFalse(result.fieldErrors().isEmpty(), "the fields Bloomberg does not know, refused");
        }
    }

    /**
     * A value of each of those datatypes, scripted and read back. What Bloomberg does not send in a reference
     * response, and so what cannot be scripted into one, is refused saying what it does send.
     */
    @Test
    public void aScriptedValueOfEveryRecordedDatatypeIsAnswered() {
        LocalDate date = LocalDate.of(2026, 9, 5);
        OffsetDateTime timestamp = OffsetDateTime.parse("2026-09-05T14:30:00Z");
        try (FakeBloombergSession fake = new FakeBloombergSession()
                .reference(SECURITY, "PX_LAST", 123.5)
                .reference(SECURITY, "NAME", "IBM Inc")
                .reference(SECURITY, "NUM_OF_EMPLOYEES", 270_000)
                .reference(SECURITY, "SHARES_OUT", 5_000_000_000L)
                .reference(SECURITY, "IS_ACTIVE", true)
                .reference(SECURITY, "LAST_UPDATE_DT", date)
                .reference(SECURITY, "LAST_UPDATE_DATE_TIME", timestamp)
                .reference(SECURITY, "DVD_HIST", List.of(Map.of("Dividend Amount", 1.67,
                        "Declared Date", date, "Dividend Type", "Regular Cash")))) {
            assertEquals(123.5, fake.get(SECURITY, Fields.PX_LAST));
            assertEquals("IBM Inc", fake.get(SECURITY, Field.of("NAME", String.class)));
            assertEquals(270_000, fake.get(SECURITY, Field.of("NUM_OF_EMPLOYEES", Integer.class)));
            assertEquals(5_000_000_000L, fake.get(SECURITY, Field.of("SHARES_OUT", Long.class)));
            assertTrue(fake.get(SECURITY, Field.of("IS_ACTIVE", Boolean.class)));
            assertEquals(date, fake.get(SECURITY, Field.of("LAST_UPDATE_DT", LocalDate.class)));
            assertEquals(timestamp, fake.get(SECURITY, Field.of("LAST_UPDATE_DATE_TIME", OffsetDateTime.class)));
            List<?> dividends = fake.get(SECURITY, Field.of("DVD_HIST", List.class));
            assertEquals(1.67, ((Map<?, ?>) dividends.get(0)).get("Dividend Amount"));
        }
    }

    @Test
    public void referenceDataIsAnsweredAsTheSessionAnswersIt() {
        Field<String> name = Field.of("NAME", String.class);
        List<Field<?>> fields = List.of(Fields.PX_LAST, name, Fields.EQY_SH_OUT);
        try (BloombergSession real = new FakeTerminal().connect()) {
            FieldData recorded = real.get(SECURITY, fields);

            try (FakeBloombergSession fake = new FakeBloombergSession()
                    .reference(SECURITY, Fields.PX_LAST, recorded.require(Fields.PX_LAST))
                    .reference(SECURITY, name, recorded.require(name))
                    .reference(SECURITY, Fields.EQY_SH_OUT, recorded.require(Fields.EQY_SH_OUT))) {
                assertEquals(recorded.asMap(), fake.get(SECURITY, fields).asMap());
            }
        }
    }

    @Test
    public void historyIsAnsweredAsTheSessionAnswersIt() {
        History week = History.between(RecordedWindows.HISTORY.from(), RecordedWindows.HISTORY.to());
        try (BloombergSession real = new FakeTerminal().connect()) {
            NavigableMap<LocalDate, Double> recorded = real.history(SECURITY, Fields.PX_LAST, week);

            try (FakeBloombergSession fake = new FakeBloombergSession()
                    .history(SECURITY, Fields.PX_LAST, recorded)) {
                NavigableMap<LocalDate, Double> answered = fake.history(SECURITY, Fields.PX_LAST, week);
                assertFalse(recorded.isEmpty(), "the recording has rows to compare");
                assertEquals(recorded, answered);
            }
        }
    }

    @Test
    public void barsAreAnsweredAsTheSessionAnswersThem() {
        Bars hourly = Bars.between(RecordedWindows.BARS.from(), RecordedWindows.BARS.to(), Duration.ofHours(1));
        try (BloombergSession real = new FakeTerminal().connect()) {
            List<Bar> recorded = real.bars(INDEX, hourly);

            try (FakeBloombergSession fake = new FakeBloombergSession().bars(INDEX, recorded)) {
                assertFalse(recorded.isEmpty(), "the recording has bars to compare");
                assertEquals(recorded, fake.bars(INDEX, hourly));
            }
        }
    }

    @Test
    public void ticksAreAnsweredAsTheSessionAnswersThem() {
        RecordedWindows.Window window = RecordedWindows.TICKS_WITH_CODES;
        Ticks options = Ticks.between(window.from(), window.to(), TickType.TRADE)
                .conditionCodes(true)
                .exchangeCodes(true);
        try (BloombergSession real = new FakeTerminal().connect()) {
            List<Tick> recorded = new ArrayList<>();
            try (ResponseStream<Tick> rows = real.ticks(SECURITY, options)) {
                rows.forEach(recorded::add);
            }

            try (FakeBloombergSession fake = new FakeBloombergSession().ticks(SECURITY, recorded)) {
                List<Tick> answered = new ArrayList<>();
                try (ResponseStream<Tick> rows = fake.ticks(SECURITY, options)) {
                    rows.forEach(answered::add);
                }
                assertFalse(recorded.isEmpty(), "the recording has ticks to compare");
                assertEquals(recorded, answered);
            }
        }
    }

    /**
     * The record of the recorded subscription, whose fields the message carries.
     */
    record Quote(@Nullable Double lastPrice, @Nullable Double ask, @Nullable Integer askSize) {}

    /**
     * A consumer that keeps the updates and nothing else.
     */
    private static <T> java.util.function.Consumer<SubscriptionEvent<T>> updatesTo(List<SubscriptionEvent<T>> kept) {
        return e -> {
            if (e instanceof SubscriptionEvent.Update<T>) kept.add(e);
        };
    }

    @Test
    public void aRealTimeMessageIsDeliveredAsTheSessionDeliversIt() throws Exception {
        String security = "ESA Index";
        FakeTerminal terminal = new FakeTerminal();
        List<SubscriptionEvent<Quote>> fromTheRecording = new CopyOnWriteArrayList<>();
        try (BloombergSession real = terminal.connect()) {
            real.subscribe(List.of(security), Quote.class, SubscriptionOptions.defaults(), updatesTo(fromTheRecording));
            terminal.push(terminal.correlationIdOf(security),
                    values -> values.set("LAST_PRICE", 10.5).set("ASK", 11.5).set("ASK_SIZE", 12));
            ((DefaultSession) real).awaitDelivery();
        }

        assertTrue(fromTheRecording.get(0) instanceof SubscriptionEvent.Update, "the recorded message");
        SubscriptionEvent.Update<Quote> recorded = (SubscriptionEvent.Update<Quote>) fromTheRecording.get(0);

        List<SubscriptionEvent<Quote>> fromTheFake = new ArrayList<>();
        try (FakeBloombergSession fake = new FakeBloombergSession()) {
            fake.subscribe(List.of(security), Quote.class, SubscriptionOptions.defaults(), updatesTo(fromTheFake));
            fake.publish(security, Map.of("LAST_PRICE", recorded.snapshot().lastPrice(),
                    "ASK", recorded.snapshot().ask(), "ASK_SIZE", recorded.snapshot().askSize()));

            SubscriptionEvent.Update<Quote> answered = (SubscriptionEvent.Update<Quote>) fromTheFake.get(0);
            assertEquals(recorded.security(), answered.security());
            assertEquals(recorded.snapshot(), answered.snapshot());
            assertEquals(recorded.changed(), answered.changed());
        }
    }


    @Test
    public void theSecuritiesOfAReferenceAnswerAreNumberedInTheOrderAsked() {
        Recording.Element response = ScriptedShapes.reference(List.of("PX_LAST"), List.of(), List.of(
                new ScriptedShapes.Security("IBM US Equity", null, Map.of("PX_LAST", 1.0), Map.of()),
                new ScriptedShapes.Security("XXX", new ScriptedShapes.Failed("BAD_SEC", "Unknown/Invalid Security"),
                        Map.of(), Map.of())));

        List<Integer> numbers = new ArrayList<>();
        for (Recording.Element child : response.children()) {
            if (!child.name().equals("securityData")) continue;
            for (Recording.Element block : child.values()) {
                for (Recording.Element element : block.children()) {
                    if (element.name().equals("sequenceNumber")) {
                        numbers.add((int) ((Recording.Numeral) element.value()).longValue());
                    }
                }
            }
        }
        assertEquals(List.of(0, 1), numbers);
    }
}
