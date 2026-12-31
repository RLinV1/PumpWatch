package dev.pumpwatch.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.jdbc.JdbcTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers(disabledWithoutDocker = true)
@JdbcTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class RetentionJobDbTest {
    @Container static PostgreSQLContainer<?> pg = new PostgreSQLContainer<>("postgres:16-alpine");

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", pg::getJdbcUrl);
        r.add("spring.datasource.username", pg::getUsername);
        r.add("spring.datasource.password", pg::getPassword);
        r.add("spring.flyway.table", () -> "flyway_history_api");
    }

    @Autowired JdbcTemplate jdbc;

    void flag(String run, long off, String age) {
        jdbc.update("""
                INSERT INTO api_flags (run_id, topic, kafka_partition, kafka_offset, ticker, raised_at, evidence, stored_at)
                VALUES (?, 't', 0, ?, 'GME', now() - interval '400 days', '{"score":70}', now() - ?::interval)""",
                run, off, age);
    }

    void score(String run, long off, String age) {
        jdbc.update("""
                INSERT INTO api_scores (run_id, topic, kafka_partition, kafka_offset, ticker, window_end, score,
                  model_version, ingest_time) VALUES (?, 't', 0, ?, 'GME', now(), 50, 'rules-1', now() - ?::interval)""",
                run, off, age);
    }

    void outcome(String run, long off, String age) {
        jdbc.update("""
                INSERT INTO api_flag_outcomes (run_id, topic, kafka_partition, kafka_offset, ticker, raised_at,
                  horizon_minutes, measured_at, score, model_version, price_at_flag, price_at_horizon, return_at_horizon,
                  peak_return, drawdown_from_peak, dumped, no_trade_at_horizon, stored_at)
                VALUES (?, 't', 0, ?, 'GME', now() - interval '400 days', 60, now(), 70, 'rules-1', 1, 1, 0, 0, 0,
                  false, false, now() - ?::interval)""", run, off, age);
    }

    void signal(String run, long off, String age) {
        jdbc.update("""
                INSERT INTO api_signals (run_id, topic, kafka_partition, kafka_offset, ticker, kind, raised_at, summary,
                  measures, stored_at) VALUES (?, 't', 0, ?, 'GME', 'hype', now() - ? * interval '1 second', 's', '{}',
                  now() - ?::interval)""", run, off, off, age);
    }

    int count(String sql) {
        return jdbc.queryForObject(sql, Integer.class);
    }

    @Test
    void oldReplayRunsGoAndTheLiveTrackRecordStays() {
        flag("live", 1, "400 days");
        outcome("live", 2, "400 days");
        flag("run-old", 3, "40 days");
        flag("run-new", 4, "2 days");
        score("run-old", 5, "40 days");
        score("run-new", 6, "2 days");
        outcome("run-old", 7, "40 days");
        signal("run-old", 8, "40 days");
        signal("live", 9, "100 days");
        signal("live", 10, "10 days");
        jdbc.update("""
                INSERT INTO alert_outbox (channel, kind, payload, status, next_attempt_at, created_at)
                VALUES ('webhook-1', 'flag', 'm', 'sent', now(), now() - interval '40 days'),
                       ('webhook-1', 'flag', 'm', 'pending', now(), now() - interval '40 days'),
                       ('webhook-1', 'flag', 'm', 'sent', now(), now() - interval '2 days')""");

        var out = new RetentionJob(jdbc, Clock.systemUTC(), 30, 30, 90, Duration.ofMinutes(90)).purge();

        assertThat(count("SELECT COUNT(*) FROM api_flags WHERE run_id = 'live'")).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM api_flag_outcomes WHERE run_id = 'live'")).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM api_flags WHERE run_id = 'run-old'")).isZero();
        assertThat(count("SELECT COUNT(*) FROM api_flags WHERE run_id = 'run-new'")).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM api_scores WHERE run_id = 'run-old'")).isZero();
        assertThat(count("SELECT COUNT(*) FROM api_scores WHERE run_id = 'run-new'")).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM api_flag_outcomes WHERE run_id = 'run-old'")).isZero();
        assertThat(count("SELECT COUNT(*) FROM api_signals")).isEqualTo(1); // only the 10-day live one
        assertThat(count("SELECT COUNT(*) FROM alert_outbox")).isEqualTo(2); // pending kept whatever its age
        assertThat(out).containsEntry("replay flags", 1).containsEntry("live signals", 1);
    }

    @Test
    void existingRowsReadAsStoredWhenTheColumnArrived() {
        jdbc.update("""
                INSERT INTO api_flags (run_id, topic, kafka_partition, kafka_offset, ticker, raised_at, evidence)
                VALUES ('run-x', 't', 0, 99, 'AMC', now() - interval '400 days', '{"score":70}')""");
        new RetentionJob(jdbc, Clock.systemUTC(), 30, 30, 90, Duration.ofMinutes(90)).purge();
        assertThat(count("SELECT COUNT(*) FROM api_flags WHERE run_id = 'run-x'")).isEqualTo(1);
    }

    @Test
    void liveScoresOlderThanAWeekGoWhateverTheSettings() {
        for (int i = 0; i < 3; i++) {
            jdbc.update("""
                    INSERT INTO api_scores (run_id, topic, kafka_partition, kafka_offset, ticker, window_end, score,
                      model_version, ingest_time) VALUES ('live', 't', 0, ?, 'GME', now() - ?::interval, 50, 'rules-1', now())""",
                    100 + i, i == 2 ? "1 day" : (8 + i) + " days");
        }
        var out = new RetentionJob(jdbc, Clock.systemUTC(), 0, 0, 0, Duration.ofMinutes(90)).purge();
        assertThat(out).containsEntry("live scores", 2);
        assertThat(count("SELECT COUNT(*) FROM api_scores WHERE run_id = 'live' AND kafka_offset >= 100")).isEqualTo(1);
    }
}
