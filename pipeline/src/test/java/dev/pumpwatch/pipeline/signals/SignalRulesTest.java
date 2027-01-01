package dev.pumpwatch.pipeline.signals;

import static org.assertj.core.api.Assertions.assertThat;

import dev.pumpwatch.common.DailyBar;
import dev.pumpwatch.common.Features;
import dev.pumpwatch.common.OptionsActivity;
import dev.pumpwatch.common.SchemaVersions;
import dev.pumpwatch.common.Signal;
import dev.pumpwatch.common.TickRecord;
import dev.pumpwatch.common.Validator;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

class SignalRulesTest {
    private static final SignalConfig C = SignalConfig.defaults();
    /** 10:30 New York on Monday 2 March 2026. */
    private static final Instant T = Instant.parse("2026-03-02T15:30:00Z");

    private static Features features(Instant end, Map<String, Double> values) {
        return new Features(SchemaVersions.FEATURES, end, end, "ABC", end.minusSeconds(300), end, 5, values, Set.of());
    }

    private static TickRecord tick(Instant at, String price, long size) {
        return new TickRecord(SchemaVersions.TICK, at, at, "ABC", new BigDecimal(price), size, "IEX");
    }

    private static DailyBar bar(String day, double close, long volume) {
        Instant t = LocalDate.parse(day).atStartOfDay(java.time.ZoneId.of("America/New_York")).toInstant();
        return new DailyBar(SchemaVersions.DAILY_BAR, t, T, "ABC", day, close, close, close, close, volume, "iex");
    }

    /** {@code n} sessions before 2026-03-02, oldest first, each closing at {@code close}. */
    private static SignalRules.State history(int n, double close, long volume) {
        var s = SignalRules.State.EMPTY;
        LocalDate d = LocalDate.parse("2026-03-02");
        List<LocalDate> days = new java.util.ArrayList<>();
        while (days.size() < n) {
            d = d.minusDays(1);
            if (d.getDayOfWeek().getValue() <= 5) days.add(0, d);
        }
        for (LocalDate day : days) s = SignalRules.onBar(s, bar(day.toString(), close, volume)).state();
        return s;
    }

    private static List<Signal> valid(List<Signal> signals) {
        signals.forEach(sig -> assertThat(Validator.validate(sig)).as(sig.toString()).isEmpty());
        return signals;
    }

    @Test
    void defaultsMatchTheSpringDefaults() {
        var bound = new Binder(new MapConfigurationPropertySource(Map.of())).bindOrCreate("pipeline.signals", SignalConfig.class);
        assertThat(bound).isEqualTo(SignalConfig.defaults());
        assertThat(SignalConfig.off().enabled()).isFalse();
    }

    @Test
    void aMemeRallyWithOrdinaryAccountsRaisesHypeOncePerCooldown() {
        Map<String, Double> v = Map.of("organicCrowd", 8.0, "return60", 0.14, "mentions60", 20.0, "dollarVolume", 1.0);
        var step = SignalRules.onFeatures(C, SignalRules.State.EMPTY, features(T, v));
        assertThat(valid(step.signals())).extracting(Signal::kind).containsExactly(Signal.HYPE);
        assertThat(step.signals().get(0).summary()).contains("8 organic posts").contains("14% rise");
        assertThat(step.signals().get(0).measures()).containsEntry("organicCrowd", 8.0);

        var again = SignalRules.onFeatures(C, step.state(), features(T.plus(Duration.ofMinutes(30)), v));
        assertThat(again.signals()).isEmpty();
        var later = SignalRules.onFeatures(C, again.state(), features(T.plus(Duration.ofMinutes(61)), v));
        assertThat(later.signals()).extracting(Signal::kind).containsExactly(Signal.HYPE);
    }

    @Test
    void chatterWithoutARiseOrARiseWithoutOrdinaryChatterIsNotHype() {
        var quiet = SignalRules.onFeatures(C, SignalRules.State.EMPTY,
                features(T, Map.of("organicCrowd", 12.0, "return60", 0.02)));
        var pushed = SignalRules.onFeatures(C, SignalRules.State.EMPTY,
                features(T, Map.of("organicCrowd", 2.0, "return60", 0.40)));
        assertThat(quiet.signals()).isEmpty();
        assertThat(pushed.signals()).isEmpty();
    }

