package dev.pumpwatch.pipeline.features;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

class AggDuplicateSampleTest {
    static Agg post(int i, long hash) {
        return Agg.mention(1_000 + i, "a" + i, false, hash, Agg.postPriority("bluesky", "post-" + i), null, 0, null);
    }

    /** 2,500 different posts plus 1,500 copies of one text whose SimHash sorts above all of them. */
    static List<Agg> rally(long seed) {
        var rnd = new Random(seed);
        var out = new ArrayList<Agg>();
        for (int i = 0; i < 2_500; i++) out.add(post(i, rnd.nextLong()));
        for (int i = 2_500; i < 4_000; i++) out.add(post(i, Long.MAX_VALUE - 7));
        Collections.shuffle(out, rnd);
        return out;
    }

    static Agg fold(List<Agg> deltas) {
        Agg a = Agg.EMPTY;
        for (Agg d : deltas) a = a.merge(d);
        return a;
    }

    @Test
    void aCopyCampaignPastTheSampleSizeStillReadsAsDuplicates() {
        Agg a = fold(rally(1));
        assertThat(a.hashes()).hasSize(Agg.MAX_HASHES);
        // 1,500 of 4,000 posts are copies (37.5%); the old smallest-hash sample kept none of them and read about 0
        assertThat(a.duplicateShare()).isBetween(0.32, 0.43);
    }

    @Test
    void theSampleDoesNotDependOnArrivalOrder() {
        var deltas = rally(2);
        Agg forward = fold(deltas);
        var reversed = new ArrayList<>(deltas);
        Collections.reverse(reversed);
        Agg backward = fold(reversed);
        assertThat(backward.hashes()).isEqualTo(forward.hashes());
        assertThat(backward.prios()).isEqualTo(forward.prios());
        // and in two halves merged together, as overlapping windows do
        Agg halves = fold(deltas.subList(0, 2_000)).merge(fold(deltas.subList(2_000, deltas.size())));
        assertThat(halves.hashes()).isEqualTo(forward.hashes());
    }

    @Test
    void theSampleSurvivesTheStoreFormat() {
        Agg a = fold(rally(3));
        Agg back = AggSerde.read(AggSerde.write(a));
        assertThat(back.prios()).isEqualTo(a.prios());
        assertThat(back.hashes()).isEqualTo(a.hashes());
    }

    @Test
    void valuesStoredBeforePrioritiesUseTheHashAsBefore() {
        String json = "{\"mentions\":3,\"authors\":[\"a\"],\"newAccounts\":0,\"hashes\":[5,1,9],\"trades\":0,"
                + "\"volume\":0,\"dollarMicros\":0,\"secs\":{},\"ms\":1}";
        Agg legacy = AggSerde.read(json.getBytes(StandardCharsets.UTF_8));
        assertThat(legacy.prios()).isEmpty();
        assertThat(legacy.prio(0)).isEqualTo(5);
        Agg merged = legacy.merge(post(1, 7));
        assertThat(merged.hashes()).hasSize(4);
        assertThat(merged.prios()).hasSize(4);
        // a value written by the previous binary version (no sample tail) reads with no priorities
        Agg old = new Agg(1, java.util.Set.of("a"), 0, List.of(4L), 0, 0, 0, java.util.Map.of(), 1, List.of(), 0, 0, 0,
                java.util.Map.of(), 0, null, null, List.of());
        assertThat(AggSerde.read(AggSerde.write(old)).prios()).isEmpty();
    }

    @Test
    void priorityIsStableAndSpreadsPosts() {
        assertThat(Agg.postPriority("bluesky", "abc")).isEqualTo(Agg.postPriority("bluesky", "abc"));
        assertThat(Agg.postPriority("bluesky", "abc")).isNotEqualTo(Agg.postPriority("reddit", "abc"));
        assertThat(Agg.postPriority(null, null)).isEqualTo(Agg.postPriority("", ""));
    }
}
