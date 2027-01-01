package dev.pumpwatch.pipeline.features;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.Month;
import java.time.ZoneId;
import java.time.temporal.TemporalAdjusters;

/**
 * US regular trading hours, 9:30 to 16:00 New York time on weekdays. Alpaca streams pre-market and after-hours
 * prints too; they are real trades but thin, and a baseline or a "close" built from them reads the session wrong.
 * Holidays need nothing (a closed day has no trades). Half days close at 13:00; after that, prints are after-hours
 * trades, so {@link #closeMinute} knows the standing NYSE early closes.
 */
public final class Session {
    static final ZoneId EXCHANGE = ZoneId.of("America/New_York");
    static final int OPEN_MINUTE_OF_DAY = 9 * 60 + 30, CLOSE_MINUTE_OF_DAY = 16 * 60;

    private Session() {}

    /** Minute of the New York day, 0 to 1439. */
    static int minuteOfDay(long ms) {
        var t = Instant.ofEpochMilli(ms).atZone(EXCHANGE);
        return t.getHour() * 60 + t.getMinute();
    }

    static boolean weekday(long ms) {
        var d = Instant.ofEpochMilli(ms).atZone(EXCHANGE).getDayOfWeek();
        return d != DayOfWeek.SATURDAY && d != DayOfWeek.SUNDAY;
    }

    static final int EARLY_CLOSE_MINUTE_OF_DAY = 13 * 60;

    /**
     * The session's close, as minute of the day: 13:00 on the NYSE's standing early-close days (the day after
     * Thanksgiving, and July 3 and December 24 when they fall Monday to Thursday; on a Friday they are the observed
     * holiday), 16:00 otherwise. One-off early closes announced by the exchange are not known here.
     */
    static int closeMinute(LocalDate d) {
        boolean monToThu = d.getDayOfWeek().getValue() <= DayOfWeek.THURSDAY.getValue();
        if (d.getMonth() == Month.JULY && d.getDayOfMonth() == 3 && monToThu) return EARLY_CLOSE_MINUTE_OF_DAY;
        if (d.getMonth() == Month.DECEMBER && d.getDayOfMonth() == 24 && monToThu) return EARLY_CLOSE_MINUTE_OF_DAY;
        if (d.getMonth() == Month.NOVEMBER && d.getDayOfWeek() == DayOfWeek.FRIDAY
                && d.minusDays(1).equals(d.with(TemporalAdjusters.dayOfWeekInMonth(4, DayOfWeek.THURSDAY)))) {
            return EARLY_CLOSE_MINUTE_OF_DAY;
        }
        return CLOSE_MINUTE_OF_DAY;
    }

    private static int closeMinute(long ms) {
        return closeMinute(Instant.ofEpochMilli(ms).atZone(EXCHANGE).toLocalDate());
    }

    /** True from 9:30:00 up to, not including, the close (16:00:00, or 13:00:00 on a half day) New York time on a weekday. */
    public static boolean regular(long ms) {
        int m = minuteOfDay(ms);
        return weekday(ms) && m >= OPEN_MINUTE_OF_DAY && m < closeMinute(ms);
    }

    /** True at or after the close New York time: an after-hours print, which does not set the day's close. */
    public static boolean afterClose(long ms) {
        return minuteOfDay(ms) >= closeMinute(ms);
    }
}
