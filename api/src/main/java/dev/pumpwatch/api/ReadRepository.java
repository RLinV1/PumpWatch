package dev.pumpwatch.api;

import dev.pumpwatch.api.Views.FlagView;
import dev.pumpwatch.api.Views.OutcomeBand;
import dev.pumpwatch.api.Views.OutcomeView;
import dev.pumpwatch.api.Views.ScoreView;
import dev.pumpwatch.api.Views.SignalView;
import dev.pumpwatch.common.Flag;
import dev.pumpwatch.common.FlagOutcome;
import dev.pumpwatch.common.Json;
import dev.pumpwatch.common.Score;
import dev.pumpwatch.common.Signal;
import dev.pumpwatch.common.Swing;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Repository;

@Repository
public class ReadRepository {
    private final JdbcTemplate jdbc;

    public ReadRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Idempotent: the same run, ticker, window and model is stored once, whatever the Kafka offset. */
    public void saveScore(String runId, String topic, int partition, long offset, Score s) {
        jdbc.update("""
                INSERT INTO api_scores (run_id, topic, kafka_partition, kafka_offset, ticker, window_end, score,
                                        model_version, stale_sources, ingest_time, swing)
                VALUES (?,?,?,?,?,?,?,?,?,?,?::jsonb) ON CONFLICT (run_id, ticker, window_end, model_version) DO NOTHING""",
                runId, topic, partition, offset, s.ticker(), Timestamp.from(s.windowEnd()), s.score(),
                s.modelVersion(), String.join(",", new TreeSet<>(s.staleSources())), Timestamp.from(s.ingestTime()),
                s.swing() == null ? null : Json.toJson(s.swing()));
    }

    public void saveFlag(String runId, String topic, int partition, long offset, Flag f) {
        jdbc.update("""
                INSERT INTO api_flags (run_id, topic, kafka_partition, kafka_offset, ticker, raised_at, evidence)
                VALUES (?,?,?,?,?,?,?::jsonb) ON CONFLICT (run_id, ticker, raised_at) DO NOTHING""",
                runId, topic, partition, offset, f.ticker(), Timestamp.from(f.raisedAt()), Json.toJson(f.evidence()));
    }

    /** Idempotent: the same run, ticker, kind and time is stored once, whatever the Kafka offset. */
    public void saveSignal(String runId, String topic, int partition, long offset, Signal g) {
        jdbc.update("""
                INSERT INTO api_signals (run_id, topic, kafka_partition, kafka_offset, ticker, kind, raised_at, summary,
                                         measures)
                VALUES (?,?,?,?,?,?,?,?,?::jsonb) ON CONFLICT (run_id, ticker, kind, raised_at) DO NOTHING""",
                runId, topic, partition, offset, g.ticker(), g.kind(), Timestamp.from(g.eventTime()), g.summary(),
                Json.toJson(g.measures()));
    }

    /** A connector's latest health report. */
    public record SourceHealthRow(String source, boolean healthy, Instant unhealthySince, Instant reportedAt) {}

    /** Keeps the newest report per source; an older report read late (a rebalance, a replay) never overwrites it. */
    public void saveSourceHealth(dev.pumpwatch.common.SourceHealth h) {
        jdbc.update("""
                INSERT INTO api_source_health (source, healthy, unhealthy_since, reported_at) VALUES (?,?,?,?)
                ON CONFLICT (source) DO UPDATE SET healthy = EXCLUDED.healthy, unhealthy_since = EXCLUDED.unhealthy_since,
                    reported_at = EXCLUDED.reported_at
                WHERE api_source_health.reported_at < EXCLUDED.reported_at""",
                h.source(), h.healthy(), ts(h.unhealthySince()), Timestamp.from(h.eventTime()));
    }

    /** At most a few hundred sources; anything past that is not a connector of ours. */
    public List<SourceHealthRow> sourceHealth() {
        return jdbc.query("SELECT source, healthy, unhealthy_since, reported_at FROM api_source_health ORDER BY source LIMIT 200",
                (rs, i) -> new SourceHealthRow(rs.getString("source"), rs.getBoolean("healthy"),
                        rs.getTimestamp("unhealthy_since") == null ? null : rs.getTimestamp("unhealthy_since").toInstant(),
                        rs.getTimestamp("reported_at").toInstant()));
    }

