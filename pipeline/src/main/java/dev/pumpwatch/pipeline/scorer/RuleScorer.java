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
 */
public class RuleScorer implements Scorer {
    public static final String VERSION = "rules-v1";
    public static final String ANOMALY_VERSION = "anomaly-v1";

    /**
     * One row of the table: a term earns {@code points} when {@code feature >= atLeast}. Rows of one term are listed
     * by rising threshold; the last matching row counts. Negative points (catalyst terms) lower the score.
     */
    public record Term(String name, String group, String feature, double atLeast, double points) {}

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
            new Term("new accounts", "social", "newAccountShare", 0.3, 5),
            new Term("new accounts", "social", "newAccountShare", 0.6, 10),
            new Term("copied posts", "social", "duplicateShare", 0.3, 5),
            new Term("copied posts", "social", "duplicateShare", 0.6, 10),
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

    public RuleScorer() {
        this(VERSION, TERMS, LONG_TABLES);
    }

    private RuleScorer(String version, List<Term> terms, List<List<Term>> longTables) {
        this.version = version;
        this.terms = terms;
        this.longTables = longTables;
    }

    public static RuleScorer anomaly() {
        return new RuleScorer(ANOMALY_VERSION, ANOMALY_TERMS, null);
    }

    /** The rule tables without the 30 minute view: market terms from the scored window only. */
    public static RuleScorer shortOnly() {
        return new RuleScorer(VERSION, TERMS, null);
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
        Map<String, Term> best = fired(f, terms);
        if (longTables == null) return best;
        for (List<Term> table : longTables) {
            Map<String, Term> view = fired(f, table);
            if (sum(view) > sum(best)) best = view;
        }
        return best;
    }

    private static Map<String, Term> fired(Features f, List<Term> table) {
        Map<String, Term> perTerm = new LinkedHashMap<>();
        for (Term t : table) {
            if (f.values().getOrDefault(t.feature(), 0.0) >= t.atLeast()) perTerm.put(t.name(), t);
        }
        return perTerm;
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
