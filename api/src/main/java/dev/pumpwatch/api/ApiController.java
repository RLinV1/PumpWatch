package dev.pumpwatch.api;

import dev.pumpwatch.api.Views.Envelope;
import dev.pumpwatch.api.Views.FlagDetail;
import dev.pumpwatch.api.Views.FlagMarker;
import dev.pumpwatch.api.Views.FlagView;
import dev.pumpwatch.api.Views.OutcomeSummary;
import dev.pumpwatch.api.Views.OutcomeView;
import dev.pumpwatch.api.Views.ScorePoint;
import dev.pumpwatch.api.Views.ScoreView;
import dev.pumpwatch.api.Views.SignalView;
import dev.pumpwatch.api.Views.Timeline;
import dev.pumpwatch.common.Signal;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** Every endpoint serves live data unless a runId is given. */
@RestController
public class ApiController {
    /** Same rule as the ingest Validator, so every stored ticker (BRK.B included) has a timeline. */
    public static final Pattern TICKER = Pattern.compile("[A-Z.]{1,10}");
    /** Earliest and latest instants a timeline may ask for; Postgres timestamps cannot hold far-off years. */
    static final Instant EARLIEST = Instant.EPOCH;
    static final Duration MAX_FUTURE = Duration.ofDays(1);
    static final int MAX_FLAGS = 100;
    static final Duration MAX_SPAN = Duration.ofHours(48);

    private final ReadRepository repo;
    private final SseHub hub;

    public ApiController(ReadRepository repo, SseHub hub) {
        this.repo = repo;
        this.hub = hub;
    }

    @GetMapping("/api/v1/watchlist")
    Envelope<List<ScoreView>> watchlist(@RequestParam(required = false) String runId) {
        return Envelope.of(repo.latestScores(run(runId)));
    }

    @GetMapping("/api/v1/tickers/{ticker}/timeline")
    Envelope<Timeline> timeline(@PathVariable String ticker, @RequestParam(required = false) Instant from,
                                @RequestParam(required = false) Instant to, @RequestParam(required = false) String runId) {
        if (!TICKER.matcher(ticker).matches()) throw new BadRequest("ticker must be 1-10 upper-case letters A-Z or dots");
        // Bounds first: end.minus(6h) on an extreme year would throw DateTimeException and answer 500.
        if (!inRange(from) || !inRange(to)) throw new BadRequest("from and to must fall between 1970 and tomorrow");
        Instant end = to != null ? to : Instant.now();
        Instant start = from != null ? from : end.minus(Duration.ofHours(6));
        if (!start.isBefore(end) || Duration.between(start, end).compareTo(MAX_SPAN) > 0)
            throw new BadRequest("from must be before to, and the range at most 48 hours");
        if (start.isBefore(EARLIEST) || end.isAfter(Instant.now().plus(MAX_FUTURE)))
            throw new BadRequest("from and to must fall between 1970 and tomorrow");
        String run = run(runId);
        var scores = repo.scores(run, ticker, start, end).stream()
                .map(s -> new ScorePoint(s.windowEnd(), s.score(), s.modelVersion())).toList();
        var flags = repo.flagMarkers(run, ticker, start, end);
        return Envelope.of(new Timeline(ticker, start, end, scores, flags));
    }

    @GetMapping("/api/v1/flags")
    Envelope<List<FlagView>> flags(@RequestParam(defaultValue = "20") int limit,
                                   @RequestParam(required = false) String runId,
                                   @RequestParam(required = false) String ticker,
                                   @RequestParam(required = false) Instant from,
                                   @RequestParam(required = false) Instant to,
                                   @RequestParam(required = false) String before) {
        if (limit < 1 || limit > MAX_FLAGS) throw new BadRequest("limit must be between 1 and " + MAX_FLAGS);
        String run = run(runId);
        if (ticker == null && from == null && to == null && before == null) return Envelope.of(repo.recentFlags(run, limit));
        String t = ticker == null || ticker.isBlank() ? null : ticker.trim().toUpperCase(java.util.Locale.ROOT);
        if (t != null && !TICKER.matcher(t).matches()) throw new BadRequest("invalid ticker");
        Instant latest = Instant.now().plus(MAX_FUTURE);
        for (Instant t0 : new Instant[] {from, to})
            if (t0 != null && (t0.isBefore(EARLIEST) || t0.isAfter(latest)))
                throw new BadRequest("from and to must fall between 1970 and tomorrow");
        if (from != null && to != null && !from.isBefore(to)) throw new BadRequest("from must be before to");
        Instant beforeAt = null;
        Long beforeId = null;
        if (before != null) { // the last flag of the previous page, as <raisedAt>_<id>
            var m = CURSOR.matcher(before);
            if (!m.matches()) throw new BadRequest("before must be <raisedAt>_<id> from the previous page");
            try {
                beforeAt = Instant.parse(m.group(1));
                beforeId = Long.parseLong(m.group(2));
                if (beforeAt.isBefore(EARLIEST) || beforeAt.isAfter(latest)) throw new IllegalArgumentException();
            } catch (RuntimeException e) {
                throw new BadRequest("before must be <raisedAt>_<id> from the previous page");
            }
        }
        return Envelope.of(repo.searchFlags(run, t, from, to, beforeAt, beforeId, limit));
    }

    /** A page cursor: the raisedAt and id of the last flag shown. */
    static final java.util.regex.Pattern CURSOR = java.util.regex.Pattern.compile("([0-9T:.\\-]{10,40}Z)_([0-9]{1,18})");

