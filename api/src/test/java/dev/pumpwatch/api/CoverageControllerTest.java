package dev.pumpwatch.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.pumpwatch.api.CoverageController.State;
import dev.pumpwatch.api.ReadRepository.SourceHealthRow;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class CoverageControllerTest {
    static final Instant NOW = Instant.parse("2026-01-06T15:00:00Z");

    private Map<String, CoverageController.SourceCoverage> read(List<SourceHealthRow> rows, List<String> expected) {
        ReadRepository repo = mock(ReadRepository.class);
        when(repo.sourceHealth()).thenReturn(rows);
        var c = new CoverageController(repo, expected, Clock.fixed(NOW, ZoneOffset.UTC));
        var data = c.coverage().data();
        assertThat(data.asOf()).isEqualTo(NOW);
        return data.sources().stream().collect(Collectors.toMap(CoverageController.SourceCoverage::source, s -> s));
    }

    @Test
    void eachStateIsTold() {
        var out = read(List.of(
                new SourceHealthRow("alpaca", true, null, NOW.minusSeconds(5)),
                new SourceHealthRow("bluesky", false, NOW.minusSeconds(300), NOW.minusSeconds(5)),
                new SourceHealthRow("sec", true, null, NOW.minusSeconds(600))), List.of("alpaca", "bluesky", "sec", "rss"));
        assertThat(out.get("alpaca").state()).isEqualTo(State.reporting);
        assertThat(out.get("alpaca").unhealthySince()).isNull();
        assertThat(out.get("bluesky").state()).isEqualTo(State.unhealthy);
        assertThat(out.get("bluesky").unhealthySince()).isEqualTo(NOW.minusSeconds(300));
        assertThat(out.get("sec").state()).isEqualTo(State.delayed); // a stopped heartbeat
        assertThat(out.get("rss").state()).isEqualTo(State.awaiting);
        assertThat(out.get("finnhub").state()).isEqualTo(State.off);
        assertThat(out.get("finnhub").lastReportAt()).isNull();
    }

    @Test
    void aRecoveredFeedReadsAsReportingAndAnUnknownReportingSourceIsListed() {
        var out = read(List.of(new SourceHealthRow("bluesky", true, null, NOW.minusSeconds(1)),
                new SourceHealthRow("custom-feed", true, null, NOW.minusSeconds(1))), List.of());
        assertThat(out.get("bluesky").state()).isEqualTo(State.reporting);
        assertThat(out.get("custom-feed").state()).isEqualTo(State.reporting);
        assertThat(out.get("alpaca").state()).isEqualTo(State.off);
    }
}