    @Test
    void overlappingWindowsCannotMakeAQuietTickerPassTheDollarThreshold() {
        var state = SignalRules.State.EMPTY;
        var values = Map.of("volumeRatio60", 6.5, "dollarVolume", 20_000.0);
        // As the window hops, each observation still includes the same $20K.
        for (int i = 0; i < 5; i++) {
            var step = SignalRules.onFeatures(C, state, features(T.plusSeconds(i * 15L), values));
            assertThat(step.signals()).isEmpty();
            state = step.state();
        }
    }

    @Test
    void unusualVolumeNeedsTheStocksOwnPaceAndRealDollars() {
        var s = SignalRules.State.EMPTY;
        List<Signal> out = new java.util.ArrayList<>();
        for (int k = 0; k < 12; k++) { // an hour of 5 minute windows, $20K each = $240K
            var step = SignalRules.onFeatures(C, s, features(T.plusSeconds(300L * k),
                    Map.of("volumeRatio60", 6.5, "dollarVolume", 20_000.0, "return60", 0.03)));
            s = step.state();
            out.addAll(step.signals());
        }
        assertThat(valid(out)).extracting(Signal::kind).containsExactly(Signal.UNUSUAL_VOLUME);
        assertThat(out.get(0).summary()).contains("6.5x its usual pace").contains("$100K");
        assertThat(s.hour()).hasSize(12);

        var thin = SignalRules.onFeatures(C, SignalRules.State.EMPTY,
                features(T, Map.of("volumeRatio60", 40.0, "dollarVolume", 5_000.0)));
        assertThat(thin.signals()).as("a thin stock trading 40x its usual $ few hundred is not flow").isEmpty();
    }

    @Test
    void runUpsCompareWithTheCloseOneFiveAndTwentyOneSessionsBack() {
        var s = history(25, 1.00, 1_000_000);
        // yesterday closed at 1.40, so today at 1.70 is +21% on the day, +70% on the week and month
        s = SignalRules.onBar(s, bar("2026-02-27", 1.40, 1_000_000)).state();
        var step = SignalRules.onTick(C, s, tick(T, "1.70", 5000));
        assertThat(valid(step.signals())).extracting(Signal::kind)
                .containsExactly(Signal.RUN_UP_DAY, Signal.RUN_UP_WEEK, Signal.RUN_UP_MONTH);
        assertThat(step.signals().get(0).summary()).contains("Up 21% since the last close").contains("2026-02-27");
        assertThat(step.signals().get(1).measures()).containsEntry("sessionsBack", 5.0);

        var sameDay = SignalRules.onTick(C, step.state(), tick(T.plusSeconds(3600), "1.90", 5000));
        assertThat(sameDay.signals()).as("once per kind per day").isEmpty();
        var nextDay = SignalRules.onTick(C, sameDay.state(), tick(T.plus(Duration.ofDays(1)), "2.40", 5000));
        assertThat(nextDay.signals()).extracting(Signal::kind).contains(Signal.RUN_UP_DAY);
    }

    @Test
    void aSmallPrintCannotSetOffARunUpAndShortHistoryOnlyAllowsTheDay() {
        var s = history(3, 1.00, 1_000_000);
        assertThat(SignalRules.onTick(C, s, tick(T, "1.50", 100)).signals()).as("$150 odd lot").isEmpty();
        assertThat(SignalRules.onTick(C, s, tick(T, "1.50", 5000)).signals()).extracting(Signal::kind)
                .containsExactly(Signal.RUN_UP_DAY);
    }

    @Test
    void tradesBuildTheirOwnClosesWhenNoBarsArrive() {
        var s = SignalRules.State.EMPTY;
        Instant day0 = Instant.parse("2026-02-27T20:59:00Z"); // Friday close in New York
        s = SignalRules.onTick(C, s, tick(day0, "2.00", 5000)).state();
        var monday = SignalRules.onTick(C, s, tick(T, "2.40", 5000));
        assertThat(monday.signals()).extracting(Signal::kind).containsExactly(Signal.RUN_UP_DAY);
        assertThat(monday.state().days()).extracting(SignalRules.Day::day).containsExactly("2026-02-27", "2026-03-02");
    }

