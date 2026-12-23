package dev.pumpwatch.api;

import org.junit.jupiter.api.Test;

class RateLimitCapacityTest {
    @Test
    void evictionKeepsClientsThatAreStillLimited() {
        var clock = new java.time.Clock() {
            java.time.Instant now = java.time.Instant.parse("2026-01-01T00:00:00Z");
            public java.time.ZoneId getZone() { return java.time.ZoneOffset.UTC; }
            public java.time.Clock withZone(java.time.ZoneId z) { return this; }
            public java.time.Instant instant() { return now; }
        };
        // 6 per minute: one token every 10 seconds, burst of 2
        var props = new ApiProperties(java.util.List.of(), 6, 2, java.time.Duration.ofSeconds(15),
                java.time.Duration.ofSeconds(1), 2, 5);
        var filter = new RateLimitFilter(props, clock);
        org.assertj.core.api.Assertions.assertThat(filter.take("abuser")).isZero();
        org.assertj.core.api.Assertions.assertThat(filter.take("abuser")).isZero();
        org.assertj.core.api.Assertions.assertThat(filter.take("abuser")).isPositive();
        for (int i = 0; i < RateLimitFilter.MAX_CLIENTS - 1; i++) filter.take("visitor-" + i);
        org.assertj.core.api.Assertions.assertThat(filter.take("newcomer")).isPositive();
        org.assertj.core.api.Assertions.assertThat(filter.trackedClients()).isEqualTo(RateLimitFilter.MAX_CLIENTS);
        org.assertj.core.api.Assertions.assertThat(filter.take("abuser")).isPositive();

        clock.now = clock.now.plusSeconds(15); // visitors have refilled; the abuser has 1.5 of 2 tokens
        org.assertj.core.api.Assertions.assertThat(filter.take("newcomer")).isZero();
        org.assertj.core.api.Assertions.assertThat(filter.trackedClients()).isEqualTo(2);
        org.assertj.core.api.Assertions.assertThat(filter.take("abuser")).isZero();
        org.assertj.core.api.Assertions.assertThat(filter.take("abuser")).isPositive(); // no fresh burst
    }
}
