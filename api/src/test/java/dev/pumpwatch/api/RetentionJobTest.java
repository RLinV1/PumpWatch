package dev.pumpwatch.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class RetentionJobTest {
    static final Instant NOW = Instant.parse("2026-06-01T03:37:00Z");
    static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    @Test
    void liveFlagsAndOutcomesAreNeverDeleted() {
        var jdbc = mock(JdbcTemplate.class);
        new RetentionJob(jdbc, CLOCK, 30, 30, 90, Duration.ofMinutes(90)).purge();
        verify(jdbc, never()).update(argThat((String sql) -> sql.contains("FROM api_flags WHERE run_id = 'live'")
                || sql.contains("FROM api_flag_outcomes WHERE run_id = 'live'")), any(Object[].class));
        verify(jdbc, never()).update(argThat((String sql) -> (sql.contains("api_flags") || sql.contains("api_flag_outcomes"))
                && !sql.contains("run_id <> 'live'")), any(Object[].class));
    }

    @Test
    void zeroKeepsEverythingButWeekOldLiveScores() {
        var jdbc = mock(JdbcTemplate.class);
        assertThat(new RetentionJob(jdbc, CLOCK, 0, 0, 0, Duration.ofMinutes(90)).purge()).containsOnlyKeys("live scores");
        var cut = Timestamp.from(NOW.minus(Duration.ofDays(7)));
        verify(jdbc).update(argThat((String sql) -> sql.contains("FROM api_scores WHERE run_id = 'live' AND window_end < ?")
                && sql.contains("LIMIT " + RetentionJob.BATCH)), argThat((Object o) -> cut.equals(o)));
        verify(jdbc, times(1)).update(anyString(), any(Object[].class));
    }

    @Test
    void aBigBacklogIsDeletedInBatchesUntilAShortOne() {
        var jdbc = mock(JdbcTemplate.class);
        when(jdbc.update(argThat((String sql) -> sql.startsWith("DELETE FROM api_scores") && sql.contains("<> 'live'")),
                any(Object[].class))).thenReturn(RetentionJob.BATCH, RetentionJob.BATCH, 7);
        var out = new RetentionJob(jdbc, CLOCK, 30, 0, 0, Duration.ofMinutes(90)).purge();
        assertThat(out).containsEntry("replay scores", 2 * RetentionJob.BATCH + 7);
        verify(jdbc, times(3)).update(argThat((String sql) -> sql.startsWith("DELETE FROM api_scores")
                && sql.contains("<> 'live'") && sql.contains("LIMIT " + RetentionJob.BATCH)), any(Object[].class));
    }

    @Test
    void replayRowsAreCutByStoredAgeNotEventTime() {
        var jdbc = mock(JdbcTemplate.class);
        new RetentionJob(jdbc, CLOCK, 30, 0, 0, Duration.ofMinutes(90)).purge();
        var cut = Timestamp.from(NOW.minus(Duration.ofDays(30)));
        verify(jdbc).update(argThat((String sql) -> sql.contains("FROM api_scores WHERE run_id <> 'live' AND ingest_time < ?")),
                argThat((Object o) -> cut.equals(o)));
        verify(jdbc).update(argThat((String sql) -> sql.contains("FROM api_flags WHERE run_id <> 'live' AND stored_at < ?")),
                argThat((Object o) -> cut.equals(o)));
    }

    @Test
    void alertHistoryIsNeverCutInsideTheWindowAFlagCanStillBePlanned() {
        var jdbc = mock(JdbcTemplate.class);
        // a 40-day flag age setting wins over a 1-day history setting
        new RetentionJob(jdbc, CLOCK, 0, 1, 0, Duration.ofDays(40)).purge();
        var floor = Timestamp.from(NOW.minus(Duration.ofDays(41)));
        verify(jdbc).update(argThat((String sql) -> sql.contains("FROM alert_flags WHERE raised_at < ?")),
                argThat((Object o) -> floor.equals(o)));
        verify(jdbc).update(argThat((String sql) -> sql.contains("status IN ('sent', 'failed')")),
                argThat((Object o) -> floor.equals(o)));
    }

    @Test
    void aNegativeSettingIsRejected() {
        assertThatThrownBy(() -> new RetentionJob(mock(JdbcTemplate.class), CLOCK, -1, 30, 90, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