    @Test
    void anAfterHoursPrintDoesNotMoveTheClose() {
        var s = SignalRules.State.EMPTY;
        s = SignalRules.onTick(C, s, tick(Instant.parse("2026-02-27T20:59:00Z"), "2.00", 5000)).state(); // 15:59
        s = SignalRules.onTick(C, s, tick(Instant.parse("2026-02-27T23:30:00Z"), "2.30", 100)).state(); // 18:30
        var friday = s.days().getLast();
        assertThat(friday.close()).isEqualTo(2.00);
        assertThat(friday.high()).isEqualTo(2.30);
        // Monday at 2.40 is 20% over Friday's session close; against the evening print it read as 4%
        assertThat(SignalRules.onTick(C, s, tick(T, "2.40", 5000)).signals()).extracting(Signal::kind)
                .containsExactly(Signal.RUN_UP_DAY);
    }

    @Test
    void aDayFirstSeenAfterTheCloseHasNoCloseAndIsNotARunUpReference() {
        // the stage started in the evening: Friday's only print is a thin 18:30 trade
        var s = SignalRules.onTick(C, SignalRules.State.EMPTY,
                tick(Instant.parse("2026-02-27T23:30:00Z"), "1.00", 100)).state();
        assertThat(s.days().getLast().close()).isZero();
        assertThat(SignalRules.onTick(C, s, tick(T, "2.40", 5000)).signals()).extracting(Signal::kind)
                .doesNotContain(Signal.RUN_UP_DAY);
    }

    @Test
    void aBlockTradeIsLargeInDollarsAndAgainstANormalDay() {
        var s = history(10, 10.00, 2_000_000); // $20M a day
        var big = SignalRules.onTick(C, s, tick(T, "10.00", 60_000)); // $600K = 3% of a day
        assertThat(valid(big.signals())).extracting(Signal::kind).containsExactly(Signal.BLOCK_TRADE);
        assertThat(big.signals().get(0).summary()).contains("60,000 shares").contains("$600K").contains("3.0% of a normal day");

        var liquid = history(10, 10.00, 200_000_000); // $2B a day: $600K is a routine print
        assertThat(SignalRules.onTick(C, liquid, tick(T, "10.00", 60_000)).signals()).isEmpty();

        var unknown = SignalRules.onTick(C, SignalRules.State.EMPTY, tick(T, "10.00", 60_000));
        assertThat(unknown.signals()).as("no history: needs $1M").isEmpty();
        assertThat(SignalRules.onTick(C, SignalRules.State.EMPTY, tick(T, "10.00", 120_000)).signals())
                .extracting(Signal::kind).containsExactly(Signal.BLOCK_TRADE);
    }

    private static OptionsActivity options(long calls, long puts, long prevCalls, List<OptionsActivity.Contract> top) {
        return new OptionsActivity(SchemaVersions.OPTIONS_ACTIVITY, T, T, "ABC", "indicative", calls, puts, prevCalls,
                1000, calls * 50.0, puts * 50.0, 40_000, 30_000, 120, top);
    }

    @Test
    void unusualOptionsNamesEachReasonAndFiresOncePerDay() {
        var hot = new OptionsActivity.Contract("ABC260320C00005000", "call", 5.0, "2026-03-20", 4000, 800, 20_000, 1.2);
        var step = SignalRules.onOptions(C, SignalRules.State.EMPTY, options(9000, 1500, 2000, List.of(hot)));
        assertThat(valid(step.signals())).extracting(Signal::kind).containsExactly(Signal.UNUSUAL_OPTIONS);
        String summary = step.signals().get(0).summary();
        assertThat(summary).contains("9,000 calls traded, 4.5x the last session")
                .contains("2026-03-20 $5.00 call traded 4,000 against open interest of 800")
                .contains("calls outnumber puts 6.0 to 1").contains("15 minutes delayed");
        assertThat(step.signals().get(0).measures()).containsEntry("contractVolumeOverOi", 5.0);
        assertThat(SignalRules.onOptions(C, step.state(), options(9000, 1500, 2000, List.of(hot))).signals()).isEmpty();
    }

    @Test
    void ordinaryOptionsTradingIsQuiet() {
        var normal = new OptionsActivity.Contract("ABC260320C00005000", "call", 5.0, "2026-03-20", 900, 5000, 4500, 0.6);
        assertThat(SignalRules.onOptions(C, SignalRules.State.EMPTY, options(2500, 2000, 2200, List.of(normal))).signals())
                .isEmpty();
        assertThat(SignalRules.onOptions(C, SignalRules.State.EMPTY, options(300, 10, 50, List.of())).signals())
                .as("a few hundred calls is not unusual, however lopsided").isEmpty();
    }

