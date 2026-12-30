package dev.pumpwatch.pipeline;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.atomic.AtomicInteger;
import org.apache.kafka.streams.KafkaStreams.State;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.health.Status;

class StreamHealthTest {
    @Test
    void startingAndRebalancingAreUpAndADeadClientIsDown() {
        var exits = new AtomicInteger();
        var h = new StreamHealth(false, exits::incrementAndGet);
        assertThat(h.health().getStatus()).isEqualTo(Status.UP);
        h.onChange(State.REBALANCING, State.CREATED);
        assertThat(h.health().getStatus()).isEqualTo(Status.UP);
        h.onChange(State.RUNNING, State.REBALANCING);
        assertThat(h.health().getDetails()).containsEntry("state", "RUNNING");
        h.onChange(State.PENDING_ERROR, State.RUNNING);
        assertThat(h.health().getStatus()).isEqualTo(Status.DOWN);
        h.onChange(State.ERROR, State.PENDING_ERROR);
        assertThat(h.health().getStatus()).isEqualTo(Status.DOWN);
        assertThat(exits).as("exit is off").hasValue(0);
    }

    @Test
    void errorExitsOnlyWhenAskedTo() {
        var exits = new AtomicInteger();
        var h = new StreamHealth(true, exits::incrementAndGet);
        h.onChange(State.PENDING_SHUTDOWN, State.RUNNING);
        h.onChange(State.NOT_RUNNING, State.PENDING_SHUTDOWN);
        assertThat(exits).as("a normal shutdown does not exit again").hasValue(0);
        h.onChange(State.ERROR, State.PENDING_ERROR);
        assertThat(exits).hasValue(1);
    }
}
