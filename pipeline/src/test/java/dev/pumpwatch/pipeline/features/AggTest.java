package dev.pumpwatch.pipeline.features;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class AggTest {
    @Test
    void promoShareCountsOnlyScoredPosts() {
        Agg a = Agg.EMPTY.merge(Agg.mention(1, "a", false, 1, true, 0))
                .merge(Agg.mention(2, "b", false, 2, false, 0))
                .merge(Agg.mention(3, "c", false, 3, null, 0));
        assertThat(a.mentions()).isEqualTo(3);
        assertThat(a.promoShare()).isEqualTo(0.5);
        assertThat(Agg.EMPTY.merge(Agg.mention(1, "a", false, 1)).promoShare()).isZero();
    }

    @Test
    void campaignShareCountsAuthorsPushingAtLeastTwoOtherTickers() {
        Agg a = Agg.EMPTY.merge(Agg.mention(1, "a", false, 1, null, 1))
                .merge(Agg.mention(2, "b", false, 2, null, 2))
                .merge(Agg.mention(3, "c", false, 3, null, 5))
                .merge(Agg.mention(4, "d", false, 4, null, 0));
        assertThat(a.campaignShare()).isEqualTo(0.5);
    }

    @Test
    void oldStoredWindowsWithoutTheNewCountsStillRead() {
        String old = "{\"mentions\":2,\"authors\":[\"a\"],\"newAccounts\":0,\"hashes\":[],\"trades\":0,\"volume\":0,"
                + "\"dollarMicros\":0,\"secs\":{},\"ms\":5,\"cats\":[]}";
        Agg a = dev.pumpwatch.common.Json.fromJson(old, Agg.class);
        assertThat(a.mentions()).isEqualTo(2);
        assertThat(a.promoShare()).isZero();
        assertThat(a.campaignShare()).isZero();
    }
}
