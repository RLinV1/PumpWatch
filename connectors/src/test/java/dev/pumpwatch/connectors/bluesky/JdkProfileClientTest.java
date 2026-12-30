package dev.pumpwatch.connectors.bluesky;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import org.junit.jupiter.api.Test;

class JdkProfileClientTest {
    @Test
    void aBadDateInOneProfileLeavesOnlyThatAccountUnknown() throws Exception {
        var out = JdkProfileClient.parse("""
                {"profiles":[{"did":"did:plc:a","createdAt":"2026-01-02T03:04:05.000Z"},
                             {"did":"did:plc:b","createdAt":"last tuesday"},
                             {"did":"did:plc:c"}]}""");
        assertThat(out).containsOnlyKeys("did:plc:a");
        assertThat(out.get("did:plc:a")).isEqualTo(Instant.parse("2026-01-02T03:04:05Z"));
    }
}