    /** Idempotent: the same run, ticker, flag time and horizon is stored once, whatever the Kafka offset. */
    public void saveOutcome(String runId, String topic, int partition, long offset, FlagOutcome o) {
        jdbc.update("""
                INSERT INTO api_flag_outcomes (run_id, topic, kafka_partition, kafka_offset, ticker, raised_at,
                                               horizon_minutes, measured_at, score, model_version, price_at_flag,
                                               price_at_horizon, return_at_horizon, peak_return, drawdown_from_peak,
                                               dumped, no_trade_at_horizon)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                ON CONFLICT (run_id, ticker, raised_at, horizon_minutes) DO NOTHING""",
                runId, topic, partition, offset, o.ticker(), Timestamp.from(o.raisedAt()), o.horizonMinutes(),
                Timestamp.from(o.eventTime()), o.score(), o.modelVersion(), o.priceAtFlag(), o.priceAtHorizon(),
                o.returnAtHorizon(), o.peakReturn(), o.drawdownFromPeak(), o.dumped(), o.noTradeAtHorizon());
    }

    /** Newest flags first; ticker is an optional filter. */
    public List<OutcomeView> recentOutcomes(String runId, String ticker, int limit) {
        return jdbc.query("""
                SELECT id, ticker, raised_at, horizon_minutes, measured_at, score, model_version, price_at_flag,
                       price_at_horizon, return_at_horizon, peak_return, drawdown_from_peak, dumped, no_trade_at_horizon
                FROM api_flag_outcomes WHERE run_id = ? AND (?::text IS NULL OR ticker = ?)
                ORDER BY raised_at DESC, horizon_minutes, id DESC LIMIT ?""", OUTCOME, runId, ticker, ticker, limit);
    }

    /** Score bands of the flag-level rule table: 60 to 79, 80 to 99, and 100 or more; flags under 60 (a lowered flag
     *  level) get their own band rather than counting as 60 to 79. */
    static final String BAND =
            "CASE WHEN score < 60 THEN 'under 60' WHEN score < 80 THEN '60-79' WHEN score < 100 THEN '80-99' ELSE '100+' END";

    /** Flags raised since the given time, per horizon and score band, smallest horizon and lowest band first. */
    public List<OutcomeBand> outcomeSummary(String runId, Instant since) {
        return jdbc.query("""
                SELECT horizon_minutes, %s AS band, count(*) AS flags, count(*) FILTER (WHERE dumped) AS dumped,
                       count(*) FILTER (WHERE return_at_horizon <= -0.10) AS fell,
                       percentile_cont(0.5) WITHIN GROUP (ORDER BY return_at_horizon) AS median_return,
                       percentile_cont(0.5) WITHIN GROUP (ORDER BY peak_return) AS median_peak,
                       count(*) FILTER (WHERE no_trade_at_horizon) AS no_trade
                FROM api_flag_outcomes WHERE run_id = ? AND raised_at >= ?
                GROUP BY horizon_minutes, band ORDER BY horizon_minutes, min(score)""".formatted(BAND),
                (rs, i) -> new OutcomeBand(rs.getInt("horizon_minutes"), rs.getString("band"), rs.getInt("flags"),
                        rs.getInt("dumped"), rs.getInt("fell"), rs.getDouble("median_return"),
                        rs.getDouble("median_peak"), rs.getInt("no_trade")),
                runId, Timestamp.from(since));
    }

    /** Newest first; ticker and kind are optional filters. */
    public List<SignalView> recentSignals(String runId, String ticker, String kind, int limit) {
        return jdbc.query("""
                SELECT id, ticker, kind, raised_at, summary, measures FROM api_signals
                WHERE run_id = ? AND (?::text IS NULL OR ticker = ?) AND (?::text IS NULL OR kind = ?)
                ORDER BY raised_at DESC, id DESC LIMIT ?""", SIGNAL, runId, ticker, ticker, kind, kind, limit);
    }

