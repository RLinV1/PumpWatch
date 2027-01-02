package dev.pumpwatch.connectors.alpaca;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pumpwatch.common.Json;
import dev.pumpwatch.connectors.core.RateLimiter;
import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** Pages through {@code GET /v2/stocks/trades}; every request waits on the rate limiter. */
public final class HttpTradeHistory implements TradeHistory {
    private static final Logger log = LoggerFactory.getLogger(HttpTradeHistory.class);
    public record Response(int status, String body, String retryAfterSeconds) {}

    /** Seam over the HTTP call so tests can fake it. Headers carry the credentials: implementations must not log them. */
    public interface Http {
        Response get(URI uri, String keyId, String secretKey) throws IOException, InterruptedException;
    }

    private static final ObjectMapper MAPPER = Json.newMapper();
    private static final int MAX_ATTEMPTS = 3;

    private final Http http;
    private final String baseUrl;
    private final String feed;
    private final String keyId;
    private final String secretKey;
    private final RateLimiter limiter;
    private final Clock clock;

    HttpTradeHistory(Http http, String baseUrl, String feed, String keyId, String secretKey, RateLimiter limiter,
                     Clock clock) {
        this.http = http;
        this.baseUrl = baseUrl;
        this.feed = feed;
        this.keyId = keyId;
        this.secretKey = secretKey;
        this.limiter = limiter;
        this.clock = clock;
    }

    public static Http jdk(HttpClient client) {
        return (uri, key, secret) -> {
            var req = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(30))
                    .header("APCA-API-KEY-ID", key).header("APCA-API-SECRET-KEY", secret).GET().build();
            var r = client.send(req, HttpResponse.BodyHandlers.ofInputStream());
            // a page is at most 10,000 trades; the deadline keeps a stalled body from holding the gap fill for good
            String body = dev.pumpwatch.connectors.core.Bodies.text(r.body(), 64 * 1024 * 1024, Duration.ofSeconds(90));
            return new Response(r.statusCode(), body, r.headers().firstValue("Retry-After").orElse(null));
        };
    }

    @Override
    public Page trades(List<String> symbols, Instant start, Instant end, String pageToken) throws IOException,
            InterruptedException {
        var url = new StringBuilder(baseUrl).append("/v2/stocks/trades?symbols=")
                .append(enc(String.join(",", symbols))).append("&start=").append(enc(start.toString()))
                .append("&end=").append(enc(end.toString())).append("&feed=").append(enc(feed))
                .append("&limit=10000&sort=asc");
        if (pageToken != null) url.append("&page_token=").append(enc(pageToken));
        var uri = URI.create(url.toString());
        for (int attempt = 1; ; attempt++) {
            limiter.acquire();
            var r = http.get(uri, keyId, secretKey);
            if (r.status() == 429) { // pause the shared limiter on the last attempt too, so the next request waits
                limiter.pauseUntil(clock.instant().plusSeconds(retryAfter(r.retryAfterSeconds())));
                if (attempt < MAX_ATTEMPTS) continue;
            }
            if (r.status() != 200) throw new IOException("Alpaca trades request failed with HTTP " + r.status());
            return parse(r.body());
        }
    }

    static Page parse(String body) throws IOException {
        var root = MAPPER.readTree(body);
        var out = new ArrayList<Trade>();
        int[] skipped = {0};
        root.path("trades").fields().forEachRemaining(e -> {
            for (var n : e.getValue()) {
                try {
                    out.add(Trade.parse(n, e.getKey()));
                } catch (RuntimeException bad) { // one malformed trade must not fail the page and stall the gap fill
                    skipped[0]++;
                }
            }
        });
        if (skipped[0] > 0) log.warn("skipped {} malformed trades in a history page", skipped[0]);
        var next = root.path("next_page_token");
        return new Page(out, next.isNull() || next.isMissingNode() ? null : next.asText());
    }

    private static long retryAfter(String header) {
        try {
            return header == null ? 60 : Math.max(1, Long.parseLong(header.trim()));
        } catch (NumberFormatException e) {
            return 60;
        }
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
