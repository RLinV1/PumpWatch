package dev.pumpwatch.connectors.alpacasignals;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pumpwatch.common.DailyBar;
import dev.pumpwatch.common.Json;
import dev.pumpwatch.common.Keys;
import dev.pumpwatch.common.SchemaVersions;
import dev.pumpwatch.connectors.alpaca.HttpTradeHistory;
import dev.pumpwatch.connectors.core.RateLimiter;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Alpaca REST reads for the market signals: daily stock bars, option contracts (for open interest) and option chain
 * snapshots. Every request waits on the rate limiter and a 429 is retried after Retry-After.
 */
final class HttpMarketData {
    static final ZoneId NEW_YORK = ZoneId.of("America/New_York");
    private static final ObjectMapper MAPPER = Json.newMapper();
    private static final int MAX_ATTEMPTS = 3;
    private static final int MAX_PAGES = 50;

    /** One option contract's day so far. {@code todayVolume} is 0 when it has not traded today. */
    record Snap(String symbol, String type, double strike, String expiration, long todayVolume, long prevVolume,
                double averagePrice, Double impliedVolatility) {}

    private final HttpTradeHistory.Http http;
    private final AlpacaSignalsProperties props;
    private final RateLimiter limiter;
    private final Clock clock;

    /** Called after every successful response, so a cycle that runs for minutes still counts as fetching. */
    private volatile Runnable onFetched = () -> {};

    void onFetched(Runnable r) {
        onFetched = r;
    }

    HttpMarketData(HttpTradeHistory.Http http, AlpacaSignalsProperties props, RateLimiter limiter, Clock clock) {
        this.http = http;
        this.props = props;
        this.limiter = limiter;
        this.clock = clock;
    }

    /** Finished days from {@code from} to {@code to} inclusive, all symbols, in the configured bars feed. */
    List<DailyBar> dailyBars(List<String> symbols, LocalDate from, LocalDate to) throws IOException, InterruptedException {
        List<DailyBar> out = new ArrayList<>();
        Instant now = clock.instant();
        String token = null;
        for (int page = 0; page < MAX_PAGES; page++) {
            var url = new StringBuilder(props.dataUrl()).append("/v2/stocks/bars?symbols=")
                    .append(enc(String.join(",", symbols))).append("&timeframe=1Day&start=").append(from)
                    .append("&end=").append(to).append("&adjustment=split&feed=").append(enc(props.barsFeed()))
                    .append("&limit=10000&sort=asc");
            if (token != null) url.append("&page_token=").append(enc(token));
            JsonNode root = get(url.toString());
            root.path("bars").fields().forEachRemaining(e -> {
                for (JsonNode n : e.getValue()) {
                    Instant t = time(n);
                    if (t == null) continue; // one unreadable bar must not throw away the others
                    String day = LocalDate.ofInstant(t, NEW_YORK).toString();
                    if (day.compareTo(to.toString()) > 0) continue; // never today's unfinished bar
                    out.add(new DailyBar(SchemaVersions.DAILY_BAR, t, now, Keys.tickerKey(e.getKey()), day,
                            n.path("o").asDouble(), n.path("h").asDouble(), n.path("l").asDouble(),
                            n.path("c").asDouble(), n.path("v").asLong(), props.barsFeed()));
                }
            });
            token = next(root);
            if (token == null) break;
        }
        return out;
    }

    /** Open interest (as of the previous close) of the active contracts expiring between today and {@code until}. */
    Map<String, Long> openInterest(String underlying, LocalDate today, LocalDate until) throws IOException,
            InterruptedException {
        Map<String, Long> out = new HashMap<>();
        String token = null;
        for (int page = 0; page < MAX_PAGES; page++) {
            var url = new StringBuilder(props.tradingUrl()).append("/v2/options/contracts?underlying_symbols=")
                    .append(enc(underlying)).append("&status=active&expiration_date_gte=").append(today)
                    .append("&expiration_date_lte=").append(until).append("&limit=10000");
            if (token != null) url.append("&page_token=").append(enc(token));
            JsonNode root = get(url.toString());
            for (JsonNode c : root.path("option_contracts")) {
                String oi = c.path("open_interest").asText("");
                if (!oi.isBlank()) {
                    try {
                        out.put(c.path("symbol").asText(), Long.parseLong(oi.trim()));
                    } catch (NumberFormatException e) {
                        // a contract without a readable open interest counts as unknown
                    }
                }
            }
            token = next(root);
            if (token == null) break;
        }
        return out;
    }

