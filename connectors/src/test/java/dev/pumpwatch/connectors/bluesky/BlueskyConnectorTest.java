package dev.pumpwatch.connectors.bluesky;

import static org.assertj.core.api.Assertions.assertThat;

import dev.pumpwatch.common.DeadLetter;
import dev.pumpwatch.common.Json;
import dev.pumpwatch.common.Keys;
import dev.pumpwatch.common.PostDeletion;
import dev.pumpwatch.common.PostRecord;
import dev.pumpwatch.common.SimHash;
import dev.pumpwatch.common.Topics;
import dev.pumpwatch.connectors.core.ConnectorPublisher;
import dev.pumpwatch.connectors.core.FakePositions;
import dev.pumpwatch.connectors.core.FakeSeenItems;
import dev.pumpwatch.connectors.core.InMemoryOutbox;
import dev.pumpwatch.connectors.core.PumpwatchKafkaProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

class BlueskyConnectorTest {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-10-27T12:05:00Z"), ZoneOffset.UTC);
    private static final BlueskyProperties PROPS = new BlueskyProperties(true, "wss://example.test/subscribe",
            List.of("stock", "shares", "short squeeze"), false, "");

    private final List<String[]> sent = new CopyOnWriteArrayList<>(); // topic, key, value
    private final FakeSeenItems seen = new FakeSeenItems();
    private final FakePositions positions = new FakePositions();
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private ConnectorPublisher publisher;
    private BlueskyConnector connector;

    @AfterEach
    void tearDown() throws Exception {
        if (connector != null) connector.stop();
        if (publisher != null) publisher.close();
    }

    /** Fake socket: each connect() replays the next scripted batch and returns, as if the server closed. */
    private static final class Fake implements JetstreamClient {
        final List<URI> uris = new CopyOnWriteArrayList<>();
        final List<List<String>> batches;
        Fake(List<List<String>> batches) { this.batches = batches; }

        @Override public void connect(URI uri, Consumer<String> onMessage) throws Exception {
            int i = uris.size();
            uris.add(uri);
            if (i >= batches.size()) { Thread.sleep(60_000); return; }
            batches.get(i).forEach(onMessage);
        }
    }

    private Fake run(List<List<String>> batches) throws Exception {
        return run(PROPS, batches);
    }

    private Fake run(BlueskyProperties props, List<List<String>> batches) throws Exception {
        publisher = new ConnectorPublisher("bluesky", new InMemoryOutbox(), (t, k, v) -> {
            sent.add(new String[] {t, k, v});
            return CompletableFuture.completedFuture(null);
        }, PumpwatchKafkaProperties.defaults(), meters, CLOCK);
        publisher.start();
        var fake = new Fake(batches);
        connector = new BlueskyConnector(props, List.of("GME", "AMC", "SNDL"), publisher,
                seen, positions, fake, meters, CLOCK, Duration.ofMillis(1), Duration.ofMillis(4));
        connector.start();
        return fake;
    }

    private static List<String> lines(String resource) throws Exception {
        return Files.readAllLines(Path.of(BlueskyConnectorTest.class.getResource("/bluesky/" + resource).toURI()));
    }

    private void await(BooleanSupplier c) throws Exception {
        for (int i = 0; i < 500 && !c.getAsBoolean(); i++) Thread.sleep(10);
        assertThat(c.getAsBoolean()).isTrue();
    }

