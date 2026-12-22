package dev.pumpwatch.pipeline.features;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.util.Map;
import org.junit.jupiter.api.Test;

class LongViewTest {
    private static Map<String, Double> window(double ret, double ratio, double volume) {
        return Map.of("return", ret, "volumeRatio", ratio, "volume", volume);
    }

    @Test
    void chainsSixWindowsForThirtyAndTwelveForSixtyMinutes() {
        LongView v = LongView.EMPTY;
        long end = 1_000_000L;
        for (int k = 11; k >= 0; k--) v = v.add(end - k * 300L, window(0.01, 3.0, 1000));
        Map<String, Double> f = v.features(end);
        assertThat(f.get("return30")).isCloseTo(Math.pow(1.01, 6) - 1, within(1e-12));
        assertThat(f.get("return60")).isCloseTo(Math.pow(1.01, 12) - 1, within(1e-12));
        assertThat(f.get("volumeRatio30")).isCloseTo(3.0, within(1e-12));
        assertThat(f.get("volume30")).isEqualTo(6000.0);
        assertThat(f.get("volume60")).isEqualTo(12000.0);
    }

    @Test
    void missingWindowsCountAsFlatWithANeutralRatio() {
        long end = 1_000_000L;
        LongView v = LongView.EMPTY.add(end - 600L, window(0.1, 9.0, 500)).add(end, window(0.1, 9.0, 500));
        Map<String, Double> f = v.features(end);
        assertThat(f.get("return30")).isCloseTo(1.1 * 1.1 - 1, within(1e-12));
        assertThat(f.get("volumeRatio30")).isCloseTo((9.0 * 2 + 4) / 6, within(1e-12));
        assertThat(f.get("volumeRatio60")).isCloseTo((9.0 * 2 + 10) / 12, within(1e-12));
        assertThat(f.get("volume60")).isEqualTo(1000.0);
    }

    @Test
    void windowsOffTheFiveMinuteGridAreNotChained() {
        long end = 1_000_000L;
        LongView v = LongView.EMPTY.add(end - 315L, window(0.5, 50.0, 9000)).add(end, window(0.0, 1.0, 0));
        assertThat(v.features(end).get("return30")).isEqualTo(0.0);
    }

    @Test
    void keepsOnlyWhatTheSixtyMinuteViewCanStillUse() {
        LongView v = LongView.EMPTY;
        for (int k = 0; k < 40; k++) v = v.add(k * 15L, window(0.0, 1.0, 1));
        assertThat(v.entries()).allMatch(e -> e.endSecond() >= 39 * 15L - 12 * 300L); // the hour before, for burstRatio
    }

    private static Map<String, Double> chatter(double mentions, double organic) {
        return Map.of("return", 0.0, "volumeRatio", 1.0, "volume", 0.0, "mentions", mentions, "organicMentions", organic);
    }

    @Test
    void organicCrowdSumsTheHoursOrdinaryMentions() {
        long end = 1_000_000L;
        LongView v = LongView.EMPTY;
        for (int k = 12; k >= 0; k--) v = v.add(end - k * 300L, chatter(2, 2));
        Map<String, Double> f = v.features(end);
        assertThat(f.get("mentions60")).isEqualTo(24.0);
        assertThat(f.get("organicCrowd")).isEqualTo(24.0);
    }

    @Test
    void pumpMarkedMentionsLowerTheCrowdButDoNotTurnItOff() {
        long end = 1_000_000L;
        LongView v = LongView.EMPTY.add(end - 300L, chatter(10, 10)).add(end, chatter(10, 3));
        Map<String, Double> f = v.features(end);
        assertThat(f.get("organicMentions60")).isEqualTo(13.0);
        assertThat(f.get("organicCrowd")).isEqualTo(13.0);
        assertThat(LongView.EMPTY.add(end, chatter(10, 0)).features(end).get("organicCrowd")).isEqualTo(0.0);
    }

    private static LongView path(long end, double... returns) {
        LongView v = LongView.EMPTY;
        for (int i = 0; i < returns.length; i++) v = v.add(end - (returns.length - 1 - i) * 300L, window(returns[i], 1.0, 0));
        return v;
    }

    @Test
    void runUpAndGiveBackFollowTheHoursCloses() {
        long end = 1_000_000L;
        // flat, then +10% three times (high 1.331), then -10% twice (1.0781): gave back 0.2529 of the 0.331 rise
        Map<String, Double> f = path(end, 0, 0, 0, 0, 0, 0, 0, 0.1, 0.1, 0.1, -0.1, -0.1).features(end);
        assertThat(f.get("runUp60")).isCloseTo(0.331, within(1e-9));
        assertThat(f.get("giveBack60")).isCloseTo((1.331 - 1.331 * 0.81) / 0.331, within(1e-9));
    }

    @Test
    void theRunUpStartsFromTheLowBeforeTheHighAndAStillRisingPathGivesNothingBack() {
        long end = 1_000_000L;
        // dips 20% first, then climbs 50%: the run-up is measured from the dip
        Map<String, Double> f = path(end, -0.2, 0.5).features(end);
        assertThat(f.get("runUp60")).isCloseTo(0.5, within(1e-9));
        assertThat(f.get("giveBack60")).isZero();
        Map<String, Double> down = path(end, -0.1, -0.1).features(end);
        assertThat(down.get("runUp60")).isZero();
        assertThat(down.get("giveBack60")).isZero();
    }

    @Test
    void viewsStoredBeforeTheMentionCountsStillRead() {
        LongView old = dev.pumpwatch.common.Json.fromJson(
                "{\"entries\":[{\"endSecond\":700,\"ret\":0.01,\"volumeRatio\":2.0,\"volume\":10.0}]}", LongView.class);
        Map<String, Double> f = old.add(1000, chatter(4, 4)).features(1000);
        assertThat(f.get("mentions60")).isEqualTo(4.0);
        assertThat(f.get("return30")).isCloseTo(0.01, within(1e-12));
    }

    private static Map<String, Double> bursts(double n) {
        return Map.of("return", 0.0, "volumeRatio", 1.0, "volume", 1.0, "bursts", n);
    }

    @Test
    void burstRatioIsNeutralUntilHalfAnHourOfHistory() {
        long end = 1_000_000L;
        LongView v = LongView.EMPTY;
        for (int k = 5; k >= 1; k--) v = v.add(end - k * 300L, bursts(2));
        v = v.add(end, bursts(50));
        assertThat(v.features(end).get("burstRatio")).isEqualTo(1.0);
    }

    @Test
    void burstRatioComparesWithTheHourBefore() {
        long end = 1_000_000L;
        LongView v = LongView.EMPTY;
        for (int k = 12; k >= 1; k--) v = v.add(end - k * 300L, bursts(k % 2 == 0 ? 4 : 2)); // mean 3 per window
        v = v.add(end, bursts(60));
        assertThat(v.features(end).get("burstRatio")).isCloseTo(20.0, within(1e-12));
    }

    @Test
    void burstRatioFloorsAQuietHourAtOneBurstPerWindow() {
        long end = 1_000_000L;
        LongView v = LongView.EMPTY;
        for (int k = 8; k >= 1; k--) v = v.add(end - k * 300L, bursts(0)); // 8 of 12 windows, none with bursts
        v = v.add(end, bursts(7));
        assertThat(v.features(end).get("burstRatio")).isCloseTo(7.0, within(1e-12));
    }
}
