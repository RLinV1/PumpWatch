package dev.pumpwatch.api;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Clock;
import java.util.HashMap;
import java.util.Map;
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
        long lastMs;
    }

    private final Clock clock;
    private final double perSecond;
    private final double burst;
    private final Map<String, Bucket> buckets = new HashMap<>();
    private long nextSweepMs = Long.MIN_VALUE;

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

    /** A full bucket can be forgotten because a new bucket starts with the same budget. */
    private double available(Bucket bucket, long now) {
        double elapsed = Math.max(0, now - bucket.lastMs) / 1000.0;
        return Math.min(burst, bucket.tokens + elapsed * perSecond);
    }

    synchronized int trackedClients() {
        return buckets.size();
    }

    /** 0 when a token was taken, otherwise whole seconds until one is available. */
    synchronized long take(String client) {
        long now = clock.millis();
        Bucket bucket = buckets.get(client);
        if (bucket == null) {
            if (buckets.size() >= MAX_CLIENTS && now >= nextSweepMs) {
                buckets.values().removeIf(candidate -> available(candidate, now) >= burst);
                nextSweepMs = now + 1000;
            }
            // Keep active clients' limits intact when there is no room for a new client.
            if (buckets.size() >= MAX_CLIENTS) return 1;
            bucket = new Bucket();
            bucket.tokens = burst;
            bucket.lastMs = now;
            buckets.put(client, bucket);
        }
        bucket.tokens = available(bucket, now);
        bucket.lastMs = Math.max(now, bucket.lastMs);
        if (bucket.tokens >= 1) {
            bucket.tokens -= 1;
            return 0;
        }
        return Math.max(1, (long) Math.ceil((1 - bucket.tokens) / perSecond));
    }
}
