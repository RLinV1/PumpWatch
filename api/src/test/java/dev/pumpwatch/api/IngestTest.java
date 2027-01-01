package dev.pumpwatch.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import dev.pumpwatch.common.Flag;
import dev.pumpwatch.common.FlagOutcome;
import dev.pumpwatch.common.Headers;
import dev.pumpwatch.common.Json;
import dev.pumpwatch.common.SchemaVersions;
import dev.pumpwatch.common.Signal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;

class IngestTest {
    static final Instant T = Instant.parse("2026-01-01T00:00:00Z");
    ReadRepository repo = mock(ReadRepository.class);
    Ingest ingest = new Ingest(repo);

    static Flag flag() {
        var e = new Flag.Evidence(70, "rules-1", List.of(), 5, 2, new Flag.CatalystCheck(false, T, T, List.of()));
        return new Flag(SchemaVersions.FLAG, T, T, "GME", T, e);
    }

    @Test
    void runIdComesFromHeaderThenTopicThenLive() {
        assertThat(RunIds.of("flags", null)).isEqualTo("live");
        assertThat(RunIds.of("scores", "")).isEqualTo("live");
        assertThat(RunIds.of("replay.abc-1.flags", null)).isEqualTo("abc-1");
        assertThat(RunIds.of("flags", "xyz")).isEqualTo("xyz"); // replayed into a live topic
    }

    @Test
    void liveTopicIsLive_replayTopicIsNot() {
        ingest.handle(new ConsumerRecord<>("flags", 0, 1L, "GME", Json.toJson(flag())));
        verify(repo).saveFlag(eq("live"), eq("flags"), eq(0), eq(1L), any());
        ingest.handle(new ConsumerRecord<>("replay.run-9.flags", 0, 1L, "GME", Json.toJson(flag())));
        verify(repo).saveFlag(eq("run-9"), eq("replay.run-9.flags"), eq(0), eq(1L), any());
    }

    @Test
    void replayHeaderOnALiveTopicIsNotLive() {
        var r = new ConsumerRecord<>("flags", 0, 2L, "GME", Json.toJson(flag()));
        r.headers().add(Headers.RUN_ID, "run-9".getBytes(StandardCharsets.UTF_8));
        ingest.handle(r);
        verify(repo).saveFlag(eq("run-9"), eq("flags"), eq(0), eq(2L), any());
        verify(repo, never()).saveFlag(eq("live"), any(), anyInt(), anyLong(), any());
    }

    @Test
    void rawTextAndAuthorFieldsInAPayloadAreNeverStored() {
        String json = Json.toJson(flag()).replaceFirst("\\{", "{\"text\":\"RAW POST\",\"authorId\":\"someone\",");
        ingest.handle(new ConsumerRecord<>("flags", 0, 3L, "GME", json));
        var saved = ArgumentCaptor.forClass(Flag.class);
        verify(repo).saveFlag(eq("live"), eq("flags"), eq(0), eq(3L), saved.capture());
        String stored = Json.toJson(saved.getValue().evidence());
        assertThat(stored).doesNotContain("RAW POST").doesNotContain("someone").doesNotContain("authorId");
    }

    @Test
    void nullPayloadsAreSkippedAndTheBatchContinues() {
        ingest.onRecords(List.of(
                new ConsumerRecord<>("scores", 0, 1L, "GME", "null"),
                new ConsumerRecord<>("flags", 0, 2L, "GME", "null"),
                new ConsumerRecord<>("flags", 0, 3L, "GME", null),
                new ConsumerRecord<>("flags", 0, 4L, "GME", Json.toJson(flag()))));
        verify(repo).saveFlag(eq("live"), eq("flags"), eq(0), eq(4L), any());
        verify(repo, never()).saveScore(any(), any(), anyInt(), anyLong(), any());
    }

    @Test
    void nullRunHeaderIsAbsent() {
        var r = new ConsumerRecord<>("replay.run-9.flags", 0, 7L, "GME", Json.toJson(flag()));
        r.headers().add(Headers.RUN_ID, null);
        ingest.handle(r);
        verify(repo).saveFlag(eq("run-9"), eq("replay.run-9.flags"), eq(0), eq(7L), any());
    }

