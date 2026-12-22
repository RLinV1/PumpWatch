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
 * {@code organicCrowd} is {@code organicMentions60}: how many ordinary accounts are talking about a move, as in a meme
 * rally. It counts them whatever share of the chatter they are, because a real rally draws copied posts and new
 * accounts too.
 *
 * <p>From the same 12 windows it reads the hour's price path: {@code runUp60} is the rise from the lowest close to the
 * highest one after it, and {@code giveBack60} the share of that rise lost since the high (0 = still at the high,
 * 1 = back to where it started). A pump that spikes and collapses gives back most of its run-up within the hour.
 *
 * <p>{@code burstRatio} compares the window's burst milliseconds ({@code bursts}, see {@link Agg#bursts()}) with the
 * mean per window over the 12 windows before it, missing windows counting as none, and with a floor of one burst per
 * window. It is 1 (neutral) until at least {@link #BURST_HISTORY} of those 12 windows exist.
 */
public record LongView(List<Entry> entries) {
    public static final LongView EMPTY = new LongView(List.of());
    public static final int WINDOW_MINUTES = 5;
    /** Chained windows per view, by view length in minutes. */
    public static final Map<Integer, Integer> VIEWS = Map.of(30, 6, 60, 12);
    static final int KEEP = 12;
    static final long STEP_SECONDS = WINDOW_MINUTES * 60L;
    static final int CROWD_PARTS = 12;
    static final int PATH_PARTS = 12;
    /** Earlier windows (of the 12 before) needed before {@code burstRatio} is read. */
    public static final int BURST_HISTORY = 6;

    /** {@code mentions}, {@code organic} and {@code bursts} read 0 in views stored before they existed. */
    public record Entry(long endSecond, double ret, double volumeRatio, double volume, double mentions, double organic,
                        double bursts) {}

    public LongView {
        entries = entries == null ? List.of() : entries;
    }

    /** Adds the window ending at {@code endSecond} and drops windows too old to be chained again. */
    public LongView add(long endSecond, Map<String, Double> values) {
        List<Entry> kept = new ArrayList<>();
        long oldest = endSecond - KEEP * STEP_SECONDS; // the current window plus the 12 before it
        for (Entry e : entries) if (e.endSecond() >= oldest && e.endSecond() < endSecond) kept.add(e);
        kept.add(new Entry(endSecond, finite(values.get("return"), 0.0), finite(values.get("volumeRatio"), 1.0),
                finite(values.get("volume"), 0.0), finite(values.get("mentions"), 0.0),
                finite(values.get("organicMentions"), 0.0), finite(values.get("bursts"), 0.0)));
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
        out.put("organicCrowd", organic);
        path(endSecond, out);
        out.put("burstRatio", burstRatio(endSecond));
        return out;
    }

    private double burstRatio(long endSecond) {
        Entry now = find(endSecond);
        double before = 0.0;
        int seen = 0;
        for (int k = 1; k <= KEEP; k++) {
            Entry e = find(endSecond - k * STEP_SECONDS);
            if (e == null) continue;
            before += e.bursts();
            seen++;
        }
        if (now == null || seen < BURST_HISTORY) return 1.0;
        return now.bursts() / Math.max(1.0, before / KEEP);
    }

    /** {@code runUp60} and {@code giveBack60} from the closes of the hour's 12 windows, oldest first. */
    private void path(long endSecond, Map<String, Double> out) {
        double close = 0.0, high = 0.0, low = 0.0, lowBeforeHigh = 0.0; // log closes, start of the hour = 0
        for (int k = PATH_PARTS - 1; k >= 0; k--) {
            Entry e = find(endSecond - k * STEP_SECONDS);
            close += Math.log1p(e == null ? 0.0 : e.ret());
            low = Math.min(low, close);
            if (close > high) {
                high = close;
                lowBeforeHigh = low;
            }
        }
        double rise = Math.exp(high) - Math.exp(lowBeforeHigh);
        out.put("runUp60", Math.expm1(high - lowBeforeHigh));
        out.put("giveBack60", rise > 1e-12 ? (Math.exp(high) - Math.exp(close)) / rise : 0.0);
    }

    private Entry find(long endSecond) {
        for (Entry e : entries) if (e.endSecond() == endSecond) return e;
        return null;
    }

    private static double finite(Double v, double fallback) {
        return v == null || !Double.isFinite(v) ? fallback : v;
    }
}
