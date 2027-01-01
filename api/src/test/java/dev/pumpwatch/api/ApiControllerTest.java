package dev.pumpwatch.api;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.pumpwatch.api.Views.FlagView;
import dev.pumpwatch.api.Views.ScoreView;
import dev.pumpwatch.api.Views.SignalView;
import dev.pumpwatch.common.Flag;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(ApiController.class)
@Import({RateLimitFilter.class, WebConfig.class})
@org.springframework.boot.context.properties.EnableConfigurationProperties(ApiProperties.class)
// burst above the request count of this class, so tests do not depend on their order (RateLimitTest covers the limit)
@TestPropertySource(properties = {"api.allowed-origins=https://pumpwatch.example", "api.burst=100"})
class ApiControllerTest {
    @Autowired MockMvc mvc;
    @MockitoBean ReadRepository repo;
    @MockitoBean SseHub hub;

    static final Instant T = Instant.parse("2026-01-01T00:00:00Z");

    static FlagView flag() {
        var evidence = new Flag.Evidence(72.5, "rules-1", List.of(new Flag.Contributor("chatter", 30)), 40, 12,
                new Flag.CatalystCheck(false, T.minusSeconds(3600), T, List.of()));
        return new FlagView(7, "GME", T, evidence);
    }

    @Test
    void watchlistIsLiveByDefaultAndCarriesNotice() throws Exception {
        when(repo.latestScores("live")).thenReturn(List.of(new ScoreView("GME", 55, "rules-1", T, T, Set.of("news"))));
        mvc.perform(get("/api/v1/watchlist"))
                .andExpect(status().isOk())
                .andExpect(header().string(Views.NOTICE_HEADER, Views.NOTICE))
                .andExpect(jsonPath("$.notice").value(Views.NOTICE))
                .andExpect(jsonPath("$.data[0].ticker").value("GME"))
                .andExpect(jsonPath("$.data[0].staleSources[0]").value("news"));
    }

    @Test
    void watchlistCarriesSwingAndNullWhenNoForecast() throws Exception {
        var swing = new dev.pumpwatch.common.Swing(1.5, 4.0, dev.pumpwatch.common.Swing.Regime.ELEVATED);
        when(repo.latestScores("live")).thenReturn(List.of(
                new ScoreView("GME", 55, "rules-1", T, T, Set.of(), swing), new ScoreView("AMC", 40, "rules-1", T, T, Set.of())));
        mvc.perform(get("/api/v1/watchlist"))
                .andExpect(jsonPath("$.data[0].swing.median").value(1.5))
                .andExpect(jsonPath("$.data[0].swing.upperBand").value(4.0))
                .andExpect(jsonPath("$.data[0].swing.regime").value("elevated"))
                .andExpect(jsonPath("$.data[1].swing").doesNotExist());
    }

    @Test
    void liveEndpointsNeverReadAReplayRun() throws Exception {
        mvc.perform(get("/api/v1/flags")).andExpect(status().isOk());
        mvc.perform(get("/api/v1/watchlist")).andExpect(status().isOk());
        mvc.perform(get("/api/v1/tickers/GME/timeline")).andExpect(status().isOk());
        verify(repo).recentFlags(eq("live"), anyInt());
        verify(repo).latestScores("live");
        verify(repo).scores(eq("live"), eq("GME"), any(), any());
        verify(repo).flagMarkers(eq("live"), eq("GME"), any(), any());
        verify(repo, never()).recentFlags(eq("run-1"), anyInt());
    }

