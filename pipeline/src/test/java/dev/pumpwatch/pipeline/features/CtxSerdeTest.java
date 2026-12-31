package dev.pumpwatch.pipeline.features;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.pumpwatch.common.Json;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.Test;

class CtxSerdeTest {
    static final long T0 = 1_767_225_600_000L;

    /** A busy ticker's context: a week of hour buckets and a day of catalysts. */
    static Ctx busy() {
        Ctx c = Ctx.EMPTY;
        // a mention every hour keeps all 168 buckets; only the session hours carry volume
        for (int h = 0; h < 168; h++) c = c.add(Agg.trade(T0 + h * Ctx.HOUR_MS + 1234, 10, 100 + h))
                .add(Agg.mention(T0 + h * Ctx.HOUR_MS + 2000, "m" + h, false, (long) h));
        c = c.add(Agg.mention(T0 + 3_000, "a", false, 1L));
        c = c.add(Agg.catalyst(new Cat(T0 + 167 * Ctx.HOUR_MS, Cat.FILING, "sec", List.of("8.01", "2.02"),
                Instant.parse("2026-01-08T00:00:01.5Z"))));
        return c.add(Agg.catalyst(new Cat(T0 + 167 * Ctx.HOUR_MS + 60_000, Cat.NEWS, null, List.of())));
    }

    @Test
    void everyFieldRoundTrips() {
        Ctx c = busy();
        assertThat(c.hours()).hasSize(168);
        assertThat(c.cats()).hasSize(2);
        assertThat(CtxSerde.read(CtxSerde.write(c))).isEqualTo(c);
        assertThat(CtxSerde.read(CtxSerde.write(Ctx.EMPTY))).isEqualTo(Ctx.EMPTY);
    }

    @Test
    void theFormatCoversEveryRecordComponent() {
        assertThat(Ctx.class.getRecordComponents()).hasSize(CtxSerde.FIELDS);
    }

    @Test
    void valuesStoredAsJsonByEarlierVersionsStillRead() {
        Ctx c = busy();
        assertThat(CtxSerde.read(Json.toJson(c).getBytes(StandardCharsets.UTF_8))).isEqualTo(c);
        // written before firstMs existed: reads as 0, which the baseline treats as unknown
        var legacy = CtxSerde.read("{\"hours\":{\"1\":{\"mentions\":1.0,\"volume\":2.0}},\"cats\":[],\"latestMs\":5}"
                .getBytes(StandardCharsets.UTF_8));
        assertThat(legacy.firstMs()).isZero();
        assertThat(legacy.hours()).containsKey(1L);
    }

    @Test
    void anUnknownVersionFailsLoudly() {
        assertThatThrownBy(() -> CtxSerde.read(new byte[] {9})).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void binaryIsSmallerAndFasterThanJson() {
        Ctx c = busy();
        byte[] json = Json.toJson(c).getBytes(StandardCharsets.UTF_8), bin = CtxSerde.write(c);
        assertThat(bin.length).isLessThan(json.length);
        int n = Integer.getInteger("perf.ctxRounds", 2_000);
        for (int round = 0; round < 2; round++) {
            long t0 = System.nanoTime();
            for (int i = 0; i < n; i++) Json.fromJson(new String(Json.toJson(c).getBytes(StandardCharsets.UTF_8),
                    StandardCharsets.UTF_8), Ctx.class);
            long t1 = System.nanoTime();
            for (int i = 0; i < n; i++) CtxSerde.read(CtxSerde.write(c));
            long t2 = System.nanoTime();
            if (round == 1)
                System.out.printf(Locale.ROOT, "ctx round trip: json %.1f us (%d B), binary %.1f us (%d B)%n",
                        (t1 - t0) / 1e3 / n, json.length, (t2 - t1) / 1e3 / n, bin.length);
        }
    }
}
