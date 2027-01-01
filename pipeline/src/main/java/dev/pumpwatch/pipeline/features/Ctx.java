package dev.pumpwatch.pipeline.features;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Per-ticker context that outlives a window, kept in the "ctx" state store (changelog-backed): hourly mention and
 * volume buckets for the trailing seven-day baseline, and recent catalysts. Pruning is relative to the latest event
 * time seen, never the wall clock. Reads are always bounded by the asking window's own start and end, so records
 * that arrived after the window ended cannot change its features.
 */
public record Ctx(Map<Long, Bucket> hours, List<Cat> cats, long latestMs, long firstMs) {
    /** firstMs 0 (state written before it existed) means unknown: no hour is treated as partial. */
    public static final Ctx EMPTY = new Ctx(Map.of(), List.of(), Long.MIN_VALUE, Long.MAX_VALUE);
    public static final long HOUR_MS = Duration.ofHours(1).toMillis();
    public static final int BASELINE_HOURS = 168;
    /** Catalysts kept per ticker. Far more than a day of filings and headlines; bounds state if a feed floods. */
    static final int MAX_CATS = 1000;
    /** The first hour of a ticker's data counts toward the baseline only if it covers at least this share. */
    static final double MIN_FIRST_HOUR_COVER = 1.0 / 6;
    public static final Duration FILING_LOOKBACK = Duration.ofHours(24);
    public static final Duration NEWS_LOOKBACK = Duration.ofHours(6);
    /** Reported as minutesSinceCatalyst when no catalyst is inside the 24 hour lookback. */
    public static final double NO_CATALYST_MINUTES = 1440.0;

    /**
     * One hour's mentions and volume. volFromMin is the minute of the hour of its first trade, 60 while it has none;
     * buckets stored before it existed read as 0 (a full hour of trading, the old behaviour).
     */
    public record Bucket(double mentions, double volume, int volFromMin) {
        public Bucket(double mentions, double volume) {
            this(mentions, volume, 0);
        }

        Bucket plus(Bucket o) {
            return new Bucket(mentions + o.mentions, volume + o.volume, Math.min(volFromMin, o.volFromMin));
        }
    }

    /** Regular trading opens at 9:30 New York time, so its 9 o'clock hour holds at most 30 minutes of the session. */
    static final java.time.ZoneId EXCHANGE = java.time.ZoneId.of("America/New_York");
    static final int OPEN_HOUR = 9, OPEN_MINUTE = 30;

    /** Trailing baseline per minute; known is false until one full hour of history exists. */
    public record Baseline(boolean known, double mentionsPerMinute, double volumePerMinute) {}

    public Ctx {
        hours = hours == null ? Map.of() : hours;
        cats = cats == null ? List.of() : cats;
    }

    /** Folds one delta in: its mentions and volume into an hour bucket, its catalysts into the list. */
    public Ctx add(Agg d) {
        long latest = Math.max(latestMs, d.ms());
        // Only regular-session volume enters the baseline. Pre-market and after-hours prints made about 16 active
        // hours a day out of 6.5 busy ones, so the rate read well under the session's and every session volumeRatio
        // read high; a 9:05 print also kept the 9:30 opening hour counted as a full one. Mentions count at any hour.
        double volume = d.volume() > 0 && Session.regular(d.ms()) ? d.volume() : 0;
        long first = d.mentions() > 0 || volume > 0 ? Math.min(firstMs, d.ms()) : firstMs;
        Map<Long, Bucket> h = new TreeMap<>(hours);
        if (d.mentions() > 0 || volume > 0) {
            int from = volume > 0 ? (int) (Math.floorMod(d.ms(), HOUR_MS) / 60_000L) : 60;
            h.merge(Math.floorDiv(d.ms(), HOUR_MS), new Bucket(d.mentions(), volume, from), Bucket::plus);
        }
        long minHour = Math.floorDiv(latest, HOUR_MS) - BASELINE_HOURS - 2;
        h.keySet().removeIf(k -> k < minHour);
        List<Cat> c = new ArrayList<>(cats);
        c.addAll(d.cats());
        long minCat = latest - FILING_LOOKBACK.toMillis() - Duration.ofHours(1).toMillis();
        c.removeIf(x -> x.ms() < minCat);
        if (c.size() > MAX_CATS) { // a flooded feed: keep the newest, which is what the lookbacks read
            c.sort(java.util.Comparator.comparingLong(Cat::ms).reversed());
            c = new ArrayList<>(c.subList(0, MAX_CATS));
        }
        return new Ctx(h, c, latest, first);
    }

