package dev.pumpwatch.connectors.alpacasignals;

import dev.pumpwatch.common.Keys;
import dev.pumpwatch.common.OptionsActivity;
import dev.pumpwatch.common.SchemaVersions;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/** Sums an option chain into one {@link OptionsActivity}: volumes, premium (x100 multiplier), open interest, top 5. */
final class OptionsAggregator {
    static final int TOP = 5;
    static final double MULTIPLIER = 100;

    private OptionsAggregator() {}

    /** Null when the chain is empty or nothing traded in either session (a holiday, or no listed options). */
    static OptionsActivity aggregate(String ticker, String feed, List<HttpMarketData.Snap> chain,
                                     Map<String, Long> openInterest, Instant at) {
        long calls = 0, puts = 0, prevCalls = 0, prevPuts = 0, callOi = 0, putOi = 0;
        double callPremium = 0, putPremium = 0;
        for (var s : chain) {
            boolean call = s.type().equals("call");
            double premium = s.todayVolume() * s.averagePrice() * MULTIPLIER;
            long oi = openInterest.getOrDefault(s.symbol(), 0L);
            if (call) {
                calls += s.todayVolume();
                prevCalls += s.prevVolume();
                callPremium += premium;
                callOi += oi;
            } else {
                puts += s.todayVolume();
                prevPuts += s.prevVolume();
                putPremium += premium;
                putOi += oi;
            }
        }
        if (chain.isEmpty() || calls + puts + prevCalls + prevPuts == 0) return null;
        var top = chain.stream().filter(s -> s.todayVolume() > 0)
                .sorted(Comparator.comparingLong(HttpMarketData.Snap::todayVolume).reversed()
                        .thenComparing(HttpMarketData.Snap::symbol))
                .limit(TOP)
                .map(s -> new OptionsActivity.Contract(s.symbol(), s.type(), s.strike(), s.expiration(), s.todayVolume(),
                        openInterest.getOrDefault(s.symbol(), 0L), s.todayVolume() * s.averagePrice() * MULTIPLIER,
                        s.impliedVolatility()))
                .toList();
        return new OptionsActivity(SchemaVersions.OPTIONS_ACTIVITY, at, at, Keys.tickerKey(ticker), feed, calls, puts,
                prevCalls, prevPuts, callPremium, putPremium, callOi, putOi, chain.size(), top);
    }
}
