package dev.pumpwatch.pipeline.outcome;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import dev.pumpwatch.common.Flag;
import dev.pumpwatch.common.FlagOutcome;
import dev.pumpwatch.common.Json;
import dev.pumpwatch.common.Topics;
import dev.pumpwatch.pipeline.Fx;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.apache.kafka.common.serialization.Serdes;
import org.apache.kafka.streams.StreamsBuilder;
import org.apache.kafka.streams.TestInputTopic;
import org.apache.kafka.streams.TopologyTestDriver;
import org.junit.jupiter.api.Test;

class OutcomeStageTest {
    private static final Instant T = Instant.parse("2026-03-02T15:00:00Z");

    private static String flag(Instant at, String ticker) {
        return Json.toJson(new Flag(1, at, at, ticker, at,
                new Flag.Evidence(72, "rules-v1", List.of(), 10, 100,
                        new Flag.CatalystCheck(false, at.minus(Duration.ofHours(1)), at, List.of()))));
    }

    private List<FlagOutcome> run(Object[][] events) {
        StreamsBuilder b = new StreamsBuilder();
        OutcomeStage.build(b);
        try (TopologyTestDriver d = Fx.driver(b.build())) {
            var s = Serdes.String().serializer();
            TestInputTopic<String, String> flags = d.createInputTopic(Topics.FLAGS, s, s);
            TestInputTopic<String, String> ticks = d.createInputTopic(Topics.TICKS, s, s);
            for (Object[] e : events) {
                if (e[0].equals("flag")) flags.pipeInput((String) e[1], flag((Instant) e[2], (String) e[1]));
                else if (e[0].equals("beat")) ticks.pipeInput((String) e[1],
                        Json.toJson(dev.pumpwatch.common.TickRecord.heartbeat((Instant) e[2], (String) e[1])));
                else ticks.pipeInput((String) e[1], Fx.tick((Instant) e[2], (String) e[1], (String) e[3], 100));
            }
            return d.createOutputTopic(Topics.FLAG_OUTCOMES, Serdes.String().deserializer(),
                    Serdes.String().deserializer()).readValuesToList().stream()
                    .map(v -> Json.fromJson(v, FlagOutcome.class)).toList();
        }
    }

    private static Instant after(Duration d) {
        return T.plus(d);
    }

    @Test
    void aPumpThatDumpsIsReportedAtEachHorizon() {
        var out = run(new Object[][] {
                {"tick", "PUMP", T.minusSeconds(60), "2.00"},
                {"flag", "PUMP", T},
                {"tick", "PUMP", after(Duration.ofMinutes(30)), "3.00"},
                {"tick", "PUMP", after(Duration.ofMinutes(61)), "2.80"},
                {"tick", "PUMP", after(Duration.ofHours(30)), "1.50"},
                {"tick", "PUMP", after(Duration.ofDays(6)), "1.20"},
                {"tick", "PUMP", after(Duration.ofDays(7)), "1.00"}});
        assertThat(out).extracting(FlagOutcome::horizonMinutes).containsExactly(60, 1440, 7200);
        FlagOutcome hour = out.get(0), day = out.get(1), week = out.get(2);
        assertThat(hour.priceAtFlag()).isEqualTo(2.0);
        assertThat(hour.returnAtHorizon()).isCloseTo(0.4, within(1e-9));
        assertThat(hour.peakReturn()).isCloseTo(0.5, within(1e-9));
        assertThat(hour.dumped()).isFalse();
        assertThat(day.drawdownFromPeak()).isCloseTo(-0.5, within(1e-9));
        assertThat(day.dumped()).isTrue();
        assertThat(week.priceAtHorizon()).isEqualTo(1.2); // the first trade after 5 days, not a later one
        assertThat(week.score()).isEqualTo(72);
    }

    @Test
    void aMoveThatHoldsIsNotADump() {
        var out = run(new Object[][] {
                {"tick", "NEWS", T.minusSeconds(60), "10.00"},
                {"flag", "NEWS", T},
                {"tick", "NEWS", after(Duration.ofHours(2)), "12.00"},
                {"tick", "NEWS", after(Duration.ofDays(2)), "11.50"},
                {"tick", "NEWS", after(Duration.ofDays(6)), "11.80"}});
        assertThat(out).hasSize(3).noneMatch(FlagOutcome::dumped);
    }

