package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.DataError;
import com.assylias.jbloomberg.api.Dated;
import com.assylias.jbloomberg.api.Field;
import com.assylias.jbloomberg.api.FieldError;
import com.assylias.jbloomberg.api.History;
import com.assylias.jbloomberg.api.Missing;
import com.assylias.jbloomberg.api.ResponseStream;
import com.assylias.jbloomberg.api.Result;
import com.assylias.jbloomberg.api.testing.FakeBloombergSession;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The errors of a history mapped to records: an error concerns the dates it lists and no other, and a field in error
 * on every date of a long history is reported once, in time that grows with the number of dates, not with its square.
 */
@Tag("unit")
class HistoryErrorsTest {

    private static final String IBM = "IBM US Equity";
    private static final Field<Double> PX_LAST = Field.of("PX_LAST", Double.class);
    private static final Field<Double> VOLUME = Field.of("VOLUME", Double.class);
    private static final LocalDate MONDAY = LocalDate.of(2026, 8, 24);
    private static final LocalDate TUESDAY = MONDAY.plusDays(1);

    /**
     * A volume too large for a float cannot be read on Monday, and Bloomberg sends none on Tuesday.
     */
    record Traded(double pxLast, float volume) {}

    record Price(double pxLast, double volume) {}

    record Unreadable(double pxLast, @Nullable Float volume) {}

    private static FakeBloombergSession unreadableOnMondayAbsentOnTuesday() {
        return new FakeBloombergSession()
                .history(IBM, PX_LAST, Map.of(MONDAY, 1.5, TUESDAY, 2.5))
                .history(IBM, VOLUME, Map.of(MONDAY, 1e300));
    }

    private static History mondayToTuesday() {
        return History.between(MONDAY, TUESDAY).missing(Missing.NAN);
    }

    @Test
    void aValueUnreadableOnOneDateIsNotTheReasonTheFieldIsAbsentOnAnother() {
        try (FakeBloombergSession session = unreadableOnMondayAbsentOnTuesday()) {
            Result<Map<String, NavigableMap<LocalDate, Traded>>> result = session.history(List.of(IBM), Traded.class,
                    mondayToTuesday());

            assertEquals(Map.of(TUESDAY, new Traded(2.5, Float.NaN)), result.value().get(IBM));
            FieldError error = (FieldError) result.errors().get(0);
            assertEquals("BAD_RESPONSE", error.category());
            assertEquals(List.of(MONDAY), error.dates());
            assertEquals(1, result.errors().size(), result.errors().toString());
        }
    }

    @Test
    void aStreamedHistoryMapsTheDatesAnErrorDoesNotConcern() {
        try (FakeBloombergSession session = unreadableOnMondayAbsentOnTuesday();
             ResponseStream<Dated<Traded>> stream = session.historyStream(List.of(IBM), Traded.class,
                     mondayToTuesday())) {
            assertEquals(List.of(new Dated<>(IBM, TUESDAY, new Traded(2.5, Float.NaN))), stream.toList());
            assertEquals(List.of(MONDAY), ((FieldError) stream.errors().get(0)).dates());
        }
    }

    /**
     * Under {@link Missing#FAIL} the Tuesday is left out, and said to be: the Monday's error does not stand for it.
     */
    @Test
    void aDateLeftOutForAnAbsentValueIsReportedEvenWhenAnotherDateHasAnError() {
        try (FakeBloombergSession session = unreadableOnMondayAbsentOnTuesday()) {
            Result<Map<String, NavigableMap<LocalDate, Traded>>> result = session.history(List.of(IBM), Traded.class,
                    History.between(MONDAY, TUESDAY));

            assertEquals(Map.of(), result.value().get(IBM));
            Map<String, List<LocalDate>> datesByCategory = new LinkedHashMap<>();
            for (DataError error : result.errors()) datesByCategory.put(error.category(), ((FieldError) error).dates());
            assertEquals(Map.of("BAD_RESPONSE", List.of(MONDAY), "MISSING_VALUE", List.of(TUESDAY)), datesByCategory);
        }
    }

    private static final int DATES = 20_000;

    /**
     * Twenty thousand dates take well under a second when each error is built once with all its dates, and about ten
     * seconds when every date in error copies the dates reported before it.
     */
    private static final Duration LONG_HISTORY = Duration.ofSeconds(5);

    private static Map<LocalDate, Double> everyDay(double value) {
        Map<LocalDate, Double> values = new LinkedHashMap<>();
        for (int i = 0; i < DATES; i++) values.put(first().plusDays(i), value);
        return values;
    }

    private static LocalDate first() {
        return LocalDate.of(1960, 1, 1);
    }

    private static History everyDayOfTheScript() {
        return History.between(first(), first().plusDays(DATES - 1));
    }

    @Test
    void aFieldMissingOnEveryDateOfALongHistoryIsReportedOnceAndQuickly() {
        try (FakeBloombergSession session = new FakeBloombergSession()
                .history(IBM, PX_LAST, everyDay(1.5))
                .history(IBM, VOLUME, Map.of(first(), 10d))) {
            Result<Map<String, NavigableMap<LocalDate, Price>>> result = assertTimeoutPreemptively(LONG_HISTORY,
                    () -> session.history(List.of(IBM), Price.class, everyDayOfTheScript()));

            assertEquals(1, result.value().get(IBM).size());
            assertEquals(1, result.errors().size(), result.errors().toString());
            FieldError error = (FieldError) result.errors().get(0);
            assertEquals("MISSING_VALUE", error.category());
            assertEquals(DATES - 1, error.dates().size());
            assertTrue(error.dates().get(0).isBefore(error.dates().get(1)), error.dates().subList(0, 2).toString());
        }
    }

    @Test
    void aFieldUnreadableOnEveryDateOfALongHistoryIsReportedOnceAndQuickly() {
        try (FakeBloombergSession session = new FakeBloombergSession()
                .history(IBM, PX_LAST, everyDay(1.5))
                .history(IBM, VOLUME, everyDay(1e300))) {
            Result<Map<String, NavigableMap<LocalDate, Unreadable>>> result = assertTimeoutPreemptively(LONG_HISTORY,
                    () -> session.history(List.of(IBM), Unreadable.class, everyDayOfTheScript()));

            assertEquals(DATES, result.value().get(IBM).size());
            assertEquals(1, result.errors().size(), result.errors().toString());
            assertEquals(DATES, ((FieldError) result.errors().get(0)).dates().size());
        }
    }
}
