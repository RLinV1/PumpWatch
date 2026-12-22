package dev.pumpwatch.pipeline.scorer;

import dev.pumpwatch.common.Features;
import dev.pumpwatch.common.Flag;
import dev.pumpwatch.common.SchemaVersions;
import dev.pumpwatch.common.Score;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Threshold-and-weight scorer. The tables are documented in docs/ml/rule-scorer.md; RuleScorerTest keeps them equal.
 * {@link #anomaly()} is the same machinery over the z-score features, for use before labels exist.
 *
 * <p>The rule scorer also reads the 30 and 60 minute views of a 5 minute window ({@code return30}, {@code volume60},
 * ..., see {@code LongView}): it scores the window with the 5 minute market terms, then with the 30 minute ones, then
 * with the 60 minute ones, and keeps the highest score, so a pump that climbs slowly over an hour still adds up.
 * {@link #shortOnly()} turns that off.
 *
 * <p>News and filings lower the score because a real catalyst explains a move. A pump can come with its own press
 * release, though, and then collapses where a repriced stock holds. With {@link #withDumpShape()} (off by default),
 * once the last hour shows a run-up of at least
 * {@link #DUMP_RUN_UP} with at least {@link #DUMP_GIVE_BACK} of it given back ({@code runUp60}, {@code giveBack60}),
 * the news, filing and catalyst-timing deductions stop counting and the rule "gave back the run-up" is listed instead.
 * The organic crowd deduction still counts.
 *
 * <p>With {@link #withStaleNews()} (off by default, {@code pipeline.stale-news}) the same news, filing and
 * catalyst-timing rows stop counting in a table whose whole span started at least {@link #STALE_NEWS_MINUTES} after
 * the latest catalyst: in the 5 minute table once {@code minutesSinceCatalyst} is at least 5 + 20, in the 30 minute
 * table at 30 + 20, in the 60 minute one at 60 + 20. A story moves a stock soon after it lands; a rise that starts
 * well after it is not explained by it. That catches pumps that ship with their own press release before the peak, and
 * flags news moves that keep climbing for longer than that, so it is opt-in (docs/ml/pump-detection-findings.md).
 *
 * <p>With {@link #withBuyBursts()} (off by default, {@code pipeline.buy-bursts}) every table also scores
 * {@link #BURST_TERMS}: the window's burst milliseconds against the last hour ({@code burstRatio}, see
 * {@code LongView}), counted only while the 5 minute window's price is up. On public crypto pumps, the rush-order count
 * was the input that did most of the detecting (docs/ml/public-datasets.md); on stocks it is untested.
 */
public class RuleScorer implements Scorer {
    public static final String VERSION = "rules-v1";
    public static final String ANOMALY_VERSION = "anomaly-v1";

    /**
     * One row of the table: a term earns {@code points} when {@code feature >= atLeast}. Rows of one term are listed
     * by rising threshold; the last matching row counts. Negative points (catalyst terms) lower the score.
     */
    public record Term(String name, String group, String feature, double atLeast, double points) {}

    /** A run-up over the last hour at least this large (0.2 = 20%) ... */
    public static final double DUMP_RUN_UP = 0.2;
    /** ... with at least this share of it given back turns the news and filing deductions off. */
    public static final double DUMP_GIVE_BACK = 0.5;
    /** The catalyst terms a pump-and-dump shape turns off: everything but the organic crowd. */
    public static final java.util.Set<String> NEWS_TERMS = java.util.Set.of("newsOutlets6h", "filings24h", "catalystPrecededMove");
    static final Term GAVE_BACK = new Term("gave back the run-up", "market", "giveBack60", DUMP_GIVE_BACK, 0);
    /** With stale news on, a table's news rows stop counting this many minutes after its span could include the news. */
    public static final double STALE_NEWS_MINUTES = 20;
    static final String STALE_NEWS = "move started after the news";
    /** Opt-in buy-burst rows, scored only when the window's {@code return} is above 0. */
    public static final List<Term> BURST_TERMS = List.of(
            new Term("buy bursts", "market", "burstRatio", 5, 10),
            new Term("buy bursts", "market", "burstRatio", 20, 20));

    private static final List<Term> CATALYST_TERMS = List.of(
            new Term("news coverage", "catalyst", "newsOutlets6h", 1, -20),
            new Term("news coverage", "catalyst", "newsOutlets6h", 3, -30),
            new Term("8-K filing", "catalyst", "filings24h", 1, -20),
            new Term("catalyst before the move", "catalyst", "catalystPrecededMove", 1, -15),
            new Term("organic crowd", "catalyst", "organicCrowd", 5, -65));

    public static final List<Term> TERMS = concat(List.of(
            new Term("mention surge", "social", "mentionRatio", 3, 20),
            new Term("mention surge", "social", "mentionRatio", 10, 35),
            new Term("broad chatter", "social", "distinctAuthors", 5, 5),
            new Term("broad chatter", "social", "distinctAuthors", 20, 10),
            new Term("new accounts", "social", "newAccountShare", 0.5, 5),
            new Term("new accounts", "social", "newAccountShare", 0.8, 10),
            new Term("copied posts", "social", "duplicateShare", 0.5, 5),
            new Term("copied posts", "social", "duplicateShare", 0.8, 10),
            new Term("promotional language", "social", "promoShare", 0.5, 10),
            new Term("multi-ticker pushers", "social", "campaignShare", 0.3, 5),
            new Term("multi-ticker pushers", "social", "campaignShare", 0.6, 10),
            new Term("price jump", "market", "return", 0.05, 20),
            new Term("price jump", "market", "return", 0.15, 35),
            new Term("traded volume", "market", "volume", 100_000, 10),
            new Term("traded volume", "market", "volume", 1_000_000, 20),
            new Term("volume surge", "market", "volumeRatio", 5, 10),
            new Term("volume surge", "market", "volumeRatio", 20, 20)), CATALYST_TERMS);

    /** The market terms read from the 30 and 60 minute views; the social and catalyst terms stay those of the window. */
    public static final List<Term> LONG_MARKET_TERMS = concat(longMarket(30), longMarket(60));

    /** One table per view: the window's social terms, that view's market terms, the catalyst terms. */
    public static final List<List<Term>> LONG_TABLES = List.of(longTable(30), longTable(60));

    private static List<Term> longMarket(int minutes) {
        String over = " over " + minutes + " min";
        return List.of(
                new Term("price jump" + over, "market", "return" + minutes, 0.05, 20),
                new Term("price jump" + over, "market", "return" + minutes, 0.15, 35),
                new Term("traded volume" + over, "market", "volume" + minutes, 100_000, 10),
                new Term("traded volume" + over, "market", "volume" + minutes, 1_000_000, 20),
                new Term("volume surge" + over, "market", "volumeRatio" + minutes, 5, 10),
                new Term("volume surge" + over, "market", "volumeRatio" + minutes, 20, 20));
    }

    private static List<Term> longTable(int minutes) {
        return concat(concat(TERMS.stream().filter(t -> t.group().equals("social")).toList(), longMarket(minutes)),
                CATALYST_TERMS);
    }

    /** Same shape over z-scores (see {@link AnomalyBaseline}); a z-score below the history minimum is absent. */
    public static final List<Term> ANOMALY_TERMS = concat(List.of(
            new Term("mention surge", "social", "z.mentionRatio", 3, 20),
            new Term("mention surge", "social", "z.mentionRatio", 5, 35),
            new Term("broad chatter", "social", "z.distinctAuthors", 3, 5),
            new Term("broad chatter", "social", "z.distinctAuthors", 5, 10),
            new Term("new accounts", "social", "z.newAccountShare", 3, 5),
            new Term("new accounts", "social", "z.newAccountShare", 5, 10),
            new Term("copied posts", "social", "z.duplicateShare", 3, 5),
            new Term("copied posts", "social", "z.duplicateShare", 5, 10),
            new Term("price jump", "market", "z.return", 3, 20),
            new Term("price jump", "market", "z.return", 5, 35),
            new Term("traded volume", "market", "z.volume", 3, 10),
            new Term("traded volume", "market", "z.volume", 5, 20),
            new Term("volume surge", "market", "z.volumeRatio", 3, 10),
            new Term("volume surge", "market", "z.volumeRatio", 5, 20)), CATALYST_TERMS);

    private final String version;
    private final List<Term> terms;
    private final List<List<Term>> longTables;
    private final boolean dumpShape;
    private final boolean buyBursts;
    private final boolean staleNews;

    public RuleScorer() {
        this(VERSION, TERMS, LONG_TABLES, false, false, false);
    }

    private RuleScorer(String version, List<Term> terms, List<List<Term>> longTables, boolean dumpShape,
                       boolean buyBursts, boolean staleNews) {
        this.version = version;
        this.terms = terms;
        this.longTables = longTables;
        this.dumpShape = dumpShape;
        this.buyBursts = buyBursts;
        this.staleNews = staleNews;
    }

    public static RuleScorer anomaly() {
        return new RuleScorer(ANOMALY_VERSION, ANOMALY_TERMS, null, false, false, false);
    }

    /** The rule tables without the 30 minute view: market terms from the scored window only. */
    public static RuleScorer shortOnly() {
        return new RuleScorer(VERSION, TERMS, null, false, false, false);
    }

    /**
     * The same tables with the pump-and-dump shape on ({@code pipeline.dump-shape}): see {@link #dumped(Features)}.
     * Off by default, because on the replay it flags about as many fading news moves as it catches pumps with a press
     * release, and it catches those after the peak.
     */
    public RuleScorer withDumpShape() {
        return new RuleScorer(version, terms, longTables, true, buyBursts, staleNews);
    }

    /** The same tables plus {@link #BURST_TERMS} ({@code pipeline.buy-bursts}); off by default, untested on stocks. */
    public RuleScorer withBuyBursts() {
        return new RuleScorer(version, terms, longTables, dumpShape, true, staleNews);
    }

    /**
     * The same tables with stale news on ({@code pipeline.stale-news}): see {@link #staleNews(Features, int)}. Off by
     * default, because the replay's news moves finish within 20 minutes of the story, so it cannot show how often a
     * real one keeps climbing past that.
     */
    public RuleScorer withStaleNews() {
        return new RuleScorer(version, terms, longTables, dumpShape, buyBursts, true);
    }

    @Override
    public String modelVersion() {
        return version;
    }

    @Override
    public Score score(Features f) {
        double total = Math.max(0.0, Math.min(100.0, points(f)));
        return new Score(SchemaVersions.SCORE, f.eventTime(), Instant.now(), f.ticker(), f.windowEnd(), total, version,
                f.staleSources(), null);
    }

    /** The fired terms of whichever table scores highest; the window's own table, then the shorter view, wins a tie. */
    private Map<String, Term> fired(Features f) {
        Map<String, Term> best = fired(f, terms, 5);
        if (longTables == null) return best;
        int[] minutes = {30, 60};
        for (int i = 0; i < longTables.size(); i++) {
            Map<String, Term> view = fired(f, longTables.get(i), minutes[i]);
            if (sum(view) > sum(best)) best = view;
        }
        return best;
    }

    /** One table's fired terms; {@code minutes} is the span its market terms read (5, 30 or 60). */
    private Map<String, Term> fired(Features f, List<Term> table, int minutes) {
        boolean dumped = dumpShape && dumped(f);
        boolean stale = staleNews && staleNews(f, minutes);
        boolean skipped = false;
        Map<String, Term> perTerm = new LinkedHashMap<>();
        for (Term t : table) {
            boolean on = f.values().getOrDefault(t.feature(), 0.0) >= t.atLeast();
            if ((dumped || stale) && NEWS_TERMS.contains(t.feature())) {
                skipped |= on;
                continue;
            }
            if (on) perTerm.put(t.name(), t);
        }
        if (stale && skipped && !dumped) {
            perTerm.put(STALE_NEWS, new Term(STALE_NEWS, "catalyst", "minutesSinceCatalyst",
                    minutes + STALE_NEWS_MINUTES, 0));
        }
        if (buyBursts && f.values().getOrDefault("return", 0.0) > 0) {
            for (Term t : BURST_TERMS) {
                if (f.values().getOrDefault(t.feature(), 0.0) >= t.atLeast()) perTerm.put(t.name(), t);
            }
        }
        if (dumped) perTerm.put(GAVE_BACK.name(), GAVE_BACK);
        return perTerm;
    }

    /**
     * The latest catalyst landed at least {@link #STALE_NEWS_MINUTES} before a span of this many minutes began. A
     * window without the field keeps its news rows.
     */
    static boolean staleNews(Features f, int minutes) {
        return f.values().getOrDefault("minutesSinceCatalyst", 0.0) >= minutes + STALE_NEWS_MINUTES;
    }

    /** The last hour ran up and gave most of it back: a pump-and-dump shape, which news does not explain. */
    static boolean dumped(Features f) {
        return f.values().getOrDefault("runUp60", 0.0) >= DUMP_RUN_UP
                && f.values().getOrDefault("giveBack60", 0.0) >= DUMP_GIVE_BACK;
    }

    private static double sum(Map<String, Term> fired) {
        return fired.values().stream().mapToDouble(Term::points).sum();
    }

    private double points(Features f) {
        return sum(fired(f));
    }

    @Override
    public List<Flag.Rule> rules(Features f) {
        return fired(f).values().stream()
                .map(t -> new Flag.Rule(t.name(), t.feature(), f.values().getOrDefault(t.feature(), 0.0), t.atLeast(), t.points()))
                .toList();
    }

    private static List<Term> concat(List<Term> a, List<Term> b) {
        return java.util.stream.Stream.concat(a.stream(), b.stream()).toList();
    }
}
