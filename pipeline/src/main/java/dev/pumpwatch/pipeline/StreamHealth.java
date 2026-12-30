package dev.pumpwatch.pipeline;

import java.util.concurrent.atomic.AtomicReference;
import org.apache.kafka.streams.KafkaStreams;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;

/**
 * The Kafka Streams client's own state on {@code /actuator/health}. Without it a client whose stream threads died
 * (broker gone past {@code task.timeout.ms}, a fenced producer, a state store error) sat in ERROR while the JVM and
 * the health check stayed UP, so nothing restarted it and scores stopped without a sign.
 *
 * <p>On ERROR the process exits (status 70) so the container's restart policy brings it back; a client in ERROR
 * never recovers by itself. Set {@code pipeline.exit-on-stream-error=false} to only report DOWN.
 */
public final class StreamHealth implements HealthIndicator, KafkaStreams.StateListener {
    static final int EXIT_STATUS = 70;
    private static final Logger log = LoggerFactory.getLogger(StreamHealth.class);
    private final AtomicReference<KafkaStreams.State> state = new AtomicReference<>(KafkaStreams.State.CREATED);
    private final boolean exitOnError;
    private final Runnable exit;

    public StreamHealth(boolean exitOnError) {
        // from its own thread: closing the client from a stream thread's callback would wait on itself
        this(exitOnError, () -> new Thread(() -> System.exit(EXIT_STATUS), "stream-error-exit").start());
    }

    StreamHealth(boolean exitOnError, Runnable exit) {
        this.exitOnError = exitOnError;
        this.exit = exit;
    }

    @Override
    public void onChange(KafkaStreams.State newState, KafkaStreams.State oldState) {
        state.set(newState);
        if (newState == KafkaStreams.State.ERROR) {
            log.error("Kafka Streams moved from {} to ERROR: stream threads are gone{}", oldState,
                    exitOnError ? ", exiting so the container restarts" : "");
            if (exitOnError) exit.run();
        }
    }

    KafkaStreams.State state() {
        return state.get();
    }

    @Override
    public Health health() {
        var s = state.get();
        // CREATED and REBALANCING are normal while starting or when partitions move
        boolean down = s == KafkaStreams.State.ERROR || s == KafkaStreams.State.PENDING_ERROR
                || s == KafkaStreams.State.PENDING_SHUTDOWN || s == KafkaStreams.State.NOT_RUNNING;
        return (down ? Health.down() : Health.up()).withDetail("state", s.name()).build();
    }
}
