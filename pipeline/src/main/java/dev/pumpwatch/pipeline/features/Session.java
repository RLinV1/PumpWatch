package dev.pumpwatch.pipeline.features;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.ZoneId;

/**
 * US regular trading hours, 9:30 to 16:00 New York time on weekdays. Alpaca streams pre-market and after-hours
 * prints too; they are real trades but thin, and a baseline or a "close" built from them reads the session wrong.
 * Holidays and half days are not known here: a closed day has no trades, and a half day's last hours are thin ones.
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

    /** True from 9:30:00 up to, not including, 16:00:00 New York time on a weekday. */
    public static boolean regular(long ms) {
        int m = minuteOfDay(ms);
        return weekday(ms) && m >= OPEN_MINUTE_OF_DAY && m < CLOSE_MINUTE_OF_DAY;
    }

    /** True at or after 16:00 New York time: an after-hours print, which does not set the day's close. */
    public static boolean afterClose(long ms) {
        return minuteOfDay(ms) >= CLOSE_MINUTE_OF_DAY;
    }
}
