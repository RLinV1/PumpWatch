package dev.pumpwatch.pipeline;

import dev.pumpwatch.pipeline.flagger.FlagConfig;
import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("pipeline")
public record PipelineProperties(
        @DefaultValue("GME,AMC,SNDL") List<String> watchlist,
        @DefaultValue("5") int scoringWindowMinutes,
        @DefaultValue("1.0") double baselineMentionsPerMinute,
        @DefaultValue("60") double flagLevel,
        @DefaultValue("PT30M") Duration cooldown,
        @DefaultValue("10") double reflagMargin,
        @DefaultValue("PT1H") Duration catalystLookback,
        @DefaultValue("rules") String scorer,
        @DefaultValue("PT5M") Duration staleAfter,
        /** Directory holding model.onnx, model.json and reference.json; empty means no model, so the rule scorer. */
        @DefaultValue("") String modelDir,
        /** Directory of a vol-train model (median.onnx, upper.onnx, model.json, reference.json); empty means the HAR-RV baseline. */
        @DefaultValue("") String volModelDir,
        /** Feature windows to build. Only scoring-window-minutes is read downstream; each extra window costs state and CPU. */
        @DefaultValue("5") List<Integer> windowMinutes,
        /** rules-v1 also scores the 5 minute window's 30 minute view and keeps the higher score; false = 5 minutes only. */
        @DefaultValue("true") boolean longView,
        /** rules-v1 stops counting news and filings once the last hour ran up and gave most of it back; off by default. */
        @DefaultValue("false") boolean dumpShape,
        /** rules-v1 adds points for bursts of multi-print milliseconds while the price is up; off by default, untested on stocks. */
        @DefaultValue("false") boolean buyBursts,
        /** rules-v1 stops counting news and filings in a view that began 20+ minutes after the latest story; off by default. */
        @DefaultValue("false") boolean staleNews) {

    public PipelineProperties {
        // The scorer reads only the scoring window: if it is not built, nothing is scored or flagged, silently.
        if (windowMinutes != null && !windowMinutes.contains(scoringWindowMinutes)) {
            throw new IllegalArgumentException("pipeline.window-minutes " + windowMinutes
                    + " must include pipeline.scoring-window-minutes " + scoringWindowMinutes);
        }
    }

    public FlagConfig flagConfig() {
        return new FlagConfig(scoringWindowMinutes, flagLevel, cooldown, reflagMargin, catalystLookback);
    }
}
