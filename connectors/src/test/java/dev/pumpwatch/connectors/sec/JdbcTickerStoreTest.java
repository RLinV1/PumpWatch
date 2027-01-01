package dev.pumpwatch.connectors.sec;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Needs Docker; skipped without it. */
@Testcontainers(disabledWithoutDocker = true)
class JdbcTickerStoreTest {
    @Container static PostgreSQLContainer<?> pg = new PostgreSQLContainer<>("postgres:16-alpine");

    @Test
    void aCompanyTheNewFileNoLongerListsLosesItsTickerButAShortFileChangesNothing() {
        var ds = new DriverManagerDataSource(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
        Flyway.configure().dataSource(ds).table("flyway_history_connectors").baselineOnMigrate(true).load().migrate();
        var store = new JdbcTickerStore(new JdbcTemplate(ds));
        var all = new ArrayList<TickerStore.Entry>();
        for (int i = 1; i <= 10; i++) all.add(new TickerStore.Entry(String.valueOf(i), "T" + (char) ('A' + i), "Co " + i));
        store.saveAll(all);
        assertThat(store.ticker("10")).contains("TK");

        store.saveAll(all.subList(0, 9)); // CIK 10 delisted
        assertThat(store.ticker("10")).isEmpty();
        assertThat(store.ticker("1")).contains("TB");

        store.saveAll(List.of(all.get(0))); // a cut-short file: keep the rest
        assertThat(store.ticker("9")).contains("TJ");
    }
}
