package dev.pumpwatch.connectors.alpacasignals;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * {@code pumpwatch.sources.alpaca-signals.*}: daily bars and option chain summaries for the market signals. Off by
 * default; credentials are the same ALPACA_KEY_ID / ALPACA_SECRET_KEY as market data and stay on the owner's machine.
 *
 * @param barsFeed     feed for daily bars; keep it the same as the trade feed so a block trade is compared with a day
 *                     of the same feed
 * @param optionsFeed  {@code indicative} (free, 15 minutes delayed) or {@code opra} (paid subscription)
 * @param optionsDays  only contracts expiring within this many days are read
 * @param interval     how often option chains are read during market hours
 */
@ConfigurationProperties("pumpwatch.sources.alpaca-signals")
public record AlpacaSignalsProperties(@DefaultValue("false") boolean enabled,
                                      @DefaultValue("40") int requestsPerMinute,
                                      String keyId,
                                      String secretKey,
                                      @DefaultValue("true") boolean bars,
                                      @DefaultValue("iex") String barsFeed,
                                      @DefaultValue("45") int barsDays,
                                      @DefaultValue("true") boolean options,
                                      @DefaultValue("indicative") String optionsFeed,
                                      @DefaultValue("60") int optionsDays,
                                      @DefaultValue("PT15M") Duration interval,
                                      @DefaultValue("30") int symbolLimit,
                                      @DefaultValue("https://data.alpaca.markets") String dataUrl,
                                      @DefaultValue("https://paper-api.alpaca.markets") String tradingUrl) {
    /** Never prints credentials. */
    @Override
    public String toString() {
        return "AlpacaSignalsProperties[enabled=" + enabled + ", bars=" + bars + ", barsFeed=" + barsFeed
                + ", options=" + options + ", optionsFeed=" + optionsFeed + ", interval=" + interval + "]";
    }
}