    /**
     * The newest score per ticker of the run, for tickers scored within a day of the run's newest row (measured from
     * that row so replay runs work too). A DISTINCT ON over the day read and sorted every row of it, about 5,760 per
     * ticker since the window advances every 15 seconds. This walks the (run_id, ticker, window_end DESC) index
     * instead: one probe for each next ticker, then one for its newest row.
     */
    public List<ScoreView> latestScores(String runId) {
        return jdbc.query("""
                WITH RECURSIVE t(ticker) AS (
                    (SELECT ticker FROM api_scores WHERE run_id = ? ORDER BY ticker LIMIT 1)
                    UNION ALL
                    SELECT (SELECT s.ticker FROM api_scores s WHERE s.run_id = ? AND s.ticker > t.ticker
                            ORDER BY s.ticker LIMIT 1)
                    FROM t WHERE t.ticker IS NOT NULL
                ), newest AS (SELECT MAX(window_end) AS at FROM api_scores WHERE run_id = ?)
                SELECT l.ticker, l.score, l.model_version, l.window_end, l.ingest_time, l.stale_sources, l.swing
                FROM t CROSS JOIN LATERAL (
                    SELECT ticker, score, model_version, window_end, ingest_time, stale_sources, swing FROM api_scores s
                    WHERE s.run_id = ? AND s.ticker = t.ticker ORDER BY s.window_end DESC, s.id DESC LIMIT 1) l
                CROSS JOIN newest
                WHERE t.ticker IS NOT NULL AND l.window_end > newest.at - interval '1 day'
                ORDER BY l.ticker LIMIT ?""", SCORE, runId, runId, runId, runId, MAX_WATCHLIST);
    }

    /** More tickers than a watchlist response carries; the pipeline scores the configured watchlist only. */
    static final int MAX_WATCHLIST = 1000;

    static final int SCORE_RETENTION_DAYS = 7;

    public List<ScoreView> scores(String runId, String ticker, Instant from, Instant to) {
        return jdbc.query("""
                SELECT ticker, score, model_version, window_end, ingest_time, stale_sources, swing
                FROM api_scores WHERE run_id = ? AND ticker = ? AND window_end >= ? AND window_end <= ?
                ORDER BY window_end, id""", SCORE, runId, ticker, Timestamp.from(from), Timestamp.from(to));
    }

    public List<FlagView> flags(String runId, String ticker, Instant from, Instant to) {
        return jdbc.query("""
                SELECT id, ticker, raised_at, evidence, (SELECT s.swing FROM api_scores s WHERE s.run_id = api_flags.run_id AND s.ticker = api_flags.ticker AND s.window_end <= api_flags.raised_at ORDER BY s.window_end DESC, s.id DESC LIMIT 1) AS swing FROM api_flags
                WHERE run_id = ? AND ticker = ? AND raised_at >= ? AND raised_at <= ? ORDER BY raised_at, id""",
                FLAG, runId, ticker, Timestamp.from(from), Timestamp.from(to));
    }

    /**
     * Chart markers for a ticker's timeline: id, time and score only, read from the evidence column, so the timeline
     * skips the swing-forecast lookup and evidence decoding that {@link #flags} does for every flag.
     */
    public List<Views.FlagMarker> flagMarkers(String runId, String ticker, Instant from, Instant to) {
        return jdbc.query("""
                SELECT id, raised_at, (evidence->>'score')::float8 AS score FROM api_flags
                WHERE run_id = ? AND ticker = ? AND raised_at >= ? AND raised_at <= ? ORDER BY raised_at, id""",
                (rs, i) -> new Views.FlagMarker(rs.getLong("id"), rs.getTimestamp("raised_at").toInstant(),
                        rs.getDouble("score")),
                runId, ticker, Timestamp.from(from), Timestamp.from(to));
    }

    /**
     * Flag history, newest first. Each filter is optional: ticker, raised at or after {@code from}, raised before
     * {@code to}, and {@code beforeId}/{@code beforeAt} as the cursor of the last flag of the previous page.
     */
    public List<FlagView> searchFlags(String runId, String ticker, Instant from, Instant to, Instant beforeAt,
                                      Long beforeId, int limit) {
        return jdbc.query("""
                SELECT id, ticker, raised_at, evidence, (SELECT s.swing FROM api_scores s WHERE s.run_id = api_flags.run_id AND s.ticker = api_flags.ticker AND s.window_end <= api_flags.raised_at ORDER BY s.window_end DESC, s.id DESC LIMIT 1) AS swing FROM api_flags
                WHERE run_id = ? AND (?::text IS NULL OR ticker = ?)
                  AND (?::timestamptz IS NULL OR raised_at >= ?) AND (?::timestamptz IS NULL OR raised_at < ?)
                  AND (?::timestamptz IS NULL OR (raised_at, id) < (?::timestamptz, ?::bigint))
                ORDER BY raised_at DESC, id DESC LIMIT ?""", FLAG, runId, ticker, ticker, ts(from), ts(from), ts(to),
                ts(to), ts(beforeAt), ts(beforeAt), beforeId == null ? Long.MAX_VALUE : beforeId, limit);
    }