    @Test
    void springStartsTheFeedAndStopsItWhenTheContextCloses() throws Exception {
        var stopped = new CountDownLatch(1);
        publisher = new ConnectorPublisher("bluesky", new InMemoryOutbox(), (t, k, v) -> {
            sent.add(new String[] {t, k, v});
            return CompletableFuture.completedFuture(null);
        }, PumpwatchKafkaProperties.defaults(), meters, CLOCK);
        publisher.start();
        String post = lines("jetstream-sample.jsonl").getFirst();
        JetstreamClient socket = (uri, onMessage) -> {
            try {
                onMessage.accept(post);
                new CountDownLatch(1).await();
            } finally {
                stopped.countDown();
            }
        };
        connector = new BlueskyConnector(PROPS, List.of("GME"), publisher, seen, positions, socket, meters, CLOCK,
                Duration.ofMillis(1), Duration.ofMillis(4));
        try (var context = new AnnotationConfigApplicationContext()) {
            TestPropertyValues.of("pumpwatch.sources.bluesky.enabled=true").applyTo(context);
            context.registerBean(BlueskyConnector.class, () -> connector);
            context.refresh();
            await(() -> !sent.isEmpty());
            assertThat(Json.fromJson(sent.getFirst()[2], PostRecord.class).tickers()).containsExactly("GME");
        }
        assertThat(stopped.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(positions.saved).containsKey("bluesky");
    }

    @Test
    void keepsCashtagAndFinanceTermPostsAndNormalizes() throws Exception {
        run(List.of(lines("jetstream-sample.jsonl")));
        await(() -> sent.size() >= 2);
        Thread.sleep(100);
        assertThat(sent).hasSize(2); // boring, bare ticker, delete and identity events are dropped
        assertThat(sent).allSatisfy(s -> assertThat(s[0]).isEqualTo(Topics.RAW_POSTS));
        assertThat(sent.get(0)[1]).isEqualTo("bluesky:did:plc:aaa/3kcash");
        var p = Json.fromJson(sent.get(0)[2], PostRecord.class);
        assertThat(p.source()).isEqualTo("bluesky");
        assertThat(p.postId()).isEqualTo("did:plc:aaa/3kcash");
        assertThat(p.authorId()).isEqualTo(Keys.authorKey("did:plc:aaa")).doesNotContain("did:plc");
        assertThat(p.authorCreatedAt()).isNull();
        assertThat(p.tickers()).containsExactly("GME");
        assertThat(p.eventTime()).isEqualTo(Instant.parse("2026-10-27T12:00:00Z"));
        assertThat(p.ingestTime()).isEqualTo(Instant.parse("2026-10-27T12:05:00Z"));
        assertThat(Json.fromJson(sent.get(1)[2], PostRecord.class).postId()).isEqualTo("did:plc:bbb/3kterm");
    }

    @Test
    void postsCarryNoPromoScoreWithoutAModel() throws Exception {
        run(List.of(lines("jetstream-sample.jsonl")));
        await(() -> sent.size() >= 2);
        assertThat(Json.fromJson(sent.get(0)[2], PostRecord.class).promo()).isNull();
        assertThat(sent.get(0)[2]).doesNotContain("promo");
    }

    @Test
    void aLocalPromoModelScoresEachKeptPostWithoutKeepingItsText(@org.junit.jupiter.api.io.TempDir Path dir)
            throws Exception {
        Path model = dir.resolve("model.json");
        Files.writeString(model, """
                {"kind":"tfidf","vocabulary":{"gme":0},"idf":[1.0],"coef":[2.0],"intercept":-1.0,"threshold":0.5}""");
        var props = new BlueskyProperties(true, PROPS.url(), PROPS.financeTerms(), false, model.toString());
        run(props, List.of(lines("jetstream-sample.jsonl")));
        await(() -> sent.size() >= 2);
        var p = Json.fromJson(sent.get(0)[2], PostRecord.class);
        assertThat(p.promo()).isBetween(0.0, 1.0);
        assertThat(p.text()).isNull();
    }

    @Test
    void anUnreadablePromoModelStopsStartup() {
        var props = new BlueskyProperties(true, PROPS.url(), PROPS.financeTerms(), false, "/no/such/model.json");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new BlueskyConnector(props, List.of("GME"), null, seen,
                positions, (u, m) -> { }, meters, CLOCK, Duration.ofMillis(1), Duration.ofMillis(4)))
                .hasMessageContaining("promo model");
    }

