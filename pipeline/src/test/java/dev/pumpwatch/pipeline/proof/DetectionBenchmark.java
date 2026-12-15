package dev.pumpwatch.pipeline.proof;

import dev.pumpwatch.common.Features;
import dev.pumpwatch.common.Flag;
import dev.pumpwatch.common.Json;
import dev.pumpwatch.common.Score;
import dev.pumpwatch.common.Topics;
import dev.pumpwatch.pipeline.PipelineApplication;
import dev.pumpwatch.pipeline.PipelineProperties;
import dev.pumpwatch.pipeline.proof.MarketScenarios.Episode;
import dev.pumpwatch.pipeline.proof.MarketScenarios.Kind;
import dev.pumpwatch.pipeline.proof.SyntheticDay.Ev;
import dev.pumpwatch.pipeline.scorer.Scorer;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import org.apache.kafka.common.serialization.Serdes;
import org.apache.kafka.streams.StreamsBuilder;
import org.apache.kafka.streams.StreamsConfig;
import org.apache.kafka.streams.TopologyTestDriver;

/**
 * Replays {@link MarketScenarios} episodes through the real topology (connectors excluded) and collects, per episode,
 * the scores, the flags raised at the configured flag level, and the 5 minute features. Several episodes share one
 * driver (different tickers on the same two days), which keeps a few hundred episodes to minutes.
 */
final class DetectionBenchmark {
    static final double FLAG_LEVEL = 60;

    record Result(Episode episode, List<Score> scores, List<Flag> flags, List<Features> features,
                  List<dev.pumpwatch.common.Signal> signals) {
        /** True if a market signal of this kind fired on day 1. */
        boolean signalled(String kind) {
            return signals.stream().anyMatch(s -> s.kind().equals(kind));
        }

        /** Highest score from the event start to the event end (whole of day 1 for kinds without an event). */
        double maxEventScore() {
            return scores.stream().filter(this::inEvent).mapToDouble(Score::score).max().orElse(0);
        }

        /** Highest score anywhere on day 1: what an analyst watching that ticker all day would have seen. */
        double maxDayScore() {
            return scores.stream().filter(s -> !s.windowEnd().isBefore(MarketScenarios.DAY1)).mapToDouble(Score::score).max().orElse(0);
        }

        /** Minutes from the peak to the first event-span score at or above {@code level}; negative = before the peak. */
        Double leadMinutes(double level) {
            return scores.stream().filter(this::inEvent).filter(s -> s.score() >= level)
                    .map(Score::windowEnd).min(Comparator.naturalOrder())
                    .map(t -> Duration.between(episode.peak(), t).toSeconds() / 60.0).orElse(null);
        }

        boolean inEvent(Score s) {
            return !s.windowEnd().isBefore(episode.eventStart().plusSeconds(60)) && !s.windowEnd().isAfter(episode.eventEnd());
        }
    }

    private DetectionBenchmark() {}

    /** Batches run on {@code threads} threads; each batch has its own driver and state directory. */
    static List<Result> run(List<Episode> episodes, java.util.function.Supplier<Scorer> scorer, int batch, int threads) {
        List<List<Episode>> batches = new ArrayList<>();
        for (int i = 0; i < episodes.size(); i += batch) batches.add(episodes.subList(i, Math.min(episodes.size(), i + batch)));
        var pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
        try {
            List<java.util.concurrent.Future<List<Result>>> fs = batches.stream().map(bt -> pool.submit(() -> runBatch(bt, scorer.get()))).toList();
            List<Result> out = new ArrayList<>();
            for (var f : fs) out.addAll(f.get());
            return out;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        } finally {
            pool.shutdownNow();
        }
    }

