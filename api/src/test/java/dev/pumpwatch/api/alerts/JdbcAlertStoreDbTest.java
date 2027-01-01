package dev.pumpwatch.api.alerts;

import static org.assertj.core.api.Assertions.assertThat;

import dev.pumpwatch.api.ReadRepository;
import dev.pumpwatch.common.Flag;
import dev.pumpwatch.common.SchemaVersions;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.jdbc.JdbcTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers(disabledWithoutDocker = true)
@JdbcTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({ReadRepository.class, JdbcAlertStore.class})
class JdbcAlertStoreDbTest {
    @Container static PostgreSQLContainer<?> pg = new PostgreSQLContainer<>("postgres:16-alpine");

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", pg::getJdbcUrl);
        r.add("spring.datasource.username", pg::getUsername);
        r.add("spring.datasource.password", pg::getPassword);
        r.add("spring.flyway.table", () -> "flyway_history_api");
    }

    @Autowired ReadRepository repo;
    @Autowired JdbcAlertStore store;
    @Autowired JdbcTemplate jdbc;

    static final Instant T = Instant.parse("2026-01-01T00:00:00Z");

    static void save(ReadRepository repo, String run, String topic, long off, String ticker) {
        var e = new Flag.Evidence(70, "rules-1", List.of(), 5, 2, new Flag.CatalystCheck(false, T, T, List.of()));
        repo.saveFlag(run, topic, 0, off, new Flag(SchemaVersions.FLAG, T, T, ticker, T, e));
    }

    @Test
    void onlyLiveFlagsAreDecidedAndEachFlagIsQueuedOncePerChannel() {
        save(repo, "live", "flags", 1, "GME");
        save(repo, "run-1", "replay.run-1.flags", 1, "AMC");
        var pending = store.pendingFlags("webhook-1", T.minusSeconds(60), 10);
        assertThat(pending).extracting(f -> f.ticker()).containsExactly("GME");

        assertThat(store.enqueueSingle("webhook-1", pending.get(0), "msg", T)).isTrue();
        assertThat(store.enqueueSingle("webhook-1", pending.get(0), "msg", T)).isFalse();
        assertThat(store.pendingFlags("webhook-1", T.minusSeconds(60), 10)).isEmpty();
        assertThat(store.pendingFlags("webhook-2", T.minusSeconds(60), 10)).hasSize(1); // other channel still owed
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM alert_outbox", Integer.class)).isEqualTo(1);
        assertThat(store.lastAlerted("webhook-1")).containsKey("GME");
        assertThat(store.lastAlerted("webhook-1", T.minusSeconds(60))).containsKey("GME");
        assertThat(store.lastAlerted("webhook-1", T.plusSeconds(60))).doesNotContainKey("GME"); // too old to matter
        assertThat(store.lastAlertedScores("webhook-1", T.minusSeconds(60))).containsEntry("GME", 70.0);
        assertThat(store.lastAlertedScores("webhook-2", T.minusSeconds(60))).isEmpty();
    }

    @Test
    void dueTakesAtMostTheLimitFromEachChannel() {
        for (int i = 0; i < 5; i++)
            jdbc.update("INSERT INTO alert_outbox (channel, kind, payload, next_attempt_at, created_at) VALUES (?,?,?,?,?)",
                    "webhook-dead", "flag", "m", java.sql.Timestamp.from(T), java.sql.Timestamp.from(T));
        jdbc.update("INSERT INTO alert_outbox (channel, kind, payload, next_attempt_at, created_at) VALUES (?,?,?,?,?)",
                "webhook-ok", "flag", "m", java.sql.Timestamp.from(T), java.sql.Timestamp.from(T));
        var due = store.due(T, 2).stream().filter(d -> d.channel().startsWith("webhook-dead")
                || d.channel().equals("webhook-ok")).toList();
        assertThat(due).extracting(AlertStore.Due::channel)
                .containsExactly("webhook-dead", "webhook-dead", "webhook-ok");
        assertThat(due.get(0).id()).isLessThan(due.get(1).id());
    }

    @Test
    void failureSchedulesRetryThenGivesUp() {
        save(repo, "live", "flags", 2, "TSLA");
        var f = store.pendingFlags("webhook-9", T.minusSeconds(60), 10).get(0);
        store.enqueueSingle("webhook-9", f, "msg", T);
        long id = store.due(T, 10).stream().filter(d -> d.channel().equals("webhook-9")).findFirst().orElseThrow().id();
        store.markFailed(id, "HTTP 503", T.plusSeconds(10));
        assertThat(store.due(T, 10)).noneMatch(d -> d.id() == id);
        assertThat(store.due(T.plusSeconds(10), 10)).anyMatch(d -> d.id() == id && d.attempts() == 1);
        store.markFailed(id, "HTTP 503", null);
        assertThat(store.due(T.plusSeconds(999), 10)).noneMatch(d -> d.id() == id);
    }

    @Test
    void suppressedFlagIsDecidedAndStartsNoCooldown() {
        save(repo, "live", "flags", 3, "NVDA");
        var f = store.pendingFlags("webhook-7", T.minusSeconds(60), 10).get(0);
        store.suppress("webhook-7", List.of(f));
        assertThat(store.pendingFlags("webhook-7", T.minusSeconds(60), 10)).isEmpty();
        assertThat(store.lastAlerted("webhook-7")).doesNotContainKey("NVDA");
        assertThat(jdbc.queryForObject("SELECT outcome FROM alert_flags WHERE channel = 'webhook-7' AND flag_id = ?",
                String.class, f.id())).isEqualTo("suppressed");
    }

    @Test
    void aClaimedMessageIsTakenOnceAndACutOffSendIsDecidedOnce() {
        save(repo, "live", "flags", 4, "AMD");
        var f = store.pendingFlags("webhook-5", T.minusSeconds(60), 10).get(0);
        store.enqueueSingle("webhook-5", f, "msg", T);
        long id = store.due(T, 10).stream().filter(d -> d.channel().equals("webhook-5")).findFirst().orElseThrow().id();
        assertThat(store.claim(id, T)).isTrue();
        assertThat(store.claim(id, T)).isFalse(); // a second scheduler cannot take it
        assertThat(store.due(T, 10)).noneMatch(d -> d.id() == id);

        assertThat(store.recoverInterrupted(T, T, false, "note: ")).isZero(); // still inside the lease
        assertThat(store.recoverInterrupted(T.plusSeconds(1), T.plusSeconds(200), true, "note: ")).isEqualTo(1);
        var again = store.due(T.plusSeconds(200), 10).stream().filter(d -> d.id() == id).findFirst().orElseThrow();
        assertThat(again.payload()).isEqualTo("note: msg");
        assertThat(store.claim(id, T.plusSeconds(200))).isTrue();
        store.recoverInterrupted(T.plusSeconds(201), T.plusSeconds(400), true, "note: ");
        assertThat(store.due(T.plusSeconds(400), 10).stream().filter(d -> d.id() == id).findFirst().orElseThrow()
                .payload()).isEqualTo("note: msg"); // the note does not stack

        store.claim(id, T.plusSeconds(400));
        assertThat(store.recoverInterrupted(T.plusSeconds(401), T.plusSeconds(600), false, "note: ")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM alert_outbox WHERE id = ?", String.class, id))
                .isEqualTo("failed");
        assertThat(store.due(T.plusSeconds(999), 10)).noneMatch(d -> d.id() == id);
    }

    @Test
    void aRetryPutsAClaimedMessageBackAsDue() {
        save(repo, "live", "flags", 5, "INTC");
        var f = store.pendingFlags("webhook-6", T.minusSeconds(60), 10).get(0);
        store.enqueueSingle("webhook-6", f, "msg", T);
        long id = store.due(T, 10).stream().filter(d -> d.channel().equals("webhook-6")).findFirst().orElseThrow().id();
        store.claim(id, T);
        store.markFailed(id, "HTTP 503", T.plusSeconds(5));
        assertThat(store.due(T.plusSeconds(5), 10)).anyMatch(d -> d.id() == id);
        store.claim(id, T.plusSeconds(5));
        store.markSent(id, T.plusSeconds(6));
        assertThat(store.recoverInterrupted(T.plusSeconds(999), T.plusSeconds(999), true, "n")).isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM alert_outbox WHERE id = ?", String.class, id))
                .isEqualTo("sent");
    }

    @Test
    void planningSkipsAChannelAnotherInstanceIsPlanning() throws Exception {
        // (the test runs in one transaction, which keeps every lock it takes, so ch-0 is not taken here first)
        // another instance: its own connection holds the channel's lock
        try (var other = java.sql.DriverManager.getConnection(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
             var st = other.prepareStatement("SELECT pg_advisory_lock(?, hashtext(?))")) {
            st.setInt(1, JdbcAlertStore.PLAN_LOCK);
            st.setString(2, "ch-0");
            st.execute();
            var ran = new java.util.concurrent.atomic.AtomicBoolean();
            assertThat(store.planExclusively("ch-0", () -> ran.set(true))).isFalse();
            assertThat(ran).isFalse();
            assertThat(store.planExclusively("ch-1", () -> ran.set(true))).isTrue(); // other channels still plan
            assertThat(ran).isTrue();
        }
    }
}
