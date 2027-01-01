package dev.pumpwatch.api;

import dev.pumpwatch.api.Views.Envelope;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Which detector inputs are reporting, from the connectors' latest health reports. Lets the terminal tell a quiet
 * detector with working feeds from missing coverage. Only source names, a state and two times leave the API.
 */
@RestController
public class CoverageController {
    /** Every input the connectors can run, in display order; {@code api.coverage.expected} names the ones that should. */
    static final List<String> KNOWN = List.of("alpaca", "bluesky", "sec", "alpaca-news", "rss", "finnhub", "alpaca-signals");
    /** Connectors report every few seconds; a report older than this means the connector is down or cut off. */
    static final Duration DELAYED_AFTER = Duration.ofMinutes(2);

    public enum State { reporting, delayed, unhealthy, awaiting, off }

    public record SourceCoverage(String source, State state, Instant lastReportAt, Instant unhealthySince) {}

    public record Coverage(Instant asOf, List<SourceCoverage> sources) {}

    private final ReadRepository repo;
    private final Set<String> expected;
    private final Clock clock;

    @org.springframework.beans.factory.annotation.Autowired
    public CoverageController(ReadRepository repo, @Value("${api.coverage.expected:alpaca,bluesky,sec}") List<String> expected) {
        this(repo, expected, Clock.systemUTC());
    }

    CoverageController(ReadRepository repo, List<String> expected, Clock clock) {
        this.repo = repo;
        this.expected = expected.stream().map(String::trim).filter(s -> !s.isEmpty()).collect(Collectors.toSet());
        this.clock = clock;
    }

    @GetMapping("/api/v1/coverage")
    Envelope<Coverage> coverage() {
        Instant now = clock.instant();
        Map<String, ReadRepository.SourceHealthRow> seen = repo.sourceHealth().stream()
                .collect(Collectors.toMap(ReadRepository.SourceHealthRow::source, Function.identity(), (a, b) -> a));
        Set<String> names = new LinkedHashSet<>(KNOWN);
        names.addAll(expected);
        names.addAll(seen.keySet());
        List<SourceCoverage> out = new ArrayList<>();
        for (String name : names) out.add(of(name, seen.get(name), expected.contains(name), now));
        return Envelope.of(new Coverage(now, out));
    }

    static SourceCoverage of(String name, ReadRepository.SourceHealthRow h, boolean expected, Instant now) {
        if (h == null) return new SourceCoverage(name, expected ? State.awaiting : State.off, null, null);
        State s = h.reportedAt().isBefore(now.minus(DELAYED_AFTER)) ? State.delayed
                : h.healthy() ? State.reporting : State.unhealthy;
        return new SourceCoverage(name, s, h.reportedAt(), h.healthy() ? null : h.unhealthySince());
    }
}
