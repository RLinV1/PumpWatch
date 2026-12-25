package dev.pumpwatch.common;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** Business-rule checks. Returns human-readable problems; empty means valid. */
public final class Validator {
    private static final Pattern TICKER = Pattern.compile("^[A-Z.]{1,10}$");
    private static final Duration CLOCK_SKEW = Duration.ofMinutes(5);

    private Validator() {}

    public static List<String> validate(PostRecord r) {
        var p = new ArrayList<String>();
        version(p, r.schemaVersion(), SchemaVersions.POST);
        times(p, r.eventTime(), r.ingestTime());
        text(p, "source", r.source());
        text(p, "postId", r.postId());
        text(p, "authorId", r.authorId());
        if (r.tickers().isEmpty()) p.add("tickers is required");
        return p;
    }

    public static List<String> validate(PostDeletion r) {
        var p = new ArrayList<String>();
        version(p, r.schemaVersion(), SchemaVersions.POST);
        text(p, "source", r.source());
        text(p, "postId", r.postId());
        if (!r.deleted()) p.add("deleted must be true");
        return p;
    }

    public static List<String> validate(TickRecord r) {
        var p = new ArrayList<String>();
        version(p, r.schemaVersion(), SchemaVersions.TICK);
        times(p, r.eventTime(), r.ingestTime());
        ticker(p, r.ticker());
        if (r.price() == null || r.price().signum() <= 0) p.add("price must be > 0");
        if (r.size() <= 0) p.add("size must be > 0");
        return p;
    }

    /** A heartbeat tick: a real ticker and time, size 0 and the heartbeat exchange. */
    public static List<String> validateHeartbeat(TickRecord r) {
        var p = new ArrayList<String>();
        version(p, r.schemaVersion(), SchemaVersions.TICK);
        times(p, r.eventTime(), r.ingestTime());
        ticker(p, r.ticker());
        if (!r.isHeartbeat()) p.add("not a heartbeat");
        return p;
    }

    public static List<String> validate(ArticleRecord r) {
        var p = new ArrayList<String>();
        version(p, r.schemaVersion(), SchemaVersions.ARTICLE);
        times(p, r.eventTime(), r.ingestTime());
        text(p, "source", r.source());
        text(p, "itemId", r.itemId());
        text(p, "headline", r.headline());
        text(p, "fingerprint", r.fingerprint());
        r.tickers().forEach(t -> ticker(p, t));
        return p;
    }

    public static List<String> validate(FilingRecord r) {
        var p = new ArrayList<String>();
        version(p, r.schemaVersion(), SchemaVersions.FILING);
        times(p, r.eventTime(), r.ingestTime());
        text(p, "accessionNumber", r.accessionNumber());
        text(p, "cik", r.cik());
        text(p, "form", r.form());
        if (r.ticker() != null) ticker(p, r.ticker());
        return p;
    }

    public static List<String> validate(Features r) {
        var p = new ArrayList<String>();
        version(p, r.schemaVersion(), SchemaVersions.FEATURES);
        times(p, r.eventTime(), r.ingestTime());
        ticker(p, r.ticker());
        if (r.windowStart() == null || r.windowEnd() == null) p.add("windowStart and windowEnd are required");
        else if (!r.windowStart().isBefore(r.windowEnd())) p.add("windowStart must be before windowEnd");
        if (r.eventTime() != null && r.windowEnd() != null && !r.eventTime().equals(r.windowEnd()))
            p.add("eventTime must equal windowEnd");
        r.values().forEach((k, v) -> finite(p, "values." + k, v));
        if (r.windowMinutes() <= 0) p.add("windowMinutes must be > 0");
        return p;
    }

