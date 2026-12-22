package dev.pumpwatch.connectors.core;

import java.time.Clock;
import java.util.HashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Rate limiters and client identification per source. An enabled source that needs a User-Agent but has none is left
 * off with a warning at startup, so a source can be on by default and start as soon as the operator names a contact.
 */
public final class SourceRegistry {
    private static final Logger log = LoggerFactory.getLogger(SourceRegistry.class);
    private final Map<String, SourcesProperties.Source> sources;
    private final Map<String, RateLimiter> limiters = new HashMap<>();

    public SourceRegistry(SourcesProperties props, Clock clock) {
        this.sources = Map.copyOf(props.sources());
        Map<String, RateLimiter> groups = new HashMap<>();
        (props.rateLimitGroups() == null ? Map.<String, Integer>of() : props.rateLimitGroups())
                .forEach((group, perMinute) -> groups.put(group, new RateLimiter(perMinute, clock)));
        sources.forEach((name, s) -> {
            if (s.enabled() && s.requiresUserAgent() && blank(s.userAgent()))
                log.warn("pumpwatch.sources.{}.user-agent is not set, so the {} source stays off (set it in the "
                        + "environment, see .env.example)", name, name);
            RateLimiter group = null;
            if (!blank(s.rateLimitGroup())) {
                group = groups.get(s.rateLimitGroup());
                if (group == null) throw new IllegalStateException("pumpwatch.sources." + name + ".rate-limit-group "
                        + s.rateLimitGroup() + " has no pumpwatch.rate-limit-groups." + s.rateLimitGroup() + " limit");
            }
            limiters.put(name, new RateLimiter(s.requestsPerMinute(), clock, group));
        });
    }

    /** Value for the User-Agent header. Never log it alongside credentials; it holds only a contact address. */
    public String userAgent(String source) {
        var ua = source(source).userAgent();
        if (blank(ua)) throw new IllegalStateException("pumpwatch.sources." + source + ".user-agent is not configured");
        return ua;
    }

    /** True when the source is enabled and has the identification it needs, so its connector may start. */
    public boolean ready(String source) {
        var s = source(source);
        return s.enabled() && !(s.requiresUserAgent() && blank(s.userAgent()));
    }

    public RateLimiter rateLimiter(String source) {
        source(source);
        return limiters.get(source);
    }

    private SourcesProperties.Source source(String name) {
        var s = sources.get(name);
        if (s == null) throw new IllegalArgumentException("unknown source: " + name);
        return s;
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
