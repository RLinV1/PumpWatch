package dev.pumpwatch.pipeline.features;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A ticker's recent 5 minute windows, chained into 30 and 60 minute views: the 6 (or 12) back-to-back windows that end
 * 0, 5, 10, ... minutes before the current one. {@code return30} compounds their returns, {@code volumeRatio30}
 * averages their volume ratios and {@code volume30} sums their volume; the {@code 60} features do the same over 12
 * windows. A missing window counts as no move, a neutral volume ratio and no volume. Same numbers as
 * {@code add_long_views} in {@code ml/pumpml/replay_bench.py}.
 *
 * <p>Over the last hour it also sums the window mentions ({@code mentions60}) and the organic ones
 * ({@code organicMentions60}: no new account, no copied text, no promotional language, no multi-ticker pusher).
 * {@code organicCrowd} is {@code organicMentions60} when at most {@link #MAX_SUSPECT_SHARE} of the hour's mentions
 * carry a pump marker, else 0: a crowd of ordinary accounts talking about a move, as in a meme rally.
 */
public record LongView(List<Entry> entries) {
    public static final LongView EMPTY = new LongView(List.of());
    public static final int WINDOW_MINUTES = 5;
    /** Chained windows per view, by view length in minutes. */
    public static final Map<Integer, Integer> VIEWS = Map.of(30, 6, 60, 12);
    static final int KEEP = 12;
    static final long STEP_SECONDS = WINDOW_MINUTES * 60L;
    /** The organic crowd counts only while pump-marked mentions stay below this share of the hour's mentions. */
    public static final double MAX_SUSPECT_SHARE = 0.1;
    static final int CROWD_PARTS = 12;

    /** {@code mentions} and {@code organic} read 0 in views stored before they existed. */
    public record Entry(long endSecond, double ret, double volumeRatio, double volume, double mentions, double organic) {}

    public LongView {
        entries = entries == null ? List.of() : entries;
    }

    /** Adds the window ending at {@code endSecond} and drops windows too old to be chained again. */
    public LongView add(long endSecond, Map<String, Double> values) {
        List<Entry> kept = new ArrayList<>();
        long oldest = endSecond - (KEEP - 1) * STEP_SECONDS;
        for (Entry e : entries) if (e.endSecond() >= oldest && e.endSecond() < endSecond) kept.add(e);
        kept.add(new Entry(endSecond, finite(values.get("return"), 0.0), finite(values.get("volumeRatio"), 1.0),
                finite(values.get("volume"), 0.0), finite(values.get("mentions"), 0.0),
                finite(values.get("organicMentions"), 0.0)));
        return new LongView(kept);
    }

    /** The 30 and 60 minute views for the window ending at {@code endSecond}, which must already be added. */
    public Map<String, Double> features(long endSecond) {
        Map<String, Double> out = new HashMap<>();
        VIEWS.forEach((minutes, parts) -> {
            double logReturn = 0.0, ratio = 0.0, volume = 0.0;
            for (int k = 0; k < parts; k++) {
                Entry e = find(endSecond - k * STEP_SECONDS);
                logReturn += Math.log1p(e == null ? 0.0 : e.ret());
                ratio += e == null ? 1.0 : e.volumeRatio();
                volume += e == null ? 0.0 : e.volume();
            }
            out.put("return" + minutes, Math.expm1(logReturn));
            out.put("volumeRatio" + minutes, ratio / parts);
            out.put("volume" + minutes, volume);
        });
        double mentions = 0.0, organic = 0.0;
        for (int k = 0; k < CROWD_PARTS; k++) {
            Entry e = find(endSecond - k * STEP_SECONDS);
            if (e == null) continue;
            mentions += e.mentions();
            organic += e.organic();
        }
        out.put("mentions60", mentions);
        out.put("organicMentions60", organic);
        out.put("organicCrowd", mentions - organic <= MAX_SUSPECT_SHARE * mentions ? organic : 0.0);
        return out;
    }

    private Entry find(long endSecond) {
        for (Entry e : entries) if (e.endSecond() == endSecond) return e;
        return null;
    }

    private static double finite(Double v, double fallback) {
        return v == null || !Double.isFinite(v) ? fallback : v;
    }
}