    /** Baseline over complete hour buckets that end at or before {@code startMs}, within the previous seven days.
     *  Rates divide by active hours only, so nights and weekends (no bucket) do not dilute the baseline. The hour in
     *  which this ticker's data began counts only for the part it covers: after a deploy or a watchlist change at
     *  10:55 it holds five minutes of activity, and counted as a full hour it made every ratio about twelve times
     *  too high. Under ten minutes of cover it is left out, since a few seconds of trades say little about a rate.
     *  The 9 o'clock New York hour counts as half an hour of volume when its first trade came at or after 9:30: with
     *  no pre-market trades it held only the session's first 30 minutes, and counted as a full hour it halved that
     *  hour's rate and pulled the baseline down. Hours are UTC-aligned and New York is a whole number of hours off,
     *  so the bucket is exactly that hour. */
    public Baseline baseline(long startMs) {
        long lo = startMs - BASELINE_HOURS * HOUR_MS;
        boolean firstKnown = firstMs != 0 && firstMs != Long.MAX_VALUE;
        long firstHour = firstKnown ? Math.floorDiv(firstMs, HOUR_MS) : Long.MIN_VALUE;
        double firstCover = firstKnown ? (HOUR_MS - Math.floorMod(firstMs, HOUR_MS)) / (double) HOUR_MS : 1.0;
        double m = 0, v = 0, mHours = 0, vHours = 0;
        int any = 0;
        for (Map.Entry<Long, Bucket> e : hours.entrySet()) {
            long bs = e.getKey() * HOUR_MS;
            if (bs < lo || bs + HOUR_MS > startMs) continue;
            double cover = e.getKey() == firstHour ? firstCover : 1.0;
            if (cover < MIN_FIRST_HOUR_COVER) continue;
            any++;
            m += e.getValue().mentions();
            v += e.getValue().volume();
            if (e.getValue().mentions() > 0) mHours += cover;
            if (e.getValue().volume() > 0) vHours += Math.min(cover, sessionCover(e.getKey(), e.getValue()));
        }
        if (any == 0) return new Baseline(false, 0, 0);
        return new Baseline(true, mHours == 0 ? 0 : m / (mHours * 60.0), vHours == 0 ? 0 : v / (vHours * 60.0));
    }

    /** Share of the hour that regular trading could fill: 0.5 for an opening hour whose first trade was at 9:30 or later. */
    static double sessionCover(long hour, Bucket b) {
        if (b.volFromMin() < OPEN_MINUTE || b.volFromMin() >= 60) return 1.0;
        var at = java.time.Instant.ofEpochMilli(hour * HOUR_MS).atZone(EXCHANGE);
        return at.getHour() == OPEN_HOUR && at.getMinute() == 0 ? (60.0 - OPEN_MINUTE) / 60.0 : 1.0;
    }

    /** Catalyst feature values for the window [startMs, endMs]. Only catalysts at or before endMs are read. */
    public Map<String, Double> catalystFeatures(long startMs, long endMs) {
        Map<String, Double> out = new TreeMap<>();
        Set<String> outlets = new HashSet<>();
        double filings = 0;
        long latest = Long.MIN_VALUE;
        boolean preceded = false;
        for (Cat c : cats) {
            if (c.ms() > endMs || c.ms() <= endMs - FILING_LOOKBACK.toMillis()) continue;
            latest = Math.max(latest, c.ms());
            if (c.ms() <= startMs) preceded = true;
            if (Cat.FILING.equals(c.kind())) {
                filings++;
                for (String code : c.items()) out.merge("item." + code, 1.0, Double::sum);
            } else if (c.ms() > endMs - NEWS_LOOKBACK.toMillis()) {
                outlets.add(c.source());
            }
        }
        out.put("filings24h", filings);
        out.put("newsOutlets6h", (double) outlets.size());
        out.put("minutesSinceCatalyst", latest == Long.MIN_VALUE ? NO_CATALYST_MINUTES : (endMs - latest) / 60000.0);
        out.put("catalystPrecededMove", preceded ? 1.0 : 0.0);
        return out;
    }
}
