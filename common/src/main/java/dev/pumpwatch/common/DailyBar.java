package dev.pumpwatch.common;

import java.time.Instant;

/**
 * One finished trading day for a ticker. {@code day} is the New York session date (yyyy-MM-dd); {@code eventTime} is
 * the provider's bar time. The signal stage uses these closes for week and month run-ups and the dollar volume for
 * how big a normal day is.
 */
public record DailyBar(int schemaVersion, Instant eventTime, Instant ingestTime, String ticker, String day,
                       double open, double high, double low, double close, long volume, String feed) {}
