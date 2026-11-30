package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.BloombergException;
import com.assylias.jbloomberg.api.BloombergSession;
import com.assylias.jbloomberg.api.Connection;
import com.assylias.jbloomberg.api.Fields;
import com.assylias.jbloomberg.api.RequestTimeoutException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Opening a service is the first part of the first request to it, and waits no longer than a request does.
 */
@Tag("unit")
public class ServiceOpeningTest {

    private static final String EQUITY = "IBM US Equity";

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    public void aServiceBloombergNeverOpensTimesOutAfterTheRequestTimeout() {
        FakeTerminal terminal = new FakeTerminal().serviceNeverOpens();
        try (BloombergSession session = terminal.connect(Connection.desktop().requestTimeout(Duration.ofMillis(200)))) {
            long start = System.nanoTime();
            RequestTimeoutException e = assertThrows(RequestTimeoutException.class,
                    () -> session.get(EQUITY, Fields.PX_LAST));
            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue(e.getMessage().contains(ServiceUri.REFERENCE_DATA.uri()), e.getMessage());
            assertTrue(elapsed >= 200 && elapsed < 5_000, elapsed + " ms");
            assertEquals(List.of(), terminal.sent(), "no request was sent");
        }
    }

    @Test
    public void aServiceBloombergCannotOpenGivesBloombergsReason() {
        try (BloombergSession session = new FakeTerminal().serviceDoesNotOpen().connect()) {
            BloombergException e = assertThrows(BloombergException.class, () -> session.get(EQUITY, Fields.PX_LAST));
            assertTrue(e.getMessage().contains("could not be opened"), e.getMessage());
            assertTrue(e.getMessage().contains("The request schema or service doesn't exist."), e.getMessage());
        }
    }

    @Test
    public void aServiceIsOpenedOnce() {
        FakeTerminal terminal = new FakeTerminal();
        try (BloombergSession session = terminal.connect()) {
            session.get(EQUITY, Fields.PX_LAST);
            session.get(EQUITY, Fields.PX_LAST);
        }
        assertEquals(List.of(ServiceUri.REFERENCE_DATA.uri()), terminal.openedServices());
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    public void withoutATimeoutClosingTheSessionReleasesACallerWaitingForAService() throws Exception {
        FakeTerminal terminal = new FakeTerminal().serviceNeverOpens();
        BloombergSession session = terminal.connect(Connection.desktop().requestTimeout(Connection.NO_TIMEOUT));
        CompletableFuture<Object> call = CompletableFuture.supplyAsync(() -> session.get(EQUITY, Fields.PX_LAST));
        while (terminal.openedServices().isEmpty()) Thread.onSpinWait();
        assertFalse(call.isDone(), "the call did not wait for the service");

        session.close();

        ExecutionException e = assertThrows(ExecutionException.class, () -> call.get(5, TimeUnit.SECONDS));
        assertInstanceOf(IllegalStateException.class, e.getCause());
    }
}
