package dev.pumpwatch.connectors.alpacasignals;

import dev.pumpwatch.connectors.alpaca.HttpTradeHistory;
import dev.pumpwatch.connectors.core.ConnectorPublishers;
import dev.pumpwatch.connectors.core.SourceRegistry;
import java.net.http.HttpClient;
import java.time.Clock;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Wires the source only when {@code pumpwatch.sources.alpaca-signals.enabled=true}. */
@Configuration
@ConditionalOnProperty(name = "pumpwatch.sources.alpaca-signals.enabled", havingValue = "true")
@EnableConfigurationProperties(AlpacaSignalsProperties.class)
class AlpacaSignalsConfig {
    @Bean(initMethod = "start", destroyMethod = "stop")
    AlpacaSignalsConnector alpacaSignalsConnector(AlpacaSignalsProperties props,
                                                  @Value("${pumpwatch.watchlist}") List<String> watchlist,
                                                  ConnectorPublishers publishers, SourceRegistry registry, Clock clock) {
        AlpacaSignalsConnector.validate(props, watchlist); // fail before creating the publisher
        var data = new HttpMarketData(HttpTradeHistory.jdk(HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(10)).build()), props,
                registry.rateLimiter(AlpacaSignalsConnector.NAME), clock);
        return new AlpacaSignalsConnector(props, watchlist, data, publishers.create(AlpacaSignalsConnector.NAME), clock);
    }
}
