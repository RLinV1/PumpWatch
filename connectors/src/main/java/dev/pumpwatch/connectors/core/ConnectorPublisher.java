package dev.pumpwatch.connectors.core;

import dev.pumpwatch.common.ArticleRecord;
import dev.pumpwatch.common.DailyBar;
import dev.pumpwatch.common.DeadLetter;
import dev.pumpwatch.common.FilingRecord;
import dev.pumpwatch.common.Json;
import dev.pumpwatch.common.OptionsActivity;
import dev.pumpwatch.common.PostDeletion;
import dev.pumpwatch.common.PostRecord;
import dev.pumpwatch.common.SchemaVersions;
import dev.pumpwatch.common.SourceHealth;
import dev.pumpwatch.common.TickRecord;
import dev.pumpwatch.common.Topics;
import dev.pumpwatch.common.Validator;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.Status;

/**
 * Bounded, ack-gated Postgres outbox in front of Kafka for one connector. A row is deleted only after the broker
 * acknowledged it, so a broker outage or a restart loses nothing; when the outbox is full {@link #offer} returns false
 * and health goes DOWN so the connector stops fetching instead of dropping records.
 *
 * <p>Limit: a resend after the delivery timeout can duplicate a record (idempotence only dedupes within one attempt);
 * consumers dedupe by key.
 */
public final class ConnectorPublisher implements AutoCloseable {
    /** Completes when the broker acknowledged the record, fails otherwise. */
    @FunctionalInterface
    public interface Sender {
        CompletableFuture<?> send(String topic, String key, String value);
    }

    private static final Logger log = LoggerFactory.getLogger(ConnectorPublisher.class);

    /**
     * Largest payload sent as is. The producer keeps Kafka's 1 MB max.request.size, and a record over it used to fail
     * on every retry and hold the whole outbox behind it. Larger records go to the dead-letter topic, cut to
     * {@link #DEAD_LETTER_PAYLOAD_CHARS}.
     */
    static final int MAX_RECORD_BYTES = 512 * 1024;
    static final int DEAD_LETTER_PAYLOAD_CHARS = 4096;

    private final String name;
    private final OutboxStore outbox;
    private final Sender sender;
    private final PumpwatchKafkaProperties props;
    private final Clock clock;
    private final AtomicInteger size; // rows in the outbox for this connector
    private final Counter published;
    private final Counter deadLettered;
    private volatile Instant lastFetch;
    private volatile Instant failingSince;
    private volatile Instant unhealthySince;
    private volatile Thread loop;

    public ConnectorPublisher(String name, OutboxStore outbox, Sender sender, PumpwatchKafkaProperties props, MeterRegistry meters,
                              Clock clock) {
        this.name = name;
        this.outbox = outbox;
        this.sender = sender;
        this.props = props;
        this.clock = clock;
        this.size = new AtomicInteger((int) outbox.count(name));
        this.lastFetch = clock.instant(); // start fresh so a new connector is not instantly stale
        this.published = Counter.builder("pumpwatch.connector.published").tag("connector", name).register(meters);
        this.deadLettered = Counter.builder("pumpwatch.connector.dead_letter").tag("connector", name).register(meters);
        Gauge.builder("pumpwatch.connector.buffer.size", size, AtomicInteger::get)
                .tag("connector", name).register(meters);
        Gauge.builder("pumpwatch.connector.last_fetch.age.seconds", this, p -> p.lastFetchAge().toMillis() / 1000.0)
                .tag("connector", name).register(meters);
    }

    /**
     * Validates and queues a record. Returns false only when the buffer is full (the caller must stop fetching and
     * retry the same record later). Invalid records are queued for the dead-letter topic and still return true.
     */
    public boolean offer(String topic, String key, Object record) {
        if (!isAcceptingRecords()) return false;
        String json = Json.toJson(record);
        List<String> problems = new ArrayList<>(problems(record));
        int bytes = json.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        if (bytes > MAX_RECORD_BYTES) problems.add("record is " + bytes + " bytes, over the " + MAX_RECORD_BYTES + " byte limit");
        if (problems.isEmpty()) return add(topic, key, json);
        return add(Topics.INGEST_DLQ, key, deadLetter(topic, String.join("; ", problems), json));
    }

    private String deadLetter(String topic, String reason, String payload) {
        Instant now = clock.instant();
        int cut = DEAD_LETTER_PAYLOAD_CHARS;
        if (payload.length() > cut && Character.isHighSurrogate(payload.charAt(cut - 1))) cut--; // never half an emoji
        String kept = payload.length() > cut ? payload.substring(0, cut) : payload;
        return Json.toJson(new DeadLetter(topic, reason, kept, now, now, SchemaVersions.DEAD_LETTER));
    }

    /** A send the broker will refuse however often it is retried, so the row must leave the outbox. */
    static boolean permanent(Throwable ex) {
        for (Throwable t = ex; t != null; t = t.getCause()) {
            if (t instanceof org.apache.kafka.common.errors.RecordTooLargeException
                    || t instanceof org.apache.kafka.common.errors.InvalidTopicException
                    || t instanceof org.apache.kafka.common.errors.SerializationException) return true;
            if (t.getCause() == t) break;
        }
        return false;
    }

    private boolean add(String topic, String key, String payload) {
        outbox.add(name, topic, key, payload);
        size.incrementAndGet();
        return true;
    }

    /** False while the buffer is full: the connector must pause fetching. */
    public boolean isAcceptingRecords() {
        return size.get() < props.bufferCapacity();
    }

    public int bufferSize() {
        return size.get();
    }

    /** Call after every successful fetch, even one that returned nothing. */
    public void markFetched() {
        lastFetch = clock.instant();
    }