    @Test
    void duplicateAfterReconnectIsPublishedOnceAndCursorResumes() throws Exception {
        var all = lines("jetstream-sample.jsonl");
        var fake = run(List.of(all, all.subList(0, 2)));
        await(() -> fake.uris.size() >= 3); // first, reconnect (replays), reconnect again
        Thread.sleep(100);
        assertThat(sent).hasSize(2);
        assertThat(fake.uris.get(0).toString()).isEqualTo(
                "wss://example.test/subscribe?wantedCollections=app.bsky.feed.post");
        // last time_us in the sample is ...600; resume 5 seconds earlier
        assertThat(fake.uris.get(1).toString()).endsWith("&cursor=" + (1790000000000600L - 5_000_000L));
    }

    @Test
    void savedCursorIsUsedOnStartAndTheLatestOneSavedOnStop() throws Exception {
        positions.saved.put("bluesky", "1790000000000000");
        var fake = run(List.of(lines("jetstream-sample.jsonl")));
        await(() -> fake.uris.size() >= 2);
        assertThat(fake.uris.get(0).toString()).endsWith("&cursor=" + (1790000000000000L - 5_000_000L));
        connector.stop();
        assertThat(positions.saved.get("bluesky")).isEqualTo("1790000000000600");
    }

    @Test
    void postIsNotMarkedSeenWhenConnectorStoppedBeforeItWasAccepted() throws Exception {
        run(List.of()); // started, then stopped below: the offer loop never runs
        connector.stop();
        var savedAtStop = positions.saved.get("bluesky");
        connector.onMessage(lines("jetstream-sample.jsonl").get(0));
        connector.stop();
        assertThat(seen.marked).isEmpty();
        assertThat(sent).isEmpty();
        assertThat(positions.saved.get("bluesky")).isEqualTo(savedAtStop); // the cursor did not move past the post
    }

    @Test
    void malformedMessagesAreCountedOrDeadLettered() throws Exception {
        run(List.of(lines("jetstream-bad.jsonl")));
        await(() -> sent.size() >= 1);
        assertThat(sent.get(0)[0]).isEqualTo(Topics.INGEST_DLQ);
        assertThat(Json.fromJson(sent.get(0)[2], DeadLetter.class).reason()).contains("eventTime");
        assertThat(meters.get("pumpwatch.bluesky.unparseable").counter().count()).isEqualTo(1.0);
        assertThat(new ArrayList<>(sent)).hasSize(1);
    }

    @Test
    void deletedPostThatWasKeptPublishesAPurgeMarker() throws Exception {
        var del = "{\"did\":\"did:plc:aaa\",\"time_us\":1790000000000700,\"kind\":\"commit\",\"commit\":{\"rev\":\"r9\","
                + "\"operation\":\"delete\",\"collection\":\"app.bsky.feed.post\",\"rkey\":\"3kcash\"}}";
        var batch = new ArrayList<>(lines("jetstream-sample.jsonl"));
        batch.add(del);
        run(List.of(batch));
        await(() -> sent.size() >= 3);
        var last = sent.get(2);
        assertThat(last[0]).isEqualTo(Topics.RAW_POSTS);
        assertThat(last[1]).isEqualTo("bluesky:did:plc:aaa/3kcash"); // same key as the post it removes
        var d = Json.fromJson(last[2], PostDeletion.class);
        assertThat(d.deleted()).isTrue();
        assertThat(d.postId()).isEqualTo("did:plc:aaa/3kcash");
    }

    @Test
    void textIsKeptOnlyWhenExplicitlyOptedIn() throws Exception {
        publisher = new ConnectorPublisher("bluesky", new InMemoryOutbox(), (t, k, v) -> {
            sent.add(new String[] {t, k, v});
            return CompletableFuture.completedFuture(null);
        }, PumpwatchKafkaProperties.defaults(), meters, CLOCK);
        publisher.start();
        var props = new BlueskyProperties(true, "wss://example.test/subscribe", List.of("stock"), true, "");
        connector = new BlueskyConnector(props, List.of("GME"), publisher, seen, positions,
                (uri, onMessage) -> { onMessage.accept(lines("jetstream-sample.jsonl").getFirst()); Thread.sleep(60_000); },
                meters, CLOCK, Duration.ofMillis(1), Duration.ofMillis(4));
        connector.start();
        await(() -> !sent.isEmpty());
        assertThat(Json.fromJson(sent.getFirst()[2], PostRecord.class).text()).isEqualTo("Loading up on $GME today");
    }

