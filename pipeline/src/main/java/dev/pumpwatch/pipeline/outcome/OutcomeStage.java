package dev.pumpwatch.pipeline.outcome;

import dev.pumpwatch.common.Flag;
import dev.pumpwatch.common.FlagOutcome;
import dev.pumpwatch.common.Json;
import dev.pumpwatch.common.TickRecord;
import dev.pumpwatch.common.Topics;
import dev.pumpwatch.common.Validator;
import dev.pumpwatch.pipeline.EventTime;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.apache.kafka.common.serialization.Serdes;
import org.apache.kafka.streams.KeyValue;
import org.apache.kafka.streams.StreamsBuilder;
import org.apache.kafka.streams.kstream.Consumed;
import org.apache.kafka.streams.kstream.Produced;
import org.apache.kafka.streams.processor.PunctuationType;
import org.apache.kafka.streams.processor.api.Processor;
import org.apache.kafka.streams.processor.api.ProcessorContext;
import org.apache.kafka.streams.processor.api.Record;
import org.apache.kafka.streams.state.KeyValueStore;
import org.apache.kafka.streams.state.Stores;
import org.apache.kafka.streams.state.WindowStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * flags + ticks to flag-outcomes: after each flag, follows the ticker's trades and publishes what the price did 1 hour,
 * 1 day and 5 days later, including whether it gave back a quarter or more from its post-flag high. This is how a
 * flag can be checked against what happened next, the closest thing to a label that live data gives.
 * The trade history covers up to one hour of delay between a flag's event time and its arrival here, trade by trade.
 * A flag that arrives later, as after a long outage when the ticks catch up before the flags, is measured from
 * per-minute price summaries kept for {@link #LATE_HISTORY}, to within a minute.
 */
public final class OutcomeStage {
    public static final String STORE = "flag-outcome-state";
    static final String RECENT_TRADES = "flag-outcome-recent-trades";
    // The flagger waits for feature windows to close, so newer ticks regularly arrive before the flag.
    static final Duration TRADE_HISTORY = Duration.ofHours(1);
    static final String RECENT_MINUTES = "flag-outcome-recent-minutes";
    /**
     * How late a flag can arrive and still be measured: per-minute summaries (first, highest and last trade of each
     * minute) cover this long. Three days covers an outage over a weekend; at most 1,440 small rows a trading ticker a day.
     */
    static final Duration LATE_HISTORY = Duration.ofDays(3);
    static final long MINUTE_MS = 60_000;
    public static final List<Duration> HORIZONS = List.of(Duration.ofHours(1), Duration.ofDays(1), Duration.ofDays(5));
    /**
     * Open flags per ticker are capped (each trade reads and writes the list). At about 13 flags a session, 5 days of
     * one heavily flagged ticker fit. Past the cap the flag with the fewest horizons left goes first, oldest first
     * among those, so a new flag never costs an old one more than its last outcome.
     */
    static final int MAX_OPEN = 100;
    /**
     * A ticker with no trade for this long while the stream moves on has stopped trading (a halt or an SEC suspension,
     * the usual end of a pump). Its due horizons are then published at its last price. Four days covers a long weekend,
     * so an ordinary stock is still measured at its first trade after the horizon.
     */
    static final Duration HALTED_AFTER = Duration.ofDays(4);
    static final Duration SWEEP_EVERY = Duration.ofMinutes(5);
    private static final Logger log = LoggerFactory.getLogger(OutcomeStage.class);

    private OutcomeStage() {}

    /** Per ticker: the last trade seen and the flags still waiting for a horizon. */
    record State(long lastMs, double lastPrice, List<Open> open) {
        State {
            open = open == null ? List.of() : open;
        }
    }

    /** One flag being followed. price is 0 until a trade gives one; done counts the horizons already published. */
    record Open(long raisedMs, double score, String model, double price, double peak, int done) {}

    /** One input, either a flag or a trade, so both go through one processor keyed by ticker. */
    record Event(Flag flag, TickRecord tick) {}

    /** One minute of a ticker's trades: the first, the highest and the last, with the times of the first and last. */
    record Minute(long firstMs, double first, double max, long lastMs, double last) {
        static Minute of(long ms, double price) {
            return new Minute(ms, price, price, ms, price);
        }

        Minute with(long ms, double price) {
            boolean earlier = ms < firstMs, later = ms >= lastMs;
            return new Minute(earlier ? ms : firstMs, earlier ? price : first, Math.max(max, price),
                    later ? ms : lastMs, later ? price : last);
        }

        String encode() {
            return firstMs + "," + first + "," + max + "," + lastMs + "," + last;
        }

        static Minute decode(String s) {
            String[] p = s.split(",");
            return new Minute(Long.parseLong(p[0]), Double.parseDouble(p[1]), Double.parseDouble(p[2]),
                    Long.parseLong(p[3]), Double.parseDouble(p[4]));
        }
    }

    public static void build(StreamsBuilder b) {
        Consumed<String, String> consumed =
                Consumed.with(Serdes.String(), Serdes.String()).withTimestampExtractor(new EventTime());
        b.addStateStore(Stores.keyValueStoreBuilder(Stores.persistentKeyValueStore(STORE), Serdes.String(), Serdes.String())
                .withLoggingEnabled(Map.of()));
        b.addStateStore(Stores.windowStoreBuilder(
                Stores.persistentWindowStore(RECENT_TRADES, TRADE_HISTORY, Duration.ofMillis(1), true),
                Serdes.String(), Serdes.Double()));
        b.addStateStore(Stores.windowStoreBuilder(
                Stores.persistentWindowStore(RECENT_MINUTES, LATE_HISTORY, Duration.ofMinutes(1), false),
                Serdes.String(), Serdes.String()));
        var flags = b.stream(Topics.FLAGS, consumed).flatMapValues(OutcomeStage::flag);
        var ticks = b.stream(Topics.TICKS, consumed).flatMapValues(OutcomeStage::tick);
        flags.merge(ticks)
                .process(Follow::new, STORE, RECENT_TRADES, RECENT_MINUTES)
                .flatMapValues(outcomes -> outcomes)
                .mapValues(Json::toJson)
                .to(Topics.FLAG_OUTCOMES, Produced.with(Serdes.String(), Serdes.String()));
    }

    private static List<Event> flag(String json) {
        try {
            Flag f = Json.fromJson(json, Flag.class);
            return Validator.validate(f).isEmpty() ? List.of(new Event(f, null)) : List.of();
        } catch (RuntimeException e) {
            log.warn("dropping unreadable flag: {}", e.getMessage());
            return List.of();
        }
    }

    private static List<Event> tick(String json) {
        try {
            TickRecord t = Json.fromJson(json, TickRecord.class);
            return Validator.validate(t).isEmpty() ? List.of(new Event(null, t)) : List.of();
        } catch (RuntimeException e) {
            log.warn("dropping unreadable tick: {}", e.getMessage());
            return List.of();
        }
    }

    static final class Follow implements Processor<String, Event, String, List<FlagOutcome>> {
        private ProcessorContext<String, List<FlagOutcome>> ctx;
        private KeyValueStore<String, String> store;
        private WindowStore<String, Double> recentTrades;
        private WindowStore<String, String> recentMinutes;

        @Override
        public void init(ProcessorContext<String, List<FlagOutcome>> context) {
            ctx = context;
            store = context.getStateStore(STORE);
            recentTrades = context.getStateStore(RECENT_TRADES);
            recentMinutes = context.getStateStore(RECENT_MINUTES);
            context.schedule(SWEEP_EVERY, PunctuationType.STREAM_TIME, this::sweep);
        }

        /** Publishes due horizons of tickers that stopped trading; the key stays the ticker, as for trades. */
        private void sweep(long now) {
            List<KeyValue<String, State>> changed = new ArrayList<>();
            try (var all = store.all()) {
                while (all.hasNext()) {
                    var kv = all.next();
                    State s = Json.fromJson(kv.value, State.class);
                    var step = onHalt(s, kv.key, now);
                    if (step.value.isEmpty()) continue;
                    changed.add(KeyValue.pair(kv.key, step.key));
                    ctx.forward(new Record<>(kv.key, step.value, now));
                }
            }
            changed.forEach(kv -> store.put(kv.key, Json.toJson(kv.value)));
        }

        @Override
        public void process(Record<String, Event> r) {
            String saved = store.get(r.key());
            State s = saved == null ? new State(Long.MIN_VALUE, 0, List.of()) : Json.fromJson(saved, State.class);
            Flag flag = r.value().flag();
            if (flag != null) {
                var next = followFlag(r.key(), s, flag);
                if (next.key != s) store.put(r.key(), Json.toJson(next.key));
                if (!next.value.isEmpty()) ctx.forward(r.withValue(next.value));
                return;
            }
            TickRecord tick = r.value().tick();
            long tickMs = tick.eventTime().toEpochMilli();
            double tickPrice = tick.price().doubleValue();
            recentTrades.put(r.key(), tickPrice, tickMs);
            long minute = Math.floorDiv(tickMs, MINUTE_MS) * MINUTE_MS;
            String seen = recentMinutes.fetch(r.key(), minute);
            recentMinutes.put(r.key(), (seen == null ? Minute.of(tickMs, tickPrice)
                    : Minute.decode(seen).with(tickMs, tickPrice)).encode(), minute);
            var step = onTick(s, r.key(), tick);
            store.put(r.key(), Json.toJson(step.key));
            if (!step.value.isEmpty()) ctx.forward(r.withValue(step.value));
        }
        private KeyValue<State, List<FlagOutcome>> fromMinutes(String ticker, State s, Flag f) {
            List<Minute> minutes = new ArrayList<>();
            try (var it = recentMinutes.fetch(ticker, f.raisedAt().minus(LATE_HISTORY), Instant.ofEpochMilli(s.lastMs()))) {
                while (it.hasNext()) minutes.add(Minute.decode(it.next().value));
            }
            var late = lateFlag(ticker, s, f, minutes);
            if (late == null) {
                log.warn("ignoring delayed flag for {} at {} without retained trades", ticker, f.raisedAt());
                return KeyValue.pair(s, List.of());
            }
            return late;
        }

        private KeyValue<State, List<FlagOutcome>> followFlag(String ticker, State s, Flag f) {
            long raisedMs = f.raisedAt().toEpochMilli();
            double base = s.lastPrice();
            double peak = base;
            if (s.lastMs() > raisedMs && s.lastMs() - raisedMs >= TRADE_HISTORY.toMillis()) {
                if (s.lastMs() - raisedMs >= LATE_HISTORY.toMillis()) {
                    log.warn("ignoring delayed flag for {} at {} outside the retained minute history", ticker, f.raisedAt());
                    return KeyValue.pair(s, List.of());
                }
                return fromMinutes(ticker, s, f);
            }
            if (s.lastMs() > raisedMs) {
                base = 0;
                Instant at = f.raisedAt();
                try (var before = recentTrades.backwardFetch(ticker, at.minus(TRADE_HISTORY), at)) {
                    if (before.hasNext()) base = before.next().value;
                }
                peak = base;
                try (var after = recentTrades.fetch(ticker, at.plusMillis(1), Instant.ofEpochMilli(s.lastMs()))) {
                    if (!after.hasNext()) {
                        // The trade store keeps one hour of the task's stream time, which other tickers on the
                        // partition move on. A ticker that went quiet soon after its flag can have its trades
                        // expire while its own last trade is still recent, so measure from the minute summary.
                        return fromMinutes(ticker, s, f);
                    }
                    while (after.hasNext()) {
                        double price = after.next().value;
                        if (base == 0) base = price;
                        peak = Math.max(peak, price);
                    }
                }
            }
            List<Open> open = new ArrayList<>(s.open());
            open.add(new Open(raisedMs, f.evidence().score(), f.evidence().modelVersion(), base, peak, 0));
            while (open.size() > MAX_OPEN) open.remove(evictable(open));
            return KeyValue.pair(new State(s.lastMs(), s.lastPrice(), open), List.of());
        }
    }

    /**
     * A flag that arrived more than {@link #TRADE_HISTORY} after it was raised, measured from the ticker's minute
     * summaries in time order. The price at the flag is the last trade of the last minute before the flag's minute
     * (the flag's own minute when it has no earlier trade). A horizon is measured at the first minute whose first trade
     * is at or after it, or at the last trade of the minute it falls in; the peak counts whole minutes before that, so
     * both are exact to within a minute. Horizons already due are published; the rest stay open as for any flag.
     *
     * @return null when no trade from the flag's minute on is retained
     */
    static KeyValue<State, List<FlagOutcome>> lateFlag(String ticker, State s, Flag f, List<Minute> minutes) {
        long raisedMs = f.raisedAt().toEpochMilli();
        long raisedMinute = Math.floorDiv(raisedMs, MINUTE_MS) * MINUTE_MS;
        double base = 0, peak = 0;
        int done = 0;
        List<FlagOutcome> out = new ArrayList<>();
        boolean any = false;
        for (Minute m : minutes) {
            if (m.lastMs() < raisedMinute) {
                base = m.last();
                continue;
            }
            any = true;
            if (base == 0) base = m.first();
            while (done < HORIZONS.size()) {
                long due = raisedMs + HORIZONS.get(done).toMillis();
                long atMs;
                double price;
                if (m.firstMs() >= due) {
                    atMs = m.firstMs();
                    price = m.first();
                } else if (m.lastMs() >= due) {
                    atMs = m.lastMs();
                    price = m.last();
                } else break;
                double top = Math.max(peak == 0 ? base : peak, price);
                double drawdown = price / top - 1;
                out.add(new FlagOutcome(FlagOutcome.VERSION, Instant.ofEpochMilli(atMs), ticker, f.raisedAt(),
                        (int) HORIZONS.get(done).toMinutes(), f.evidence().score(), f.evidence().modelVersion(), base, price,
                        price / base - 1, top / base - 1, drawdown, drawdown <= FlagOutcome.DUMP_DRAWDOWN, false));
                done++;
            }
            peak = Math.max(peak == 0 ? base : peak, m.max());
        }
        if (!any || base <= 0) return null;
        List<Open> open = new ArrayList<>(s.open());
        if (done < HORIZONS.size())
            open.add(new Open(raisedMs, f.evidence().score(), f.evidence().modelVersion(), base, Math.max(peak, base), done));
        while (open.size() > MAX_OPEN) open.remove(evictable(open));
        return KeyValue.pair(new State(s.lastMs(), s.lastPrice(), open), out);
    }

    static KeyValue<State, List<FlagOutcome>> onTick(State s, String ticker, TickRecord t) {
        long ms = t.eventTime().toEpochMilli();
        double price = t.price().doubleValue();
        List<Open> open = new ArrayList<>();
        List<FlagOutcome> out = new ArrayList<>();
        for (Open o : s.open()) {
            if (ms < o.raisedMs()) { // a late trade from before the flag only sets the starting price
                open.add(o.price() == 0 ? new Open(o.raisedMs(), o.score(), o.model(), price, price, o.done()) : o);
                continue;
            }
            double base = o.price() == 0 ? price : o.price();
            double peak = Math.max(o.price() == 0 ? price : o.peak(), price);
            int done = o.done();
            while (done < HORIZONS.size() && ms >= o.raisedMs() + HORIZONS.get(done).toMillis()) {
                double drawdown = price / peak - 1;
                out.add(new FlagOutcome(FlagOutcome.VERSION, t.eventTime(), ticker, Instant.ofEpochMilli(o.raisedMs()),
                        (int) HORIZONS.get(done).toMinutes(), o.score(), o.model(), base, price, price / base - 1,
                        peak / base - 1, drawdown, drawdown <= FlagOutcome.DUMP_DRAWDOWN, false));
                done++;
            }
            if (done < HORIZONS.size()) open.add(new Open(o.raisedMs(), o.score(), o.model(), base, peak, done));
        }
        return KeyValue.pair(new State(Math.max(ms, s.lastMs()), ms >= s.lastMs() ? price : s.lastPrice(), open), out);
    }

    /** The open flag with the most horizons already published; the oldest of those. */
    static int evictable(List<Open> open) {
        int best = 0;
        for (int i = 1; i < open.size(); i++) if (open.get(i).done() > open.get(best).done()) best = i;
        return best;
    }

    /**
     * Horizons that fell due while the ticker had no trade for {@link #HALTED_AFTER}, at its last price. Flags still
     * waiting on a later horizon stay open, so a ticker that resumes trading is measured normally from then on.
     */
    static KeyValue<State, List<FlagOutcome>> onHalt(State s, String ticker, long now) {
        if (s.open().isEmpty() || s.lastMs() == Long.MIN_VALUE || now - s.lastMs() < HALTED_AFTER.toMillis())
            return KeyValue.pair(s, List.of());
        List<Open> open = new ArrayList<>();
        List<FlagOutcome> out = new ArrayList<>();
        double price = s.lastPrice();
        for (Open o : s.open()) {
            int done = o.done();
            if (o.price() > 0) {
                double base = o.price();
                double peak = Math.max(o.peak(), price);
                while (done < HORIZONS.size() && now >= o.raisedMs() + HORIZONS.get(done).toMillis()) {
                    Instant due = Instant.ofEpochMilli(o.raisedMs()).plus(HORIZONS.get(done));
                    double drawdown = price / peak - 1;
                    out.add(new FlagOutcome(FlagOutcome.VERSION, due, ticker, Instant.ofEpochMilli(o.raisedMs()),
                            (int) HORIZONS.get(done).toMinutes(), o.score(), o.model(), base, price, price / base - 1,
                            peak / base - 1, drawdown, drawdown <= FlagOutcome.DUMP_DRAWDOWN, true));
                    done++;
                }
            }
            // a flag with no price yet never had a trade to measure from; it stays until one arrives or it is evicted
            if (done < HORIZONS.size()) open.add(done == o.done() ? o : new Open(o.raisedMs(), o.score(), o.model(),
                    o.price(), Math.max(o.peak(), price), done));
        }
        return KeyValue.pair(new State(s.lastMs(), s.lastPrice(), open), out);
    }
}
