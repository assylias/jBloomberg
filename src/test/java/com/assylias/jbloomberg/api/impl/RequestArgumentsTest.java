package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.BloombergSession;
import com.assylias.jbloomberg.api.Dated;
import com.assylias.jbloomberg.api.Field;
import com.assylias.jbloomberg.api.FieldData;
import com.assylias.jbloomberg.api.Fields;
import com.assylias.jbloomberg.api.History;
import com.assylias.jbloomberg.api.ResponseStream;
import com.assylias.jbloomberg.api.Result;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a call does with its arguments before anything reaches Bloomberg: an empty list of securities is an empty
 * answer, and an argument the library can tell is wrong is refused before a service is opened or a request sent.
 */
@Tag("unit")
public class RequestArgumentsTest {

    private static final History WEEK = History.between(RecordedWindows.HISTORY.from(), RecordedWindows.HISTORY.to());

    record Quote(double pxLast) {}

    /**
     * Runs the call on a fresh session and checks that it sent nothing and opened no service.
     */
    private static void nothingReachesBloomberg(Consumer<BloombergSession> call) {
        FakeTerminal terminal = new FakeTerminal();
        try (BloombergSession session = terminal.connect()) {
            call.accept(session);
        }
        assertEquals(List.of(), terminal.openedServices(), "services opened");
        assertEquals(List.of(), terminal.sent(), "requests sent");
    }

    // ---- an empty list of securities ------------------------------------------------------------------------------

    @Test
    public void noSecuritiesIsAnEmptyReferenceAnswer() {
        nothingReachesBloomberg(session -> {
            Result<Map<String, Quote>> records = session.get(List.of(), Quote.class);
            Result<Map<String, FieldData>> data = session.get(List.of(), List.of(Fields.PX_LAST));
            assertEquals(Map.of(), records.value());
            assertEquals(List.of(), records.errors());
            assertEquals(Map.of(), data.value());
            assertEquals(List.of(), data.errors());
        });
    }

    @Test
    public void noSecuritiesIsAnEmptyHistory() {
        nothingReachesBloomberg(session -> {
            Result<Map<String, NavigableMap<LocalDate, Quote>>> records = session.history(List.of(), Quote.class, WEEK);
            Result<Map<String, NavigableMap<LocalDate, Double>>> series = session.history(List.of(), Fields.PX_LAST, WEEK);
            assertEquals(Map.of(), records.value());
            assertEquals(List.of(), records.errors());
            assertEquals(Map.of(), series.value());
            assertEquals(List.of(), series.errors());
        });
    }

    @Test
    public void noSecuritiesIsAnEmptyHistoryStream() {
        nothingReachesBloomberg(session -> {
            try (ResponseStream<Dated<Quote>> stream = session.historyStream(List.of(), Quote.class, WEEK)) {
                assertEquals(List.of(), stream.stream().toList());
                assertEquals(List.of(), stream.errors());
            }
        });
    }

    @Test
    public void noSecuritiesWithNoFieldsIsStillRefused() {
        nothingReachesBloomberg(session ->
                assertThrows(IllegalArgumentException.class, () -> session.get(List.of(), List.of())));
    }

    // ---- refused before any service is opened ---------------------------------------------------------------------

    @Test
    public void aBlankSearchIsRefusedBeforeTheFieldServiceOpens() {
        nothingReachesBloomberg(session -> assertThrows(IllegalArgumentException.class, () -> session.fieldSearch(" ")));
    }

    @Test
    public void aFieldNameWithoutALetterIsRefusedBeforeTheFieldServiceOpens() {
        nothingReachesBloomberg(session -> assertThrows(IllegalArgumentException.class, () -> session.fieldInfo("-")));
    }

    @Test
    public void anyRequestChecksItsArgumentsBeforeItsServiceOpens() {
        nothingReachesBloomberg(session -> {
            assertThrows(NullPointerException.class,
                    () -> session.request(ServiceUri.REFERENCE_DATA.uri(), "ReferenceDataRequest", null));
            assertThrows(IllegalArgumentException.class,
                    () -> session.request(ServiceUri.REFERENCE_DATA.uri(), " ", Map.of()));
            assertThrows(IllegalArgumentException.class, () -> session.request(" ", "ReferenceDataRequest", Map.of()));
        });
    }

    // ---- refused by Bloomberg's definition of the service -----------------------------------------------------------

    @Test
    public void anOperationTheServiceDoesNotHaveIsAnArgumentError() {
        try (BloombergSession session = new FakeTerminal().connect()) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> session.request(ServiceUri.REFERENCE_DATA.uri(), "ReferenceDataRequestX", Map.of()));
            assertTrue(e.getMessage().contains("ReferenceDataRequestX"), e.getMessage());
            assertTrue(e.getMessage().contains(ServiceUri.REFERENCE_DATA.uri()), e.getMessage());
        }
    }
}