    private PostRecord firstPostWith(ProfileClient profiles) throws Exception {
        publisher = new ConnectorPublisher("bluesky", new InMemoryOutbox(), (t, k, v) -> {
            sent.add(new String[] {t, k, v});
            return CompletableFuture.completedFuture(null);
        }, PumpwatchKafkaProperties.defaults(), meters, CLOCK);
        publisher.start();
        connector = new BlueskyConnector(PROPS, List.of("GME"), publisher, seen, positions,
                (uri, onMessage) -> { onMessage.accept(lines("jetstream-sample.jsonl").getFirst()); Thread.sleep(60_000); },
                profiles, meters, CLOCK, Duration.ofMillis(1), Duration.ofMillis(4));
        connector.start();
        await(() -> !sent.isEmpty());
        return Json.fromJson(sent.getFirst()[2], PostRecord.class);
    }

    @Test
    void passesTheAuthorsAccountCreationDate() throws Exception {
        var created = java.time.Instant.parse("2025-06-01T00:00:00Z");
        var post = firstPostWith(dids -> dids.stream().collect(java.util.stream.Collectors.toMap(d -> d, d -> created)));
        assertThat(post.authorCreatedAt()).isEqualTo(created);
    }

    @Test
    void aFailedProfileLookupStillPublishesThePostWithoutADate() throws Exception {
        var post = firstPostWith(dids -> { throw new java.io.IOException("appview down"); });
        assertThat(post.authorCreatedAt()).isNull();
    }

    @Test
    void afterAFailedLookupNoProfileCallsAreMadeForAMinuteAndMissingProfilesAreNotRetried() {
        var now = new java.util.concurrent.atomic.AtomicReference<>(Instant.parse("2026-10-27T12:00:00Z"));
        var clock = new Clock() {
            public ZoneOffset getZone() { return ZoneOffset.UTC; }
            public Clock withZone(java.time.ZoneId z) { return this; }
            public Instant instant() { return now.get(); }
        };
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var failing = new java.util.concurrent.atomic.AtomicBoolean(true);
        ProfileClient profiles = dids -> {
            calls.incrementAndGet();
            if (failing.get()) throw new java.io.IOException("down");
            return java.util.Map.of();
        };
        var c = new BlueskyConnector(PROPS, List.of("GME"), null, seen, positions, (u, m) -> { }, profiles, meters, clock,
                Duration.ofMillis(1), Duration.ofMillis(4));
        assertThat(c.accountCreatedAt("did:a")).isNull();
        assertThat(c.accountCreatedAt("did:b")).isNull();
        assertThat(c.accountCreatedAt("did:c")).isNull();
        assertThat(calls).hasValue(1); // paused after the first failure
        now.set(now.get().plusSeconds(61));
        failing.set(false);
        assertThat(c.accountCreatedAt("did:a")).isNull();
        assertThat(calls).hasValue(2); // tried again after the minute
        assertThat(c.accountCreatedAt("did:a")).isNull();
        assertThat(calls).hasValue(2); // no profile in a good response: not asked again
    }

    @Test
    void aPostDatedInTheFutureIsTakenAsNow() throws Exception {
        String future = "{\"did\":\"did:plc:fff\",\"time_us\":1790000000000900,\"kind\":\"commit\",\"commit\":{\"rev\":\"r9\","
                + "\"operation\":\"create\",\"collection\":\"app.bsky.feed.post\",\"rkey\":\"3kfut\",\"record\":{"
                + "\"$type\":\"app.bsky.feed.post\",\"createdAt\":\"2026-10-27T12:09:00Z\",\"text\":\"Loading up on $GME now\"}}}";
        run(List.of(List.of(future)));
        await(() -> !sent.isEmpty());
        var p = Json.fromJson(sent.get(0)[2], PostRecord.class);
        assertThat(p.eventTime()).isEqualTo(CLOCK.instant()); // 4 minutes ahead of the connector's clock: clamped
    }
}
