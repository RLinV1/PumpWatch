package dev.pumpwatch.connectors.alpaca;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pumpwatch.common.Json;
import dev.pumpwatch.common.Keys;
import dev.pumpwatch.common.SchemaVersions;
import dev.pumpwatch.common.TickRecord;
import dev.pumpwatch.common.Topics;
import dev.pumpwatch.connectors.core.Connector;
import dev.pumpwatch.connectors.core.ConnectorPositions;
import dev.pumpwatch.connectors.core.ConnectorPublisher;
import dev.pumpwatch.connectors.core.SeenItems;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Streams Alpaca trades into the ticks topic. On reconnect it backfills from the last trade seen before the drop;
 * live and gap-filled trades share one dedupe check, so nothing is published twice.
 *
 * <p>shortcut: gap-filled trades may interleave with live ones for the same ticker (the spec allows "alongside");
 * hold live ticks until the backfill ends if strict per-ticker order across a reconnect is needed.
 */
public final class AlpacaConnector implements Connector {
    static final String NAME = "alpaca";
    private static final Logger log = LoggerFactory.getLogger(AlpacaConnector.class);
    private static final ObjectMapper MAPPER = Json.newMapper();
    private static final long SUBSCRIBE_TIMEOUT_SECONDS = 30;
    private static final Duration MAX_GAP_FILL = Duration.ofHours(24);
    /**
     * A gap fill starts this long before the last saved trade. One frame can hold trades out of time order, and a
     * late print can arrive after a newer one; without the margin a trade older than lastSeen that was lost at the
     * disconnect is never filled. Already-seen trades are skipped, so the overlap costs nothing downstream.
     */
    static final Duration GAP_FILL_MARGIN = Duration.ofSeconds(60);
    /** How often a live, caught-up stream sends a heartbeat tick for each recently traded symbol. */
    static final Duration HEARTBEAT_EVERY = Duration.ofMinutes(1);
    /**
     * How long after a symbol's last trade the heartbeats go on: long enough for the pipeline's 30 minute windows and
     * the 2 minute pane grace to close (about 33 minutes), then they stop, so nights and weekends stay quiet.
     */
    static final Duration HEARTBEAT_FOR = Duration.ofMinutes(40);
    /**
     * How often every subscribed symbol gets a heartbeat, traded or not. Kafka Streams keeps time per partition, so
     * a halted stock alone on its partition otherwise froze the clock there, and the flag outcome sweep (which needs
     * four days without a trade) never ran for it. Once an hour is about 170 records a symbol a week.
     */
    static final Duration HEARTBEAT_ALL_EVERY = Duration.ofHours(1);

    private final AlpacaProperties props;
    private final List<String> symbols;
    private final ConnectorPublisher publisher;
    private final TradeStream stream;
    private final TradeHistory history;
    private final SeenItems seen;
    private final ConnectorPositions positions;
    private final Clock clock;
    private final String streamUrl;

    private volatile boolean stopped;
    private volatile Thread thread;
    private volatile TradeStream.Connection current;
    private Instant lastSeen; // guarded by this
    private long lastSavedMs; // guarded by this
    private Instant gapFrom;  // set when a session ends, cleared once a backfill from it succeeded; session thread only
    /** Start of a gap fill that has not finished, or null. The saved position never moves past it. */
    private volatile Instant fillingFrom;
    /** Latest trade time per symbol (ticker key), for the heartbeats. Guarded by this. */
    private final java.util.Map<String, Instant> lastTradeAt = new java.util.HashMap<>();
    private Instant lastHeartbeat = Instant.EPOCH; // session thread only
    private Instant lastHeartbeatAll = Instant.EPOCH; // session thread only

    AlpacaConnector(AlpacaProperties props, List<String> watchlist, ConnectorPublisher publisher,
                    TradeStream stream, TradeHistory history, SeenItems seen, ConnectorPositions positions, Clock clock) {
        this.symbols = validate(props, watchlist);
        this.props = props;
        this.publisher = publisher;
        this.stream = stream;
        this.history = history;
        this.seen = seen;
        this.positions = positions;
        this.clock = clock;
        this.streamUrl = "wss://stream.data.alpaca.markets/v2/" + props.feed();
    }