    @Test
    void databaseFailuresStillPropagateForRetry() {
        doThrow(new DataAccessResourceFailureException("database unavailable"))
                .when(repo).saveFlag(any(), any(), anyInt(), anyLong(), any());
        assertThatThrownBy(() -> ingest.handle(new ConsumerRecord<>("flags", 0, 8L, "GME", Json.toJson(flag()))))
                .isInstanceOf(DataAccessResourceFailureException.class);
    }

    @Test
    void aRecordTheDatabaseRejectsIsSkippedSoThePartitionKeepsMoving() {
        doThrow(new DataIntegrityViolationException("invalid byte sequence for encoding UTF8: 0x00"))
                .when(repo).saveFlag(any(), any(), anyInt(), anyLong(), any());
        ingest.handle(new ConsumerRecord<>("flags", 0, 9L, "GME", Json.toJson(flag())));
        verify(repo).saveFlag(eq("live"), eq("flags"), eq(0), eq(9L), any());
    }

    @Test
    void invalidAndUnparseableRecordsAreSkipped() {
        ingest.handle(new ConsumerRecord<>("flags", 0, 4L, "GME", "not json"));
        ingest.handle(new ConsumerRecord<>("flags", 0, 5L, "GME", Json.toJson(flag()).replace("GME", "gme")));
        ingest.handle(new ConsumerRecord<>("flags", 0, 6L, "GME", Json.toJson(flag())) {{
            headers().add(Headers.RUN_ID, "bad/id".getBytes(StandardCharsets.UTF_8));
        }});
        verify(repo, never()).saveFlag(any(), any(), anyInt(), anyLong(), any());
    }

    @Test
    void signalsAreStoredLiveAndPerReplayRunAndInvalidOnesSkipped() {
        var g = new Signal(SchemaVersions.SIGNAL, T, T, "GME", Signal.HYPE, "12 ordinary accounts, up 14%",
                Map.of("organicCrowd", 12.0));
        ingest.handle(new ConsumerRecord<>("signals", 0, 5L, "GME", Json.toJson(g)));
        verify(repo).saveSignal(eq("live"), eq("signals"), eq(0), eq(5L), any());
        ingest.handle(new ConsumerRecord<>("replay.run-9.signals", 1, 6L, "GME", Json.toJson(g)));
        verify(repo).saveSignal(eq("run-9"), eq("replay.run-9.signals"), eq(1), eq(6L), any());
        var bad = new Signal(SchemaVersions.SIGNAL, T, T, "GME", "moon", "x", Map.of());
        ingest.handle(new ConsumerRecord<>("signals", 0, 7L, "GME", Json.toJson(bad)));
        verify(repo, never()).saveSignal(any(), any(), anyInt(), eq(7L), any());
        verify(repo, never()).saveFlag(any(), any(), anyInt(), anyLong(), any());
    }

    @Test
    void flagOutcomesAreStoredLiveAndPerReplayRunAndInvalidOnesSkipped() {
        var o = new FlagOutcome(FlagOutcome.VERSION, T.plusSeconds(3600), "GME", T, 60, 72, "rules-1", 10, 7.4, -0.26,
                0.05, -0.295, true, false);
        ingest.handle(new ConsumerRecord<>("flag-outcomes", 0, 5L, "GME", Json.toJson(o)));
        verify(repo).saveOutcome(eq("live"), eq("flag-outcomes"), eq(0), eq(5L), any());
        ingest.handle(new ConsumerRecord<>("replay.run-9.flag-outcomes", 1, 6L, "GME", Json.toJson(o)));
        verify(repo).saveOutcome(eq("run-9"), eq("replay.run-9.flag-outcomes"), eq(1), eq(6L), any());
        var bad = new FlagOutcome(FlagOutcome.VERSION, T, "GME", T, 45, 72, "rules-1", 0, 7.4, -0.26, 0.05, -0.295,
                true, false); // no such horizon, and no price at the flag
        ingest.handle(new ConsumerRecord<>("flag-outcomes", 0, 7L, "GME", Json.toJson(bad)));
        verify(repo, never()).saveOutcome(any(), any(), anyInt(), eq(7L), any());
        verify(repo, never()).saveFlag(any(), any(), anyInt(), anyLong(), any());
    }