    @Test
    void aFlagWithNoEarlierTradeStartsFromTheFirstTradeAfterIt() {
        var out = run(new Object[][] {
                {"flag", "NEW", T},
                {"tick", "NEW", after(Duration.ofMinutes(5)), "4.00"},
                {"tick", "NEW", after(Duration.ofMinutes(70)), "5.00"}});
        assertThat(out).singleElement().satisfies(o -> {
            assertThat(o.priceAtFlag()).isEqualTo(4.0);
            assertThat(o.returnAtHorizon()).isCloseTo(0.25, within(1e-9));
        });
    }

    @Test
    void aDelayedFlagUsesTheLastTradeAtTheFlagAndKeepsThePeakAlreadySeen() {
        var out = run(new Object[][] {
                {"tick", "PUMP", T.minusSeconds(15), "2.00"},
                {"tick", "PUMP", T.plusSeconds(10), "4.00"},
                {"tick", "PUMP", T.plusSeconds(30), "3.00"},
                {"flag", "PUMP", T},
                {"tick", "PUMP", after(Duration.ofHours(1)), "2.50"}});
        assertThat(out).singleElement().satisfies(o -> {
            assertThat(o.priceAtFlag()).isEqualTo(2.0);
            assertThat(o.peakReturn()).isEqualTo(1.0);
            assertThat(o.drawdownFromPeak()).isEqualTo(-0.375);
            assertThat(o.dumped()).isTrue();
        });
    }

    @Test
    void aDelayedFlagWithoutAnEarlierTradeUsesTheFirstTradeAfterIt() {
        var out = run(new Object[][] {
                {"tick", "NEW", T.plusSeconds(10), "2.00"},
                {"tick", "NEW", T.plusSeconds(30), "4.00"},
                {"flag", "NEW", T},
                {"tick", "NEW", after(Duration.ofHours(1)), "3.00"}});
        assertThat(out).singleElement().satisfies(o -> {
            assertThat(o.priceAtFlag()).isEqualTo(2.0);
            assertThat(o.peakReturn()).isEqualTo(1.0);
        });
    }

    @Test
    void tickersAreFollowedSeparately() {
        var out = run(new Object[][] {
                {"tick", "AAA", T.minusSeconds(60), "1.00"},
                {"flag", "AAA", T},
                {"tick", "BBB", after(Duration.ofHours(2)), "9.00"}});
        assertThat(out).isEmpty();
    }

    @Test
    void aTickerThatStopsTradingStillGetsItsOutcomesAtItsLastPrice() {
        // HALT trades up to 3.00 and is suspended; only another ticker's trades move the stream on
        var out = run(new Object[][] {
                {"tick", "HALT", T.minusSeconds(60), "2.00"},
                {"flag", "HALT", T},
                {"tick", "HALT", after(Duration.ofMinutes(20)), "3.00"},
                {"tick", "OTHER", after(Duration.ofDays(3)), "5.00"},
                {"tick", "OTHER", after(Duration.ofDays(6)), "5.00"}});
        assertThat(out).extracting(FlagOutcome::horizonMinutes).containsExactly(60, 1440, 7200);
        assertThat(out).allSatisfy(o -> {
            assertThat(o.ticker()).isEqualTo("HALT");
            assertThat(o.noTradeAtHorizon()).isTrue();
            assertThat(o.priceAtHorizon()).isEqualTo(3.0);
            assertThat(o.returnAtHorizon()).isCloseTo(0.5, within(1e-9));
        });
        assertThat(out.get(0).eventTime()).isEqualTo(after(Duration.ofHours(1)));
    }

    @Test
    void aHaltedTickerAloneOnItsPartitionIsClosedByItsOwnHeartbeats() {
        // the connector's hourly heartbeat is the only record on the partition after the halt
        var events = new java.util.ArrayList<Object[]>(List.of(new Object[][] {
                {"tick", "HALT", T.minusSeconds(60), "2.00"},
                {"flag", "HALT", T},
                {"tick", "HALT", after(Duration.ofMinutes(20)), "3.00"}}));
        for (int h = 1; h <= 6 * 24; h++) events.add(new Object[] {"beat", "HALT", after(Duration.ofHours(h))});
        var out = run(events.toArray(new Object[0][]));
        assertThat(out).extracting(FlagOutcome::horizonMinutes).containsExactly(60, 1440, 7200);
        assertThat(out).allSatisfy(o -> assertThat(o.priceAtHorizon()).isEqualTo(3.0));
    }

    @Test
    void aLongWeekendIsNotAHalt() {
        // Friday's flag; the stock's next trade is Tuesday, three and a half days later: measured at that trade
        var out = run(new Object[][] {
                {"tick", "WKND", T.minusSeconds(60), "2.00"},
                {"flag", "WKND", T},
                {"tick", "OTHER", after(Duration.ofHours(84)), "5.00"},
                {"tick", "WKND", after(Duration.ofHours(85)), "2.50"}});
        assertThat(out).extracting(FlagOutcome::horizonMinutes).containsExactly(60, 1440);
        assertThat(out).noneMatch(FlagOutcome::noTradeAtHorizon).allSatisfy(o -> assertThat(o.priceAtHorizon()).isEqualTo(2.5));
    }

