package dev.pumpwatch.connectors.core;

import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Per-source settings under {@code pumpwatch.sources.<name>.*}, and account-wide limits under
 * {@code pumpwatch.rate-limit-groups.<group>} for sources that share one API key (the three Alpaca sources).
 */
@ConfigurationProperties("pumpwatch")
public record SourcesProperties(@DefaultValue Map<String, Source> sources,
                                @DefaultValue Map<String, Integer> rateLimitGroups) {

    @ConstructorBinding
    public SourcesProperties {}

    public SourcesProperties(Map<String, Source> sources) {
        this(sources, Map.of());
    }

    /**
     * @param requestsPerMinute set BELOW the source's published limit, never at it
     * @param userAgent         descriptive client name, read from the environment (never logged)
     * @param requiresUserAgent startup fails if true, enabled and userAgent is blank
     * @param rateLimitGroup    optional group whose limit every request of this source also counts against
     */
    public record Source(@DefaultValue("60") int requestsPerMinute, String userAgent,
                         @DefaultValue("false") boolean requiresUserAgent,
                         @DefaultValue("false") boolean enabled, String rateLimitGroup) {

        @ConstructorBinding
        public Source {}

        public Source(int requestsPerMinute, String userAgent, boolean requiresUserAgent, boolean enabled) {
            this(requestsPerMinute, userAgent, requiresUserAgent, enabled, null);
        }
    }
}
