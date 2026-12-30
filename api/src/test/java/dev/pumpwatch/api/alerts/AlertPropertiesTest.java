package dev.pumpwatch.api.alerts;

import static dev.pumpwatch.api.alerts.AlertServiceTest.T;
import static dev.pumpwatch.api.alerts.AlertServiceTest.flag;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.pumpwatch.api.alerts.AlertProperties.ChannelFilter;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

class AlertPropertiesTest {
    static final String URL_A = "https://hooks.example.com/a";
    static final String URL_B = "https://hooks.example.com/b";

    static AlertProperties bind(Map<String, Object> env) {
        var source = new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, env);
        return new Binder(ConfigurationPropertySources.from(source)).bindOrCreate("alerts", AlertProperties.class);
    }

    static String chain(Throwable t) {
        var sb = new StringBuilder();
        for (; t != null; t = t.getCause()) sb.append(t.getMessage()).append('\n');
        return sb.toString();
    }

    static Map<String, Object> enabled(String urls) {
        var env = new HashMap<String, Object>();
        env.put("ALERTS_ENABLED", "true");
        env.put("ALERTS_WEBHOOK_URLS", urls);
        return env;
    }

    @Test
    void bindsDocumentedEnvironmentVariables() {
        var env = enabled(URL_A + "," + URL_B);
        env.put("ALERTS_CHANNEL_FILTERS_0_TICKERS", " gme, AMC ,");
        env.put("ALERTS_CHANNEL_FILTERS_0_MIN_SCORE", "75");
        var p = bind(env);
        assertThat(p.filter(0).tickers()).containsExactlyInAnyOrder("GME", "AMC");
        assertThat(p.filter(0).minScore()).isEqualTo(75.0);
        assertThat(p.filter(1)).isSameAs(ChannelFilter.NONE);
        assertThat(p.filter(7)).isSameAs(ChannelFilter.NONE);
    }

    @Test
    void noFilterVariablesMeanEveryFlagPasses() {
        var p = bind(enabled(URL_A));
        assertThat(p.channelFilters()).isEmpty();
        assertThat(p.filter(0).allows(flag(1, "TSLA", T, 61))).isTrue();
    }

    @Test
    void blankFilterValuesMeanNoFilter() {
        var env = enabled(URL_A);
        env.put("ALERTS_CHANNEL_FILTERS_0_TICKERS", "");
        env.put("ALERTS_CHANNEL_FILTERS_0_MIN_SCORE", "");
        var p = bind(env);
        assertThat(p.channelFilters()).hasSize(1);
        assertThat(p.filter(0).allows(flag(1, "TSLA", T, 1))).isTrue();
    }

    @Test
    void allowsChecksTickerAndInclusiveMinScore() {
        var f = new ChannelFilter(List.of("GME"), "75");
        assertThat(f.allows(flag(1, "GME", T, 75))).isTrue();
        assertThat(f.allows(flag(2, "GME", T, 74.9))).isFalse();
        assertThat(f.allows(flag(3, "AMC", T, 99))).isFalse();
        assertThat(new ChannelFilter(List.of(), "75").allows(flag(4, "AMC", T, 80))).isTrue();
        assertThat(new ChannelFilter(List.of("gme"), null).allows(flag(5, "GME", T, 1))).isTrue();
    }

    @Test
    void invalidTickerFailsWithoutEchoingIt() {
        for (var c : List.of(List.of("GME,G1ME", "G1ME"), List.of("GME,ELEVENCHARS", "ELEVENCHARS"), List.of("GME,BRK-B", "BRK-B"))) {
            var env = enabled(URL_A);
            env.put("ALERTS_CHANNEL_FILTERS_0_TICKERS", c.get(0));
            assertThatThrownBy(() -> bind(env))
                    .isInstanceOf(BindException.class)
                    .hasMessageContaining("alerts.channel-filters[0]")
                    .hasRootCauseMessage("tickers must be 1 to 10 letters A-Z or dots")
                    .satisfies(t -> assertThat(chain(t)).doesNotContain(c.get(1)));
        }
    }

    @Test
    void invalidMinScoreFailsWithoutEchoingIt() {
        for (var bad : List.of("xyzzy", "101", "-1", "NaN", "Infinity")) {
            var env = enabled(URL_A);
            env.put("ALERTS_CHANNEL_FILTERS_0_MIN_SCORE", bad);
            assertThatThrownBy(() -> bind(env))
                    .isInstanceOf(BindException.class)
                    .hasMessageContaining("alerts.channel-filters[0]")
                    .hasRootCauseMessage("min-score must be a number from 0 to 100")
                    .satisfies(t -> assertThat(chain(t)).doesNotContain(bad));
        }
    }

    @Test
    void moreFiltersThanWebhooksFailsOnlyWhenEnabled() {
        var env = enabled(URL_A);
        env.put("ALERTS_CHANNEL_FILTERS_0_TICKERS", "GME");
        env.put("ALERTS_CHANNEL_FILTERS_1_TICKERS", "AMC");
        assertThatThrownBy(() -> bind(env))
                .hasRootCauseMessage("alerts.channel-filters has 2 entries for 1 webhook(s)");
        env.put("ALERTS_ENABLED", "false");
        assertThat(bind(env).channelFilters()).hasSize(2);
    }

    @Test
    void filterNamesMustBeKnownAndContiguous() {
        assertThatThrownBy(() -> AlertProperties.checkFilterNames(Set.of("ALERTS_CHANNEL_FILTERS_1_TICKERS"), 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("ALERTS_CHANNEL_FILTERS_1_TICKERS has no filter entry; filter positions start at 0 with no gaps");
        assertThatThrownBy(() -> AlertProperties.checkFilterNames(Set.of("ALERTS_CHANNEL_FILTERS_0_TICKER"), 1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("ALERTS_CHANNEL_FILTERS_0_TICKER is not a filter setting; use ALERTS_CHANNEL_FILTERS_<n>_TICKERS or ALERTS_CHANNEL_FILTERS_<n>_MIN_SCORE");
        assertThatThrownBy(() -> AlertProperties.checkFilterNames(Set.of("ALERTS_CHANNEL_FILTERS_00_TICKERS"), 1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("ALERTS_CHANNEL_FILTERS_00_TICKERS is not a filter setting; use ALERTS_CHANNEL_FILTERS_<n>_TICKERS or ALERTS_CHANNEL_FILTERS_<n>_MIN_SCORE");
        assertThatCode(() -> AlertProperties.checkFilterNames(
                Set.of("ALERTS_CHANNEL_FILTERS_0_TICKERS", "ALERTS_CHANNEL_FILTERS_0_MIN_SCORE", "ALERTS_ENABLED", "PATH"), 1))
                .doesNotThrowAnyException();
    }

    @Test
    void toStringHidesUrlsAndFilters() {
        var s = new AlertProperties(true, List.of(AlertServiceTest.SECRET), "http://127.0.0.1:3000", Duration.ofMinutes(30),
                5, 3, Duration.ofSeconds(5), Duration.ofMinutes(1), Duration.ofHours(1),
                List.of(new ChannelFilter(List.of("ZZZZ"), "88")), 10, Duration.ofMinutes(2), false).toString();
        assertThat(s).doesNotContain("SECRETTOKEN", "ZZZZ", "88");
    }

    @Test
    void channelFilterToStringHidesValues() {
        var s = new ChannelFilter(List.of("GME"), "90").toString();
        assertThat(s).doesNotContain("GME", "90");
    }

    @Test
    void aClaimLeaseShorterThanASendIsRejected() {
        assertThatThrownBy(() -> new AlertProperties(true, List.of(AlertServiceTest.SECRET), "http://127.0.0.1:3000",
                Duration.ofMinutes(30), 5, 3, Duration.ofSeconds(5), Duration.ofMinutes(1), Duration.ofHours(1),
                List.of(), 10, Duration.ofSeconds(10), false))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("claim-lease");
    }
}