    /** The chain of {@code underlying} expiring by {@code until}, in the configured options feed. */
    List<Snap> snapshots(String underlying, LocalDate today, LocalDate until) throws IOException, InterruptedException {
        List<Snap> out = new ArrayList<>();
        String token = null;
        for (int page = 0; page < MAX_PAGES; page++) {
            var url = new StringBuilder(props.dataUrl()).append("/v1beta1/options/snapshots/").append(enc(underlying))
                    .append("?feed=").append(enc(props.optionsFeed())).append("&expiration_date_lte=").append(until)
                    .append("&limit=1000");
            if (token != null) url.append("&page_token=").append(enc(token));
            JsonNode root = get(url.toString());
            root.path("snapshots").fields().forEachRemaining(e -> {
                Snap s = snap(e.getKey(), e.getValue(), today);
                if (s != null) out.add(s);
            });
            token = next(root);
            if (token == null) break;
        }
        return out;
    }

    /**
     * Reads one snapshot. The daily bar is today's only when its New York date is today; otherwise the contract has
     * not traded today and that bar is the previous session.
     */
    static Snap snap(String symbol, JsonNode n, LocalDate today) {
        var occ = Occ.parse(symbol);
        if (occ == null) return null;
        JsonNode daily = n.path("dailyBar"), prev = n.path("prevDailyBar");
        Instant dailyAt = time(daily);
        boolean dailyIsToday = dailyAt != null && LocalDate.ofInstant(dailyAt, NEW_YORK).equals(today);
        long todayVolume = dailyIsToday ? daily.path("v").asLong() : 0;
        long prevVolume = dailyIsToday ? prev.path("v").asLong() : daily.path("v").asLong();
        double vw = dailyIsToday ? daily.path("vw").asDouble(0) : 0;
        double avg = vw > 0 ? vw : dailyIsToday ? daily.path("c").asDouble(0) : 0;
        Double iv = n.hasNonNull("impliedVolatility") ? n.get("impliedVolatility").asDouble() : null;
        return new Snap(symbol, occ.type(), occ.strike(), occ.expiration(), todayVolume, prevVolume, avg, iv);
    }

    /** An OCC option symbol: root, yyMMdd expiration, C or P, strike x 1000 in 8 digits. */
    record Occ(String root, String expiration, String type, double strike) {
        static Occ parse(String s) {
            if (s == null || s.length() < 16) return null;
            int n = s.length();
            String date = s.substring(n - 15, n - 9), cp = s.substring(n - 9, n - 8), strike = s.substring(n - 8);
            if (!date.matches("\\d{6}") || !strike.matches("\\d{8}") || !(cp.equals("C") || cp.equals("P"))) return null;
            String exp = "20" + date.substring(0, 2) + "-" + date.substring(2, 4) + "-" + date.substring(4, 6);
            return new Occ(s.substring(0, n - 15), exp, cp.equals("C") ? "call" : "put", Long.parseLong(strike) / 1000.0);
        }
    }

    private JsonNode get(String url) throws IOException, InterruptedException {
        URI uri = URI.create(url);
        for (int attempt = 1; ; attempt++) {
            limiter.acquire();
            var r = http.get(uri, props.keyId(), props.secretKey());
            if (r.status() == 429) { // pause the shared limiter on the last attempt too, so the next request waits
                limiter.pauseUntil(clock.instant().plusSeconds(retryAfter(r.retryAfterSeconds())));
                if (attempt < MAX_ATTEMPTS) continue;
            }
            if (r.status() != 200) throw new IOException("Alpaca request failed with HTTP " + r.status() + " for "
                    + uri.getPath());
            JsonNode root = MAPPER.readTree(r.body());
            onFetched.run();
            return root;
        }
    }

    /** The bar's "t" time, or null when it is missing or not an ISO instant. */
    static Instant time(JsonNode n) {
        JsonNode t = n.path("t");
        if (!t.isTextual()) return null;
        try {
            return Instant.parse(t.asText());
        } catch (java.time.format.DateTimeParseException e) {
            return null;
        }
    }

    private static String next(JsonNode root) {
        JsonNode t = root.path("next_page_token");
        return t.isNull() || t.isMissingNode() || t.asText().isBlank() ? null : t.asText();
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
