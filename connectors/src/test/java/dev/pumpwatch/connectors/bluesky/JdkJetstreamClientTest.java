package dev.pumpwatch.connectors.bluesky;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class JdkJetstreamClientTest {
    static final long MIN = 60_000_000_000L;

    @Test
    void aHandlerBlockedOnAFullOutboxIsNotASilentConnection() {
        assertThat(JdkJetstreamClient.silent(false, 0, 3 * MIN)).isTrue();
        assertThat(JdkJetstreamClient.silent(true, 0, 30 * MIN)).as("backpressure, not a dead socket").isFalse();
        assertThat(JdkJetstreamClient.silent(false, 0, MIN)).isFalse();
    }
}
