package dev.pumpwatch.connectors.sec;

import dev.pumpwatch.connectors.core.ConnectorPublishers;
import dev.pumpwatch.connectors.core.SeenItems;
import dev.pumpwatch.connectors.core.SourceRegistry;
import java.net.http.HttpClient;
import java.time.Clock;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Wires the connector when {@code pumpwatch.sources.sec.enabled} is true (the default) and
 * {@code pumpwatch.sources.sec.user-agent} is set, since SEC asks every client to name a contact. Needs the database.
 */
@Configuration
@Conditional(SecConfig.Ready.class)
@EnableConfigurationProperties(SecProperties.class)
class SecConfig {
    static final class Ready implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            var env = context.getEnvironment();
            String ua = env.getProperty("pumpwatch.sources.sec.user-agent", "");
            return "true".equalsIgnoreCase(env.getProperty("pumpwatch.sources.sec.enabled", "false").trim())
                    && !ua.isBlank();
        }
    }

    @Bean(initMethod = "start", destroyMethod = "stop")
    SecConnector secConnector(SecProperties props, ConnectorPublishers publishers, SourceRegistry registry,
                              SeenItems seen, JdbcTemplate jdbc, Clock clock,
                              @org.springframework.beans.factory.annotation.Value("${pumpwatch.watchlist:}") java.util.List<String> watchlist) {
        var http = new SecHttp(SecHttp.jdk(HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(10)).build()), registry.rateLimiter(SecConnector.NAME),
                registry.userAgent(SecConnector.NAME), d -> Thread.sleep(d));
        var publisher = publishers.create(SecConnector.NAME);
        var sink = new SecConnector.Sink() {
            public boolean offer(String topic, String key, Object record) {
                return publisher.offer(topic, key, record);
            }

            public void markFetched() {
                publisher.markFetched();
            }
        };
        return new SecConnector(props, http, new JdbcTickerStore(jdbc), sink, seen, clock, watchlist);
    }
}