    public Health health() {
        var reasons = new ArrayList<String>();
        if (!isAcceptingRecords()) reasons.add("buffer full");
        var failing = failingSince;
        if (failing != null && Duration.between(failing, clock.instant()).compareTo(props.brokerDownAfter()) > 0)
            reasons.add("broker failing since " + failing);
        if (lastFetchAge().compareTo(props.maxFetchAge()) > 0) reasons.add("last fetch older than " + props.maxFetchAge());
        var b = reasons.isEmpty() ? Health.up() : Health.down().withDetail("reasons", reasons);
        return b.withDetail("bufferSize", size.get()).withDetail("bufferCapacity", props.bufferCapacity())
                .withDetail("lastFetchAgeSeconds", lastFetchAge().toSeconds()).build();
    }

    public String name() {
        return name;
    }

    /**
     * Health as a record for the {@link Topics#SOURCE_HEALTH} topic. Meant for one caller (the reporter), because it
     * tracks when the current unhealthy spell began.
     */
    public SourceHealth sourceHealth() {
        Instant now = clock.instant();
        boolean up = Status.UP.equals(health().getStatus());
        if (up) unhealthySince = null;
        else if (unhealthySince == null) unhealthySince = now;
        return new SourceHealth(SchemaVersions.SOURCE_HEALTH, now, now, name, up, unhealthySince);
    }

    /** One pass of the sender loop: sends a batch, deletes the acknowledged prefix. True if the whole batch succeeded. */
    boolean drainOnce() {
        var batch = outbox.oldest(name, props.batchSize());
        if (batch.isEmpty()) return true;
        var pending = new ArrayList<CompletableFuture<?>>();
        boolean ok = true;
        try {
            for (var e : batch) {
                pending.add(sender.send(e.topic(), e.key(), e.payload()));
                // without broker metadata each send blocks max-block and returns already failed: stop, don't try 500
                if (pending.getLast().isCompletedExceptionally()) break;
            }
        } catch (RuntimeException ex) {
            ok = false;
            log.warn("[{}] send failed: {}", name, ex.toString());
        }
        long ackWaitMs = props.deliveryTimeout().plusSeconds(5).toMillis();
        var acked = new ArrayList<Long>();
        for (var f : pending) {
            try {
                f.get(ackWaitMs, TimeUnit.MILLISECONDS);
                var done = batch.get(acked.size());
                // counted on acknowledgement, like published, so a queued-but-unsent dead letter is not counted
                (done.topic().equals(Topics.INGEST_DLQ) ? deadLettered : published).increment();
                acked.add(done.id());
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                ok = false;
                break;
            } catch (Exception ex) {
                var done = batch.get(acked.size());
                if (permanent(ex) && !done.topic().equals(Topics.INGEST_DLQ)) {
                    // a refused record would block every row behind it forever: dead-letter it and go on
                    log.warn("[{}] broker refused a record for {}, sending it to the dead-letter topic: {}", name,
                            done.topic(), ex.toString());
                    add(Topics.INGEST_DLQ, done.key(), deadLetter(done.topic(), "broker refused: " + ex, done.payload()));
                    acked.add(done.id());
                    continue;
                }
                if (permanent(ex)) {
                    // the dead letter itself was refused (a key or payload over the broker's limit): keeping it would
                    // block every row behind it for good, so drop it with an error in the log
                    log.error("[{}] broker refused a dead letter, dropping it: {}", name, ex.toString());
                    acked.add(done.id());
                    continue;
                }
                ok = false;
                log.warn("[{}] broker did not acknowledge, keeping {} records: {}", name, size.get(), ex.toString());
                break;
            }
        }
        outbox.delete(acked); // exactly the acknowledged rows, in one statement
        size.addAndGet(-acked.size());
        if (ok) failingSince = null;
        else if (failingSince == null) failingSince = clock.instant();
        return ok;
    }

    public void start() {
        if (loop != null) return;
        loop = Thread.ofPlatform().daemon().name("publisher-" + name).start(this::run);
    }

    private void run() {
        long backoff = props.initialBackoff().toMillis();
        try {
            while (!Thread.currentThread().isInterrupted()) {
                if (size.get() == 0) { // nothing buffered: skip the outbox query rather than run it 100 times a second
                    Thread.sleep(10);
                    continue;
                }
                if (drainOnceSafely()) {
                    backoff = props.initialBackoff().toMillis();
                    if (size.get() == 0) Thread.sleep(10);
                } else {
                    Thread.sleep(backoff);
                    backoff = Math.min(backoff * 2, props.maxBackoff().toMillis());
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** A database error must not kill the sender thread: treat it like a failed send and back off. */
    private boolean drainOnceSafely() {
        try {
            return drainOnce();
        } catch (RuntimeException ex) {
            log.warn("[{}] outbox error: {}", name, ex.toString());
            return false;
        }
    }

    /** Stops the loop. Rows still in the outbox are sent after the next start. */
    @Override
    public void close() throws InterruptedException {
        var t = loop;
        if (t == null) return;
        t.interrupt();
        t.join(5000);
        loop = null;
    }

    private Duration lastFetchAge() {
        return Duration.between(lastFetch, clock.instant());
    }

    private static List<String> problems(Object r) {
        return switch (r) {
            case TickRecord t -> t.isHeartbeat() ? Validator.validateHeartbeat(t) : Validator.validate(t);
            case PostRecord p -> Validator.validate(p);
            case PostDeletion d -> Validator.validate(d);
            case ArticleRecord a -> Validator.validate(a);
            case FilingRecord f -> Validator.validate(f);
            case DailyBar b -> Validator.validate(b);
            case OptionsActivity o -> Validator.validate(o);
            default -> List.of("unsupported record type " + r.getClass().getSimpleName());
        };
    }
}