    private static Timestamp ts(Instant t) {
        return t == null ? null : Timestamp.from(t);
    }

    public java.util.Optional<FlagView> flag(String runId, long id) {
        return jdbc.query("""
                SELECT id, ticker, raised_at, evidence, (SELECT s.swing FROM api_scores s WHERE s.run_id = api_flags.run_id AND s.ticker = api_flags.ticker AND s.window_end <= api_flags.raised_at ORDER BY s.window_end DESC, s.id DESC LIMIT 1) AS swing
                FROM api_flags WHERE run_id = ? AND id = ?""", FLAG, runId, id).stream().findFirst();
    }

    /** Newest first. */
    public List<FlagView> recentFlags(String runId, int limit) {
        return jdbc.query("""
                SELECT id, ticker, raised_at, evidence, (SELECT s.swing FROM api_scores s WHERE s.run_id = api_flags.run_id AND s.ticker = api_flags.ticker AND s.window_end <= api_flags.raised_at ORDER BY s.window_end DESC, s.id DESC LIMIT 1) AS swing FROM api_flags WHERE run_id = ?
                ORDER BY raised_at DESC, id DESC LIMIT ?""", FLAG, runId, limit);
    }

    /** Oldest first, for the stream and Last-Event-ID resume. */
    public List<FlagView> flagsAfter(String runId, long afterId, int limit) {
        return jdbc.query("""
                SELECT id, ticker, raised_at, evidence, (SELECT s.swing FROM api_scores s WHERE s.run_id = api_flags.run_id AND s.ticker = api_flags.ticker AND s.window_end <= api_flags.raised_at ORDER BY s.window_end DESC, s.id DESC LIMIT 1) AS swing FROM api_flags WHERE run_id = ? AND id > ?
                ORDER BY id LIMIT ?""", FLAG, runId, afterId, limit);
    }

    /** The id just before the run's newest {@code n} flags, or 0 when the run has no more than {@code n}. */
    public long flagIdBeforeNewest(String runId, int n) {
        List<Long> ids = jdbc.queryForList("SELECT id FROM api_flags WHERE run_id = ? ORDER BY id DESC OFFSET ? LIMIT 1",
                Long.class, runId, n);
        return ids.isEmpty() ? 0 : ids.get(0);
    }

    public long maxFlagId(String runId) {
        Long id = jdbc.queryForObject("SELECT COALESCE(MAX(id), 0) FROM api_flags WHERE run_id = ?", Long.class, runId);
        return id == null ? 0 : id;
    }

    private static final RowMapper<ScoreView> SCORE = (rs, i) -> {
        String stale = rs.getString("stale_sources");
        Set<String> sources = stale.isEmpty() ? Set.of() : Arrays.stream(stale.split(",")).collect(Collectors.toSet());
        return new ScoreView(rs.getString("ticker"), rs.getDouble("score"), rs.getString("model_version"),
                rs.getTimestamp("window_end").toInstant(), rs.getTimestamp("ingest_time").toInstant(), sources, swing(rs.getString("swing")));
    };

    private static final RowMapper<FlagView> FLAG = (rs, i) -> new FlagView(rs.getLong("id"), rs.getString("ticker"),
            rs.getTimestamp("raised_at").toInstant(), Json.fromJson(rs.getString("evidence"), Flag.Evidence.class),
            swing(rs.getString("swing")));

    @SuppressWarnings("unchecked")
    private static final RowMapper<SignalView> SIGNAL = (rs, i) -> new SignalView(rs.getLong("id"), rs.getString("ticker"),
            rs.getString("kind"), rs.getTimestamp("raised_at").toInstant(), rs.getString("summary"),
            (Map<String, Double>) Json.fromJson(rs.getString("measures"), Map.class));

    private static final RowMapper<OutcomeView> OUTCOME = (rs, i) -> new OutcomeView(rs.getLong("id"),
            rs.getString("ticker"), rs.getTimestamp("raised_at").toInstant(), rs.getInt("horizon_minutes"),
            rs.getTimestamp("measured_at").toInstant(), rs.getDouble("score"), rs.getString("model_version"),
            rs.getDouble("price_at_flag"), rs.getDouble("price_at_horizon"), rs.getDouble("return_at_horizon"),
            rs.getDouble("peak_return"), rs.getDouble("drawdown_from_peak"), rs.getBoolean("dumped"),
            rs.getBoolean("no_trade_at_horizon"));

    private static Swing swing(String json) {
        return json == null ? null : Json.fromJson(json, Swing.class);
    }
}