    public static List<String> validate(Score r) {
        var p = new ArrayList<String>();
        version(p, r.schemaVersion(), SchemaVersions.SCORE);
        times(p, r.eventTime(), r.ingestTime());
        ticker(p, r.ticker());
        if (r.windowEnd() == null) p.add("windowEnd is required");
        else if (r.eventTime() != null && !r.eventTime().equals(r.windowEnd())) p.add("eventTime must equal windowEnd");
        finite(p, "score", r.score());
        text(p, "modelVersion", r.modelVersion());
        var s = r.swing();
        if (s != null) {
            finite(p, "swing.median", s.median());
            finite(p, "swing.upperBand", s.upperBand());
            if (s.median() < 0) p.add("swing.median must be >= 0");
            if (s.upperBand() < s.median()) p.add("swing.upperBand must be >= swing.median");
            if (s.regime() == null) p.add("swing.regime is required");
        }
        return p;
    }

    public static List<String> validate(Flag r) {
        var p = new ArrayList<String>();
        version(p, r.schemaVersion(), SchemaVersions.FLAG);
        times(p, r.eventTime(), r.ingestTime());
        ticker(p, r.ticker());
        if (r.raisedAt() == null) p.add("raisedAt is required");
        else if (r.eventTime() != null && !r.eventTime().equals(r.raisedAt())) p.add("eventTime must equal raisedAt");
        var e = r.evidence();
        if (e == null) p.add("evidence is required");
        else {
            text(p, "evidence.modelVersion", e.modelVersion());
            finite(p, "evidence.score", e.score());
            e.topContributors().forEach(c -> finite(p, "contributor " + c.featureGroup() + " delta", c.delta()));
            for (int i = 0; i < e.rules().size(); i++) {
                var rule = e.rules().get(i);
                var at = "evidence.rules[" + i + "].";
                text(p, at + "name", rule.name());
                text(p, at + "feature", rule.feature());
                finite(p, at + "value", rule.value());
                finite(p, at + "threshold", rule.threshold());
                finite(p, at + "points", rule.points());
            }
            if (e.catalyst() == null) p.add("evidence.catalyst is required");
            else if (e.catalyst().lookbackStart() == null || e.catalyst().lookbackEnd() == null)
                p.add("evidence.catalyst lookback window is required");
        }
        return p;
    }

    public static List<String> validate(Signal r) {
        var p = new ArrayList<String>();
        version(p, r.schemaVersion(), SchemaVersions.SIGNAL);
        times(p, r.eventTime(), r.ingestTime());
        ticker(p, r.ticker());
        if (r.kind() == null || !Signal.KINDS.contains(r.kind())) p.add("kind must be one of " + Signal.KINDS);
        text(p, "summary", r.summary());
        r.measures().forEach((k, v) -> finite(p, "measures." + k, v));
        return p;
    }

    /** Horizons the outcome stage publishes, in minutes (1 hour, 1 day, 5 days). */
    public static final java.util.Set<Integer> OUTCOME_HORIZONS = java.util.Set.of(60, 1440, 7200);

    public static List<String> validate(FlagOutcome r) {
        var p = new ArrayList<String>();
        version(p, r.schemaVersion(), FlagOutcome.VERSION);
        ticker(p, r.ticker());
        if (r.eventTime() == null) p.add("eventTime is required");
        if (r.raisedAt() == null) p.add("raisedAt is required");
        if (r.eventTime() != null && r.raisedAt() != null && r.eventTime().isBefore(r.raisedAt()))
            p.add("eventTime must not be before raisedAt");
        if (!OUTCOME_HORIZONS.contains(r.horizonMinutes())) p.add("horizonMinutes must be one of " + OUTCOME_HORIZONS);
        text(p, "modelVersion", r.modelVersion());
        finite(p, "score", r.score());
        finite(p, "priceAtFlag", r.priceAtFlag());
        finite(p, "priceAtHorizon", r.priceAtHorizon());
        if (Double.isFinite(r.priceAtFlag()) && r.priceAtFlag() <= 0) p.add("priceAtFlag must be > 0");
        if (Double.isFinite(r.priceAtHorizon()) && r.priceAtHorizon() <= 0) p.add("priceAtHorizon must be > 0");
        finite(p, "returnAtHorizon", r.returnAtHorizon());
        finite(p, "peakReturn", r.peakReturn());
        finite(p, "drawdownFromPeak", r.drawdownFromPeak());
        if (Double.isFinite(r.drawdownFromPeak()) && (r.drawdownFromPeak() > 0 || r.drawdownFromPeak() < -1))
            p.add("drawdownFromPeak must be between -1 and 0");
        return p;
    }