    @Test
    void sourceHealthIsStoredAndBadReportsAreSkipped() {
        var ok = new dev.pumpwatch.common.SourceHealth(1, T, T, "alpaca-news", true, null);
        ingest.handle(new ConsumerRecord<>("source-health", 0, 1L, "alpaca-news", Json.toJson(ok)));
        verify(repo).saveSourceHealth(ok);
        var bad = new dev.pumpwatch.common.SourceHealth(1, T, T, "<script>", true, null);
        ingest.handle(new ConsumerRecord<>("source-health", 0, 2L, "x", Json.toJson(bad)));
        ingest.handle(new ConsumerRecord<>("source-health", 0, 3L, "x", "not json"));
        ingest.handle(new ConsumerRecord<>("replay.run-1.source-health", 0, 4L, "x", Json.toJson(ok)));
        var future = new dev.pumpwatch.common.SourceHealth(1, Instant.now().plus(java.time.Duration.ofDays(1)), T,
                "alpaca-news", true, null); // a clock far ahead must not freeze the stored status
        ingest.handle(new ConsumerRecord<>("source-health", 0, 5L, "alpaca-news", Json.toJson(future)));
        verify(repo, org.mockito.Mockito.times(1)).saveSourceHealth(any());
        verify(repo, never()).saveFlag(any(), any(), anyInt(), anyLong(), any());
    }

    @Test
    void sourceHealthWithAnImpossibleDateOrOneTheDatabaseRefusesIsSkipped() {
        var ancient = new dev.pumpwatch.common.SourceHealth(1, Instant.parse("-5000-01-01T00:00:00Z"), T,
                "alpaca-news", true, null);
        ingest.handle(new ConsumerRecord<>("source-health", 0, 1L, "alpaca-news", Json.toJson(ancient)));
        var farSpell = new dev.pumpwatch.common.SourceHealth(1, T, T, "alpaca-news", false,
                Instant.parse("+300000-01-01T00:00:00Z"));
        ingest.handle(new ConsumerRecord<>("source-health", 0, 2L, "alpaca-news", Json.toJson(farSpell)));
        verify(repo, never()).saveSourceHealth(any());
        doThrow(new DataIntegrityViolationException("date/time field value out of range"))
                .when(repo).saveSourceHealth(any());
        var ok = new dev.pumpwatch.common.SourceHealth(1, T, T, "alpaca-news", false, T.minusSeconds(60));
        ingest.handle(new ConsumerRecord<>("source-health", 0, 3L, "alpaca-news", Json.toJson(ok))); // no throw
        verify(repo).saveSourceHealth(ok);
    }

    @Test
    void scoresFlagsSignalsAndOutcomesDatedAheadOfThisClockAreSkipped() {
        Instant ahead = Instant.now().plus(java.time.Duration.ofDays(2));
        var e = new Flag.Evidence(70, "rules-1", List.of(), 5, 2, new Flag.CatalystCheck(false, ahead, ahead, List.of()));
        var f = new Flag(SchemaVersions.FLAG, ahead, ahead, "GME", ahead, e);
        ingest.handle(new ConsumerRecord<>("flags", 0, 1L, "GME", Json.toJson(f)));
        var g = new Signal(SchemaVersions.SIGNAL, ahead, ahead, "GME", Signal.HYPE, "x", Map.of());
        ingest.handle(new ConsumerRecord<>("signals", 0, 2L, "GME", Json.toJson(g)));
        verify(repo, never()).saveFlag(any(), any(), anyInt(), anyLong(), any());
        verify(repo, never()).saveSignal(any(), any(), anyInt(), anyLong(), any());
        Instant soon = Instant.now().plusSeconds(60); // inside the allowed skew
        var near = new Flag(SchemaVersions.FLAG, soon, soon, "GME", soon,
                new Flag.Evidence(70, "rules-1", List.of(), 5, 2, new Flag.CatalystCheck(false, soon, soon, List.of())));
        ingest.handle(new ConsumerRecord<>("flags", 0, 3L, "GME", Json.toJson(near)));
        verify(repo).saveFlag(eq("live"), eq("flags"), eq(0), eq(3L), any());
    }
}