    /** Market signals, newest first; filter by ticker and kind (hype, unusual-volume, block-trade, run-up-day, ...). */
    @GetMapping("/api/v1/signals")
    Envelope<List<SignalView>> signals(@RequestParam(defaultValue = "20") int limit,
                                       @RequestParam(required = false) String ticker,
                                       @RequestParam(required = false) String kind,
                                       @RequestParam(required = false) String runId) {
        if (limit < 1 || limit > MAX_FLAGS) throw new BadRequest("limit must be between 1 and " + MAX_FLAGS);
        if (kind != null && !Signal.KINDS.contains(kind)) throw new BadRequest("kind must be one of " + Signal.KINDS);
        String t = ticker == null ? null : ticker.trim().toUpperCase(java.util.Locale.ROOT);
        if (t != null && !TICKER.matcher(t).matches()) throw new BadRequest("invalid ticker");
        return Envelope.of(repo.recentSignals(run(runId), t, kind, limit));
    }

    @GetMapping("/api/v1/flags/{id}")
    ResponseEntity<Envelope<FlagDetail>> flag(@PathVariable long id, @RequestParam(required = false) String runId) {
        if (id <= 0) throw new BadRequest("flag id must be positive");
        String run = run(runId);
        var found = repo.flag(run, id);
        if (found.isEmpty()) return ResponseEntity.notFound().build();
        var flag = found.get();
        Instant to = flag.raisedAt();
        Instant from = to.minus(Duration.ofHours(1));
        var scores = repo.scores(run, flag.ticker(), from, to);
        var recorded = scores.stream()
                .filter(s -> s.windowEnd().equals(to) && s.modelVersion().equals(flag.evidence().modelVersion())
                        && s.score() == flag.evidence().score())
                .reduce((first, last) -> last).orElse(null);
        var points = scores.stream().map(s -> new ScorePoint(s.windowEnd(), s.score(), s.modelVersion())).toList();
        var timeline = new Timeline(flag.ticker(), from, to, points, List.of(new FlagMarker(id, to, flag.evidence().score())));
        var timing = flag.evidence().timing();
        var stale = timing != null ? timing.staleSources() : recorded == null ? null : recorded.staleSources();
        return ResponseEntity.ok(Envelope.of(new FlagDetail(flag, timeline, stale,
                recorded == null ? null : recorded.computedAt())));
    }

    static final int MAX_OUTCOME_DAYS = 3650;

    /** What prices did after recent flags, newest flag first, one row per horizon; filter by ticker. */
    @GetMapping("/api/v1/outcomes")
    Envelope<List<OutcomeView>> outcomes(@RequestParam(defaultValue = "30") int limit,
                                         @RequestParam(required = false) String ticker,
                                         @RequestParam(required = false) String runId) {
        if (limit < 1 || limit > MAX_FLAGS) throw new BadRequest("limit must be between 1 and " + MAX_FLAGS);
        String t = ticker == null ? null : ticker.trim().toUpperCase(java.util.Locale.ROOT);
        if (t != null && !TICKER.matcher(t).matches()) throw new BadRequest("invalid ticker");
        return Envelope.of(repo.recentOutcomes(run(runId), t, limit));
    }

    /** The flags' track record over the last `days` days, per horizon and score band. */
    @GetMapping("/api/v1/outcomes/summary")
    Envelope<OutcomeSummary> outcomeSummary(@RequestParam(defaultValue = "90") int days,
                                            @RequestParam(required = false) String runId) {
        if (days < 1 || days > MAX_OUTCOME_DAYS) throw new BadRequest("days must be between 1 and " + MAX_OUTCOME_DAYS);
        String run = run(runId);
        // a replay run's flags carry the replayed market's dates, so its whole history is summarised
        Instant since = run.equals(RunIds.LIVE) ? Instant.now().minus(Duration.ofDays(days)) : Instant.EPOCH;
        return Envelope.of(new OutcomeSummary(days, since, repo.outcomeSummary(run, since)));
    }

    @GetMapping("/api/v1/flags/stream")
    SseEmitter stream(@RequestHeader(value = "Last-Event-ID", required = false) String lastEventId,
                      @RequestParam(required = false) String runId, HttpServletRequest request) {
        Long id = null;
        if (lastEventId != null && !lastEventId.isBlank()) {
            try {
                id = Long.parseLong(lastEventId.trim());
            } catch (NumberFormatException e) {
                throw new BadRequest("Last-Event-ID must be a number");
            }
        }
        return hub.subscribe(run(runId), id, RateLimitFilter.clientKey(request.getRemoteAddr()));
    }

    private static String run(String runId) {
        if (runId == null) return RunIds.LIVE;
        if (!RunIds.VALID.matcher(runId).matches() || runId.equals(RunIds.LIVE)) throw new BadRequest("invalid runId");
        return runId;
    }

    static final class BadRequest extends RuntimeException {
        BadRequest(String m) {
            super(m);
        }
    }

    record Error(String notice, String error) {}

    private static boolean inRange(Instant t) {
        return t == null || (!t.isBefore(EARLIEST) && !t.isAfter(Instant.now().plus(MAX_FUTURE)));
    }

    @ExceptionHandler({BadRequest.class, MethodArgumentTypeMismatchException.class,
            MissingServletRequestParameterException.class})
    ResponseEntity<Error> badRequest(Exception e) {
        String msg = e instanceof BadRequest ? e.getMessage() : "invalid request parameter";
        // explicit type: a stream client sends Accept: text/event-stream, which would otherwise turn this into a 500
        return ResponseEntity.badRequest().contentType(MediaType.APPLICATION_JSON).body(new Error(Views.NOTICE, msg));
    }

    @ExceptionHandler(SseHub.TooManyStreams.class)
    ResponseEntity<Error> busy(SseHub.TooManyStreams e) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).contentType(MediaType.APPLICATION_JSON).body(new Error(Views.NOTICE, "too many open streams"));
    }
}
