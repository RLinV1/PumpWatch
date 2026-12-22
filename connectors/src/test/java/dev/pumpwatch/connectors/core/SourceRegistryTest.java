package dev.pumpwatch.connectors.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SourceRegistryTest {
    private static SourceRegistry registry(SourcesProperties.Source s) {
        return new SourceRegistry(new SourcesProperties(Map.of("sec", s)), Clock.systemUTC());
    }

    @Test
    void enabledSourceWithoutRequiredUserAgentStaysOffInsteadOfFailingStartup() {
        var r = registry(new SourcesProperties.Source(300, " ", true, true));
        assertThat(r.ready("sec")).isFalse();
        assertThatThrownBy(() -> r.userAgent("sec")).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("user-agent");
    }

    @Test
    void enabledSourceWithUserAgentIsReady() {
        assertThat(registry(new SourcesProperties.Source(300, "pumpwatch me@example.com", true, true)).ready("sec"))
                .isTrue();
        assertThat(registry(new SourcesProperties.Source(300, "pumpwatch me@example.com", true, false)).ready("sec"))
                .isFalse();
    }

    @Test
    void returnsUserAgentAndLimiter() {
        var r = registry(new SourcesProperties.Source(300, "pumpwatch me@example.com", true, true));
        assertThat(r.userAgent("sec")).isEqualTo("pumpwatch me@example.com");
        assertThat(r.rateLimiter("sec").tryAcquire()).isTrue();
        assertThatThrownBy(() -> r.rateLimiter("nope")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void optionalUserAgentMayBeAbsentAtStartup() {
        var r = registry(new SourcesProperties.Source(60, null, false, true));
        assertThatThrownBy(() -> r.userAgent("sec")).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void disabledSourceWithoutUserAgentDoesNotFailStartup() {
        assertThat(registry(new SourcesProperties.Source(300, "", true, false))).isNotNull();
    }

    @Test
    void sourcesInARateLimitGroupShareTheGroupLimit() {
        var src = new SourcesProperties.Source(120, null, false, true, "alpaca");
        var r = new SourceRegistry(new SourcesProperties(Map.of("alpaca", src, "alpaca-news", src),
                Map.of("alpaca", 60)), Clock.systemUTC());
        assertThat(r.rateLimiter("alpaca").tryAcquire()).isTrue();
        assertThat(r.rateLimiter("alpaca-news").tryAcquire()).isFalse(); // 1/s for the key, already spent
    }

    @Test
    void aGroupWithoutALimitFailsAtStartup() {
        var src = new SourcesProperties.Source(120, null, false, true, "alpaca");
        assertThatThrownBy(() -> new SourceRegistry(new SourcesProperties(Map.of("alpaca", src)), Clock.systemUTC()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("rate-limit-groups.alpaca");
    }
}
