package dev.pumpwatch.api;

import static org.assertj.core.api.Assertions.assertThat;

import dev.pumpwatch.api.Views.FlagView;
import dev.pumpwatch.common.Flag;
import dev.pumpwatch.common.Json;
import dev.pumpwatch.common.Score;
import dev.pumpwatch.common.SchemaVersions;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.jdbc.JdbcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers(disabledWithoutDocker = true)
@JdbcTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(ReadRepository.class)
class ReadRepositoryDbTest {
    @Container static PostgreSQLContainer<?> pg = new PostgreSQLContainer<>("postgres:16-alpine");

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", pg::getJdbcUrl);
        r.add("spring.datasource.username", pg::getUsername);
        r.add("spring.datasource.password", pg::getPassword);
        r.add("spring.flyway.table", () -> "flyway_history_api");
    }

    @Autowired ReadRepository repo;

    static final Instant T = Instant.parse("2026-01-01T00:00:00Z");

    static Flag flag(String ticker, Instant at, double score) {
        var e = new Flag.Evidence(score, "rules-1", List.of(new Flag.Contributor("chatter", 20)), 5, 2,
                new Flag.CatalystCheck(false, at.minusSeconds(3600), at, List.of()));
        return new Flag(SchemaVersions.FLAG, at, at, ticker, at, e);
    }

    static Score score(String ticker, Instant at, double score) {
        return new Score(SchemaVersions.SCORE, at, at, ticker, at, score, "rules-1", Set.of("news"), null);
    }

    @Test
    void replayedFlagsNeverAppearInLiveReads() {
        repo.saveFlag("live", "flags", 0, 1, flag("GME", T, 70));
        repo.saveFlag("run-1", "replay.run-1.flags", 0, 1, flag("GME", T.plusSeconds(60), 99));
        repo.saveFlag("run-1", "flags", 0, 2, flag("AMC", T.plusSeconds(120), 98)); // replay header on a live topic

        var live = repo.recentFlags("live", 50);
        assertThat(live).hasSize(1);
        assertThat(live.get(0).evidence().score()).isEqualTo(70);
        assertThat(repo.flagsAfter("live", 0, 50)).hasSize(1);
        assertThat(repo.flags("live", "GME", T.minusSeconds(1), T.plusSeconds(600))).hasSize(1);
        assertThat(repo.recentFlags("run-1", 50)).hasSize(2);
        assertThat(repo.flagMarkers("live", "GME", T.minusSeconds(1), T.plusSeconds(600)))
                .singleElement().satisfies(m -> assertThat(m.score()).isEqualTo(70));
    }

    @Test
    void theIdBeforeTheNewestFlagsBoundsAStreamResume() {
        for (int i = 0; i < 5; i++) repo.saveFlag("run-b", "replay.run-b.flags", 0, i, flag("GME", T.plusSeconds(i), 70));
        var ids = repo.flagsAfter("run-b", 0, 10).stream().map(FlagView::id).toList();
        assertThat(repo.flagIdBeforeNewest("run-b", 2)).isEqualTo(ids.get(2)); // a resume then gets the newest two
        assertThat(repo.flagsAfter("run-b", repo.flagIdBeforeNewest("run-b", 2), 10)).hasSize(2);
        assertThat(repo.flagIdBeforeNewest("run-b", 5)).isZero();
        assertThat(repo.flagIdBeforeNewest("no-such-run", 2)).isZero();
    }

    @Test
    void flagHistoryFiltersAndPagesNewestFirst() {
        for (int i = 0; i < 5; i++) repo.saveFlag("live", "flags", 0, 10 + i, flag("GME", T.plusSeconds(60L * i), 60 + i));
        repo.saveFlag("live", "flags", 0, 20, flag("AMC", T.plusSeconds(30), 90));
        var first = repo.searchFlags("live", "GME", null, null, null, null, 2);
        assertThat(first).extracting(f -> f.evidence().score()).containsExactly(64.0, 63.0);
        var last = first.get(1);
        var next = repo.searchFlags("live", "GME", null, null, last.raisedAt(), last.id(), 2);
        assertThat(next).extracting(f -> f.evidence().score()).containsExactly(62.0, 61.0);
        assertThat(repo.searchFlags("live", null, T.plusSeconds(30), T.plusSeconds(120), null, null, 10))
                .extracting(FlagView::ticker).containsExactly("GME", "AMC");
    }

    @Test
    void writesAreIdempotentPerOffset() {
        repo.saveFlag("live", "flags", 1, 5, flag("TSLA", T, 61));
        repo.saveFlag("live", "flags", 1, 5, flag("TSLA", T, 61));
        repo.saveScore("live", "scores", 1, 5, score("TSLA", T, 10));
        repo.saveScore("live", "scores", 1, 5, score("TSLA", T, 10));
        assertThat(repo.recentFlags("live", 50).stream().filter(f -> f.ticker().equals("TSLA"))).hasSize(1);
        assertThat(repo.scores("live", "TSLA", T.minusSeconds(1), T.plusSeconds(1))).hasSize(1);
    }

    @Test
    void sameDataIsStoredOnceAndNewDataIsKeptAfterKafkaOffsetsRestart() {
        repo.saveFlag("live", "flags", 0, 0, flag("OFFS", T, 61));
        repo.saveFlag("live", "flags", 0, 7, flag("OFFS", T, 61)); // redelivered under another offset
        repo.saveFlag("live", "flags", 0, 0, flag("OFFS", T.plusSeconds(60), 62)); // Kafka wiped: offset 0 again, new flag
        repo.saveScore("live", "scores", 0, 0, score("OFFS", T, 10));
        repo.saveScore("live", "scores", 0, 0, score("OFFS", T.plusSeconds(60), 20));
        assertThat(repo.recentFlags("live", 50).stream().filter(f -> f.ticker().equals("OFFS"))).hasSize(2);
        assertThat(repo.scores("live", "OFFS", T.minusSeconds(1), T.plusSeconds(61))).hasSize(2);
    }

    @Test
    void watchlistIsLatestLiveScorePerTickerAndTimelineIsEventTimeOrdered() {
        repo.saveScore("live", "scores", 0, 10, score("NVDA", T.plusSeconds(300), 30));
        repo.saveScore("live", "scores", 0, 11, score("NVDA", T, 10)); // arrives late, older window
        repo.saveScore("run-2", "replay.run-2.scores", 0, 1, score("NVDA", T.plusSeconds(900), 90));

        var latest = repo.latestScores("live").stream().filter(s -> s.ticker().equals("NVDA")).toList();
        assertThat(latest).hasSize(1);
        assertThat(latest.get(0).score()).isEqualTo(30);
        assertThat(latest.get(0).staleSources()).containsExactly("news");

        var series = repo.scores("live", "NVDA", T.minusSeconds(1), T.plusSeconds(1000));
        assertThat(series).extracting(s -> s.score()).containsExactly(10.0, 30.0);
    }

    @Test
    void watchlistHasEveryTickerOnceAndLeavesOutTickersSilentForADay() {
        String run = "run-watch";
        repo.saveScore(run, "t", 0, 1, score("AAA", T, 10));
        repo.saveScore(run, "t", 0, 2, score("AAA", T.plusSeconds(15), 11));
        repo.saveScore(run, "t", 0, 3, score("BBB", T.plusSeconds(30), 20));
        repo.saveScore(run, "t", 0, 4, score("OLD", T.minus(java.time.Duration.ofDays(2)), 99));
        repo.saveScore(run, "t", 0, 5, score("CCC", T.minus(java.time.Duration.ofHours(20)), 30));
        var w = repo.latestScores(run);
        assertThat(w).extracting(s -> s.ticker()).containsExactly("AAA", "BBB", "CCC");
        assertThat(w).extracting(s -> s.score()).containsExactly(11.0, 20.0, 30.0);
        assertThat(repo.latestScores("no-such-run")).isEmpty();
    }

    @Test
    void storedFlagJsonHasNoRawContentFields() {
        repo.saveFlag("live", "flags", 2, 1, flag("IBM", T, 65));
        String json = Json.toJson(repo.recentFlags("live", 50).stream()
                .filter(f -> f.ticker().equals("IBM")).toList()).toLowerCase();
        assertThat(json).doesNotContain("author").doesNotContain("\"text\"");
    }

    @Test
    void swingRoundTripsToScoresAndFlagsAndIsNullWhenAbsent() {
        var sw = new dev.pumpwatch.common.Swing(1.5, 4.0, dev.pumpwatch.common.Swing.Regime.EXTREME);
        repo.saveScore("live", "scores", 0, 20, new Score(SchemaVersions.SCORE, T, T, "SWG", T, 10, "rules-1", Set.of(), sw));
        repo.saveScore("live", "scores", 0, 21, score("NOSW", T, 10));
        repo.saveFlag("live", "flags", 0, 20, flag("SWG", T.plusSeconds(30), 70));
        repo.saveFlag("live", "flags", 0, 21, flag("NOSW", T.plusSeconds(30), 70));

        var scores = repo.latestScores("live");
        assertThat(scores.stream().filter(s -> s.ticker().equals("SWG")).findFirst().get().swing()).isEqualTo(sw);
        assertThat(scores.stream().filter(s -> s.ticker().equals("NOSW")).findFirst().get().swing()).isNull();
        var flags = repo.recentFlags("live", 50);
        assertThat(flags.stream().filter(f -> f.ticker().equals("SWG")).findFirst().get().swing()).isEqualTo(sw);
        assertThat(flags.stream().filter(f -> f.ticker().equals("NOSW")).findFirst().get().swing()).isNull();
    }

    @Test
    void signalsRoundTripOncePerKindAndFilterByTickerAndKind() {
        var hype = new dev.pumpwatch.common.Signal(SchemaVersions.SIGNAL, T, T, "GME", "hype", "crowd and a rise",
                java.util.Map.of("organicCrowd", 9.0, "return60", 0.12));
        repo.saveSignal("live", "signals", 0, 1, hype);
        repo.saveSignal("live", "signals", 0, 2, hype); // same data at a new offset
        repo.saveSignal("live", "signals", 0, 3, new dev.pumpwatch.common.Signal(SchemaVersions.SIGNAL, T, T, "AMC",
                "run-up-day", "up 20%", java.util.Map.of("return", 0.2)));
        repo.saveSignal("run-1", "replay.run-1.signals", 0, 1, hype);
        assertThat(repo.recentSignals("live", null, null, 10)).hasSize(2);
        assertThat(repo.recentSignals("live", "GME", null, 10)).singleElement()
                .satisfies(v -> assertThat(v.measures()).containsEntry("organicCrowd", 9.0));
        assertThat(repo.recentSignals("live", null, "run-up-day", 10)).extracting(Views.SignalView::ticker).containsExactly("AMC");
        assertThat(repo.recentSignals("run-1", null, null, 10)).hasSize(1);
    }

    static dev.pumpwatch.common.FlagOutcome outcome(String ticker, Instant at, int horizon, double score, double ret,
                                                     boolean dumped) {
        return new dev.pumpwatch.common.FlagOutcome(dev.pumpwatch.common.FlagOutcome.VERSION,
                at.plusSeconds(horizon * 60L), ticker, at, horizon, score, "rules-1", 10, 10 * (1 + ret), ret,
                Math.max(ret, 0.1), dumped ? -0.3 : -0.05, dumped, false);
    }

    @Test
    void flagOutcomesAreStoredOnceAndSummarisedPerHorizonAndScoreBand() {
        Instant now = Instant.now().minusSeconds(86400);
        repo.saveOutcome("live", "flag-outcomes", 0, 1, outcome("GME", now, 60, 65, -0.30, true));
        repo.saveOutcome("live", "flag-outcomes", 0, 2, outcome("GME", now, 60, 65, -0.30, true)); // same data
        repo.saveOutcome("live", "flag-outcomes", 0, 3, outcome("AMC", now, 60, 70, 0.02, false));
        repo.saveOutcome("live", "flag-outcomes", 0, 4, outcome("BRK.B", now, 60, 110, -0.12, false));
        repo.saveOutcome("live", "flag-outcomes", 0, 5, outcome("GME", now, 1440, 65, -0.40, true));
        repo.saveOutcome("live", "flag-outcomes", 0, 6, outcome("OLD", now.minusSeconds(200 * 86400), 60, 65, 0, false));
        repo.saveOutcome("run-1", "replay.run-1.flag-outcomes", 0, 1, outcome("GME", now, 60, 65, -0.3, true));

        assertThat(repo.recentOutcomes("live", null, 50)).hasSize(5);
        assertThat(repo.recentOutcomes("live", "GME", 50)).extracting(Views.OutcomeView::horizonMinutes)
                .containsExactly(60, 1440);
        var bands = repo.outcomeSummary("live", now.minusSeconds(90 * 86400));
        assertThat(bands).extracting(Views.OutcomeBand::horizonMinutes, Views.OutcomeBand::band, Views.OutcomeBand::flags,
                Views.OutcomeBand::dumped, Views.OutcomeBand::fellTenPercent).containsExactly(
                org.assertj.core.groups.Tuple.tuple(60, "60-79", 2, 1, 1),
                org.assertj.core.groups.Tuple.tuple(60, "100+", 1, 0, 1),
                org.assertj.core.groups.Tuple.tuple(1440, "60-79", 1, 1, 1));
        assertThat(bands.get(0).medianReturn()).isCloseTo(-0.14, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(repo.outcomeSummary("run-1", Instant.EPOCH)).singleElement()
                .satisfies(b -> assertThat(b.flags()).isEqualTo(1));
    }

    @Test
    void sourceHealthKeepsTheNewestReport() {
        repo.saveSourceHealth(new dev.pumpwatch.common.SourceHealth(1, T.plusSeconds(10), T, "bluesky", false, T));
        repo.saveSourceHealth(new dev.pumpwatch.common.SourceHealth(1, T, T, "bluesky", true, null)); // read late
        assertThat(repo.sourceHealth()).singleElement().satisfies(h -> {
            assertThat(h.healthy()).isFalse();
            assertThat(h.reportedAt()).isEqualTo(T.plusSeconds(10));
            assertThat(h.unhealthySince()).isEqualTo(T);
        });
        repo.saveSourceHealth(new dev.pumpwatch.common.SourceHealth(1, T.plusSeconds(20), T, "bluesky", true, null));
        assertThat(repo.sourceHealth().get(0).healthy()).isTrue();
    }
}