    public static List<String> validate(DailyBar r) {
        var p = new ArrayList<String>();
        version(p, r.schemaVersion(), SchemaVersions.DAILY_BAR);
        times(p, r.eventTime(), r.ingestTime());
        ticker(p, r.ticker());
        if (r.day() == null || !r.day().matches("\\d{4}-\\d{2}-\\d{2}")) p.add("day must be yyyy-MM-dd");
        for (var e : java.util.Map.of("open", r.open(), "high", r.high(), "low", r.low(), "close", r.close()).entrySet()) {
            finite(p, e.getKey(), e.getValue());
            if (Double.isFinite(e.getValue()) && e.getValue() <= 0) p.add(e.getKey() + " must be > 0");
        }
        if (r.high() < r.low()) p.add("high must be >= low");
        if (r.volume() < 0) p.add("volume must be >= 0");
        return p;
    }

    public static List<String> validate(OptionsActivity r) {
        var p = new ArrayList<String>();
        version(p, r.schemaVersion(), SchemaVersions.OPTIONS_ACTIVITY);
        times(p, r.eventTime(), r.ingestTime());
        ticker(p, r.ticker());
        text(p, "feed", r.feed());
        if (r.callVolume() < 0 || r.putVolume() < 0 || r.prevCallVolume() < 0 || r.prevPutVolume() < 0)
            p.add("volumes must be >= 0");
        if (r.callOpenInterest() < 0 || r.putOpenInterest() < 0) p.add("open interest must be >= 0");
        finite(p, "callPremium", r.callPremium());
        finite(p, "putPremium", r.putPremium());
        if (r.contracts() < 0) p.add("contracts must be >= 0");
        for (var c : r.top()) {
            text(p, "top.symbol", c.symbol());
            if (!"call".equals(c.type()) && !"put".equals(c.type())) p.add("top.type must be call or put");
            if (c.volume() < 0 || c.openInterest() < 0) p.add("top volume and open interest must be >= 0");
            finite(p, "top.premium", c.premium());
        }
        return p;
    }

    public static List<String> validate(DeadLetter r) {
        var p = new ArrayList<String>();
        version(p, r.schemaVersion(), SchemaVersions.DEAD_LETTER);
        text(p, "sourceTopic", r.sourceTopic());
        text(p, "reason", r.reason());
        if (r.failedAt() == null) p.add("failedAt is required");
        if (r.ingestTime() == null) p.add("ingestTime is required");
        return p;
    }

    private static void version(List<String> p, int actual, int expected) {
        if (actual != expected) p.add("schemaVersion must be " + expected + " but was " + actual);
    }

    private static void times(List<String> p, Instant event, Instant ingest) {
        if (event == null) p.add("eventTime is required");
        if (ingest == null) p.add("ingestTime is required");
        if (event != null && ingest != null && event.isAfter(ingest.plus(CLOCK_SKEW)))
            p.add("eventTime is more than 5 minutes after ingestTime");
    }

    private static void finite(List<String> p, String field, Double v) {
        if (v == null || !Double.isFinite(v)) p.add(field + " must be a finite number");
    }

    private static void text(List<String> p, String field, String v) {
        if (v == null || v.isBlank()) p.add(field + " is required");
    }

    private static void ticker(List<String> p, String t) {
        if (t == null || t.isBlank()) p.add("ticker is required");
        else if (!TICKER.matcher(t).matches()) p.add("ticker is invalid: " + t);
    }
}
