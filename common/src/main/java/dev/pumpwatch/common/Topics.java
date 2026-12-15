package dev.pumpwatch.common;

import java.util.List;

public final class Topics {
    public static final String RAW_POSTS = "raw-posts";
    public static final String TICKS = "ticks";
    public static final String RAW_NEWS = "raw-news";
    public static final String RAW_FILINGS = "raw-filings";
    public static final String INGEST_DLQ = "ingest-dlq";
    public static final String MENTIONS = "mentions";
    public static final String FEATURES = "features";
    public static final String SCORES = "scores";
    public static final String FLAGS = "flags";
    public static final String SOURCE_HEALTH = "source-health";
    /** What flagged tickers' prices did after each flag ({@link FlagOutcome}). */
    public static final String FLAG_OUTCOMES = "flag-outcomes";
    /** Finished trading days per ticker ({@link DailyBar}). */
    public static final String DAILY_BARS = "daily-bars";
    /** Option chain summaries per underlying ticker ({@link OptionsActivity}). */
    public static final String OPTIONS_ACTIVITY = "options-activity";
    /** Hype, unusual flow, run-up and unusual options alerts ({@link Signal}); separate from pump flags. */
    public static final String SIGNALS = "signals";
    public static final List<String> ALL =
            List.of(RAW_POSTS, TICKS, RAW_NEWS, RAW_FILINGS, INGEST_DLQ, MENTIONS, FEATURES, SCORES, FLAGS,
            SOURCE_HEALTH, FLAG_OUTCOMES, DAILY_BARS, OPTIONS_ACTIVITY, SIGNALS);

    private Topics() {}

    /** Topic name for an isolated replay run, so replays cannot pollute live consumers. */
    public static String forRun(String topic, String runId) {
        if (runId == null || !runId.matches("[A-Za-z0-9-]+")) {
            throw new IllegalArgumentException("runId must be non-blank and match [A-Za-z0-9-]+: " + runId);
        }
        return "replay." + runId + "." + topic;
    }
}
