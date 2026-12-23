package dev.pumpwatch.replay;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.util.backoff.BackOffExecution;

class ReplayConfigTest {
    @Test
    void errorHandlerNeverGivesUp() {
        var exec = ReplayConfig.backOff().start();
        for (int i = 0; i < 1000; i++) {
            assertThat(exec.nextBackOff()).isNotEqualTo(BackOffExecution.STOP);
        }
    }

    @Test
    void theReplayPoolRefusesMoreThanItsLimit() throws Exception {
        var pool = (java.util.concurrent.ThreadPoolExecutor) new ReplayConfig().replayExecutor();
        var hold = new java.util.concurrent.CountDownLatch(1);
        try {
            for (int i = 0; i < ReplayConfig.MAX_REPLAYS; i++) pool.execute(() -> {
                try {
                    hold.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            org.junit.jupiter.api.Assertions.assertThrows(java.util.concurrent.RejectedExecutionException.class,
                    () -> pool.execute(() -> {}));
        } finally {
            hold.countDown();
            pool.shutdown();
        }
    }
}
