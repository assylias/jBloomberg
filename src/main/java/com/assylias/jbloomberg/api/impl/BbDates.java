package com.assylias.jbloomberg.api.impl;

import com.bloomberglp.blpapi.Datetime;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.ZoneOffset;
import java.util.GregorianCalendar;

import static java.util.Objects.requireNonNull;

/**
 * Conversions between Bloomberg's {@code Datetime} and {@code java.time}. A Bloomberg date time without a time zone is
 * UTC when the subscription or request asked for GMT, and in the terminal's own time zone otherwise: the offset
 * methods are for the first, the local ones for the second.
 */
final class BbDates {

    private BbDates() {
    }

    /**
     * Converts an offset date-time to a Bloomberg Datetime.
     *
     * @return a Bloomberg Datetime at the same instant with the same offset
     */
    public static Datetime toDatetime(OffsetDateTime odt) {
        requireNonNull(odt, "odt");
        Datetime dt = new Datetime(GregorianCalendar.from(odt.toZonedDateTime()));
        dt.setNanosecond(odt.getNano());
        return dt;
    }

    /**
     * Converts a Bloomberg Datetime to an offset date-time.
     *
     * @return the date and time, UTC when Bloomberg gives no offset; an hour of 24 is midnight of the next day
     * @throws java.time.DateTimeException if a part is out of range (month 0, minute 60)
     */
    public static OffsetDateTime toOffsetDateTime(Datetime dt) {
        requireNonNull(dt, "dt");
        return toLocalDateTime(dt).atOffset(offsetOf(dt));
    }

    /**
     * Converts a Bloomberg Datetime to a local date-time.
     *
     * @return the date and time as Bloomberg wrote it, ignoring any offset; an hour of 24 is midnight of the next day
     * @throws java.time.DateTimeException if a part is out of range (month 0, minute 60)
     */
    public static LocalDateTime toLocalDateTime(Datetime dt) {
        requireNonNull(dt, "dt");
        boolean hour24 = dt.hour() == 24;
        LocalDateTime ldt = LocalDateTime.of(dt.year(), dt.month(), dt.dayOfMonth(), hour24 ? 0 : dt.hour(),
                dt.minute(), dt.second(), dt.nanosecond());
        return hour24 ? ldt.plusDays(1) : ldt;
    }

    /**
     * Converts a Bloomberg Datetime to a local date.
     *
     * @return the date, ignoring any time part (which Bloomberg sometimes fills with unusable values)
     */
    public static LocalDate toLocalDate(Datetime dt) {
        requireNonNull(dt, "dt");
        return LocalDate.of(dt.year(), dt.month(), dt.dayOfMonth());
    }

    /**
     * Converts a Bloomberg Datetime to an offset time.
     *
     * @return the time of day, UTC when Bloomberg gives no offset; an hour of 24 means midnight
     */
    public static OffsetTime toOffsetTime(Datetime dt) {
        requireNonNull(dt, "dt");
        return toLocalTime(dt).atOffset(offsetOf(dt));
    }

    /**
     * Converts a Bloomberg Datetime to a local time.
     *
     * @return the time of day as Bloomberg wrote it, ignoring any offset; an hour of 24 means midnight
     */
    public static LocalTime toLocalTime(Datetime dt) {
        requireNonNull(dt, "dt");
        return LocalTime.of(dt.hour() % 24, dt.minute(), dt.second(), dt.nanosecond());
    }

    private static ZoneOffset offsetOf(Datetime dt) {
        boolean hasOffset = dt.hasParts(Datetime.TIME_ZONE_OFFSET);
        return ZoneOffset.ofTotalSeconds(hasOffset ? dt.timezoneOffsetMinutes() * 60 : 0);
    }
}
