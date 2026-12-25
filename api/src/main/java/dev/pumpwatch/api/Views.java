package dev.pumpwatch.api;

import dev.pumpwatch.common.Flag;
import dev.pumpwatch.common.Swing;
import java.time.Instant;
import java.util.List;
import java.util.Set;

/** Public response shapes. Deliberately no text or author fields: only scores, counts and feature contributions. */
public final class Views {
    /** Fixed notice carried by every response, as a header and as a field in every JSON body. */
    public static final String NOTICE = "Risk signal only. Not investment advice. Pumpwatch is a non-commercial project.";
    public static final String NOTICE_HEADER = "X-Pumpwatch-Notice";

    private Views() {}

    public record Envelope<T>(String notice, T data) {
        public static <T> Envelope<T> of(T data) {
            return new Envelope<>(NOTICE, data);
        }
    }

    public record ScoreView(String ticker, double score, String modelVersion, Instant windowEnd, Instant computedAt,
                            Set<String> staleSources, Swing swing) {
        public ScoreView(String ticker, double score, String modelVersion, Instant windowEnd, Instant computedAt,
                         Set<String> staleSources) {
            this(ticker, score, modelVersion, windowEnd, computedAt, staleSources, null);
        }
    }

    /** swing is the ticker's latest forecast at or before the flag; null when none exists yet. */
    public record FlagView(long id, String ticker, Instant raisedAt, Flag.Evidence evidence, Swing swing) {
        public FlagView(long id, String ticker, Instant raisedAt, Flag.Evidence evidence) {
            this(id, ticker, raisedAt, evidence, null);
        }
    }

    /** A market signal (hype, unusual volume, block trade, run-up, unusual options); never a flag. */
    public record SignalView(long id, String ticker, String kind, Instant raisedAt, String summary,
                             java.util.Map<String, Double> measures) {}

    /** What a flagged ticker's price did after the flag, at one horizon (60, 1440 or 7200 minutes). */
    public record OutcomeView(long id, String ticker, Instant raisedAt, int horizonMinutes, Instant measuredAt,
                              double score, String modelVersion, double priceAtFlag, double priceAtHorizon,
                              double returnAtHorizon, double peakReturn, double drawdownFromPeak, boolean dumped,
                              boolean noTradeAtHorizon) {}

    /**
     * Flags in one score band measured at one horizon: how many, how many dumped (gave back 25% from the post-flag high),
     * how many fell 10% or more from the flag price, and the median return. A track record, not a forecast.
     */
    public record OutcomeBand(int horizonMinutes, String band, int flags, int dumped, int fellTenPercent,
                              double medianReturn, double medianPeakReturn, int noTrade) {}

    public record OutcomeSummary(int days, Instant since, List<OutcomeBand> bands) {}

    /** Scores and flag markers share one event-time axis: windowEnd for scores, raisedAt for flags. */
    public record Timeline(String ticker, Instant from, Instant to, List<ScorePoint> scores, List<FlagMarker> flags) {}

    /** Staleness and computation time are present only when the score that raised the flag is still retained. */
    public record FlagDetail(FlagView flag, Timeline timeline, Set<String> staleSources, Instant computedAt) {}

    public record ScorePoint(Instant at, double score, String modelVersion) {}

    public record FlagMarker(long id, Instant at, double score) {}
}
