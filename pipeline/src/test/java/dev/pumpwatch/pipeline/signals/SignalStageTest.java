package dev.pumpwatch.pipeline.signals;

import static org.assertj.core.api.Assertions.assertThat;

import dev.pumpwatch.common.DailyBar;
import dev.pumpwatch.common.Features;
import dev.pumpwatch.common.Json;
import dev.pumpwatch.common.OptionsActivity;
import dev.pumpwatch.common.SchemaVersions;
import dev.pumpwatch.common.Signal;
import dev.pumpwatch.common.Topics;
import dev.pumpwatch.pipeline.Fx;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.kafka.common.serialization.Serdes;
import org.apache.kafka.streams.StreamsBuilder;
import org.apache.kafka.streams.TopologyTestDriver;
import org.junit.jupiter.api.Test;

class SignalStageTest {
    private static final Instant T = Instant.parse("2026-03-03T15:30:00Z");

    @Test
    void everyInputReachesTheSignalsTopicKeyedByTicker() {
        StreamsBuilder b = new StreamsBuilder();
        SignalStage.build(b, SignalConfig.defaults());
        try (TopologyTestDriver d = Fx.driver(b.build())) {
            var s = Serdes.String().serializer();
            var bars = d.createInputTopic(Topics.DAILY_BARS, s, s);
            var ticks = d.createInputTopic(Topics.TICKS, s, s);
            var feats = d.createInputTopic(Topics.FEATURES, s, s);
            var opts = d.createInputTopic(Topics.OPTIONS_ACTIVITY, s, s);
            Instant mon = Instant.parse("2026-03-02T05:00:00Z");
            bars.pipeInput("ABC", Json.toJson(new DailyBar(SchemaVersions.DAILY_BAR, mon, T, "ABC", "2026-03-02", 1, 1, 1,
                    1.00, 1_000_000, "iex")));
            ticks.pipeInput("ABC", Fx.tick(T, "ABC", "1.30", 5000));
            feats.pipeInput("ABC", Json.toJson(new Features(SchemaVersions.FEATURES, T, T, "ABC", T.minusSeconds(300), T,
                    5, Map.of("organicCrowd", 9.0, "return60", 0.2), Set.of())));
            feats.pipeInput("ABC", Json.toJson(new Features(SchemaVersions.FEATURES, T, T, "ABC", T.minusSeconds(900), T,
                    15, Map.of("organicCrowd", 9.0, "return60", 0.2), Set.of()))); // not the 5 minute window
            opts.pipeInput("ABC", Json.toJson(new OptionsActivity(SchemaVersions.OPTIONS_ACTIVITY, T, T, "ABC", "opra",
                    6000, 500, 1000, 400, 1, 1, 0, 0, 10, List.of())));
            feats.pipeInput("ABC", "not json");
            var out = d.createOutputTopic(Topics.SIGNALS, Serdes.String().deserializer(), Serdes.String().deserializer())
                    .readKeyValuesToList();
            assertThat(out).extracting(kv -> kv.key).containsOnly("ABC");
            assertThat(out).extracting(kv -> Json.fromJson(kv.value, Signal.class).kind())
                    .containsExactly(Signal.RUN_UP_DAY, Signal.HYPE, Signal.UNUSUAL_OPTIONS);
        }
    }

    @Test
    void offBuildsNothing() {
        StreamsBuilder b = new StreamsBuilder();
        SignalStage.build(b, SignalConfig.off());
        assertThat(b.build().describe().subtopologies()).isEmpty();
    }
}
