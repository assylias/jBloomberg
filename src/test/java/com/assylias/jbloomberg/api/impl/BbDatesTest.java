package com.assylias.jbloomberg.api.impl;

import com.bloomberglp.blpapi.Datetime;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Ported from {@code DateUtilsTest}: the same conversions, on the 4.0 implementation.
 */
@Tag("unit")
public class BbDatesTest {

    @Test
    public void toDatetime_null() {
        assertThrows(NullPointerException.class, () -> BbDates.toDatetime(null));
    }

    @Test
    public void toDatetime_keepsInstantAndOffset() {
        OffsetDateTime odt = OffsetDateTime.now(ZoneId.systemDefault()).plusNanos(7).withOffsetSameInstant(ZoneOffset.ofHoursMinutes(2, 7));
        Datetime dt = BbDates.toDatetime(odt);

        assertEquals(odt.getYear(), dt.year());
        assertEquals(odt.getMonthValue(), dt.month());
        assertEquals(odt.getDayOfMonth(), dt.dayOfMonth());
        assertEquals(odt.getHour(), dt.hour());
        assertEquals(odt.getMinute(), dt.minute());
        assertEquals(odt.getSecond(), dt.second());
        assertEquals(odt.getNano(), dt.nanosecond());
        assertEquals(2 * 60 + 7, dt.timezoneOffsetMinutes());
    }

    @Test
    public void toOffsetDateTime_null() {
        assertThrows(NullPointerException.class, () -> BbDates.toOffsetDateTime(null));
    }

    @Test
    public void toOffsetDateTime_withoutOffsetIsUtc() {
        assertEquals(OffsetDateTime.of(2015, 1, 1, 12, 0, 0, 0, ZoneOffset.UTC),
                BbDates.toOffsetDateTime(new Datetime(2015, 1, 1, 12, 0, 0, 0)));
    }

    @Test
    public void toOffsetDateTime_keepsOffset() {
        OffsetDateTime expected = OffsetDateTime.now(ZoneId.systemDefault()).plusNanos(7).withOffsetSameInstant(ZoneOffset.ofHoursMinutes(2, 7));
        Datetime dt = new Datetime(expected.getYear(), expected.getMonthValue(), expected.getDayOfMonth(),
                expected.getHour(), expected.getMinute(), expected.getSecond(), 0);
        dt.setNanosecond(expected.getNano());
        dt.setTimezoneOffsetMinutes(2 * 60 + 7);

        assertEquals(expected, BbDates.toOffsetDateTime(dt));
    }

    @Test
    public void toOffsetTime_keepsOffset() {
        OffsetTime expected = OffsetTime.now(ZoneId.systemDefault()).plusNanos(7).withOffsetSameInstant(ZoneOffset.ofHoursMinutes(2, 7));
        Datetime dt = new Datetime(expected.getHour(), expected.getMinute(), expected.getSecond(), 0);
        dt.setNanosecond(expected.getNano());
        dt.setTimezoneOffsetMinutes(2 * 60 + 7);

        assertEquals(expected, BbDates.toOffsetTime(dt));
    }

    /**
     * Bloomberg sometimes sends an hour of 24, meaning midnight (issue 55).
     */
    @Test
    public void toOffsetTime_hour24IsMidnight() {
        Datetime dt = new Datetime(24, 0, 0, 0);
        dt.setNanosecond(0);
        dt.setTimezoneOffsetMinutes(0);

        assertEquals(OffsetTime.of(0, 0, 0, 0, ZoneOffset.UTC), BbDates.toOffsetTime(dt));
    }

    /**
     * With a date, an hour of 24 is midnight of the next day, across a month and a year end.
     */
    @Test
    public void toOffsetDateTime_hour24IsTheNextDay() {
        assertEquals(OffsetDateTime.of(2023, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC),
                BbDates.toOffsetDateTime(new Datetime(2022, 12, 31, 24, 0, 0, 0)));
    }

    @Test
    public void toLocalDate_ignoresTime() {
        assertEquals(LocalDate.of(2015, 1, 1), BbDates.toLocalDate(new Datetime(2015, 1, 1)));
    }

    @Test
    public void toLocalDate_null() {
        assertThrows(NullPointerException.class, () -> BbDates.toLocalDate(null));
    }
}
