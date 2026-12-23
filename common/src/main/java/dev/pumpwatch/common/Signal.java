package dev.pumpwatch.common;

import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Something unusual about a stock that is worth a look but is not a manipulation flag: a meme rally ({@link #HYPE}),
 * heavy trading against the stock's own normal ({@link #UNUSUAL_VOLUME}), one very large trade ({@link #BLOCK_TRADE}),
 * a fast price run-up over a day, a week or a month, or unusual options activity. Signals go to their own topic and
 * never change a pump score or a flag.
 *
 * <p>{@code measures} holds the numbers behind the signal (for example {@code return60} or {@code callVolume}), and
 * {@code summary} says the same in one plain sentence.
 */
public record Signal(int schemaVersion, Instant eventTime, Instant ingestTime, String ticker, String kind,
                     String summary, Map<String, Double> measures) {
    public static final String HYPE = "hype";
    public static final String UNUSUAL_VOLUME = "unusual-volume";
    public static final String BLOCK_TRADE = "block-trade";
    public static final String RUN_UP_DAY = "run-up-day";
    public static final String RUN_UP_WEEK = "run-up-week";
    public static final String RUN_UP_MONTH = "run-up-month";
    public static final String UNUSUAL_OPTIONS = "unusual-options";
    /** Opt-in (pipeline.signals.dump-enabled): a stock that ran up today and has since fallen hard from its high. */
    public static final String DUMP = "dump";
    public static final List<String> KINDS =
            List.of(HYPE, UNUSUAL_VOLUME, BLOCK_TRADE, RUN_UP_DAY, RUN_UP_WEEK, RUN_UP_MONTH, UNUSUAL_OPTIONS, DUMP);

    public Signal {
        measures = measures == null ? Map.of() : Collections.unmodifiableMap(new TreeMap<>(measures));
    }
}
