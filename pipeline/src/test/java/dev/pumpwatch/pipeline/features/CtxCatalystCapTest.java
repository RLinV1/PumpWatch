package dev.pumpwatch.pipeline.features;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

class CtxCatalystCapTest {
    @Test
    void aFloodedNewsFeedKeepsOnlyTheNewestCatalysts() {
        long t0 = 1_767_700_000_000L;
        Ctx c = Ctx.EMPTY;
        for (int i = 0; i < Ctx.MAX_CATS + 300; i++)
            c = c.add(Agg.catalyst(new Cat(t0 + i * 1000L, Cat.NEWS, "outlet" + (i % 7), List.of(), null)));
        assertThat(c.cats()).hasSize(Ctx.MAX_CATS);
        assertThat(c.cats()).allMatch(x -> x.ms() >= t0 + 300 * 1000L);
        long end = t0 + (Ctx.MAX_CATS + 299) * 1000L;
        assertThat(c.catalystFeatures(end - 60_000, end).get("newsOutlets6h")).isEqualTo(7.0);
    }
}
