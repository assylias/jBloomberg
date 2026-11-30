package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.Bloomberg;
import com.assylias.jbloomberg.api.BloombergSession;
import com.assylias.jbloomberg.api.Connection;
import com.assylias.jbloomberg.api.Dated;
import com.assylias.jbloomberg.api.Field;
import com.assylias.jbloomberg.api.History;
import com.assylias.jbloomberg.api.ResponseStream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Response streams on a terminal, where one request's queue left full would hold back every other answer of the
 * session ({@code facts.ResponseQueueTest}): a stream nobody reads does not, and closing the session releases a
 * reader at once.
 * <p>
 * The response is a history of one security asked for 600 times, which Bloomberg answers with 600 events. Run with
 * {@code ./gradlew test -Pgroups=requires-bloomberg --tests "*ResponseStreamTerminalTest"}.
 */
@Tag("requires-bloomberg")
class ResponseStreamTerminalTest {

    private static final String IBM = "IBM US Equity";
    private static final List<String> SIX_HUNDRED_TIMES = Collections.nCopies(600, IBM);
    private static final History TEN_DAYS = History.between(LocalDate.now(ZoneId.systemDefault()).minusDays(10), LocalDate.now(ZoneId.systemDefault()).minusDays(1));

    record Px(double pxLast) {}

    private static BloombergSession connect() {
        return Bloomberg.connect(Connection.desktop().requestTimeout(Duration.ofSeconds(20)));
    }

    @Test
    @Timeout(value = 3, unit = TimeUnit.MINUTES)
    void anUnreadStreamDoesNotHoldBackTheSession() throws Exception {
        BloombergSession session = connect();
        try {
            ResponseStream<Dated<Px>> unread = session.historyStream(SIX_HUNDRED_TIMES, Px.class, TEN_DAYS);
            assertTrue(unread.iterator().hasNext());
            Thread.sleep(5000);

            double price = assertTimeoutPreemptively(Duration.ofSeconds(10),
                    () -> session.get(IBM, Field.of("PX_LAST", Double.class)));
            assertTrue(price > 0);
        } finally {
            assertTimeoutPreemptively(Duration.ofSeconds(10), session::close);
        }
    }

    @Test
    @Timeout(value = 3, unit = TimeUnit.MINUTES)
    void closingTheSessionReleasesAReaderAtOnce() throws Exception {
        BloombergSession session = connect();
        ResponseStream<Dated<Px>> stream = session.historyStream(SIX_HUNDRED_TIMES, Px.class, TEN_DAYS);
        Iterator<Dated<Px>> rows = stream.iterator();
        rows.next();
        CompletableFuture<Throwable> reader = new CompletableFuture<>();
        Thread.ofPlatform().daemon().start(() -> {
            try {
                while (rows.hasNext()) {
                    rows.next();
                    Thread.sleep(50);
                }
                reader.complete(new AssertionError("read to the end"));
            } catch (Throwable t) {
                reader.complete(t);
            }
        });
        Thread.sleep(1000);

        session.close();

        Throwable failure = reader.get(2, TimeUnit.SECONDS);
        assertInstanceOf(IllegalStateException.class, failure);
        assertEquals("This session is closed", failure.getMessage());
    }
}
