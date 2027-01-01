package dev.pumpwatch.api.alerts;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class AlertPlannerTest {
    static final Instant T = Instant.parse("2026-01-01T00:00:00Z");

    @Test
    void cooldownSuppressesSameTickerUntilItExpires() {
        var pending = List.of(AlertServiceTest.flag(1, "GME", T.plusSeconds(60), 80),
                AlertServiceTest.flag(2, "GME", T.plus(Duration.ofMinutes(31)), 80));
        var plan = AlertPlanner.plan(pending, AlertProperties.ChannelFilter.NONE, Map.of("GME", T), 0, Duration.ofMinutes(30), 5);
        assertThat(plan.suppressed()).extracting(f -> f.id()).containsExactly(1L);
        assertThat(plan.singles()).extracting(f -> f.id()).containsExactly(2L);
    }

    @Test
    void anEscalationInsideTheCooldownStillGoesOut() {
        // the pipeline re-flags GME inside its own cooldown only because the score rose by its margin
        var pending = List.of(AlertServiceTest.flag(1, "GME", T.plusSeconds(60), 74),
                AlertServiceTest.flag(2, "GME", T.plusSeconds(120), 82),
                AlertServiceTest.flag(3, "GME", T.plusSeconds(180), 88));
        var plan = AlertPlanner.plan(pending, AlertProperties.ChannelFilter.NONE, Map.of("GME", T), Map.of("GME", 70.0),
                10, 0, Duration.ofMinutes(30), 5);
        assertThat(plan.suppressed()).extracting(f -> f.id()).containsExactly(1L, 3L); // 74 < 80, then 88 < 82 + 10
        assertThat(plan.singles()).extracting(f -> f.id()).containsExactly(2L);
        var off = AlertPlanner.plan(pending, AlertProperties.ChannelFilter.NONE, Map.of("GME", T), Map.of("GME", 70.0),
                Double.NaN, 0, Duration.ofMinutes(30), 5);
        assertThat(off.singles()).isEmpty();
    }

    @Test
    void anEscalationIsMeasuredFromTheNewestAlertNotTheHighest() {
        // 95 at T, then 62 once the cooldown ended at T+45m: an 80 five minutes later is 18 over the newest alert
        var pending = List.of(AlertServiceTest.flag(1, "GME", T.plus(Duration.ofMinutes(45)), 62),
                AlertServiceTest.flag(2, "GME", T.plus(Duration.ofMinutes(50)), 80));
        var plan = AlertPlanner.plan(pending, AlertProperties.ChannelFilter.NONE, Map.of("GME", T), Map.of("GME", 95.0),
                10, 0, Duration.ofMinutes(30), 5);
        assertThat(plan.singles()).extracting(f -> f.id()).containsExactly(1L, 2L);
    }

    @Test
    void flagsBeyondRateGoToDigestAndRecentSendsCount() {
        var pending = List.of(AlertServiceTest.flag(1, "A", T, 70), AlertServiceTest.flag(2, "B", T, 70),
                AlertServiceTest.flag(3, "C", T, 70));
        var plan = AlertPlanner.plan(pending, AlertProperties.ChannelFilter.NONE, Map.of(), 1, Duration.ofMinutes(30), 2);
        assertThat(plan.singles()).hasSize(1);
        assertThat(plan.digest()).hasSize(2);
    }

    @Test
    void filterSuppressesOtherTickersAndLowScores() {
        var filter = new AlertProperties.ChannelFilter(List.of("GME"), "75");
        var pending = List.of(AlertServiceTest.flag(1, "AMC", T, 90), AlertServiceTest.flag(2, "GME", T, 70),
                AlertServiceTest.flag(3, "GME", T.plusSeconds(1), 80));
        var plan = AlertPlanner.plan(pending, filter, Map.of(), 0, Duration.ofMinutes(30), 5);
        assertThat(plan.suppressed()).extracting(f -> f.id()).containsExactly(1L, 2L);
        assertThat(plan.singles()).extracting(f -> f.id()).containsExactly(3L);
        assertThat(plan.digest()).isEmpty();
    }

    @Test
    void filteredFlagStartsNoCooldownAndUsesNoRate() {
        var filter = new AlertProperties.ChannelFilter(List.of(), "75");
        var pending = List.of(AlertServiceTest.flag(1, "AAA", T, 70), AlertServiceTest.flag(2, "AAA", T.plusSeconds(60), 80),
                AlertServiceTest.flag(3, "BBB", T.plusSeconds(60), 90));
        var plan = AlertPlanner.plan(pending, filter, Map.of(), 0, Duration.ofMinutes(30), 1);
        assertThat(plan.singles()).extracting(f -> f.id()).containsExactly(2L);
        assertThat(plan.digest()).extracting(f -> f.id()).containsExactly(3L);
        assertThat(plan.suppressed()).extracting(f -> f.id()).containsExactly(1L);
    }
}
