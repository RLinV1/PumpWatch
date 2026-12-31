package dev.pumpwatch.api;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Nightly cleanup of data nothing reads any more. Each setting is in days, and 0 keeps everything of that kind.
 * Live flags and flag outcomes are never deleted, because the track record is built from them. Live scores are
 * kept {@link ReadRepository#SCORE_RETENTION_DAYS} days whatever the settings. Deletes run in batches so a big backlog
 * never holds a long lock against ingest.
 */
@Component
public class RetentionJob {
    private static final Logger log = LoggerFactory.getLogger(RetentionJob.class);
    static final int BATCH = 5_000;

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final int replayDays;
    private final int alertHistoryDays;
    private final int liveSignalDays;
    private final Duration alertWindow;

    @Autowired
    RetentionJob(JdbcTemplate jdbc,
                 @Value("${retention.replay-days:30}") int replayDays,
                 @Value("${retention.alert-history-days:30}") int alertHistoryDays,
                 @Value("${retention.live-signal-days:90}") int liveSignalDays,
                 @Value("${alerts.max-flag-age:PT1H}") Duration maxFlagAge,
                 @Value("${alerts.cooldown:PT30M}") Duration cooldown) {
        this(jdbc, Clock.systemUTC(), replayDays, alertHistoryDays, liveSignalDays, maxFlagAge.plus(cooldown));
    }

    RetentionJob(JdbcTemplate jdbc, Clock clock, int replayDays, int alertHistoryDays, int liveSignalDays,
                 Duration alertWindow) {
        for (int d : new int[] {replayDays, alertHistoryDays, liveSignalDays}) {
            if (d < 0) throw new IllegalArgumentException("retention days must be 0 (keep everything) or more");
        }
        this.jdbc = jdbc;
        this.clock = clock;
        this.replayDays = replayDays;
        this.alertHistoryDays = alertHistoryDays;
        this.liveSignalDays = liveSignalDays;
        this.alertWindow = alertWindow;
    }

    @Scheduled(cron = "${retention.cron:0 37 3 * * *}")
    public void run() {
        try {
            var deleted = purge();
            if (deleted.values().stream().anyMatch(n -> n > 0)) log.info("retention removed {}", deleted);
        } catch (RuntimeException e) { // database trouble: try again tomorrow
            log.warn("retention run failed: {}", e.getClass().getSimpleName());
        }
    }

    /** Rows removed per table, in the order they ran. */
    Map<String, Integer> purge() {
        Instant now = clock.instant();
        var out = new LinkedHashMap<String, Integer>();
        // live scores are never read after a week; batched like the rest so a backlog never holds long locks
        Timestamp scoreCut = Timestamp.from(now.minus(Duration.ofDays(ReadRepository.SCORE_RETENTION_DAYS)));
        out.put("live scores", batched("api_scores", "run_id = 'live' AND window_end < ?", scoreCut));
        if (replayDays > 0) {
            Timestamp cut = Timestamp.from(now.minus(Duration.ofDays(replayDays)));
            out.put("replay scores", batched("api_scores", "run_id <> 'live' AND ingest_time < ?", cut));
            // alert_flags rows of replay flags would cascade, but replayed flags never alert
            out.put("replay flags", batched("api_flags", "run_id <> 'live' AND stored_at < ?", cut));
            out.put("replay signals", batched("api_signals", "run_id <> 'live' AND stored_at < ?", cut));
            out.put("replay outcomes", batched("api_flag_outcomes", "run_id <> 'live' AND stored_at < ?", cut));
        }
        if (liveSignalDays > 0) {
            Timestamp cut = Timestamp.from(now.minus(Duration.ofDays(liveSignalDays)));
            out.put("live signals", batched("api_signals", "run_id = 'live' AND stored_at < ?", cut));
        }
        if (alertHistoryDays > 0) {
            // Never inside the window a flag can still be planned or start a cooldown, whatever the settings.
            Instant at = now.minus(Duration.ofDays(alertHistoryDays));
            Instant floor = now.minus(alertWindow).minus(Duration.ofDays(1));
            Timestamp cut = Timestamp.from(at.isBefore(floor) ? at : floor);
            out.put("sent or failed alerts", batched("alert_outbox", "status IN ('sent', 'failed') AND created_at < ?",
                    cut));
            out.put("alert decisions", batched("alert_flags", "raised_at < ?", cut, "ctid"));
        }
        return out;
    }

    private int batched(String table, String where, Timestamp cut) {
        return batched(table, where, cut, "id");
    }

    /** table and where are constants from this class, never input. */
    private int batched(String table, String where, Timestamp cut, String key) {
        String sql = "DELETE FROM " + table + " WHERE " + key + " IN (SELECT " + key + " FROM " + table + " WHERE "
                + where + " LIMIT " + BATCH + ")";
        int total = 0;
        for (int n; (n = jdbc.update(sql, cut)) > 0; ) {
            total += n;
            if (n < BATCH) break;
        }
        return total;
    }
}
