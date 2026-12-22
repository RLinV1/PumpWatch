package dev.pumpwatch.pipeline.signals;

import dev.pumpwatch.common.DailyBar;
import dev.pumpwatch.common.Features;
import dev.pumpwatch.common.Json;
import dev.pumpwatch.common.OptionsActivity;
import dev.pumpwatch.common.Signal;
import dev.pumpwatch.common.TickRecord;
import dev.pumpwatch.common.Topics;
import dev.pumpwatch.common.Validator;
import dev.pumpwatch.pipeline.EventTime;
import dev.pumpwatch.pipeline.features.LongView;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.apache.kafka.common.serialization.Serdes;
import org.apache.kafka.streams.StreamsBuilder;
import org.apache.kafka.streams.kstream.Consumed;
import org.apache.kafka.streams.kstream.KStream;
import org.apache.kafka.streams.kstream.Produced;
import org.apache.kafka.streams.processor.api.FixedKeyProcessor;
import org.apache.kafka.streams.processor.api.FixedKeyProcessorContext;
import org.apache.kafka.streams.processor.api.FixedKeyRecord;
import org.apache.kafka.streams.state.KeyValueStore;
import org.apache.kafka.streams.state.Stores;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * features + ticks + daily-bars + options-activity to signals: market alerts that sit beside the pump flags and never
 * change them. From the 5 minute features it raises hype (a meme rally: ordinary accounts and a fast rise) and unusual
 * volume (the last hour against the stock's own usual pace); from trades, block trades and run-ups over a day, a week
 * and a month; from option chain summaries, unusual options activity. All inputs are keyed by ticker, so one processor
 * per ticker sees them in event-time order.
 *
 * <p>The state is small (at most 40 days and one hour per ticker), so it lives in an in-memory store backed by a
 * changelog.
 *
 * <p>Without the daily-bars source, past closes and day sizes are built from the trades this stage saw, so week and
 * month run-ups start working after 5 and 21 sessions of running.
 */
public final class SignalStage {
    public static final String STORE = "signal-state";
    private static final Logger log = LoggerFactory.getLogger(SignalStage.class);

    private SignalStage() {}

    /** One input of any kind, so all of them go through one processor keyed by ticker. */
    record Event(Features features, TickRecord tick, DailyBar bar, OptionsActivity options) {}

    public static void build(StreamsBuilder b, SignalConfig c) {
        if (!c.enabled()) return;
        Consumed<String, String> consumed =
                Consumed.with(Serdes.String(), Serdes.String()).withTimestampExtractor(new EventTime());
        b.addStateStore(Stores.keyValueStoreBuilder(Stores.inMemoryKeyValueStore(STORE), Serdes.String(), Serdes.String())
                .withLoggingEnabled(Map.of()));
        KStream<String, Event> features = read(b, consumed, Topics.FEATURES, Features.class, Validator::validate,
                f -> f.windowMinutes() == LongView.WINDOW_MINUTES ? new Event(f, null, null, null) : null);
        KStream<String, Event> ticks = read(b, consumed, Topics.TICKS, TickRecord.class, Validator::validate,
                t -> new Event(null, t, null, null));
        KStream<String, Event> bars = read(b, consumed, Topics.DAILY_BARS, DailyBar.class, Validator::validate,
                d -> new Event(null, null, d, null));
        KStream<String, Event> options = read(b, consumed, Topics.OPTIONS_ACTIVITY, OptionsActivity.class,
                Validator::validate, o -> new Event(null, null, null, o));
        features.merge(ticks).merge(bars).merge(options)
                .processValues(() -> new Watch(c), STORE)
                .flatMapValues(signals -> signals)
                .mapValues(Json::toJson)
                .to(Topics.SIGNALS, Produced.with(Serdes.String(), Serdes.String()));
    }

    private static <T> KStream<String, Event> read(StreamsBuilder b, Consumed<String, String> consumed, String topic,
                                                   Class<T> type, Function<T, List<String>> validate,
                                                   Function<T, Event> wrap) {
        return b.stream(topic, consumed).flatMapValues(json -> {
            try {
                T r = Json.fromJson(json, type);
                if (!validate.apply(r).isEmpty()) return List.<Event>of();
                Event e = wrap.apply(r);
                return e == null ? List.<Event>of() : List.of(e);
            } catch (RuntimeException e) {
                log.warn("dropping unreadable {} record: {}", topic, e.getMessage());
                return List.<Event>of();
            }
        });
    }

    static final class Watch implements FixedKeyProcessor<String, Event, List<Signal>> {
        private final SignalConfig c;
        private FixedKeyProcessorContext<String, List<Signal>> ctx;
        private KeyValueStore<String, String> store;
        /** Parsed state per ticker, so a trade costs one write and no parse; the store stays the source on restart. */
        private final Map<String, SignalRules.State> cache = new HashMap<>();

        Watch(SignalConfig c) {
            this.c = c;
        }

        @Override
        public void init(FixedKeyProcessorContext<String, List<Signal>> context) {
            ctx = context;
            store = context.getStateStore(STORE);
            cache.clear(); // a revived task (exactly-once abort, rebalance) reloads from the restored store

        }

        @Override
        public void process(FixedKeyRecord<String, Event> r) {
            var s = cache.computeIfAbsent(r.key(), k -> {
                String saved = store.get(k);
                return saved == null ? SignalRules.State.EMPTY : Json.fromJson(saved, SignalRules.State.class);
            });
            Event e = r.value();
            SignalRules.Step step;
            if (e.features() != null) step = SignalRules.onFeatures(c, s, e.features());
            else if (e.tick() != null) step = SignalRules.onTick(c, s, e.tick());
            else if (e.bar() != null) step = SignalRules.onBar(s, e.bar());
            else step = SignalRules.onOptions(c, s, e.options());
            if (!step.state().equals(s)) {
                cache.put(r.key(), step.state());
                store.put(r.key(), Json.toJson(step.state()));
            }
            if (!step.signals().isEmpty()) ctx.forward(r.withValue(step.signals()));
        }
    }
}
