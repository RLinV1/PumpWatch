package dev.pumpwatch.connectors.alpacasignals;

import dev.pumpwatch.common.Keys;
import dev.pumpwatch.common.Topics;
import dev.pumpwatch.connectors.core.Connector;
import dev.pumpwatch.connectors.core.ConnectorPublisher;
import java.io.IOException;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Feeds the market signals. Once per New York day it publishes the last {@code barsDays} finished daily bars of every
 * watchlist ticker (week and month run-ups, and how big a normal day is) and reads open interest; every
 * {@code interval} during market hours it reads each ticker's option chain and publishes one summary.
 *
 * <p>Limit: market hours are weekdays 09:35 to 16:15 New York; exchange holidays are not known, so on a holiday the
 * chain shows no trading today and nothing is published.
 */
public final class AlpacaSignalsConnector implements Connector {
    static final String NAME = "alpaca-signals";
    private static final Logger log = LoggerFactory.getLogger(AlpacaSignalsConnector.class);
    private static final LocalTime OPEN = LocalTime.of(9, 35), CLOSE = LocalTime.of(16, 15);

    /** Where records go; the connector waits while it returns false. */
    @FunctionalInterface
    interface Sink {
        boolean offer(String topic, String key, Object record);
    }

    private final AlpacaSignalsProperties props;
    private final List<String> symbols;
    private final HttpMarketData data;
    private final ConnectorPublisher publisher;
    private final Clock clock;
    private final Map<String, Long> openInterest = new HashMap<>();
    private LocalDate barsDay;
    private LocalDate openInterestDay;
    private Instant openInterestRetryAt = Instant.MIN;
    /** After a load where every symbol failed, the next try waits this long (not until tomorrow). */
    static final java.time.Duration OPEN_INTEREST_RETRY = java.time.Duration.ofMinutes(15);
    private volatile boolean stopped;
    private volatile Thread thread;

    AlpacaSignalsConnector(AlpacaSignalsProperties props, List<String> watchlist, HttpMarketData data,
                           ConnectorPublisher publisher, Clock clock) {
        this.symbols = validate(props, watchlist);
        this.props = props;
        this.data = data;
        if (publisher != null) data.onFetched(publisher::markFetched);
        this.publisher = publisher;
        this.clock = clock;
    }

