package dev.pumpwatch.api;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** Adds the not-advice header to every response and applies a per-client-address token bucket. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RateLimitFilter extends OncePerRequestFilter {
    static final int MAX_CLIENTS = 10_000;
    private static final String TOO_MANY = "{\"notice\":\"" + Views.NOTICE + "\",\"error\":\"rate limit exceeded\"}";

    private static final class Bucket {
        double tokens;
        Instant last;
    }

    private final Clock clock;
    private final double perSecond;
    private final double burst;
    private final ConcurrentHashMap<String, Bucket> buckets = new ConcurrentHashMap<>();

    @Autowired
    public RateLimitFilter(ApiProperties props) {
        this(props, Clock.systemUTC());
    }

    RateLimitFilter(ApiProperties props, Clock clock) {
        this.clock = clock;
        this.perSecond = props.rateLimitPerMinute() / 60.0;
        this.burst = Math.max(1, props.burst());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        res.setHeader(Views.NOTICE_HEADER, Views.NOTICE);
        res.setHeader("X-Content-Type-Options", "nosniff");
        // Tomcat resolves forwarding headers only from the configured trusted web host before this filter runs.
        long retryAfterSeconds = take(clientKey(req.getRemoteAddr()));
        if (retryAfterSeconds == 0) {
            chain.doFilter(req, res);
            return;
        }
        res.setStatus(429);
        res.setHeader("Retry-After", Long.toString(retryAfterSeconds));
        res.setContentType("application/json");
        res.getWriter().write(TOO_MANY);
    }

    /** One client is one IPv4 address or one IPv6 /64, so rotating addresses inside a /64 does not mint new buckets. */
    static String clientKey(String address) {
        if (address == null || !address.contains(":")) return address;
        try {
            byte[] b = java.net.InetAddress.getByName(address).getAddress(); // literal only, no DNS lookup
            if (b.length != 16) return address;
            return java.util.HexFormat.of().formatHex(b, 0, 8) + "::/64";
        } catch (java.net.UnknownHostException e) {
            return address;
        }
    }

    /**
     * Drops buckets that have refilled to a full burst: a new bucket starts full, so forgetting them changes nothing.
     * Only when every client is still mid-burst (a flood of distinct addresses) is the table cleared outright.
     */
    private void evict(Instant now) {
        buckets.values().removeIf(b -> {
            synchronized (b) {
                double elapsed = (now.toEpochMilli() - b.last.toEpochMilli()) / 1000.0;
                return b.tokens + elapsed * perSecond >= burst;
            }
        });
        if (buckets.size() > MAX_CLIENTS) buckets.clear();
    }

    int trackedClients() {
        return buckets.size();
    }

    /** 0 when a token was taken, otherwise whole seconds until one is available. */
    long take(String client) {
        Instant now = clock.instant();
        if (buckets.size() > MAX_CLIENTS) evict(now);
        Bucket b = buckets.computeIfAbsent(client, k -> {
            var nb = new Bucket();
            nb.tokens = burst;
            nb.last = now;
            return nb;
        });
        synchronized (b) {
            double elapsed = (now.toEpochMilli() - b.last.toEpochMilli()) / 1000.0;
            b.tokens = Math.min(burst, b.tokens + elapsed * perSecond);
            b.last = now;
            if (b.tokens >= 1) {
                b.tokens -= 1;
                return 0;
            }
            return Math.max(1, (long) Math.ceil((1 - b.tokens) / perSecond));
        }
    }
}
