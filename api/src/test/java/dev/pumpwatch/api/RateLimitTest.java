package dev.pumpwatch.api;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(ApiController.class)
@Import(RateLimitFilter.class)
@org.springframework.boot.context.properties.EnableConfigurationProperties(ApiProperties.class)
@TestPropertySource(properties = {"api.burst=2", "api.rate-limit-per-minute=1"})
class RateLimitTest {
    @Autowired MockMvc mvc;
    @MockitoBean ReadRepository repo;
    @MockitoBean SseHub hub;

    @Test
    void tooManyRequestsGetRetryTimeAndNotice() throws Exception {
        mvc.perform(get("/api/v1/flags")).andExpect(status().isOk());
        mvc.perform(get("/api/v1/flags")).andExpect(status().isOk());
        mvc.perform(get("/api/v1/flags"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andExpect(header().string(Views.NOTICE_HEADER, Views.NOTICE))
                .andExpect(jsonPath("$.notice").value(Views.NOTICE));
    }

    @Test
    void ipv6AddressesInOneSlash64ShareABucket() {
        org.assertj.core.api.Assertions.assertThat(RateLimitFilter.clientKey("2001:db8:1:2:aaaa::1"))
                .isEqualTo(RateLimitFilter.clientKey("2001:db8:1:2:bbbb::9"))
                .isNotEqualTo(RateLimitFilter.clientKey("2001:db8:1:3::1"));
        org.assertj.core.api.Assertions.assertThat(RateLimitFilter.clientKey("198.51.100.7")).isEqualTo("198.51.100.7");
    }

    @Test
    void responsesAreNotSniffable() throws Exception {
        mvc.perform(get("/api/v1/flags")).andExpect(header().string("X-Content-Type-Options", "nosniff"));
    }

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
        for (int i = 0; i < RateLimitFilter.MAX_CLIENTS; i++) filter.take("visitor-" + i);
        clock.now = clock.now.plusSeconds(15); // visitors have refilled; the abuser has 1.5 of 2 tokens
        filter.take("newcomer"); // over the cap: only the full buckets are dropped
        org.assertj.core.api.Assertions.assertThat(filter.trackedClients()).isEqualTo(2);
        org.assertj.core.api.Assertions.assertThat(filter.take("abuser")).isZero();
        org.assertj.core.api.Assertions.assertThat(filter.take("abuser")).isPositive(); // no fresh burst
    }
}