    /** Free-tier guard rails: returns the normalized symbols or throws, so the app refuses to start. */
    static List<String> validate(AlpacaProperties p, List<String> watchlist) {
        var syms = List.copyOf(new LinkedHashSet<>(watchlist.stream().map(String::trim).filter(s -> !s.isEmpty())
                .map(Keys::tickerKey).toList()));
        if (syms.isEmpty()) throw new IllegalStateException("pumpwatch.watchlist is empty; Alpaca has nothing to subscribe to");
        if (syms.size() > p.symbolLimit())
            throw new IllegalStateException("watchlist has " + syms.size() + " symbols but the " + p.plan()
                    + " plan limit is " + p.symbolLimit() + " (pumpwatch.sources.alpaca.symbol-limit)");
        if (blank(p.keyId()) || blank(p.secretKey()))
            throw new IllegalStateException("Alpaca is enabled but ALPACA_KEY_ID / ALPACA_SECRET_KEY are not set");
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
    public void start() {
        if (thread != null) return;
        var saved = positions.load(NAME);
        if (saved != null) {
            synchronized (this) {
                lastSeen = gapFrom = Instant.parse(saved);
            }
        }
        log.info("Alpaca connector starting: plan={} feed={} symbols={} (limit {})", props.plan(), props.feed(),
                symbols.size(), props.symbolLimit());
        thread = Thread.ofPlatform().daemon().name("alpaca-stream").start(this::runForever);
    }

    @Override
    public void stop() {
        stopped = true;
        synchronized (this) {
            Instant at = position();
            if (at != null) positions.save(NAME, at.toString());
        }
        var c = current;
        if (c != null) c.close();
        var t = thread;
        if (t != null) t.interrupt();
    }

    static Duration backoff(int attempt) {
        return Duration.ofSeconds(Math.min(60, 1L << Math.min(attempt, 6)));
    }

    private void runForever() {
        int attempt = 0;
        while (!stopped) {
            try {
                if (session()) attempt = 0;
            } catch (InterruptedException e) {
                return;
            } catch (Exception e) {
                log.warn("Alpaca stream failed: {}", e.toString());
            }
            if (stopped) return;
            try {
                Thread.sleep(backoff(attempt++));
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    /** One connection: auth, subscribe, backfill any pending gap, then live until it closes. True if it got subscribed. */
    boolean session() throws Exception {
        var subscribed = new CompletableFuture<Void>();
        var closed = new CompletableFuture<Void>();
        Instant started = clock.instant();
        if (gapFrom != null) fillingFrom = gapFrom; // live trades may arrive before and during the fill
        try {
            current = stream.open(URI.create(streamUrl), new TradeStream.Listener() {
                @Override
                public void onText(TradeStream.Connection c, String text) {
                    try {
                        handleFrame(c, text, subscribed);
                    } catch (Exception e) {
                        // a tick lost to a store error would be skipped forever: reconnect so the gap fill from lastSeen runs
                        log.warn("Alpaca frame failed, reconnecting to backfill: {}", e.toString());
                        c.close();
                    }
                }

                @Override
                public void onClose(String reason) {
                    log.info("Alpaca stream closed: {}", reason);
                    closed.complete(null);
                }
            });
            try {
                CompletableFuture.anyOf(subscribed, closed).get(SUBSCRIBE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            } catch (TimeoutException e) {
                log.warn("Alpaca did not confirm the subscription within {}s", SUBSCRIBE_TIMEOUT_SECONDS);
                return false;
            }
            if (!subscribed.isDone()) return false;
            if (gapFrom != null && gapFill(gapFrom)) {
                gapFrom = null;
                fillingFrom = null;
            }
            while (!closed.isDone()) {
                try {
                    closed.get(10, TimeUnit.SECONDS);
                } catch (TimeoutException e) {
                    publisher.markFetched(); // quiet market, connection still up
                    if (gapFrom == null) heartbeats(); // caught up: only then may the pipeline's clock move on
                }
            }
            return true;
        } finally {
            var c = current;
            current = null;
            if (c != null) c.close();
            synchronized (this) {
                // no saved tick yet (first trade failed, or none arrived): backfill from when this session started
                if (gapFrom == null) gapFrom = lastSeen != null ? lastSeen : started;
            }
        }
    }

    private void handleFrame(TradeStream.Connection c, String text, CompletableFuture<Void> subscribed) throws Exception {
        JsonNode root = MAPPER.readTree(text);
        for (JsonNode m : root.isArray() ? root : List.of(root)) {
            switch (m.path("T").asText()) {
                case "t" -> {
                    Trade t;
                    try {
                        t = Trade.parse(m, m.get("S").asText());
                    } catch (RuntimeException e) {
                        log.warn("Alpaca trade skipped: {}", e.toString());
                        continue;
                    }
                    publish(t);
                    publisher.markFetched();
                }
                case "success" -> {
                    String msg = m.path("msg").asText();
                    if (msg.equals("connected")) {
                        var auth = MAPPER.createObjectNode().put("action", "auth").put("key", props.keyId())
                                .put("secret", props.secretKey());
                        c.send(auth.toString());
                    } else if (msg.equals("authenticated")) {
                        var sub = MAPPER.createObjectNode().put("action", "subscribe");
                        var arr = sub.putArray("trades");
                        symbols.forEach(arr::add);
                        c.send(sub.toString());
                    }
                }
                case "subscription" -> {
                    log.info("Alpaca subscribed to {} symbols", symbols.size());
                    subscribed.complete(null);
                }
                case "error" -> {
                    log.warn("Alpaca error {}: {}", m.path("code").asText(), m.path("msg").asText());
                    c.close();
                }
                default -> { }
            }
        }
    }

    /** True when every page was read. */
    private boolean gapFill(Instant requested) throws Exception {
        Instant end = clock.instant();
        Instant from = requested.minus(GAP_FILL_MARGIN);
        if (from.isBefore(end.minus(MAX_GAP_FILL))) from = end.minus(MAX_GAP_FILL);
        log.info("Alpaca gap fill from {} to {}", from, end);
        String token = null;
        do {
            var page = history.trades(symbols, from, end, token);
            for (var t : page.trades().stream().sorted(Comparator.comparing(Trade::time)).toList()) publish(t);
            token = page.nextPageToken();
            publisher.markFetched();
        } while (token != null && !stopped);
        return token == null;
    }

    /**
     * One heartbeat tick (size 0, see {@link TickRecord#heartbeat}) per symbol that traded in the last
     * {@link #HEARTBEAT_FOR}, at most once per {@link #HEARTBEAT_EVERY}, and one for every subscribed symbol once per
     * {@link #HEARTBEAT_ALL_EVERY}. It lets the pipeline close the windows of a
     * symbol that went quiet (after the close, or a halt) instead of waiting for its next trade. A heartbeat is not a
     * trade: it is never marked seen and never moves the saved position. Skipped while the buffer is full.
     */
    void heartbeats() {
        Instant now = clock.instant();
        if (Duration.between(lastHeartbeat, now).compareTo(HEARTBEAT_EVERY) < 0) return;
        lastHeartbeat = now;
        List<String> due;
        synchronized (this) {
            lastTradeAt.values().removeIf(at -> at.isBefore(now.minus(HEARTBEAT_FOR)));
            var set = new java.util.LinkedHashSet<>(lastTradeAt.keySet());
            if (Duration.between(lastHeartbeatAll, now).compareTo(HEARTBEAT_ALL_EVERY) >= 0) {
                lastHeartbeatAll = now;
                symbols.forEach(sym -> set.add(Keys.tickerKey(sym)));
            }
            due = List.copyOf(set);
        }
        for (String ticker : due) {
            if (stopped || !publisher.isAcceptingRecords()) return;
            publisher.offer(Topics.TICKS, ticker, TickRecord.heartbeat(now, ticker));
        }
    }

    /** lastSeen, or the start of an unfinished gap fill when that is earlier, so a restart fills the rest. */
    private Instant position() {
        Instant floor = fillingFrom;
        return floor != null && (lastSeen == null || floor.isBefore(lastSeen)) ? floor : lastSeen;
    }

    /** Waits for buffer space, drops already-seen trades, publishes the rest keyed by ticker. */
    private synchronized void publish(Trade t) {
        try {
            while (!publisher.isAcceptingRecords() && !stopped) Thread.sleep(50);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        if (stopped || seen.isSeen(NAME, t.dedupeKey())) return;
        var tick = new TickRecord(SchemaVersions.TICK, t.time(), clock.instant(), t.symbol(), t.price(), t.size(),
                t.exchange());
        if (!publisher.offer(Topics.TICKS, Keys.tickerKey(t.symbol()), tick)) return;
        seen.markNew(NAME, t.dedupeKey());
        if (lastSeen == null || t.time().isAfter(lastSeen)) lastSeen = t.time();
        lastTradeAt.merge(tick.ticker(), t.time(), (a, b) -> a.isAfter(b) ? a : b);
        long now = clock.millis();
        if (now - lastSavedMs >= 1000) { // at most about once a second; stop() saves the rest
            positions.save(NAME, position().toString());
            lastSavedMs = now;
        }
    }
}