    static List<String> validate(AlpacaSignalsProperties p, List<String> watchlist) {
        var syms = List.copyOf(new LinkedHashSet<>(watchlist.stream().map(String::trim).filter(s -> !s.isEmpty())
                .map(Keys::tickerKey).toList()));
        if (syms.isEmpty()) throw new IllegalStateException("pumpwatch.watchlist is empty; alpaca-signals has nothing to read");
        if (syms.size() > p.symbolLimit())
            throw new IllegalStateException("watchlist has " + syms.size() + " symbols but alpaca-signals reads at most "
                    + p.symbolLimit() + " (pumpwatch.sources.alpaca-signals.symbol-limit)");
        if (p.keyId() == null || p.keyId().isBlank() || p.secretKey() == null || p.secretKey().isBlank())
            throw new IllegalStateException("alpaca-signals is enabled but ALPACA_KEY_ID / ALPACA_SECRET_KEY are not set");
        if (!p.optionsFeed().equals("indicative") && !p.optionsFeed().equals("opra"))
            throw new IllegalStateException("pumpwatch.sources.alpaca-signals.options-feed must be indicative or opra");
        return syms;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public void start() {
        if (thread != null) return;
        log.info("alpaca-signals starting: {} symbols, {}", symbols.size(), props);
        thread = Thread.ofPlatform().daemon().name("alpaca-signals").start(this::loop);
    }

    @Override
    public void stop() {
        stopped = true;
        var t = thread;
        if (t != null) t.interrupt();
    }

    private void loop() {
        int failures = 0;
        while (!stopped) {
            Duration wait = props.interval();
            boolean ok = false;
            try {
                poll(clock.instant(), this::offerWaiting);
                publisher.markFetched();
                failures = 0;
                ok = true;
            } catch (InterruptedException e) {
                return;
            } catch (Exception e) {
                failures++;
                wait = Duration.ofSeconds(Math.min(props.interval().toSeconds(), 30L << Math.min(failures, 4)));
                log.warn("alpaca-signals failed: {}", e.toString());
            }
            try {
                sleep(wait, ok);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    /**
     * Waits for the next cycle. The cycle runs every 15 minutes but health turns DOWN after two without a fetch, so
     * after a good cycle the wait itself counts as fetching, in slices shorter than that limit. After a failed cycle
     * it does not, and health reports the failure.
     */
    private void sleep(Duration wait, boolean ok) throws InterruptedException {
        long left = wait.toMillis();
        while (left > 0 && !stopped) {
            long slice = Math.min(left, HEALTH_SLICE.toMillis());
            Thread.sleep(slice);
            left -= slice;
            if (ok) publisher.markFetched();
        }
    }

    static final Duration HEALTH_SLICE = Duration.ofSeconds(30);

    private boolean offerWaiting(String topic, String key, Object record) {
        try {
            while (!stopped && !publisher.offer(topic, key, record)) Thread.sleep(50);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        return !stopped;
    }

    static boolean marketHours(Instant now) {
        ZonedDateTime ny = now.atZone(HttpMarketData.NEW_YORK);
        if (ny.getDayOfWeek() == DayOfWeek.SATURDAY || ny.getDayOfWeek() == DayOfWeek.SUNDAY) return false;
        LocalTime t = ny.toLocalTime();
        return !t.isBefore(OPEN) && !t.isAfter(CLOSE);
    }

    /** One cycle; package-private so tests can drive it with a fake clock and sink. */
    void poll(Instant now, Sink sink) throws IOException, InterruptedException {
        LocalDate today = LocalDate.ofInstant(now, HttpMarketData.NEW_YORK);
        if (props.bars() && !today.equals(barsDay)) {
            try {
                var bars = data.dailyBars(symbols, today.minusDays(props.barsDays()), today.minusDays(1));
                for (var b : bars) if (!sink.offer(Topics.DAILY_BARS, b.ticker(), b)) return;
                barsDay = today;
                log.info("alpaca-signals published {} daily bars", bars.size());
            } catch (IOException e) {
                // bars are retried next cycle; options activity below must not stop because the bars feed failed
                log.warn("alpaca-signals daily bars failed: {}", e.getClass().getSimpleName());
            }
        }
        if (!props.options() || !marketHours(now)) return;
        LocalDate until = today.plusDays(props.optionsDays());
        if (!today.equals(openInterestDay) && !now.isBefore(openInterestRetryAt)) {
            openInterest.clear();
            int loaded = 0;
            for (String s : symbols) {
                try {
                    openInterest.putAll(data.openInterest(s, today, until));
                    loaded++;
                } catch (IOException | RuntimeException e) { // one symbol (no listed options, a 4xx, bad JSON) must not hold back the others
                    log.warn("alpaca-signals open interest for {} failed: {}", s, e.getClass().getSimpleName());
                }
            }
            if (loaded == 0 && !symbols.isEmpty()) {
                // an outage at the first cycle would otherwise leave open interest at 0 for the whole day
                openInterestRetryAt = now.plus(OPEN_INTEREST_RETRY);
                log.info("alpaca-signals open interest failed for every symbol, trying again in {}", OPEN_INTEREST_RETRY);
            } else {
                // a partial day is kept: refetching every symbol each cycle would spend the shared budget on one bad one
                openInterestDay = today;
                if (loaded < symbols.size()) log.info("alpaca-signals open interest loaded with gaps, next full load tomorrow");
            }
        }
        for (String s : symbols) {
            List<HttpMarketData.Snap> chain;
            try {
                chain = data.snapshots(s, today, until);
            } catch (IOException | RuntimeException e) {
                log.warn("alpaca-signals options snapshots for {} failed: {}", s, e.getClass().getSimpleName());
                continue;
            }
            var activity = OptionsAggregator.aggregate(s, props.optionsFeed(), chain, openInterest, now);
            if (activity != null && !sink.offer(Topics.OPTIONS_ACTIVITY, activity.ticker(), activity)) return;
        }
    }
}