    @Test
    void replayRunOnlyWhenRequested() throws Exception {
        mvc.perform(get("/api/v1/flags?runId=run-1")).andExpect(status().isOk());
        verify(repo).recentFlags("run-1", 20);
        mvc.perform(get("/api/v1/flags?runId=live")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/flags?runId=a/b")).andExpect(status().isBadRequest());
    }

    @Test
    void exactFlagTimelineUsesOnlyTheRequestedRunAndMatchingScore() throws Exception {
        when(repo.flag("replay-1", 7L)).thenReturn(java.util.Optional.of(flag()));
        when(repo.scores("replay-1", "GME", T.minusSeconds(3600), T)).thenReturn(List.of(
                new ScoreView("GME", 30, "rules-1", T.minusSeconds(60), T, Set.of()),
                new ScoreView("GME", 72.5, "rules-1", T, T.plusSeconds(15), Set.of("news"))));
        mvc.perform(get("/api/v1/flags/7?runId=replay-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.flag.id").value(7))
                .andExpect(jsonPath("$.data.timeline.flags[0].id").value(7))
                .andExpect(jsonPath("$.data.timeline.scores[0].score").value(30))
                .andExpect(jsonPath("$.data.staleSources[0]").value("news"));
        mvc.perform(get("/api/v1/flags/7")).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/flags/0")).andExpect(status().isBadRequest());
    }

    @Test
    void flagsHaveEvidenceNoticeAndNoRawContent() throws Exception {
        when(repo.recentFlags("live", 20)).thenReturn(List.of(flag()));
        String body = mvc.perform(get("/api/v1/flags"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.notice").value(Views.NOTICE))
                .andExpect(jsonPath("$.data[0].evidence.topContributors[0].featureGroup").value("chatter"))
                .andReturn().getResponse().getContentAsString().toLowerCase();
        for (String forbidden : List.of("\"text\"", "author", "body", "username", "handle")) {
            org.assertj.core.api.Assertions.assertThat(body).doesNotContain(forbidden);
        }
    }

    @Test
    void flagsCarryFiredRulesAndOlderFlagsAnEmptyList() throws Exception {
        var withRules = new Flag.Evidence(72.5, "rules-v1", List.of(), 40, 12,
                new Flag.CatalystCheck(false, T.minusSeconds(3600), T, List.of()),
                List.of(new Flag.Rule("mention surge", "mentionRatio", 12.4, 10, 35)));
        when(repo.recentFlags("live", 20)).thenReturn(List.of(new FlagView(8, "AMC", T, withRules), flag()));
        mvc.perform(get("/api/v1/flags"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].evidence.rules[0].name").value("mention surge"))
                .andExpect(jsonPath("$.data[0].evidence.rules[0].feature").value("mentionRatio"))
                .andExpect(jsonPath("$.data[0].evidence.rules[0].value").value(12.4))
                .andExpect(jsonPath("$.data[0].evidence.rules[0].threshold").value(10.0))
                .andExpect(jsonPath("$.data[0].evidence.rules[0].points").value(35.0))
                .andExpect(jsonPath("$.data[1].evidence.rules").isEmpty());
    }

    @Test
    void limitIsBounded() throws Exception {
        mvc.perform(get("/api/v1/flags?limit=0")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/flags?limit=101")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/flags?limit=abc")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.notice").value(Views.NOTICE));
        mvc.perform(get("/api/v1/flags?limit=20")).andExpect(status().isOk());
    }

    @Test
    void tickerPathIsValidated() throws Exception {
        for (String bad : List.of("gme", "ELEVENCHARS", "G1", "G-M")) {
            mvc.perform(get("/api/v1/tickers/" + bad + "/timeline")).andExpect(status().isBadRequest())
                    .andExpect(header().string(Views.NOTICE_HEADER, Views.NOTICE));
        }
        mvc.perform(get("/api/v1/tickers/GME/timeline")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.ticker").value("GME"));
    }

    @Test
    void anExtremeTimelineBoundIsABadRequestNotAServerError() throws Exception {
        mvc.perform(get("/api/v1/tickers/GME/timeline?to=-1000000000-01-01T00:00:00Z")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/tickers/GME/timeline?from=+1000000000-01-01T00:00:00Z")).andExpect(status().isBadRequest());
    }

    @Test
    void dottedTickersThatIngestStoresHaveATimeline() throws Exception {
        mvc.perform(get("/api/v1/tickers/BRK.B/timeline")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.ticker").value("BRK.B"));
    }

    @Test
    void timelineDatesOutsideWhatPostgresStoresAreA400NotA500() throws Exception {
        mvc.perform(get("/api/v1/tickers/GME/timeline?from=%2B300000-01-01T00:00:00Z&to=%2B300000-01-01T01:00:00Z"))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/tickers/GME/timeline?from=1960-01-01T00:00:00Z&to=1960-01-01T01:00:00Z"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void timelineRangeIsValidated() throws Exception {
        mvc.perform(get("/api/v1/tickers/GME/timeline?from=2026-01-02T00:00:00Z&to=2026-01-01T00:00:00Z"))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/tickers/GME/timeline?from=2026-01-01T00:00:00Z&to=2026-01-05T00:00:00Z"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void aStreamClientOverTheLimitGets503NotA500() throws Exception {
        when(hub.subscribe(any(), any(), any())).thenThrow(new SseHub.TooManyStreams());
        mvc.perform(get("/api/v1/flags/stream").accept("text/event-stream"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error").value("too many open streams"));
    }

    @Test
    void streamRejectsNonNumericLastEventId() throws Exception {
        mvc.perform(get("/api/v1/flags/stream").header("Last-Event-ID", "abc")).andExpect(status().isBadRequest());
    }

    @Test
    void corsAllowsOnlyConfiguredOrigins() throws Exception {
        mvc.perform(get("/api/v1/flags").header("Origin", "https://pumpwatch.example"))
                .andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Allow-Origin", "https://pumpwatch.example"));
        mvc.perform(get("/api/v1/flags").header("Origin", "https://evil.example"))
                .andExpect(status().isForbidden());
    }

    @Test
    void isReadOnly() throws Exception {
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/v1/flags"))
                .andExpect(status().isMethodNotAllowed());
        mvc.perform(get("/api/v1/watchlist")).andExpect(content().contentTypeCompatibleWith("application/json"));
    }

    @Test
    void signalsAreLiveByDefaultFilteredAndValidated() throws Exception {
        when(repo.recentSignals("live", null, null, 20)).thenReturn(List.of(
                new SignalView(3, "GME", "hype", T, "12 ordinary accounts are talking about it", Map.of("organicCrowd", 12.0))));
        mvc.perform(get("/api/v1/signals"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.notice").value(Views.NOTICE))
                .andExpect(jsonPath("$.data[0].kind").value("hype"))
                .andExpect(jsonPath("$.data[0].measures.organicCrowd").value(12.0));
        mvc.perform(get("/api/v1/signals?ticker=gme&kind=run-up-week&limit=5&runId=run-1")).andExpect(status().isOk());
        verify(repo).recentSignals("run-1", "GME", "run-up-week", 5);
        mvc.perform(get("/api/v1/signals?kind=moon")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/signals?ticker=G1ME")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/signals?limit=0")).andExpect(status().isBadRequest());
    }

    @Test
    void outcomesAreLiveByDefaultFilteredAndValidated() throws Exception {
        when(repo.recentOutcomes("live", null, 30)).thenReturn(List.of(new Views.OutcomeView(4, "GME", T, 1440,
                T.plusSeconds(86400), 72, "rules-1", 10, 7, -0.3, 0.1, -0.36, true, false)));
        mvc.perform(get("/api/v1/outcomes"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.notice").value(Views.NOTICE))
                .andExpect(jsonPath("$.data[0].horizonMinutes").value(1440))
                .andExpect(jsonPath("$.data[0].dumped").value(true));
        mvc.perform(get("/api/v1/outcomes?ticker=brk.b&limit=5&runId=run-1")).andExpect(status().isOk());
        verify(repo).recentOutcomes("run-1", "BRK.B", 5);
        mvc.perform(get("/api/v1/outcomes?ticker=G1ME")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/outcomes?limit=101")).andExpect(status().isBadRequest());
    }

    @Test
    void outcomeSummaryCoversTheLastDaysLiveAndAWholeReplayRun() throws Exception {
        when(repo.outcomeSummary(eq("live"), any())).thenReturn(List.of(
                new Views.OutcomeBand(60, "60-79", 12, 3, 4, -0.02, 0.08, 1)));
        Instant before = Instant.now();
        mvc.perform(get("/api/v1/outcomes/summary?days=30"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.days").value(30))
                .andExpect(jsonPath("$.data.bands[0].band").value("60-79"))
                .andExpect(jsonPath("$.data.bands[0].dumped").value(3));
        var since = org.mockito.ArgumentCaptor.forClass(Instant.class);
        verify(repo).outcomeSummary(eq("live"), since.capture());
        org.assertj.core.api.Assertions.assertThat(since.getValue())
                .isBetween(before.minusSeconds(30L * 86400 + 5), Instant.now().minusSeconds(30L * 86400 - 5));
        mvc.perform(get("/api/v1/outcomes/summary?runId=run-1")).andExpect(status().isOk());
        verify(repo).outcomeSummary("run-1", Instant.EPOCH);
        mvc.perform(get("/api/v1/outcomes/summary?days=0")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/outcomes/summary?days=3651")).andExpect(status().isBadRequest());
    }

    @Test
    void flagHistoryFiltersByTickerAndDateAndPagesByCursor() throws Exception {
        Instant from = Instant.parse("2026-01-01T00:00:00Z"), to = Instant.parse("2026-01-08T00:00:00Z");
        when(repo.searchFlags("live", "GME", from, to, null, null, 50)).thenReturn(List.of(flag()));
        mvc.perform(get("/api/v1/flags?ticker=gme&from=2026-01-01T00:00:00Z&to=2026-01-08T00:00:00Z&limit=50"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data[0].ticker").value("GME"));
        mvc.perform(get("/api/v1/flags?before=2026-01-05T10:00:00Z_42")).andExpect(status().isOk());
        verify(repo).searchFlags("live", null, null, null, Instant.parse("2026-01-05T10:00:00Z"), 42L, 20);
        verify(repo, never()).recentFlags(eq("live"), anyInt());
    }

    @Test
    void flagHistoryRejectsBadFilters() throws Exception {
        for (String q : new String[] {"ticker=G%20ME", "before=yesterday", "before=2026-01-05T10:00:00Z_x",
                "from=2026-01-08T00:00:00Z&to=2026-01-01T00:00:00Z", "from=1960-01-01T00:00:00Z",
                "to=%2B300000-01-01T00:00:00Z", "before=%2B300000-01-01T00:00:00Z_1"})
            mvc.perform(get("/api/v1/flags?" + q)).andExpect(status().isBadRequest());
    }
}
