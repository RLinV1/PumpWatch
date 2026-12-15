package dev.pumpwatch.pipeline.features;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.pumpwatch.common.Json;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

class AggSerdeTest {
    static Agg full() {
        Agg a = Agg.mention(1_000, "alice", true, 42L, true, 3)
                .merge(Agg.mention(2_000, "bob", false, -7L, false, 0))
                .merge(Agg.trade(3_250, 10.5, 100))
                .merge(Agg.trade(3_250, 10.75, 50))
                .merge(Agg.trade(4_999, 11.125, 7));
        a = a.closePane().merge(Agg.trade(5_001, 9.0, 1)); // a burst counted and a print still open
        Cat c = new Cat(900, Cat.FILING, "sec", List.of("8.01", "2.02"));
        return new Agg(a.mentions(), a.authors(), a.newAccounts(), a.hashes(), a.trades(), a.volume(), a.dollarMicros(),
                a.secs(), a.ms(), List.of(c, new Cat(950, Cat.NEWS, null, List.of())), a.scoredPosts(), a.promoPosts(),
                a.campaignMentions(), a.prints(), a.bursts());
    }

    @Test
    void everyFieldRoundTrips() {
        Agg a = full();
        assertThat(a.bursts()).isEqualTo(1);
        assertThat(a.prints()).isNotEmpty();
        Agg back = AggSerde.read(AggSerde.write(a));
        assertThat(back).isEqualTo(a);
        assertThat(AggSerde.read(AggSerde.write(Agg.EMPTY))).isEqualTo(Agg.EMPTY);
    }

    @Test
    void theFormatCoversEveryRecordComponent() {
        // a new Agg field must be written by AggSerde (and get a new format version), or it is lost between panes
        assertThat(Agg.class.getRecordComponents()).hasSize(AggSerde.FIELDS);
    }

    @Test
    void valuesStoredAsJsonByEarlierVersionsStillRead() {
        Agg a = full();
        assertThat(AggSerde.read(Json.toJson(a).getBytes(StandardCharsets.UTF_8))).isEqualTo(a);
    }

    @Test
    void binaryIsSmallerThanJsonForAWindowOfTrades() {
        Agg w = Agg.EMPTY;
        for (int s = 0; s < 1800; s++) w = w.merge(Agg.trade(1_767_225_600_000L + s * 1000L + 137, 10 + s / 1000.0, 100));
        assertThat(AggSerde.write(w).length).isLessThan(Json.toJson(w).length());
    }

    @Test
    void anUnknownVersionIsRefused() {
        assertThatThrownBy(() -> AggSerde.read(new byte[] {9, 0, 0})).isInstanceOf(IllegalArgumentException.class);
    }
}
