package com.assylias.jbloomberg.api.impl;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;

/**
 * The intraday windows and the ranges of dates the recordings cover.
 * <p>
 * A recording is found by the key of the request that asks for it, so a test that picks a window or a range of its own
 * gets a file of its own and fails on a machine with no terminal. Every bar, tick and history test therefore asks for
 * one of the windows or ranges below, and refreshing the recordings is a matter of moving these instants and dates
 * forward and running the tests with {@code -Precord=all} on a terminal. Some answers must then be cut again before
 * they are committed, as CONTRIBUTING.md says.
 * <p>
 * The desktop API serves ticks, and intraday bars, for roughly the last hundred and forty days. Every window but
 * {@link #BEYOND_THE_ARCHIVE} sits inside that span and has to be moved forward before it leaves it;
 * {@link #BEYOND_THE_ARCHIVE} is deliberately older, since what Bloomberg answers for a window it no longer keeps is
 * itself a shape worth recording.
 * <p>
 * Every window starts on a whole minute in UTC on a past day, so that the request a test builds is the same on every
 * run and finds the same file. A tick window that carries data then lasts seconds rather than minutes: one minute of a
 * major currency is some sixteen hundred trades, and a recording of it is megabytes. A window Bloomberg answers with
 * nothing costs nothing and keeps its whole minute.
 */
final class RecordedWindows {

    /**
     * A stretch of intraday time, from its start to its end.
     */
    record Window(Instant from, Instant to) {
    }

    /**
     * A stretch of days, the first and the last both included, as a historical request asks for it.
     */
    record Range(LocalDate from, LocalDate to) {
    }

    /**
     * A week of a past summer, Monday to the Sunday that follows: five trading days, and two days on which a share
     * has no price, which is what a request for every calendar day answers with an empty row.
     */
    static final Range HISTORY = new Range(LocalDate.of(2026, 8, 24), LocalDate.of(2026, 8, 30));

    /**
     * Half a year ending on a month end, so that a monthly request answers with a handful of points.
     */
    static final Range MONTHS = new Range(LocalDate.of(2026, 3, 31), LocalDate.of(2026, 8, 31));

    /**
     * Four weeks, Monday to the Friday three weeks later, so that a weekly request answers with four points.
     */
    static final Range WEEKS = new Range(LocalDate.of(2026, 8, 3), LocalDate.of(2026, 8, 28));

    /**
     * Six quarters ending on a quarter end.
     */
    static final Range QUARTERS = new Range(LocalDate.of(2025, 1, 1), LocalDate.of(2026, 6, 30));

    /**
     * Five half years ending on a half-year end.
     */
    static final Range HALF_YEARS = new Range(LocalDate.of(2024, 1, 1), LocalDate.of(2026, 6, 30));

    /**
     * Five years ending on a year end.
     */
    static final Range YEARS = new Range(LocalDate.of(2021, 1, 1), LocalDate.of(2025, 12, 31));

    /**
     * Half a year of a share's dividends, which is two or three of them: a bulk field over the whole life of a
     * company is hundreds of rows, and the shape of one row is what the tests read.
     */
    static final Range DIVIDENDS = new Range(LocalDate.of(2026, 1, 1), LocalDate.of(2026, 6, 30));

    /**
     * The day a point-in-time call asks about: a Tuesday on which every market traded, so that the one-day history
     * such a call sends answers with a row. Daily history reaches back years, so this date does not move with the
     * intraday windows.
     */
    static final LocalDate AS_OF = LocalDate.of(2021, 6, 15);

    /**
     * A week of hourly bars on an index, Thursday to Thursday, so five trading days. The request asks for the whole
     * week. The committed answer keeps only its first 5 bars.
     */
    static final Window BARS = new Window(Instant.parse("2026-08-27T00:00:00Z"), Instant.parse("2026-09-03T00:00:00Z"));

    /**
     * A Saturday, when an index has no bars.
     */
    static final Window NO_BARS = new Window(Instant.parse("2026-08-29T00:00:00Z"),
            Instant.parse("2026-08-30T00:00:00Z"));

    /**
     * Five seconds of a Thursday afternoon in London, which is a busy time in the major currencies. The request asks
     * for all five seconds. The committed trades keep only the first 20 ticks and the first tick of each later second.
     */
    static final Window TICKS = new Window(Instant.parse("2026-09-03T13:00:00Z"),
            Instant.parse("2026-09-03T13:00:05Z"));

    /**
     * Half a minute of the same Thursday morning in New York, for the ticks of a share, which are far fewer than a
     * currency's and are the ones that carry condition codes.
     */
    static final Window TICKS_WITH_CODES = new Window(Instant.parse("2026-09-03T14:00:00Z"),
            Instant.parse("2026-09-03T14:00:30Z"));

    /**
     * A Saturday, when the currency market is shut.
     */
    static final Window NO_TICKS = new Window(Instant.parse("2026-09-05T12:00:00Z"),
            Instant.parse("2026-09-05T12:01:00Z"));

    /**
     * Five seconds either side of a Wednesday midnight, which a query cut into {@link #MIDNIGHT_CHUNK} chunks sends as
     * two requests, one per day, each with a recording of its own.
     */
    static final Window TICKS_ACROSS_MIDNIGHT = new Window(Instant.parse("2026-09-02T23:59:55Z"),
            Instant.parse("2026-09-03T00:00:05Z"));

    /**
     * The chunk that cuts {@link #TICKS_ACROSS_MIDNIGHT} at midnight.
     */
    static final Duration MIDNIGHT_CHUNK = Duration.ofSeconds(5);

    /**
     * Two hours of a Wednesday from nine o'clock in New York, for the bars of the other event types and intervals: a
     * currency trades through them, and an index opens half an hour into them.
     */
    static final Window TWO_HOURS = new Window(Instant.parse("2026-11-25T14:00:00Z"),
            Instant.parse("2026-11-25T16:00:00Z"));

    /**
     * Five seconds of the start of {@link #TWO_HOURS}, for the ticks of the other event types of a currency.
     */
    static final Window OTHER_TICKS = new Window(Instant.parse("2026-11-25T14:00:00Z"),
            Instant.parse("2026-11-25T14:00:05Z"));

    /**
     * The same Wednesday to its last minute in UTC, for a tick type a market sends a handful of times a day.
     */
    static final Window DAY = new Window(Instant.parse("2026-11-25T00:00:00Z"),
            Instant.parse("2026-11-25T23:59:00Z"));

    /**
     * A day further back than the desktop API keeps, which Bloomberg answers with an empty response rather than with
     * an error.
     */
    static final Window BEYOND_THE_ARCHIVE = new Window(Instant.parse("2025-01-08T13:00:00Z"),
            Instant.parse("2025-01-08T13:01:00Z"));

    private RecordedWindows() {
    }
}
