package dev.pumpwatch.pipeline.scorer;

import static dev.pumpwatch.pipeline.Fx.at;
import static org.assertj.core.api.Assertions.assertThat;

import dev.pumpwatch.common.Features;
import dev.pumpwatch.common.Flag;
import dev.pumpwatch.common.Json;
import dev.pumpwatch.common.Score;
import dev.pumpwatch.common.Topics;
import dev.pumpwatch.common.Validator;
import dev.pumpwatch.pipeline.Fx;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.apache.kafka.common.serialization.Serdes;
import org.apache.kafka.streams.StreamsBuilder;
import org.apache.kafka.streams.TestInputTopic;
import org.apache.kafka.streams.TestOutputTopic;
import org.apache.kafka.streams.TopologyTestDriver;
import org.junit.jupiter.api.Test;

class RuleScorerTest {
    final RuleScorer scorer = new RuleScorer();

    static Features f(int minutes, double ratio, double authors, double ret, double volume) {
        return new Features(1, at(10, 0), at(10, 1), "GME", at(10, 0).minusSeconds(minutes * 60L), at(10, 0), minutes,
                Map.of("mentions", 10.0, "trades", 5.0, "mentionRatio", ratio, "distinctAuthors", authors,
                        "return", ret, "volume", volume), null);
    }

    @Test
    void rulesAreTheFiredRowOfEachTermInTableOrder() {
        assertThat(scorer.rules(f(5, 10, 5, 0.06, 0))).containsExactly(
                new Flag.Rule("mention surge", "mentionRatio", 10, 10, 35),
                new Flag.Rule("broad chatter", "distinctAuthors", 5, 5, 5),
                new Flag.Rule("price jump", "return", 0.06, 0.05, 20));
        assertThat(scorer.rules(f(5, 1, 1, 0.0, 10))).isEmpty();
    }

    @Test
    void firedRulePointsSumToTheUnclampedScore() {
        for (Map<String, Double> v : List.of(
                Map.of("mentionRatio", 10.0, "distinctAuthors", 5.0, "return", 0.06),
                Map.of("mentionRatio", 10.0, "return", 0.2, "newsOutlets6h", 3.0, "filings24h", 2.0, "catalystPrecededMove", 1.0),
                Map.of("mentionRatio", 3.0, "newAccountShare", 0.6, "volumeRatio", 20.0))) {
            assertThat(points(scorer.rules(with(v)))).isEqualTo(scorer.score(with(v)).score());
        }
        Map<String, Double> maxed = Map.of("mentionRatio", 99.0, "distinctAuthors", 99.0, "newAccountShare", 0.9,
                "duplicateShare", 0.9, "return", 0.5, "volume", 5e6, "volumeRatio", 30.0);
        assertThat(points(scorer.rules(with(maxed)))).isEqualTo(140);
        assertThat(scorer.score(with(maxed)).score()).isEqualTo(100);
        Map<String, Double> explained = Map.of("filings24h", 1.0, "newsOutlets6h", 5.0);
        assertThat(points(scorer.rules(with(explained)))).isEqualTo(-50);
        assertThat(scorer.score(with(explained)).score()).isZero();
    }

    @Test
    void anomalyRulesCarryTheZScoreFeatureAndValue() {
        assertThat(RuleScorer.anomaly().rules(with(Map.of("z.mentionRatio", 7.0, "z.return", 5.0)))).containsExactly(
                new Flag.Rule("mention surge", "z.mentionRatio", 7.0, 5, 35),
                new Flag.Rule("price jump", "z.return", 5.0, 5, 35));
    }

    private static double points(List<Flag.Rule> rules) {
        return rules.stream().mapToDouble(Flag.Rule::points).sum();
    }

    @Test
    void quietWindowScoresZero() {
        assertThat(scorer.score(f(5, 1, 1, 0.0, 10)).score()).isZero();
        assertThat(scorer.contributors(f(5, 1, 1, 0.0, 10))).isEmpty();
    }

    @Test
    void highestMatchingTierPerTermIsUsedNotTheSum() {
        assertThat(scorer.score(f(5, 3, 0, 0, 0)).score()).isEqualTo(20);
        assertThat(scorer.score(f(5, 10, 0, 0, 0)).score()).isEqualTo(35);
        assertThat(scorer.score(f(5, 0, 5, 0, 0)).score()).isEqualTo(5);
        assertThat(scorer.score(f(5, 0, 0, 0.05, 0)).score()).isEqualTo(20);
        assertThat(scorer.score(f(5, 0, 0, 0.1499, 0)).score()).isEqualTo(20);
        assertThat(scorer.score(f(5, 0, 0, 0, 1_000_000)).score()).isEqualTo(20);
    }