    @Test
    void pastTheCapTheFlagWithFewestHorizonsLeftGoesFirst() {
        var open = new java.util.ArrayList<OutcomeStage.Open>();
        open.add(new OutcomeStage.Open(1, 70, "m", 1, 1, 1));
        open.add(new OutcomeStage.Open(2, 70, "m", 1, 1, 2)); // only its 5 day outcome is left
        open.add(new OutcomeStage.Open(3, 70, "m", 1, 1, 2));
        open.add(new OutcomeStage.Open(4, 70, "m", 1, 1, 0));
        assertThat(OutcomeStage.evictable(open)).isEqualTo(1);
    }

    @Test
    void aFlagHoursLateAfterAnOutageIsStillMeasured() {
        // the ticks caught up first; the flag arrives three hours after it was raised
        var out = run(new Object[][] {
                {"tick", "LATE", T.minusSeconds(120), "2.00"},
                {"tick", "LATE", after(Duration.ofMinutes(20)), "4.00"},
                {"tick", "LATE", after(Duration.ofMinutes(50)), "3.50"},
                {"tick", "LATE", after(Duration.ofMinutes(61)), "3.00"},
                {"tick", "LATE", after(Duration.ofMinutes(62)), "2.90"},
                {"tick", "LATE", after(Duration.ofHours(3)), "2.00"},
                {"flag", "LATE", T},
                {"tick", "LATE", after(Duration.ofHours(25)), "1.00"}});
        assertThat(out).extracting(FlagOutcome::horizonMinutes).containsExactly(60, 1440);
        FlagOutcome hour = out.get(0), day = out.get(1);
        assertThat(hour.priceAtFlag()).isEqualTo(2.0);
        assertThat(hour.priceAtHorizon()).isEqualTo(3.0);
        assertThat(hour.eventTime()).isEqualTo(after(Duration.ofMinutes(61)));
        assertThat(hour.peakReturn()).isCloseTo(1.0, within(1e-9));
        assertThat(day.priceAtHorizon()).isEqualTo(1.0);
        assertThat(day.drawdownFromPeak()).isCloseTo(-0.75, within(1e-9));
        assertThat(day.dumped()).isTrue();
    }

    @Test
    void aLateFlagForATickerThatWentQuietIsMeasuredWhileOtherTickersMoveTheStreamOn() {
        // HALT trades ten minutes past its flag and stops; OTHER carries the partition's stream time 90 minutes on
        // before the flag arrives, so HALT's trade-by-trade history has expired but its minute summary has not
        var out = run(new Object[][] {
                {"tick", "HALT", T.minusSeconds(60), "2.00"},
                {"tick", "HALT", after(Duration.ofMinutes(10)), "3.00"},
                {"tick", "OTHER", after(Duration.ofMinutes(90)), "5.00"},
                {"flag", "HALT", T},
                {"tick", "OTHER", after(Duration.ofDays(3)), "5.00"},
                {"tick", "OTHER", after(Duration.ofDays(6)), "5.00"}});
        assertThat(out).extracting(FlagOutcome::horizonMinutes).containsExactly(60, 1440, 7200);
        assertThat(out).allSatisfy(o -> {
            assertThat(o.ticker()).isEqualTo("HALT");
            assertThat(o.priceAtFlag()).isEqualTo(2.0);
            assertThat(o.priceAtHorizon()).isEqualTo(3.0);
        });
    }

    @Test
    void aFlagLaterThanTheMinuteHistoryIsDropped() {
        var out = run(new Object[][] {
                {"tick", "OLD", T.minusSeconds(60), "2.00"},
                {"tick", "OLD", after(Duration.ofDays(4)), "2.00"},
                {"flag", "OLD", T},
                {"tick", "OLD", after(Duration.ofDays(6)), "1.00"}});
        assertThat(out).isEmpty();
    }

    @Test
    void theMinuteSummaryKeepsTheFirstHighestAndLastTradeInAnyOrder() {
        var m = OutcomeStage.Minute.of(30_000, 2).with(10_000, 1).with(50_000, 3).with(20_000, 5);
        assertThat(m).isEqualTo(new OutcomeStage.Minute(10_000, 1, 5, 50_000, 3));
        assertThat(OutcomeStage.Minute.decode(m.encode())).isEqualTo(m);
    }
}