    @Test
    void stateKeepsAtMostFortyDays() {
        var s = history(60, 1.0, 1000);
        assertThat(s.days()).hasSize(SignalRules.KEEP_DAYS);
        Map<String, Double> none = new HashMap<>();
        assertThat(SignalRules.onFeatures(C, s, features(T, none)).signals()).isEmpty();
    }

    @Test
    void hoppingWindowsCountEachDollarOnce() {
        // 5 minute windows every 15 seconds, as FeatureStage emits them: $25K per window is $300K in the hour
        var s = SignalRules.State.EMPTY;
        List<Signal> out = new java.util.ArrayList<>();
        for (int k = 0; k < 240; k++) {
            var step = SignalRules.onFeatures(C, s, features(T.plusSeconds(15L * k),
                    Map.of("volumeRatio60", 6.5, "dollarVolume", 25_000.0, "return60", 0.03)));
            s = step.state();
            out.addAll(step.signals());
        }
        var last = SignalRules.onFeatures(C, new SignalRules.State(s.days(), s.hour(), Map.of()), features(T.plusSeconds(15L * 240),
                Map.of("volumeRatio60", 6.5, "dollarVolume", 25_000.0, "return60", 0.03)));
        assertThat(last.signals()).hasSize(1);
        assertThat(last.signals().get(0).measures().get("dollarVolume60")).isEqualTo(300_000.0);

        var small = SignalRules.State.EMPTY; // $5K windows: $60K in the hour, under the $100K floor
        List<Signal> none = new java.util.ArrayList<>();
        for (int k = 0; k <= 240; k++) {
            var step = SignalRules.onFeatures(C, small, features(T.plusSeconds(15L * k),
                    Map.of("volumeRatio60", 6.5, "dollarVolume", 5_000.0, "return60", 0.03)));
            small = step.state();
            none.addAll(step.signals());
        }
        assertThat(none).as("$60K an hour must not pass a $100K floor").isEmpty();
    }

    @Test
    void aDumpAfterARunUpIsSignalledOnlyWhenSwitchedOn() {
        var s = SignalRules.onBar(history(25, 1.00, 1_000_000), bar("2026-02-27", 2.00, 1_000_000)).state();
        s = SignalRules.onTick(C.withDump(), s, tick(T, "3.20", 5000)).state(); // +60% on the day: today's high
        var dumped = SignalRules.onTick(C.withDump(), s, tick(T.plusSeconds(1800), "2.30", 5000)); // 28% below it
        assertThat(valid(dumped.signals())).extracting(Signal::kind).containsExactly(Signal.DUMP);
        assertThat(dumped.signals().get(0).summary()).contains("Down 28% from today's high of $3.20")
                .contains("rising 60% from the last close");
        assertThat(SignalRules.onTick(C, s, tick(T.plusSeconds(1800), "2.30", 5000)).signals())
                .as("off by default").isEmpty();
        var again = SignalRules.onTick(C.withDump(), dumped.state(), tick(T.plusSeconds(2400), "2.00", 5000));
        assertThat(again.signals()).as("once a day").isEmpty();
    }

    @Test
    void aFallWithoutARunUpOrAShallowPullbackIsNotADump() {
        var s = SignalRules.onBar(history(25, 1.00, 1_000_000), bar("2026-02-27", 2.00, 1_000_000)).state();
        var flat = SignalRules.onTick(C.withDump(), s, tick(T, "2.10", 5000)).state(); // +5%: no run-up
        assertThat(SignalRules.onTick(C.withDump(), flat, tick(T.plusSeconds(600), "1.40", 5000)).signals())
                .extracting(Signal::kind).doesNotContain(Signal.DUMP);
        var up = SignalRules.onTick(C.withDump(), s, tick(T, "3.20", 5000)).state();
        assertThat(SignalRules.onTick(C.withDump(), up, tick(T.plusSeconds(600), "2.80", 5000)).signals())
                .as("12% off the high is a pullback").extracting(Signal::kind).doesNotContain(Signal.DUMP);
    }
}