    @Test
    void everythingMaxedScores100AndNegativeReturnsAddNothing() {
        assertThat(scorer.score(f(5, 99, 99, 0.5, 5e6)).score()).isEqualTo(100);
        assertThat(scorer.score(f(5, 0, 0, -0.5, 0)).score()).isZero();
    }

    @Test
    void scoreRecordCarriesModelVersionAndTimes() {
        Score s = scorer.score(f(5, 10, 20, 0.2, 2e6));
        assertThat(s.modelVersion()).isEqualTo("rules-v1");
        assertThat(s.eventTime()).isEqualTo(s.windowEnd()).isEqualTo(at(10, 0));
        assertThat(Validator.validate(s)).isEmpty();
    }

    @Test
    void contributorsAreGroupPointsLargestFirst() {
        List<Flag.Contributor> c = scorer.contributors(f(5, 10, 5, 0.06, 0));
        assertThat(c).extracting(Flag.Contributor::featureGroup).containsExactly("social", "market");
        assertThat(c).extracting(Flag.Contributor::delta).containsExactly(40.0, 20.0);
    }

    static Features with(Map<String, Double> values) {
        return new Features(1, at(10, 0), at(10, 1), "GME", at(9, 55), at(10, 0), 5, values, null);
    }

    @Test
    void newAccountsCopiedPostsAndVolumeSurgeScoreByTier() {
        assertThat(scorer.score(with(Map.of("newAccountShare", 0.49))).score()).isZero();
        assertThat(scorer.score(with(Map.of("newAccountShare", 0.5))).score()).isEqualTo(5);
        assertThat(scorer.score(with(Map.of("newAccountShare", 0.8))).score()).isEqualTo(10);
        assertThat(scorer.score(with(Map.of("duplicateShare", 0.49))).score()).isZero();
        assertThat(scorer.score(with(Map.of("duplicateShare", 0.8))).score()).isEqualTo(10);
        assertThat(scorer.score(with(Map.of("volumeRatio", 1.0))).score()).isZero(); // neutral without history
        assertThat(scorer.score(with(Map.of("volumeRatio", 5.0))).score()).isEqualTo(10);
        assertThat(scorer.score(with(Map.of("volumeRatio", 20.0))).score()).isEqualTo(20);
    }

    @Test
    void aCatalystLowersTheScoreByTierAndNeverBelowZero() {
        Map<String, Double> pump = Map.of("mentionRatio", 10.0, "return", 0.2); // 70
        assertThat(scorer.score(with(pump)).score()).isEqualTo(70);
        assertThat(scorer.score(with(merge(pump, "newsOutlets6h", 1.0))).score()).isEqualTo(50);
        assertThat(scorer.score(with(merge(pump, "newsOutlets6h", 3.0))).score()).isEqualTo(40);
        assertThat(scorer.score(with(merge(pump, "filings24h", 1.0))).score()).isEqualTo(50);
        assertThat(scorer.score(with(merge(pump, "catalystPrecededMove", 1.0))).score()).isEqualTo(55);
        Map<String, Double> all = Map.of("mentionRatio", 10.0, "return", 0.2, "newsOutlets6h", 3.0, "filings24h", 2.0,
                "catalystPrecededMove", 1.0);
        assertThat(scorer.score(with(all)).score()).isEqualTo(5);
        assertThat(scorer.score(with(Map.of("filings24h", 1.0, "newsOutlets6h", 5.0))).score()).isZero();
    }

    @Test
    void aMatchingNewsItemKeepsAnOtherwiseFlaggableSpikeBelowTheFlagLevel() {
        Map<String, Double> spike = Map.of("mentionRatio", 3.0, "distinctAuthors", 5.0, "newAccountShare", 0.5,
                "return", 0.15, "volume", 100_000.0); // 30 social + 45 market
        assertThat(scorer.score(with(spike)).score()).isGreaterThanOrEqualTo(60);
        assertThat(scorer.score(with(merge(spike, "newsOutlets6h", 1.0))).score()).isLessThan(60);
        assertThat(scorer.score(with(merge(spike, "filings24h", 1.0))).score()).isLessThan(60);
    }

