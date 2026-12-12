package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.BloombergSession;
import com.assylias.jbloomberg.api.Missing;
import com.assylias.jbloomberg.api.ResponseStream;
import com.assylias.jbloomberg.api.Tick;
import com.assylias.jbloomberg.api.TickType;
import com.assylias.jbloomberg.api.Ticks;
import com.bloomberglp.blpapi.Element;
import com.bloomberglp.blpapi.Event;
import com.bloomberglp.blpapi.Message;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.lang.management.ManagementFactory;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What reading a tick into a record of the caller's costs against reading it into a {@link Tick}: the record path
 * allocates an argument array and a boxed value per primitive component on top of the record. Both read the messages
 * of the recorded trades of a currency, the record having the same four components as {@link Tick} reads, and the
 * numbers are printed: heap allocated per tick, counted by the JVM for this thread, and time per tick.
 */
@Tag("unit")
class TickRecordCostTest {

    private static final String CURRENCY = "EUR Curncy";
    private static final int ROUNDS = 200;

    record Trade(Instant time, TickType type, double value, long size) {}

    @Test
    void aRecordCostsAFewAllocationsMoreThanATick() {
        List<Element> messages = recordedTicks();
        Parsers.Ticks parser = new Parsers.Ticks(CURRENCY);
        Records.ByElement<Trade> mapping = Records.ByElement.of(Trade.class);

        Cost tick = cost(messages, parser::stream);
        Cost record = cost(messages, message -> parser.stream(message, mapping, Missing.FAIL));
        Cost again = cost(messages, parser::stream);

        System.out.printf("per tick: Tick %d bytes %.0f ns, record %d bytes %.0f ns (Tick again %d bytes %.0f ns)%n",
                tick.bytes, tick.nanos, record.bytes, record.nanos, again.bytes, again.nanos);
        assertTrue(record.bytes <= 2 * Math.max(tick.bytes, again.bytes) + 128,
                "a record allocates " + record.bytes + " bytes per tick, a Tick " + tick.bytes);
    }

    private record Cost(long bytes, double nanos) {}

    private static <T> Cost cost(List<Element> messages, Function<Element, Iterator<T>> read) {
        com.sun.management.ThreadMXBean threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        for (int round = 0; round < ROUNDS; round++) drain(messages, read);
        long bytes = threads.getCurrentThreadAllocatedBytes();
        long start = System.nanoTime();
        long count = 0;
        for (int round = 0; round < ROUNDS; round++) count += drain(messages, read);
        long nanos = System.nanoTime() - start;
        bytes = threads.getCurrentThreadAllocatedBytes() - bytes;
        assertTrue(count > 0, "no tick read");
        return new Cost(bytes / count, (double) nanos / count);
    }

    private static <T> long drain(List<Element> messages, Function<Element, Iterator<T>> read) {
        long count = 0;
        for (Element message : messages) {
            Iterator<T> rows = read.apply(message);
            while (rows.hasNext()) {
                if (rows.next() != null) count++;
            }
        }
        return count;
    }

    private static List<Element> recordedTicks() {
        FakeTerminal terminal = new FakeTerminal();
        try (BloombergSession session = terminal.connect();
             ResponseStream<Tick> rows = session.ticks(CURRENCY, Ticks.between(RecordedWindows.TICKS.from(),
                     RecordedWindows.TICKS.to(), TickType.TRADE))) {
            rows.forEach(tick -> { });
        }
        List<Element> messages = new ArrayList<>();
        for (Event event : terminal.answered()) {
            for (Message message : event) messages.add(message.asElement());
        }
        return messages;
    }
}
