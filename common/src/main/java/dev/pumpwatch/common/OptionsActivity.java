package dev.pumpwatch.common;

import java.time.Instant;
import java.util.List;

/**
 * One look at a ticker's option chain: today's call and put volume next to the previous session's, the premium paid
 * (volume x average price x 100), open interest, and the contracts that traded most. {@code feed} names the data feed;
 * Alpaca's free {@code indicative} feed is delayed by 15 minutes.
 */
public record OptionsActivity(int schemaVersion, Instant eventTime, Instant ingestTime, String ticker, String feed,
                              long callVolume, long putVolume, long prevCallVolume, long prevPutVolume,
                              double callPremium, double putPremium, long callOpenInterest, long putOpenInterest,
                              int contracts, List<Contract> top) {
    /** {@code openInterest} is as of the previous close; 0 when unknown. */
    public record Contract(String symbol, String type, double strike, String expiration, long volume,
                           long openInterest, double premium, Double impliedVolatility) {}

    public OptionsActivity {
        top = top == null ? List.of() : List.copyOf(top);
    }
}
