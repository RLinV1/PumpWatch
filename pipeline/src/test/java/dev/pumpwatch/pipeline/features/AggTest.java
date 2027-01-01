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

    @Test
    void closingAPaneCountsMillisecondsWithSeveralPrints() {
        // ms 1000 has three prints, ms 2000 two, ms 3000 one: two bursts
        Agg a = Agg.EMPTY.merge(Agg.trade(1000, 10.0, 100)).merge(Agg.trade(1000, 10.1, 100))
                .merge(Agg.trade(1000, 10.2, 100)).merge(Agg.trade(2000, 10.2, 50)).merge(Agg.trade(2000, 10.3, 50))
                .merge(Agg.trade(3000, 10.3, 10));
        assertThat(a.bursts()).isZero();
        Agg closed = a.closePane();
        assertThat(closed.bursts()).isEqualTo(2);
        assertThat(closed.prints()).isEmpty();
        assertThat(closed.trades()).isEqualTo(6);
        // a window that merges closed panes adds their counts
        assertThat(Agg.EMPTY.merge(closed).merge(closed).bursts()).isEqualTo(4);
    }

    @Test
    void burstCountDoesNotDependOnArrivalOrder() {
        Agg a = Agg.EMPTY.merge(Agg.trade(5, 1, 1)).merge(Agg.trade(6, 1, 1)).merge(Agg.trade(5, 1, 1));
        Agg b = Agg.EMPTY.merge(Agg.trade(6, 1, 1)).merge(Agg.trade(5, 1, 1).merge(Agg.trade(5, 1, 1)));
        assertThat(a.closePane().bursts()).isEqualTo(1).isEqualTo(b.closePane().bursts());
    }

    @Test
    void storedWindowsWithoutBurstFieldsStillRead() {
        String old = "{\"mentions\":0,\"authors\":[],\"newAccounts\":0,\"hashes\":[],\"trades\":3,\"volume\":9,"
                + "\"dollarMicros\":0,\"secs\":{},\"ms\":5,\"cats\":[]}";
        Agg a = dev.pumpwatch.common.Json.fromJson(old, Agg.class);
        assertThat(a.bursts()).isZero();
        assertThat(a.prints()).isEmpty();
        assertThat(a.closePane().bursts()).isZero();
    }

    @Test
    void distinctAuthorsIsExactBelowTheCap() {
        Agg a = Agg.EMPTY;
        for (int i = 0; i < 500; i++) a = a.merge(Agg.mention(i, "user" + (i % 250), false, i));
        assertThat(a.distinctAuthors()).isEqualTo(250.0);
    }

    @Test
    void aHugeRallyKeepsBoundedNamesAndStillCountsItsPosters() {
        Agg a = Agg.EMPTY;
        for (int i = 0; i < 20_000; i++) a = a.merge(Agg.mention(i, "user" + i, false, i));
        assertThat(a.authors()).hasSize(Agg.MAX_AUTHORS);
        assertThat(a.distinctAuthors()).isBetween(18_000.0, 22_000.0);
    }

    @Test
    void theKeptAuthorsDoNotDependOnMergeOrder() {
        Agg forward = Agg.EMPTY, backward = Agg.EMPTY, halves;
        for (int i = 0; i < 5_000; i++) forward = forward.merge(Agg.mention(i, "u" + i, false, i));
        for (int i = 4_999; i >= 0; i--) backward = backward.merge(Agg.mention(i, "u" + i, false, i));
        Agg left = Agg.EMPTY, right = Agg.EMPTY;
        for (int i = 0; i < 2_500; i++) left = left.merge(Agg.mention(i, "u" + i, false, i));
        for (int i = 2_500; i < 5_000; i++) right = right.merge(Agg.mention(i, "u" + i, false, i));
        halves = left.merge(right);
        assertThat(backward.authors()).isEqualTo(forward.authors());
        assertThat(halves.authors()).isEqualTo(forward.authors());
        assertThat(halves.distinctAuthors()).isEqualTo(forward.distinctAuthors());
    }
}
