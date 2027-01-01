package dev.pumpwatch.api;

import dev.pumpwatch.common.Flag;
import dev.pumpwatch.common.FlagOutcome;
import dev.pumpwatch.common.Headers;
import dev.pumpwatch.common.Json;
import dev.pumpwatch.common.Score;
import dev.pumpwatch.common.Signal;
import dev.pumpwatch.common.SourceHealth;
import dev.pumpwatch.common.Topics;
import dev.pumpwatch.common.Validator;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * Copies scores, flags, market signals and flag outcomes (live and replay-run topics) into the read tables. Invalid
 * records are skipped.
 */
@Component
public class Ingest {
    private static final Logger log = LoggerFactory.getLogger(Ingest.class);
    private final ReadRepository repo;

    public Ingest(ReadRepository repo) {
        this.repo = repo;
    }

    @KafkaListener(topicPattern = "(replay\\.[A-Za-z0-9-]+\\.)?(" + Topics.SCORES + "|" + Topics.FLAGS + "|" + Topics.SIGNALS + "|"
            + Topics.FLAG_OUTCOMES + "|" + Topics.SOURCE_HEALTH + ")")
    public void onRecords(List<ConsumerRecord<String, String>> records) {
        records.forEach(this::handle);
    }

    /** How far ahead of this clock a source-health report may be dated. */
    static final java.time.Duration HEALTH_SKEW = java.time.Duration.ofMinutes(5);

    /** A connector name as the connectors use them: lower-case letters, digits and dashes. */
    static final java.util.regex.Pattern SOURCE = java.util.regex.Pattern.compile("[a-z0-9-]{1,40}");

    void handle(ConsumerRecord<String, String> r) {
        if (r.topic().endsWith(Topics.SOURCE_HEALTH)) {
            if (!r.topic().equals(Topics.SOURCE_HEALTH)) return; // live only: replays carry no connector health
            try {
                SourceHealth h = Json.fromJson(r.value(), SourceHealth.class);
                if (h == null || h.source() == null || !SOURCE.matcher(h.source()).matches() || h.eventTime() == null) {
                    log.warn("skipping invalid source health {}-{}@{}", r.topic(), r.partition(), r.offset());
                    return;
                }
                // The store keeps the newest report per source, so one dated in the future would hide every real
                // report after it until that date. Same five-minute allowance as the Validator's clock skew.
                if (h.eventTime().isAfter(java.time.Instant.now().plus(HEALTH_SKEW))) {
                    log.warn("skipping source health from the future {}-{}@{}", r.topic(), r.partition(), r.offset());
                    return;
                }
                repo.saveSourceHealth(h);
            } catch (IllegalArgumentException e) {
                log.warn("skipping unparseable source health {}-{}@{}", r.topic(), r.partition(), r.offset());
            }
            return;
        }
        String runId = RunIds.of(r.topic(), header(r, Headers.RUN_ID));
        if (!RunIds.VALID.matcher(runId).matches()) {
            log.warn("skipping record with bad run id on {}", r.topic());
            return;
        }
        try {
            if (r.topic().endsWith(Topics.SCORES)) {
                Score s = Json.fromJson(r.value(), Score.class);
                if (ok(Validator.validate(s), r)) repo.saveScore(runId, r.topic(), r.partition(), r.offset(), s);
            } else if (r.topic().endsWith(Topics.SIGNALS)) {
                Signal g = Json.fromJson(r.value(), Signal.class);
                if (ok(Validator.validate(g), r)) repo.saveSignal(runId, r.topic(), r.partition(), r.offset(), g);
            } else if (r.topic().endsWith(Topics.FLAG_OUTCOMES)) {
                FlagOutcome o = Json.fromJson(r.value(), FlagOutcome.class);
                if (ok(Validator.validate(o), r)) repo.saveOutcome(runId, r.topic(), r.partition(), r.offset(), o);
            } else {
                Flag f = Json.fromJson(r.value(), Flag.class);
                if (ok(Validator.validate(f), r)) repo.saveFlag(runId, r.topic(), r.partition(), r.offset(), f);
            }
        } catch (IllegalArgumentException e) { // unparseable payload; transient database errors propagate and are retried
            log.warn("skipping unparseable record {}-{}@{}: {}", r.topic(), r.partition(), r.offset(), e.getMessage());
        } catch (DataIntegrityViolationException e) {
            // The database refuses this record's content (for example a NUL character). Retrying would block the
            // partition for good, so skip it. The cause class is logged, not the message, which can echo the payload.
            log.warn("skipping record the database rejected {}-{}@{}: {}", r.topic(), r.partition(), r.offset(),
                    e.getMostSpecificCause().getClass().getSimpleName());
        }
    }

    private static boolean ok(List<String> problems, ConsumerRecord<?, ?> r) {
        if (problems.isEmpty()) return true;
        log.warn("skipping invalid record {}-{}@{}: {}", r.topic(), r.partition(), r.offset(), problems);
        return false;
    }

    private static String header(ConsumerRecord<?, ?> r, String name) {
        Header h = r.headers().lastHeader(name);
        return h == null || h.value() == null ? null : new String(h.value(), StandardCharsets.UTF_8);
    }
}