    @Test
    void aPumpAndDumpShapeTurnsTheNewsDeductionsOffButNotTheOrganicCrowd() {
        RuleScorer dump = new RuleScorer().withDumpShape();
        Map<String, Double> pump = Map.of("return30", 0.3, "volume30", 1_000_000.0, "volumeRatio30", 20.0, // 75
                "newsOutlets6h", 1.0, "catalystPrecededMove", 1.0); // -35
        assertThat(dump.score(with(pump)).score()).isEqualTo(40);
        Map<String, Double> dumped = merge(merge(pump, "runUp60", 0.4), "giveBack60", 0.6);
        assertThat(dump.score(with(dumped)).score()).isEqualTo(75);
        assertThat(dump.rules(with(dumped))).extracting(Flag.Rule::name).contains("gave back the run-up")
                .doesNotContain("news coverage", "catalyst before the move");
        // still near its high, or too small a run-up: news counts
        assertThat(dump.score(with(merge(merge(pump, "runUp60", 0.4), "giveBack60", 0.4))).score()).isEqualTo(40);
        assertThat(dump.score(with(merge(merge(pump, "runUp60", 0.1), "giveBack60", 0.9))).score()).isEqualTo(40);
        assertThat(dump.score(with(merge(dumped, "organicCrowd", 30.0))).score()).isEqualTo(10);
        // off by default (pipeline.dump-shape: false), and the anomaly scorer never uses it
        assertThat(scorer.score(with(dumped)).score()).isEqualTo(40);
        assertThat(scorer.rules(with(dumped))).extracting(Flag.Rule::name).doesNotContain("gave back the run-up");
        assertThat(RuleScorer.anomaly().rules(with(dumped))).extracting(Flag.Rule::name).doesNotContain("gave back the run-up");
    }

    @Test
    void buyBurstsAddPointsOnlyWhenOnAndThePriceIsUp() {
        RuleScorer bursts = new RuleScorer().withBuyBursts();
        Map<String, Double> up = Map.of("return", 0.06, "volumeRatio", 6.0, "burstRatio", 25.0); // 20 + 10 (+ 20)
        assertThat(bursts.score(with(up)).score()).isEqualTo(50);
        assertThat(bursts.rules(with(up))).extracting(Flag.Rule::name).contains("buy bursts");
        assertThat(bursts.score(with(merge(up, "burstRatio", 6.0))).score()).isEqualTo(40);
        assertThat(bursts.score(with(merge(up, "burstRatio", 4.0))).score()).isEqualTo(30);
        // a falling or flat window gets nothing for bursts (sell sweeps look the same)
        assertThat(bursts.score(with(merge(up, "return", 0.0))).score()).isEqualTo(10);
        assertThat(bursts.score(with(merge(up, "return", -0.06))).score()).isEqualTo(10);
        // a slow climb on the 60 minute view still adds the window's bursts while the window is up
        Map<String, Double> slow = Map.of("return", 0.01, "return60", 0.2, "volume60", 2_000_000.0,
                "volumeRatio60", 6.0, "burstRatio", 20.0);
        assertThat(bursts.score(with(slow)).score()).isEqualTo(85);
        // off by default, and the dump shape keeps it
        assertThat(scorer.score(with(up)).score()).isEqualTo(30);
        assertThat(scorer.rules(with(up))).extracting(Flag.Rule::name).doesNotContain("buy bursts");
        assertThat(bursts.withDumpShape().score(with(up)).score()).isEqualTo(50);
        assertThat(new RuleScorer().withDumpShape().withBuyBursts().score(with(up)).score()).isEqualTo(50);
    }

    @Test
    void staleNewsDropsTheNewsDeductionsOnlyInAViewThatBeganWellAfterTheStory() {
        RuleScorer stale = new RuleScorer().withStaleNews();
        Map<String, Double> slow = Map.of("return30", 0.3, "volume30", 1_000_000.0, "volumeRatio30", 20.0, // 75
                "newsOutlets6h", 1.0, "catalystPrecededMove", 1.0); // -35
        // the 30 minute view counts the story until 30 + 20 minutes after it
        assertThat(stale.score(with(merge(slow, "minutesSinceCatalyst", 49.0))).score()).isEqualTo(40);
        Map<String, Double> late = merge(slow, "minutesSinceCatalyst", 50.0);
        assertThat(stale.score(with(late)).score()).isEqualTo(75);
        assertThat(stale.rules(with(late))).extracting(Flag.Rule::name).contains("move started after the news")
                .doesNotContain("news coverage", "catalyst before the move");
        assertThat(stale.rules(with(late))).filteredOn(r -> r.name().equals("move started after the news"))
                .extracting(Flag.Rule::threshold).containsExactly(50.0);
        // the 5 minute table lets go sooner: 5 + 20
        Map<String, Double> spike = Map.of("mentionRatio", 3.0, "return", 0.15, "volume", 100_000.0, // 65
                "newsOutlets6h", 1.0); // -20
        assertThat(stale.score(with(merge(spike, "minutesSinceCatalyst", 24.0))).score()).isEqualTo(45);
        assertThat(stale.score(with(merge(spike, "minutesSinceCatalyst", 25.0))).score()).isEqualTo(65);
        // the organic crowd still counts, a window without the field keeps its news, and it is off by default
        assertThat(stale.score(with(merge(late, "organicCrowd", 30.0))).score()).isEqualTo(10);
        assertThat(stale.score(with(slow)).score()).isEqualTo(40);
        assertThat(scorer.score(with(late)).score()).isEqualTo(40);
        assertThat(scorer.rules(with(late))).extracting(Flag.Rule::name).doesNotContain("move started after the news");
        // with no news at all nothing is listed
        assertThat(stale.rules(with(Map.of("return", 0.15, "minutesSinceCatalyst", 1440.0))))
                .extracting(Flag.Rule::name).doesNotContain("move started after the news");
    }

