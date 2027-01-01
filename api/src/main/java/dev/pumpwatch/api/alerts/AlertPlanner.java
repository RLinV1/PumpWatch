package dev.pumpwatch.api.alerts;

import dev.pumpwatch.api.Views.FlagView;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Decides, for one channel, which pending flags go out alone, in a digest, or are dropped by the ticker cooldown. */
final class AlertPlanner {
    record Plan(List<FlagView> singles, List<FlagView> digest, List<FlagView> suppressed) {}

    private AlertPlanner() {}

    /**
     * @param pending oldest first
     * @param lastAlerted latest raisedAt already alerted per ticker on this channel
     * @param sentLastMinute single messages already created on this channel in the last minute
     */
    static Plan plan(List<FlagView> pending, AlertProperties.ChannelFilter filter, Map<String, Instant> lastAlerted,
                     int sentLastMinute, Duration cooldown, int maxPerMinute) {
        return plan(pending, filter, lastAlerted, Map.of(), Double.NaN, sentLastMinute, cooldown, maxPerMinute);
    }

    /**
     * @param lastScores score of the newest alert per ticker on this channel inside the cooldown
     * @param margin a flag at least this far above that score is an escalation and goes out inside the cooldown, the
     *               same exception the pipeline makes when it re-flags a ticker; NaN or negative means none
     */
    static Plan plan(List<FlagView> pending, AlertProperties.ChannelFilter filter, Map<String, Instant> lastAlerted,
                     Map<String, Double> lastScores, double margin, int sentLastMinute, Duration cooldown,
                     int maxPerMinute) {
        var last = new HashMap<>(lastAlerted);
        var best = new HashMap<>(lastScores);
        var singles = new ArrayList<FlagView>();
        var digest = new ArrayList<FlagView>();
        var suppressed = new ArrayList<FlagView>();
        int room = Math.max(0, maxPerMinute - sentLastMinute);
        for (FlagView f : pending) {
            if (!filter.allows(f)) {
                suppressed.add(f);
                continue;
            }
            Instant prev = last.get(f.ticker());
            double score = f.evidence() == null ? Double.NaN : f.evidence().score();
            Double before = best.get(f.ticker());
            boolean escalation = margin >= 0 && before != null && score >= before + margin;
            if (prev != null && f.raisedAt().isBefore(prev.plus(cooldown)) && !escalation) {
                suppressed.add(f);
                continue;
            }
            last.put(f.ticker(), f.raisedAt());
            // the newest alerted score is the reference, as in the pipeline's re-flag rule: after a 95 and a 62 once
            // the cooldown ended, an 80 is an escalation over the 62
            if (!Double.isNaN(score)) best.put(f.ticker(), score);
            if (singles.size() < room) singles.add(f);
            else digest.add(f);
        }
        return new Plan(singles, digest, suppressed);
    }
}
