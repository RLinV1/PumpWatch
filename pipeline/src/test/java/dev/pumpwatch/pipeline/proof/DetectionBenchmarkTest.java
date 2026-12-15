package dev.pumpwatch.pipeline.proof;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

import dev.pumpwatch.common.Features;
import dev.pumpwatch.pipeline.proof.DetectionBenchmark.Result;
import dev.pumpwatch.pipeline.scorer.RuleScorer;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/**
 * Writes the replay benchmark dataset: every 5 minute window of day 1 for every episode, with the rules-v1 score the
 * pipeline produced and all feature values (z-scores included), for ml/pumpml/replay_bench.py to score and compare.
 * Opt-in, it takes minutes: {@code mvn -pl pipeline test -Dtest=DetectionBenchmarkTest -Dbench.out=target/replay.csv}
 * (optional {@code -Dbench.perKind=20 -Dbench.seed=1 -Dbench.threads=4 -Dbench.kinds=PUMP_SOCIAL,MEME_HYPE},
 * {@code -Dbench.stress=true} to add the stress kinds, whose ranges {@code MarketScenarios.Knobs} reads, and
 * {@code -Dbench.dumpShape=true} to replay with the pump-and-dump shape on, {@code -Dbench.buyBursts=true} with the
 * buy-burst rows on, {@code -Dbench.staleNews=true} with stale news on).
 */
class DetectionBenchmarkTest {
    @Test
    void writeReplayDataset() throws IOException {
        String out = System.getProperty("bench.out");
        assumeTrue(out != null, "set -Dbench.out=<csv> to run the replay benchmark");
        int perKind = Integer.getInteger("bench.perKind", 20);
        long seed = Long.getLong("bench.seed", 1);
        int threads = Integer.getInteger("bench.threads", Runtime.getRuntime().availableProcessors());
        long t0 = System.currentTimeMillis();
        String only = System.getProperty("bench.kinds", "");
        boolean stress = Boolean.getBoolean("bench.stress");
        var kinds = only.isBlank() ? java.util.Arrays.stream(MarketScenarios.Kind.values()).filter(k -> stress || !k.stress)
                        .collect(java.util.stream.Collectors.toCollection(() -> java.util.EnumSet.noneOf(MarketScenarios.Kind.class)))
                : java.util.Arrays.stream(only.split(",")).map(String::trim).map(MarketScenarios.Kind::valueOf)
                        .collect(java.util.stream.Collectors.toCollection(() -> java.util.EnumSet.noneOf(MarketScenarios.Kind.class)));
        boolean dump = Boolean.getBoolean("bench.dumpShape"), bursts = Boolean.getBoolean("bench.buyBursts"),
                stale = Boolean.getBoolean("bench.staleNews");
        List<Result> rs = DetectionBenchmark.run(DetectionBenchmark.episodes(perKind, seed, kinds), () -> {
            RuleScorer s = new RuleScorer();
            if (dump) s = s.withDumpShape();
            if (stale) s = s.withStaleNews();
            return bursts ? s.withBuyBursts() : s;
        }, 5, threads);
        write(rs, Path.of(out));
        for (Result r : rs) {
            System.out.printf(Locale.ROOT, "BENCH %-20s %s eventMax=%5.1f dayMax=%5.1f flags@60=%d lead=%s %s%n",
                    r.episode().kind(), r.episode().ticker(), r.maxEventScore(), r.maxDayScore(), r.flags().size(),
                    r.leadMinutes(60), r.episode().params());
        }
        System.out.println("BENCH episodes=" + rs.size() + " ms=" + (System.currentTimeMillis() - t0));
        printSignals(rs);
    }

    static void write(List<Result> rs, Path out) throws IOException {
        TreeSet<String> keys = new TreeSet<>();
        rs.forEach(r -> r.features().forEach(f -> keys.addAll(f.values().keySet())));
        keys.removeIf(k -> k.startsWith("item."));
        if (out.getParent() != null) Files.createDirectories(out.getParent());
        try (PrintWriter w = new PrintWriter(Files.newBufferedWriter(out))) {
            w.println("episode_id,ticker,scenario,kind,label,window_end,peak_time,event_start,event_end,in_event,flagged_java,java_score,"
                    + String.join(",", keys));
            int id = 0;
            for (Result r : rs) {
                var e = r.episode();
                var scoreAt = new java.util.HashMap<java.time.Instant, Double>();
                r.scores().forEach(s -> scoreAt.put(s.windowEnd(), s.score()));
                int flagged = r.flags().isEmpty() ? 0 : 1;
                for (Features f : r.features()) {
                    if (f.windowEnd().isBefore(MarketScenarios.DAY1)) continue;
                    boolean in = !f.windowEnd().isBefore(e.eventStart().plusSeconds(60)) && !f.windowEnd().isAfter(e.eventEnd());
                    StringBuilder sb = new StringBuilder();
                    sb.append(id).append(',').append(e.ticker()).append(',').append(e.kind()).append(',')
                            .append(DetectionBenchmark.mlKind(e.kind())).append(',').append(e.kind().label).append(',')
                            .append(f.windowEnd()).append(',').append(e.kind().label == 1 ? e.peak().toString() : "").append(',')
                            .append(e.eventStart()).append(',').append(e.eventEnd()).append(',').append(in ? 1 : 0).append(',')
                            .append(flagged).append(',').append(scoreAt.getOrDefault(f.windowEnd(), Double.NaN));
                    for (String k : keys) {
                        Double v = f.values().get(k);
                        sb.append(',').append(v == null ? "" : String.format(Locale.ROOT, "%.6g", v));
                    }
                    w.println(sb);
                }
                id++;
            }
        }
    }

    /** Per scenario kind: how many episodes raised each market signal on day 1 (they never change scores or flags). */
    static void printSignals(List<Result> rs) {
        var kinds = dev.pumpwatch.common.Signal.KINDS;
        System.out.printf(Locale.ROOT, "SIGNALS %-20s %4s", "scenario", "n");
        kinds.forEach(k -> System.out.printf(Locale.ROOT, " %15s", k));
        System.out.println();
        for (MarketScenarios.Kind kind : MarketScenarios.Kind.values()) {
            var group = rs.stream().filter(r -> r.episode().kind() == kind).toList();
            if (group.isEmpty()) continue;
            System.out.printf(Locale.ROOT, "SIGNALS %-20s %4d", kind, group.size());
            for (String k : kinds) System.out.printf(Locale.ROOT, " %15d", group.stream().filter(r -> r.signalled(k)).count());
            System.out.println();
        }
    }
}
