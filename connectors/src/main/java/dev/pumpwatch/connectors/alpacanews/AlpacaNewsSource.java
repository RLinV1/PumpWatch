package dev.pumpwatch.connectors.alpacanews;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pumpwatch.common.ArticleRecord;
import dev.pumpwatch.common.Fingerprints;
import dev.pumpwatch.common.Json;
import dev.pumpwatch.common.Keys;
import dev.pumpwatch.common.SchemaVersions;
import dev.pumpwatch.connectors.alpaca.TradeStream;
import dev.pumpwatch.connectors.core.NewsSink;
import dev.pumpwatch.connectors.core.NewsSource;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Alpaca News over WebSocket. Each {@link #run} is one connection: after subscribing it backfills over REST from the
 * newest article seen (or {@code backfill-minutes} ago on the very first run), so a drop or restart leaves no gap;
 * the sink's seen-item check removes the overlap. That position is saved, so a restart after hours of downtime
 * backfills from it (at most a day back). The scheduler restarts it with capped backoff.
 */
public final class AlpacaNewsSource implements NewsSource {
    static final String NAME = "alpaca-news";
    static final String SOURCE = "alpaca";
    static final String STREAM_URL = "wss://stream.data.alpaca.markets/v1beta1/news";
    private static final Logger log = LoggerFactory.getLogger(AlpacaNewsSource.class);
    private static final ObjectMapper MAPPER = Json.newMapper();
    private static final long SUBSCRIBE_TIMEOUT_SECONDS = 30;

    private final AlpacaNewsProperties props;
    private final List<String> symbols;
    private final TradeStream stream;
    private final NewsHistory history;
    private final Clock clock;

    private volatile boolean stopped;
    private volatile TradeStream.Connection current;
    private volatile Instant lastSeen; // newest created_at seen; saved, so a restart backfills from it
    private final dev.pumpwatch.connectors.core.ConnectorPositions positions; // null: in memory only
    private volatile Instant savedAt = Instant.MIN;
    /** A restart backfills at most this far back, however long the connector was down. */
    static final Duration MAX_RESUME = Duration.ofHours(24);
    static final Duration SAVE_EVERY = Duration.ofSeconds(5);
    /** Start of a backfill that has not finished (a page failed or the source stopped), or null. */
    private volatile Instant unfinishedGapFrom;

    AlpacaNewsSource(AlpacaNewsProperties props, List<String> watchlist, TradeStream stream, NewsHistory history,
                     Clock clock) {
        this(props, watchlist, stream, history, null, clock);
    }

    AlpacaNewsSource(AlpacaNewsProperties props, List<String> watchlist, TradeStream stream, NewsHistory history,
                     dev.pumpwatch.connectors.core.ConnectorPositions positions, Clock clock) {
        this.symbols = validate(props, watchlist);
        this.props = props;
        this.stream = stream;
        this.history = history;
        this.clock = clock;
        this.positions = positions;
        this.lastSeen = resumeFrom(positions == null ? null : positions.load(NAME), clock.instant());
    }

    /** The saved position, no older than {@link #MAX_RESUME} and never in the future; null when none is usable. */
    static Instant resumeFrom(String saved, Instant now) {
        if (saved == null) return null;
        try {
            Instant at = Instant.parse(saved);
            Instant floor = now.minus(MAX_RESUME);
            return at.isBefore(floor) ? floor : at.isAfter(now) ? now : at;
        } catch (java.time.format.DateTimeParseException e) {
            return null;
        }
    }

    /** Saves where a restart should backfill from: an unfinished backfill's start, else the newest article. */
    private void savePosition(boolean force) {
        if (positions == null) return;
        Instant now = clock.instant();
        if (!force && now.isBefore(savedAt.plus(SAVE_EVERY))) return;
        Instant at = unfinishedGapFrom != null ? unfinishedGapFrom : lastSeen;
        if (at == null) return;
        try {
            positions.save(NAME, at.toString());
            savedAt = now;
        } catch (RuntimeException e) { // the database being away must not stop the news; the next save retries
            log.warn("Alpaca News position not saved: {}", e.getClass().getSimpleName());
        }
    }

    /** Returns the normalized symbols (empty when subscribing to everything) or throws so the app refuses to start. */
    static List<String> validate(AlpacaNewsProperties p, List<String> watchlist) {
        if (blank(p.keyId()) || blank(p.secretKey()))
            throw new IllegalStateException("Alpaca News is enabled but ALPACA_KEY_ID / ALPACA_SECRET_KEY are not set");
        if (p.subscribeAll()) return List.of();
        var syms = List.copyOf(new LinkedHashSet<>(watchlist.stream().map(String::trim).filter(s -> !s.isEmpty())
                .map(Keys::tickerKey).toList()));
        if (syms.isEmpty())
            throw new IllegalStateException("pumpwatch.watchlist is empty; Alpaca News has nothing to subscribe to");
        return syms;
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public boolean streaming() {
        return true;
    }

    @Override
    public Duration interval() {
        return Duration.ZERO;
    }

    @Override
    public void stop() {
        stopped = true;
        savePosition(true);
        var c = current;
        if (c != null) c.close();
    }

    @Override
    public void run(NewsSink sink) throws Exception {
        var subscribed = new CompletableFuture<Void>();
        var closed = new CompletableFuture<Void>();
        // taken before connecting: live articles that arrive during the handshake must not shorten the backfill
        Instant from = unfinishedGapFrom != null ? unfinishedGapFrom
                : lastSeen != null ? lastSeen : clock.instant().minus(Duration.ofMinutes(props.backfillMinutes()));
        try {
            current = stream.open(URI.create(STREAM_URL), new TradeStream.Listener() {
                @Override
                public void onText(TradeStream.Connection c, String text) {
                    try {
                        handleFrame(c, text, subscribed, sink);
                    } catch (Exception e) {
                        // an article lost to a store error would be skipped forever: reconnect so the backfill from lastSeen runs
                        log.warn("Alpaca News frame failed, reconnecting to backfill: {}", e.toString());
                        c.close();
                    }
                }

                @Override
                public void onClose(String reason) {
                    log.info("Alpaca News stream closed: {}", reason);
                    closed.complete(null);
                }
            });
            try {
                CompletableFuture.anyOf(subscribed, closed).get(SUBSCRIBE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            } catch (TimeoutException e) {
                throw new IllegalStateException("Alpaca News did not confirm the subscription in "
                        + SUBSCRIBE_TIMEOUT_SECONDS + "s");
            }
            if (!subscribed.isDone()) throw new IllegalStateException("Alpaca News closed before subscribing (auth failed?)");
            unfinishedGapFrom = from; // live articles move lastSeen during the backfill; resume from here if it fails
            if (gapFill(sink, from)) {
                unfinishedGapFrom = null;
                savePosition(true);
            }
            while (!closed.isDone() && !stopped) {
                try {
                    closed.get(10, TimeUnit.SECONDS);
                } catch (TimeoutException e) {
                    sink.fetched(); // quiet news flow, connection still up
                }
            }
        } finally {
            var c = current;
            current = null;
            if (c != null) c.close();
        }
    }

    private void handleFrame(TradeStream.Connection c, String text, CompletableFuture<Void> subscribed, NewsSink sink)
            throws Exception {
        JsonNode root = MAPPER.readTree(text);
        for (JsonNode m : root.isArray() ? root : List.of(root)) {
            switch (m.path("T").asText()) {
                case "n" -> {
                    publish(sink, m);
                    sink.fetched();
                }
                case "success" -> {
                    String msg = m.path("msg").asText();
                    if (msg.equals("connected")) {
                        c.send(MAPPER.createObjectNode().put("action", "auth").put("key", props.keyId())
                                .put("secret", props.secretKey()).toString());
                    } else if (msg.equals("authenticated")) {
                        var sub = MAPPER.createObjectNode().put("action", "subscribe");
                        var arr = sub.putArray("news");
                        if (symbols.isEmpty()) arr.add("*");
                        else symbols.forEach(arr::add);
                        c.send(sub.toString());
                    }
                }
                case "subscription" -> {
                    log.info("Alpaca News subscribed ({})", symbols.isEmpty() ? "all" : symbols.size() + " symbols");
                    subscribed.complete(null);
                }
                case "error" -> {
                    log.warn("Alpaca News error {}: {}", m.path("code").asText(), m.path("msg").asText());
                    c.close();
                }
                default -> { }
            }
        }
    }

    /** The backfill starts this long before its position, for articles that arrive out of time order. */
    static final Duration GAP_FILL_MARGIN = Duration.ofSeconds(60);

    /** True when every page was read. */
    private boolean gapFill(NewsSink sink, Instant position) throws Exception {
        Instant end = clock.instant();
        Instant from = position.minus(GAP_FILL_MARGIN); // already-seen articles are skipped
        log.info("Alpaca News backfill from {} to {}", from, end);
        String token = null;
        do {
            var page = history.news(symbols, from, end, token);
            page.articles().forEach(a -> publish(sink, a));
            token = page.nextPageToken();
            sink.fetched();
        } while (token != null && !stopped);
        return token == null;
    }

    private void publish(NewsSink sink, JsonNode n) {
        ArticleRecord a;
        try {
            a = normalize(n, clock.instant());
        } catch (RuntimeException e) {
            log.warn("Alpaca News article skipped: {}", e.toString());
            return;
        }
        // false means stopped or interrupted (or already seen): keep the checkpoint so the next backfill covers it
        if (sink.publish(a) && (lastSeen == null || a.eventTime().isAfter(lastSeen))) {
            lastSeen = a.eventTime();
            savePosition(false);
        }
    }

    /** Works for both the stream frame and the REST item. Invalid symbols (e.g. crypto pairs) are dropped. */
    static ArticleRecord normalize(JsonNode n, Instant ingest) {
        var headline = n.path("headline").asText("");
        var tickers = new LinkedHashSet<String>();
        n.path("symbols").forEach(s -> {
            var t = Keys.tickerKey(s.asText());
            if (t.matches("[A-Z.]{1,10}")) tickers.add(t);
        });
        Instant created = Instant.parse(n.path("created_at").asText());
        // an article dated ahead of this clock (a wrong zone upstream) would fail the ingest skew check, and as the
        // checkpoint it would put the next gap fill's start after its end; Finnhub, RSS and Bluesky clamp the same way
        if (created.isAfter(ingest)) created = ingest;
        return new ArticleRecord(SchemaVersions.ARTICLE, created, ingest, SOURCE,
                n.path("id").asText(), headline, n.path("url").asText(null), List.copyOf(tickers),
                Fingerprints.fingerprint(headline));
    }
}
