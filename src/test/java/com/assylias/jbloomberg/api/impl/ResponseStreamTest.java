package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.DataError;
import com.assylias.jbloomberg.api.ResponseStream;
import com.assylias.jbloomberg.api.SecurityError;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Queue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * New: 3.x had no streaming at all — a response was accumulated in full and parsed at the end, which is why a large
 * intraday tick request ran out of memory and consumers chunked their downloads by hand.
 */
@Tag("unit")
public class ResponseStreamTest {

    private final Queue<List<String>> batches = new ArrayDeque<>();
    private final List<DataError> errors = new ArrayList<>();
    private final AtomicBoolean closed = new AtomicBoolean();

    private ResponseStream<String> stream() {
        return new ResponseStreamImpl<>(batches::poll, () -> errors, () -> closed.set(true));
    }

    private static List<String> drain(ResponseStream<String> stream) {
        List<String> all = new ArrayList<>();
        for (String element : stream) all.add(element);
        return all;
    }

    @Test
    public void elementsArriveMessageByMessage() {
        batches.add(List.of("a", "b"));
        batches.add(List.of("c"));

        assertEquals(List.of("a", "b", "c"), drain(stream()));
    }

    /**
     * A message that carried no element is not the end of the response: Bloomberg sends those.
     */
    @Test
    public void anEmptyMessageIsNotTheEnd() {
        batches.add(List.of());
        batches.add(List.of("a"));

        assertEquals(List.of("a"), drain(stream()));
    }

    @Test
    public void anEmptyResponseIsAnEmptyIteration() {
        assertEquals(List.of(), drain(stream()));
    }

    /**
     * Nothing is pulled until it is asked for: that is what bounds the memory a response costs.
     */
    @Test
    public void nothingIsPulledBeforeItIsNeeded() {
        batches.add(List.of("a"));
        batches.add(List.of("b"));

        ResponseStream<String> stream = stream();
        Iterator<String> iterator = stream.iterator();
        assertEquals(2, batches.size(), "creating the iterator pulls nothing");
        assertEquals("a", iterator.next());
        assertEquals(1, batches.size(), "one message pulled, not both");
    }

    @Test
    public void exhaustingTheStreamClosesTheRequest() {
        batches.add(List.of("a"));

        drain(stream());
        assertTrue(closed.get());
    }

    @Test
    public void closingEarlyStopsTheRequest() {
        batches.add(List.of("a"));
        batches.add(List.of("b"));

        ResponseStream<String> stream = stream();
        Iterator<String> iterator = stream.iterator();
        iterator.next();
        stream.close();

        assertTrue(closed.get());
        assertThrows(IllegalStateException.class, iterator::hasNext, "reading on after closing is not the end");
    }

    @Test
    public void closingTwiceClosesOnce() {
        ResponseStream<String> stream = stream();
        stream.close();
        closed.set(false);
        stream.close();
        assertFalse(closed.get());
    }

    @Test
    public void nextPastTheEndIsAnError() {
        ResponseStream<String> stream = stream();
        assertThrows(NoSuchElementException.class, () -> stream.iterator().next());
    }

    /**
     * A response is read once: iterating it twice would mean pulling messages Bloomberg has already sent on.
     */
    @Test
    public void streamCanOnlyBeIteratedOnce() {
        ResponseStream<String> stream = stream();
        assertNotNull(stream.iterator());
        assertThrows(IllegalStateException.class, stream::iterator);
    }

    @Test
    public void streamIsTheSameIterationAsAStream() {
        batches.add(List.of("a", "b"));

        try (Stream<String> stream = stream().stream()) {
            assertEquals(List.of("a", "b"), stream.toList());
        }
    }

    /**
     * Errors accumulate as the response is read, so what {@code errors()} says grows until the stream is exhausted.
     */
    @Test
    public void errorsAreVisibleAsTheyAreReported() {
        ResponseStream<String> stream = stream();
        assertTrue(stream.errors().isEmpty());

        errors.add(new SecurityError("XXX", "BAD_SEC", null, 15, "Unknown/Invalid Security"));
        assertEquals(1, stream.errors().size());
        assertThrows(UnsupportedOperationException.class, () -> stream.errors().clear());
    }

    @Test
    public void toListCollectsEveryElementAndCloses() {
        batches.add(List.of("a", "b"));
        batches.add(List.of("c"));

        assertEquals(List.of("a", "b", "c"), stream().toList());
        assertTrue(closed.get());
    }

    @Test
    public void toListRemainsTolerantWhenErrorsAreReported() {
        batches.add(List.of("a", "b"));
        SecurityError error = new SecurityError("XXX", "BAD_SEC", null, 15, "Unknown/Invalid Security");
        errors.add(error);

        ResponseStream<String> stream = stream();
        assertEquals(List.of("a", "b"), stream.toList());
        assertEquals(List.of(error), stream.errors());
        assertTrue(closed.get());
    }
}
