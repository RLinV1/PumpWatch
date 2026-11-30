package dev.pumpwatch.api.alerts;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

class AlertServiceWiringTest {

    @Configuration
    @EnableConfigurationProperties(AlertProperties.class)
    @Import(AlertService.class)
    static class Wiring {
        @Bean
        AlertStore store() {
            return Mockito.mock(AlertStore.class);
        }

        @Bean
        WebhookSender sender() {
            return (url, message) -> 204;
        }
    }

    private static ApplicationContextRunner runner(Map<String, Object> env) {
        return new ApplicationContextRunner().withUserConfiguration(Wiring.class).withInitializer(ctx ->
                ctx.getEnvironment().getPropertySources().replace(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                        new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, env)));
    }

    private static Map<String, Object> env(String minScore, String enabled) {
        var env = new LinkedHashMap<String, Object>();
        env.put("ALERTS_ENABLED", enabled);
        env.put("ALERTS_WEBHOOK_URLS", "https://hooks.example.com/a,https://hooks.example.com/b");
        env.put("ALERTS_CHANNEL_FILTERS_0_TICKERS", "gme,AMC");
        env.put("ALERTS_CHANNEL_FILTERS_0_MIN_SCORE", minScore);
        return env;
    }

    @Test
    void springBuildsAlertServiceFromDocumentedEnvVars() {
        runner(env("75", "true")).run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx).getBeans(AlertService.class).hasSize(1);
            var filter = ctx.getBean(AlertProperties.class).filter(0);
            assertThat(filter.tickers()).containsExactlyInAnyOrder("AMC", "GME");
            assertThat(filter.minScore()).isEqualTo(75.0);
        });
    }

    @Test
    void badMinScoreStopsStartupWithoutLeakingTheValue() {
        runner(env("xyzzy", "true")).run(ctx -> {
            assertThat(ctx).hasFailed();
            for (Throwable t = ctx.getStartupFailure(); t != null; t = t.getCause()) {
                assertThat(String.valueOf(t.getMessage())).doesNotContain("xyzzy");
                if (t instanceof BindException be) assertThat(be.getProperty()).isNull();
                if (t.getCause() == t) break;
            }
        });
    }

    @Test
    void disabledAlertsCreateNoService() {
        runner(env("75", "false")).run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx).doesNotHaveBean(AlertService.class);
        });
    }
}