    private static Map<String, Double> merge(Map<String, Double> base, String k, double v) {
        var m = new java.util.HashMap<>(base);
        m.put(k, v);
        return m;
    }

    @Test
    void staleSourcesAreCarriedOntoTheScoreWithoutChangingIt() {
        Features f = new Features(1, at(10, 0), at(10, 1), "GME", at(9, 55), at(10, 0), 5,
                Map.of("mentionRatio", 10.0), java.util.Set.of("bluesky"));
        assertThat(scorer.score(f).staleSources()).containsExactly("bluesky");
        assertThat(scorer.score(f).score()).isEqualTo(35);
    }

    @Test
    void anomalyScorerReadsZScoresAndShareTheCatalystRows() {
        RuleScorer a = RuleScorer.anomaly();
        assertThat(a.modelVersion()).isEqualTo("anomaly-v1");
        assertThat(a.score(with(Map.of("z.mentionRatio", 2.9))).score()).isZero();
        assertThat(a.score(with(Map.of("z.mentionRatio", 3.0))).score()).isEqualTo(20);
        assertThat(a.score(with(Map.of("z.mentionRatio", 7.0, "z.return", 5.0))).score()).isEqualTo(70);
        assertThat(a.score(with(Map.of("z.mentionRatio", 7.0, "z.return", 5.0, "filings24h", 1.0))).score())
                .isEqualTo(50);
        // raw features are ignored by the anomaly rules
        assertThat(a.score(with(Map.of("mentionRatio", 99.0, "return", 0.5))).score()).isZero();
    }

    @Test
    void aSlowClimbScoresOnTheThirtyMinuteView() {
        Map<String, Double> slow = Map.of("return", 0.02, "volumeRatio", 6.0, "volume", 200_000.0,
                "return30", 0.2, "volumeRatio30", 6.0, "volume30", 1_200_000.0);
        assertThat(new RuleScorer().score(with(slow)).score()).isEqualTo(65);
        assertThat(RuleScorer.shortOnly().score(with(slow)).score()).isEqualTo(20);
        assertThat(new RuleScorer().rules(with(slow))).extracting(r -> r.name())
                .containsExactly("price jump over 30 min", "traded volume over 30 min", "volume surge over 30 min");
    }

    @Test
    void promotionalPostsAndMultiTickerPushersAddSocialPoints() {
        Map<String, Double> campaign = Map.of("mentionRatio", 3.0, "promoShare", 0.6, "campaignShare", 0.7);
        assertThat(new RuleScorer().score(with(campaign)).score()).isEqualTo(40);
        assertThat(new RuleScorer().rules(with(campaign))).extracting(r -> r.name())
                .contains("promotional language", "multi-ticker pushers");
        Map<String, Double> unscored = Map.of("mentionRatio", 3.0, "promoShare", 0.0, "campaignShare", 0.0);
        assertThat(new RuleScorer().score(with(unscored)).score()).isEqualTo(20);
    }

    @Test
    void anOrdinaryCrowdKeepsAStrongMoveUnderTheFlagLevel() {
        Map<String, Double> rally = Map.of("mentionRatio", 12.0, "distinctAuthors", 25.0, "return", 0.2,
                "volume", 2_000_000.0, "volumeRatio", 25.0, "organicCrowd", 5.0);
        assertThat(new RuleScorer().score(with(rally)).score()).isEqualTo(55);
        assertThat(new RuleScorer().rules(with(rally))).extracting(r -> r.name()).contains("organic crowd");
        Map<String, Double> fewer = new java.util.HashMap<>(rally);
        fewer.put("organicCrowd", 4.0);
        assertThat(new RuleScorer().score(with(fewer)).score()).isEqualTo(100);
    }

