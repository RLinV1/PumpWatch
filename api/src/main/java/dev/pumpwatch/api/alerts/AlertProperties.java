package dev.pumpwatch.api.alerts;

import java.time.Duration;
import dev.pumpwatch.api.ApiController;
import dev.pumpwatch.api.Views.FlagView;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** Disabled by default. Webhook URLs are secrets: they come from ALERTS_WEBHOOK_URLS and are never printed. */
@ConfigurationProperties("alerts")
public record AlertProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue List<String> webhookUrls,
        @DefaultValue("http://localhost:3000") String linkBase,
        @DefaultValue("PT30M") Duration cooldown,
        @DefaultValue("5") int maxPerMinute,
        @DefaultValue("6") int maxAttempts,
        @DefaultValue("PT5S") Duration backoffBase,
        @DefaultValue("PT15M") Duration backoffMax,
        @DefaultValue("PT1H") Duration maxFlagAge,
        @DefaultValue List<ChannelFilter> channelFilters,
        /** A flag this many points above the last one alerted for its ticker goes out inside the cooldown, as the
         *  pipeline's re-flag margin lets it be raised there; NaN or a negative value turns escalations off. */
        @DefaultValue("10") double escalationMargin,
        /** A message still marked as being sent this long after it was taken was cut off by a crash or a stop: its
         *  outcome is unknown. Longer than a send can take (5 s connect plus 10 s request). */
        @DefaultValue("PT2M") Duration claimLease,
        /** False (default): a message cut off mid-send is marked failed, so it can never arrive twice. True: it is
         *  sent again with a note that it may be a repeat (at least once, never lost). */
        @DefaultValue("false") boolean resendAfterCrash) {

    private static final Pattern FILTER_NAME = Pattern.compile("ALERTS_CHANNEL_FILTERS_(0|[1-9][0-9]*)_(TICKERS|MIN_SCORE)");

    public AlertProperties {
        webhookUrls = webhookUrls.stream().map(String::strip).filter(s -> !s.isEmpty()).toList();
        channelFilters = List.copyOf(channelFilters);
        if (claimLease == null || claimLease.compareTo(Duration.ofSeconds(30)) < 0) {
            throw new IllegalArgumentException("alerts.claim-lease must be at least PT30S, longer than a send can take");
        }
        if (enabled && channelFilters.size() > webhookUrls.size()) {
            throw new IllegalArgumentException("alerts.channel-filters has " + channelFilters.size()
                    + " entries for " + webhookUrls.size() + " webhook(s)");
        }
    }

    public ChannelFilter filter(int index) {
        return index < channelFilters.size() ? channelFilters.get(index) : ChannelFilter.NONE;
    }

    static void checkFilterNames(Set<String> envNames, int filterCount) {
        for (String name : envNames) {
            if (!name.startsWith("ALERTS_CHANNEL_FILTERS_")) continue;
            var m = FILTER_NAME.matcher(name);
            if (!m.matches()) {
                throw new IllegalArgumentException(name + " is not a filter setting; use ALERTS_CHANNEL_FILTERS_<n>_TICKERS"
                        + " or ALERTS_CHANNEL_FILTERS_<n>_MIN_SCORE");
            }
            if (m.group(1).length() > 9 || Integer.parseInt(m.group(1)) >= filterCount) {
                throw new IllegalArgumentException(name + " has no filter entry; filter positions start at 0 with no gaps");
            }
        }
    }

    public record ChannelFilter(Set<String> tickers, Double minScore) {
        public static final ChannelFilter NONE = new ChannelFilter(Set.of(), null);

        public ChannelFilter {
            tickers = Set.copyOf(tickers);
        }

        @ConstructorBinding
        public ChannelFilter(@DefaultValue List<String> tickers, String minScore) {
            this(parseTickers(tickers), parseMinScore(minScore));
        }

        @Override
        public String toString() {
            return "ChannelFilter[tickers=" + tickers.size() + ", minScore=" + (minScore != null) + "]";
        }

        public boolean allows(FlagView flag) {
            return (tickers.isEmpty() || tickers.contains(flag.ticker()))
                    && (minScore == null || flag.evidence().score() >= minScore);
        }

        private static Set<String> parseTickers(List<String> raw) {
            Set<String> out = raw.stream().map(t -> t.strip().toUpperCase(Locale.ROOT)).filter(t -> !t.isEmpty())
                    .collect(Collectors.toSet());
            if (!out.stream().allMatch(t -> ApiController.TICKER.matcher(t).matches())) {
                throw new IllegalArgumentException("tickers must be 1 to 10 letters A-Z or dots");
            }
            return out;
        }

        private static Double parseMinScore(String raw) {
            if (raw == null || raw.isBlank()) return null;
            double s;
            try {
                s = Double.parseDouble(raw.strip());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("min-score must be a number from 0 to 100");
            }
            if (!(s >= 0 && s <= 100)) throw new IllegalArgumentException("min-score must be a number from 0 to 100");
            return s;
        }
    }

    /** Stable channel name per configured URL (by position). Reordering the env var changes the names. */
    public static String channel(int index) {
        return "webhook-" + (index + 1);
    }

    @Override
    public String toString() {
        return "AlertProperties[enabled=" + enabled + ", webhooks=" + webhookUrls.size() + "]";
    }
}
