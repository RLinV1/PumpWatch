package dev.pumpwatch.pipeline.features;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

import dev.pumpwatch.common.Json;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Locale;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/**
 * Opt-in timing of the feature stage's per-record state work on one busy ticker:
 * {@code mvn -pl pipeline test -Dtest=FeatureStagePerfTest -Dperf.ticksPerPane=400}.
 *
 * <p>It replays what the aggregations do to their stores, without Kafka or RocksDB: each tick reads its 15 second pane,
 * merges the tick and writes the pane back; each closed pane is read, merged into every 1, 5 and 30 minute window
 * that contains it (4 + 20 + 120 windows) and each window is written back. It times that with the JSON format used
 * before {@link AggSerde} and with {@link AggSerde}. RocksDB and the broker add their own cost on top, so the numbers
 * compare formats; they are not the pipeline's throughput. (The test driver commits after every record, so timing the
 * whole topology there measures RocksDB flushes rather than this code.)
 */
class FeatureStagePerfTest {
    static final long T0 = 1_767_225_600_000L;

    @Test
    void stateWorkPerTickJsonAgainstBinary() {
        assumeTrue(System.getProperty("perf.ticksPerPane") != null, "set -Dperf.ticksPerPane=<n> to run");
        int perPane = Integer.getInteger("perf.ticksPerPane", 400);
        int minutes = Integer.getInteger("perf.minutes", 60);
        Format json = new Format("json", a -> Json.toJson(a).getBytes(StandardCharsets.UTF_8),
                b -> Json.fromJson(new String(b, StandardCharsets.UTF_8), Agg.class));
        Format binary = new Format("binary", AggSerde::write, AggSerde::read);
        for (int round = 0; round < 2; round++) {
            for (Format f : new Format[] {json, binary}) {
                long t0 = System.nanoTime();
                long ticks = run(f, perPane, minutes);
                double s = (System.nanoTime() - t0) / 1e9;
                System.out.printf(Locale.ROOT, "perf %s %s: %d ticks/pane, %.2f s for %d ticks = %.0f ticks/s of state work%n",
                        round == 0 ? "warm-up" : "measured", f.name, perPane, s, ticks, ticks / s);
            }
        }
    }

    record Format(String name, Function<Agg, byte[]> write, Function<byte[], Agg> read) {}

    static long run(Format f, int perPane, int minutes) {
        int[] sizes = {4, 20, 120}; // panes per 1, 5 and 30 minute window
        @SuppressWarnings("unchecked")
        Deque<byte[]>[] open = new Deque[sizes.length];
        for (int i = 0; i < sizes.length; i++) open[i] = new ArrayDeque<>();
        long gap = 15_000L / perPane, ticks = 0;
        for (int p = 0; p < minutes * 4; p++) {
            byte[] pane = f.write.apply(Agg.EMPTY);
            long start = T0 + 15_000L * p;
            for (int i = 0; i < perPane; i++) {
                Agg d = Agg.trade(start + i * gap, 10 + (i % 50) / 100.0, 100);
                pane = f.write.apply(f.read.apply(pane).merge(d));
                ticks++;
            }
            Agg closed = f.read.apply(pane).closePane();
            byte[] closedBytes = f.write.apply(closed); // the repartition topic
            for (int s = 0; s < sizes.length; s++) {
                Deque<byte[]> windows = open[s];
                windows.addLast(f.write.apply(Agg.EMPTY));
                if (windows.size() > sizes[s]) windows.removeFirst();
                int n = windows.size();
                for (int w = 0; w < n; w++) {
                    byte[] cur = windows.removeFirst();
                    windows.addLast(f.write.apply(f.read.apply(cur).merge(f.read.apply(closedBytes))));
                }
            }
        }
        return ticks;
    }
}