    private static List<Result> runBatch(List<Episode> eps, Scorer scorer) {
        List<String> tickers = eps.stream().map(Episode::ticker).toList();
        PipelineProperties props = new PipelineProperties(tickers, 5, 0.1, FLAG_LEVEL, Duration.ofMinutes(30), 10,
                Duration.ofHours(1), "rules", Duration.ofMinutes(5), "", "", List.of(5), true, false, false, false);
        StreamsBuilder b = new StreamsBuilder();
        PipelineApplication.build(b, props, scorer, List.of(5));
        Properties cfg = new Properties();
        cfg.put(StreamsConfig.APPLICATION_ID_CONFIG, "bench-" + UUID.randomUUID());
        cfg.put(StreamsConfig.BOOTSTRAP_SERVERS_CONFIG, "dummy:1234");
        // each batch gets its own state folder: parallel drivers sharing one base folder can delete it under each other
        try {
            cfg.put(StreamsConfig.STATE_DIR_CONFIG, java.nio.file.Files.createTempDirectory("bench-state-").toString());
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        cfg.put(StreamsConfig.DEFAULT_KEY_SERDE_CLASS_CONFIG, Serdes.StringSerde.class);
        cfg.put(StreamsConfig.DEFAULT_VALUE_SERDE_CLASS_CONFIG, Serdes.StringSerde.class);
        List<Ev> tape = new ArrayList<>();
        eps.forEach(e -> tape.addAll(e.events()));
        tape.sort(Comparator.comparing(DetectionBenchmark::time)); // stable: keeps each episode's own order at equal times
        Map<String, List<Score>> scores = new HashMap<>();
        Map<String, List<Flag>> flags = new HashMap<>();
        Map<String, List<Features>> feats = new HashMap<>();
        Map<String, List<dev.pumpwatch.common.Signal>> sigs = new HashMap<>();
        try (TopologyTestDriver d = new TopologyTestDriver(b.build(), cfg)) {
            var ser = Serdes.String().serializer();
            Map<String, org.apache.kafka.streams.TestInputTopic<String, String>> in = new HashMap<>();
            for (Ev e : tape) in.computeIfAbsent(e.topic(), t -> d.createInputTopic(t, ser, ser)).pipeInput(e.key(), e.value());
            // a closing tick far in the future advances stream time so the last windows close
            Instant close = MarketScenarios.DAY1.plus(Duration.ofDays(1));
            in.get(Topics.TICKS).pipeInput(tickers.get(0), dev.pumpwatch.pipeline.Fx.tick(close, tickers.get(0), "1.00", 1));
            var str = Serdes.String().deserializer();
            d.createOutputTopic(Topics.SCORES, str, str).readValuesToList().stream().map(v -> Json.fromJson(v, Score.class))
                    .forEach(s -> scores.computeIfAbsent(s.ticker(), k -> new ArrayList<>()).add(s));
            d.createOutputTopic(Topics.FLAGS, str, str).readValuesToList().stream().map(v -> Json.fromJson(v, Flag.class))
                    .forEach(f -> flags.computeIfAbsent(f.ticker(), k -> new ArrayList<>()).add(f));
            d.createOutputTopic(Topics.FEATURES, str, str).readValuesToList().stream().map(v -> Json.fromJson(v, Features.class))
                    .forEach(f -> feats.computeIfAbsent(f.ticker(), k -> new ArrayList<>()).add(f));
            d.createOutputTopic(Topics.SIGNALS, str, str).readValuesToList().stream()
                    .map(v -> Json.fromJson(v, dev.pumpwatch.common.Signal.class))
                    .filter(g -> !g.eventTime().isBefore(MarketScenarios.DAY1) && g.eventTime().isBefore(close))
                    .forEach(g -> sigs.computeIfAbsent(g.ticker(), k -> new ArrayList<>()).add(g));
        }
        return eps.stream().map(e -> new Result(e, scores.getOrDefault(e.ticker(), List.of()),
                flags.getOrDefault(e.ticker(), List.of()).stream().filter(f -> !f.raisedAt().isBefore(MarketScenarios.DAY1)).toList(),
                feats.getOrDefault(e.ticker(), List.of()), sigs.getOrDefault(e.ticker(), List.of()))).toList();
    }

    private static Instant time(Ev e) {
        return switch (e.topic()) {
            case Topics.TICKS -> Json.fromJson(e.value(), dev.pumpwatch.common.TickRecord.class).eventTime();
            case Topics.RAW_POSTS -> Json.fromJson(e.value(), dev.pumpwatch.common.PostRecord.class).eventTime();
            case Topics.RAW_NEWS -> Json.fromJson(e.value(), dev.pumpwatch.common.ArticleRecord.class).eventTime();
            case Topics.RAW_FILINGS -> Json.fromJson(e.value(), dev.pumpwatch.common.FilingRecord.class).eventTime();
            default -> throw new IllegalArgumentException(e.topic());
        };
    }

    static List<Episode> episodes(int perKind, long seed) {
        return episodes(perKind, seed, java.util.EnumSet.copyOf(java.util.Arrays.stream(Kind.values()).filter(k -> !k.stress).toList()));
    }

    /**
     * Seeds and tickers depend only on the position in the kind cycle, so a subset replays the same tapes. The original
     * ten kinds cycle first; the stress kinds follow in a cycle of their own, so adding them leaves the first tapes as
     * they were.
     */
    static List<Episode> episodes(int perKind, long seed, java.util.Set<Kind> kinds) {
        List<Episode> out = new ArrayList<>();
        int n = 0;
        for (boolean stress : new boolean[] {false, true}) {
            List<Kind> cycle = java.util.Arrays.stream(Kind.values()).filter(k -> k.stress == stress).toList();
            for (int i = 0; i < perKind; i++) {
                for (Kind k : cycle) {
                    n++;
                    if (kinds.contains(k)) out.add(MarketScenarios.generate(k, ticker(n - 1), seed * 1_000_003L + n));
                }
            }
        }
        return out;
    }

    /** Letters only (the validator rejects digits): ZAAA, ZAAB, ... */
    static String ticker(int n) {
        char[] c = new char[3];
        for (int i = 2; i >= 0; i--, n /= 26) c[i] = (char) ('A' + n % 26);
        return "Z" + new String(c);
    }

    /** Synthetic-kind vocabulary used by ml/pumpml (pump, news, hype, control). */
    static String mlKind(Kind k) {
        return switch (k) {
            case PUMP_FAST, PUMP_SLOW, PUMP_SOCIAL -> "pump";
            case NEWS_MOVER, NEWS_MOVER_NO_FEED, EARNINGS_GAP -> "news";
            case PUMP_PRESS -> "pump";
            case NEWS_FADE -> "news";
            case MEME_HYPE, MEME_MESSY -> "hype";
            default -> "control";
        };
    }
}