    @Test
    void theWindowsOwnMarketTermsWinWhenTheyScoreHigher() {
        Map<String, Double> fast = Map.of("return", 0.2, "volumeRatio", 25.0, "volume", 2_000_000.0,
                "return30", 0.2, "volumeRatio30", 5.0, "volume30", 2_000_000.0, "mentionRatio", 3.0);
        assertThat(new RuleScorer().score(with(fast)).score()).isEqualTo(95);
        assertThat(new RuleScorer().rules(with(fast))).extracting(r -> r.name()).contains("price jump")
                .doesNotContain("price jump over 30 min");
    }

    @Test
    void anHourLongClimbScoresOnTheSixtyMinuteView() {
        Map<String, Double> hour = Map.of("return30", 0.08, "volumeRatio30", 4.0, "volume30", 600_000.0,
                "return60", 0.18, "volumeRatio60", 4.0, "volume60", 1_200_000.0);
        assertThat(new RuleScorer().score(with(hour)).score()).isEqualTo(55);
        assertThat(new RuleScorer().rules(with(hour))).extracting(r -> r.name())
                .containsExactly("price jump over 60 min", "traded volume over 60 min");
    }

    @Test
    void catalystsLowerTheThirtyMinuteViewToo() {
        Map<String, Double> news = Map.of("return30", 0.2, "volumeRatio30", 25.0, "volume30", 2_000_000.0,
                "newsOutlets6h", 3.0, "filings24h", 1.0, "catalystPrecededMove", 1.0);
        assertThat(new RuleScorer().score(with(news)).score()).isEqualTo(10);
    }

    /** The doc tables are the contract: every row must equal a term, in order. */
    @Test
    void documentedTablesMatchTheCode() throws IOException {
        List<String> rules = new ArrayList<>(), longView = new ArrayList<>(), anomaly = new ArrayList<>(),
                bursts = new ArrayList<>();
        List<String> into = rules;
        for (String line : Files.readAllLines(Path.of("..", "docs", "ml", "rule-scorer.md"))) {
            if (line.startsWith("## 30 and 60 minute views")) into = longView;
            if (line.startsWith("## Anomaly table")) into = anomaly;
            if (line.startsWith("## Buy bursts")) into = bursts;
            String[] c = line.split("\\|");
            if (c.length == 6 && c[3].trim().startsWith("`")) {
                into.add(String.join("|", c[1].trim(), c[2].trim(), c[3].trim().replace("`", ""), num(c[4]), num(c[5])));
            }
        }
        assertThat(rules).isNotEmpty().isEqualTo(rows(RuleScorer.TERMS));
        assertThat(longView).isNotEmpty().isEqualTo(rows(RuleScorer.LONG_MARKET_TERMS));
        assertThat(anomaly).isNotEmpty().isEqualTo(rows(RuleScorer.ANOMALY_TERMS));
        assertThat(bursts).isNotEmpty().isEqualTo(rows(RuleScorer.BURST_TERMS));
    }

    private static List<String> rows(List<RuleScorer.Term> terms) {
        return terms.stream()
                .map(t -> String.join("|", t.name(), t.group(), t.feature(), num(t.atLeast()), num(t.points()))).toList();
    }

    private static String num(String s) {
        return num(Double.parseDouble(s.trim()));
    }

    private static String num(double d) {
        return new java.math.BigDecimal(d).stripTrailingZeros().toPlainString();
    }

    @Test
    void stageScoresOnlyTheScoringWindowAndWritesKeyedScores() {
        StreamsBuilder b = new StreamsBuilder();
        ScorerStage.build(b, scorer, 5);
        try (TopologyTestDriver d = Fx.driver(b.build())) {
            TestInputTopic<String, String> in =
                    d.createInputTopic(Topics.FEATURES, Serdes.String().serializer(), Serdes.String().serializer());
            in.pipeInput("GME", Json.toJson(f(1, 99, 99, 1, 9e6)));
            in.pipeInput("GME", Json.toJson(f(5, 10, 0, 0, 0)));
            in.pipeInput("GME", "garbage");
            TestOutputTopic<String, String> out = d.createOutputTopic(Topics.SCORES,
                    Serdes.String().deserializer(), Serdes.String().deserializer());
            var kvs = out.readKeyValuesToList();
            assertThat(kvs).hasSize(1);
            assertThat(kvs.get(0).key).isEqualTo("GME");
            assertThat(Json.fromJson(kvs.get(0).value, Score.class).score()).isEqualTo(35);
        }
    }
}
