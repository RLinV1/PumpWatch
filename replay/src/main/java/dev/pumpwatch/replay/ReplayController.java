package dev.pumpwatch.replay;

import java.time.Instant;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
public class ReplayController {
    /**
     * isolated defaults to true: a replay into the base topics feeds the running pipeline's live state (daily
     * signal totals, the volume and chatter baselines, flag cooldowns) with old events, so it must be asked for.
     */
    public record ReplayRequest(Instant from, Instant to, Double speed, Boolean isolated) {}

    private final Replayer replayer;

    public ReplayController(Replayer replayer) {
        this.replayer = replayer;
    }

    @PostMapping("/replays")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String, String> start(@RequestBody ReplayRequest req) {
        try {
            return Map.of("runId", replayer.start(req.from(), req.to(),
                    req.speed() == null ? 1.0 : req.speed(), req.isolated() == null || req.isolated()));
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        } catch (java.util.concurrent.RejectedExecutionException e) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                    "the most replays at once are already running; try again when one finishes");
        }
    }
}
