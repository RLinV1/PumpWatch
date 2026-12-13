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
        assertThat(v.entries()).allMatch(e -> e.endSecond() >= 39 * 15L - 11 * 300L);
    }
}
