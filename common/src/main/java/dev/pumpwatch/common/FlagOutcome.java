package dev.pumpwatch.common;

import java.time.Instant;

/**
 * What a flagged ticker's price did after the flag, at one horizon. Published to {@link Topics#FLAG_OUTCOMES} by the
 * pipeline's outcome stage, keyed by ticker. eventTime is the first trade at or after {@code raisedAt + horizon}.
 *
 * @param priceAtFlag      last trade at or before the flag (the first trade after it when none came before)
 * @param returnAtHorizon  price at the horizon over priceAtFlag, minus 1
 * @param peakReturn       highest trade between the flag and the horizon over priceAtFlag, minus 1
 * @param drawdownFromPeak price at the horizon over that highest trade, minus 1 (0 or below)
 * @param dumped           drawdownFromPeak at or below {@link #DUMP_DRAWDOWN}: the price gave back a quarter or more
 * @param noTradeAtHorizon the ticker stopped trading (a halt or suspension) before the horizon, so priceAtHorizon is its
 *                         last trade and eventTime is the horizon itself; false in records written before this field
 */
public record FlagOutcome(int schemaVersion, Instant eventTime, String ticker, Instant raisedAt, int horizonMinutes,
                          double score, String modelVersion, double priceAtFlag, double priceAtHorizon,
                          double returnAtHorizon, double peakReturn, double drawdownFromPeak, boolean dumped,
                          boolean noTradeAtHorizon) {
    public static final int VERSION = 1;
    /** A fall of 25% or more from the post-flag high counts as the dump that follows a pump. */
    public static final double DUMP_DRAWDOWN = -0.25;
}
