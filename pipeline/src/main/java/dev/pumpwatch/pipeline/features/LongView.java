package dev.pumpwatch.pipeline.features;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A ticker's recent 5 minute windows, chained into a 30 minute view: the six back-to-back windows that end 0, 5, ...,
 * 25 minutes before the current one. {@code return30} compounds their returns, {@code volumeRatio30} averages their
 * volume ratios and {@code volume30} sums their volume. A missing window counts as no move, a neutral volume ratio and
 * no volume. Same numbers as {@code add_30m} in {@code ml/pumpml/replay_bench.py}.
 */
public record LongView(List<Entry> entries) {
    public static final LongView EMPTY = new LongView(List.of());
    public static final int WINDOW_MINUTES = 5, PARTS = 6;
    static final long STEP_SECONDS = WINDOW_MINUTES * 60L;

    public record Entry(long endSecond, double ret, double volumeRatio, double volume) {}

    public LongView {
        entries = entries == null ? List.of() : entries;
    }

    /** Adds the window ending at {@code endSecond} and drops windows too old to be chained again. */
    public LongView add(long endSecond, Map<String, Double> values) {
        List<Entry> kept = new ArrayList<>();
        long oldest = endSecond - (PARTS - 1) * STEP_SECONDS;
        for (Entry e : entries) if (e.endSecond() >= oldest && e.endSecond() < endSecond) kept.add(e);
        kept.add(new Entry(endSecond, finite(values.get("return"), 0.0), finite(values.get("volumeRatio"), 1.0),
                finite(values.get("volume"), 0.0)));
        return new LongView(kept);
    }

    /** The 30 minute view for the window ending at {@code endSecond}, which must already be added. */
    public Map<String, Double> features(long endSecond) {
        double logReturn = 0.0, ratio = 0.0, volume = 0.0;
        for (int k = 0; k < PARTS; k++) {
            Entry e = find(endSecond - k * STEP_SECONDS);
            logReturn += Math.log1p(e == null ? 0.0 : e.ret());
            ratio += e == null ? 1.0 : e.volumeRatio();
            volume += e == null ? 0.0 : e.volume();
        }
        Map<String, Double> out = new HashMap<>();
        out.put("return30", Math.expm1(logReturn));
        out.put("volumeRatio30", ratio / PARTS);
        out.put("volume30", volume);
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
