package dev.pumpwatch.pipeline.extractor;

import static dev.pumpwatch.pipeline.Fx.at;
import static org.assertj.core.api.Assertions.assertThat;

import dev.pumpwatch.common.Json;
import dev.pumpwatch.common.Topics;
import dev.pumpwatch.pipeline.Fx;
import java.util.List;
import java.util.Set;
import org.apache.kafka.common.serialization.Serdes;
import org.apache.kafka.streams.StreamsBuilder;
import org.apache.kafka.streams.TestInputTopic;
import org.apache.kafka.streams.TestOutputTopic;
import org.apache.kafka.streams.TopologyTestDriver;
import org.junit.jupiter.api.Test;

class MentionExtractorTest {
    private List<org.apache.kafka.streams.KeyValue<String, String>> run(String... posts) {
        return run(Set.of("GME", "AMC"), posts);
    }

    private List<org.apache.kafka.streams.KeyValue<String, String>> run(Set<String> watchlist, String... posts) {
        StreamsBuilder b = new StreamsBuilder();
        MentionExtractor.build(b, watchlist);
        try (TopologyTestDriver d = Fx.driver(b.build())) {
            TestInputTopic<String, String> in =
                    d.createInputTopic(Topics.RAW_POSTS, Serdes.String().serializer(), Serdes.String().serializer());
            for (int i = 0; i < posts.length; i++) in.pipeInput("reddit:" + i, posts[i]);
            TestOutputTopic<String, String> out = d.createOutputTopic(Topics.MENTIONS,
                    Serdes.String().deserializer(), Serdes.String().deserializer());
            return out.readKeyValuesToList();
        }
    }

    @Test
    void oneMentionPerWatchlistCashtagKeyedByTicker() {
        var out = run(Fx.post(at(1, 0), "alice", "$gme to the moon, also $AMC and $GME again, $ZZZZ ignored, cost $5"));
        assertThat(out).extracting(kv -> kv.key).containsExactlyInAnyOrder("GME", "AMC");
        Mention m = Json.fromJson(out.get(0).value, Mention.class);
        assertThat(m.eventTime()).isEqualTo(at(1, 0));
        assertThat(m.authorId()).isEqualTo("alice");
        assertThat(m.ticker()).isEqualTo(out.get(0).key);
    }

    @Test
    void mentionCarriesHashAndNewAccountFlagButNotThePostText() {
        var out = run(Fx.post(at(1, 0), "alice", "$GME secret-phrase-xyz"));
        assertThat(out.get(0).value).doesNotContain("secret-phrase-xyz");
        Mention m = Json.fromJson(out.get(0).value, Mention.class);
        assertThat(m.newAccount()).isTrue(); // Fx.post accounts are a day old
        assertThat(m.simhash()).isEqualTo(dev.pumpwatch.common.SimHash.of("$GME secret-phrase-xyz"));
    }

    @Test
    void deletionMarkerIsNotAMention() {
        var del = Json.toJson(new dev.pumpwatch.common.PostDeletion(at(1, 0), "bluesky", "did:plc:a/3k"));
        assertThat(run(del)).isEmpty();
    }

    @Test
    void dropsPostsWithoutWatchlistCashtagAndInvalidPosts() {
        assertThat(run(Fx.post(at(1, 0), "a", "gme lowercase without a cashtag"), "not json",
                Fx.post(at(1, 0), "", "$GME blank author"))).isEmpty();
    }

    private static final Set<String> FIVE = Set.of("GME", "AMC", "AAPL", "NVDA", "TSLA");

    private static Mention only(List<org.apache.kafka.streams.KeyValue<String, String>> out, String ticker, int index) {
        return out.stream().filter(kv -> kv.key.equals(ticker)).map(kv -> Json.fromJson(kv.value, Mention.class))
                .toList().get(index);
    }

    @Test
    void mentionCountsTheOtherTickersTheSameAuthorPushedThatDay() {
        var out = run(FIVE,
                Fx.post(at(1, 0), "pusher", "$GME is next"),
                Fx.post(at(30, 0), "pusher", "$AMC is next"),
                Fx.post(at(60, 0), "pusher", "$AAPL and $NVDA are next"),
                Fx.post(at(60, 0), "fan", "$TSLA only"));
        assertThat(only(out, "GME", 0).otherTickers()).isZero();
        assertThat(only(out, "AMC", 0).otherTickers()).isEqualTo(1);
        assertThat(only(out, "AAPL", 0).otherTickers()).isEqualTo(2); // GME and AMC, not NVDA from the same post
        assertThat(only(out, "NVDA", 0).otherTickers()).isEqualTo(2);
        assertThat(only(out, "TSLA", 0).otherTickers()).isZero(); // another author's history is separate
    }

    @Test
    void aResentPostIsCountedOnce() {
        String post = Fx.post(at(1, 0), "alice", "$GME is next");
        var out = run(post, post, Fx.post(at(2, 0), "alice", "$GME again"));
        assertThat(out).extracting(kv -> kv.key).containsExactly("GME", "GME");
    }

    @Test
    void aReplayedPostIsNotDroppedAsAResend() {
        StreamsBuilder b = new StreamsBuilder();
        MentionExtractor.build(b, Set.of("GME", "AMC"));
        try (TopologyTestDriver d = Fx.driver(b.build())) {
            TestInputTopic<String, String> in =
                    d.createInputTopic(Topics.RAW_POSTS, Serdes.String().serializer(), Serdes.String().serializer());
            String post = Fx.post(at(1, 0), "alice", "$GME is next");
            in.pipeInput("reddit:1", post);
            var headers = new org.apache.kafka.common.header.internals.RecordHeaders();
            headers.add(dev.pumpwatch.common.Headers.REPLAY, "true".getBytes());
            headers.add(dev.pumpwatch.common.Headers.RUN_ID, "run-1".getBytes());
            in.pipeInput(new org.apache.kafka.streams.test.TestRecord<>("reddit:1", post, headers, at(1, 0)));
            // the recorder kept a producer resend twice: within one replay run it counts once, as it did live
            in.pipeInput(new org.apache.kafka.streams.test.TestRecord<>("reddit:1", post, headers, at(1, 0)));
            var other = new org.apache.kafka.common.header.internals.RecordHeaders();
            other.add(dev.pumpwatch.common.Headers.REPLAY, "true".getBytes());
            other.add(dev.pumpwatch.common.Headers.RUN_ID, "run-2".getBytes());
            in.pipeInput(new org.apache.kafka.streams.test.TestRecord<>("reddit:1", post, other, at(1, 0)));
            TestOutputTopic<String, String> out = d.createOutputTopic(Topics.MENTIONS,
                    Serdes.String().deserializer(), Serdes.String().deserializer());
            assertThat(out.readKeyValuesToList()).hasSize(3); // live, run-1 once, run-2
        }
    }

    @Test
    void aLongReplayDoesNotPushTheAuthorsLiveIdsOut() {
        StreamsBuilder b = new StreamsBuilder();
        MentionExtractor.build(b, Set.of("GME", "AMC"));
        try (TopologyTestDriver d = Fx.driver(b.build())) {
            TestInputTopic<String, String> in =
                    d.createInputTopic(Topics.RAW_POSTS, Serdes.String().serializer(), Serdes.String().serializer());
            String live = Fx.post(at(1, 0), "alice", "$GME is next");
            in.pipeInput("reddit:1", live);
            var headers = new org.apache.kafka.common.header.internals.RecordHeaders();
            headers.add(dev.pumpwatch.common.Headers.REPLAY, "true".getBytes());
            headers.add(dev.pumpwatch.common.Headers.RUN_ID, "run-1".getBytes());
            for (int i = 0; i < 70; i++) {
                in.pipeInput(new org.apache.kafka.streams.test.TestRecord<>("reddit:r" + i,
                        Fx.post(at(2, i), "alice", "$AMC take " + i), headers, at(2, i)));
            }
            in.pipeInput("reddit:1", live); // a producer resend of the live post, after the replay
            TestOutputTopic<String, String> out = d.createOutputTopic(Topics.MENTIONS,
                    Serdes.String().deserializer(), Serdes.String().deserializer());
            assertThat(out.readKeyValuesToList()).extracting(kv -> kv.key).filteredOn("GME"::equals).hasSize(1);
        }
    }

    @Test
    void authorsQuietForTwoDaysAreDroppedFromTheStore() {
        StreamsBuilder b = new StreamsBuilder();
        MentionExtractor.build(b, Set.of("GME", "AMC"));
        try (TopologyTestDriver d = Fx.driver(b.build())) {
            TestInputTopic<String, String> in =
                    d.createInputTopic(Topics.RAW_POSTS, Serdes.String().serializer(), Serdes.String().serializer());
            in.pipeInput("reddit:1", Fx.post(at(1, 0), "once", "$GME"));
            in.pipeInput("reddit:2", Fx.post(at(2, 0), "regular", "$AMC"));
            org.apache.kafka.streams.state.KeyValueStore<String, String> store =
                    d.getKeyValueStore(MentionExtractor.AUTHOR_STORE);
            assertThat(store.get("once")).isNotNull();
            in.pipeInput("reddit:3", Fx.post(at(47 * 60, 0), "regular", "$AMC")); // inside two days: both kept
            assertThat(store.get("once")).isNotNull();
            in.pipeInput("reddit:4", Fx.post(at(50 * 60, 0), "regular", "$AMC")); // two days on: "once" goes
            assertThat(store.get("once")).isNull();
            assertThat(store.get("regular")).isNotNull();
            assertThat(d.getKeyValueStore(MentionExtractor.POST_STORE).get("once")).isNull();
        }
    }

    @Test
    void tickersOlderThanADayAndRepeatsOfTheSameTickerDoNotCount() {
        var out = run(FIVE,
                Fx.post(at(1, 0), "pusher", "$GME"),
                Fx.post(at(25 * 60, 0), "pusher", "$AMC"),
                Fx.post(at(25 * 60 + 10, 0), "pusher", "$AMC again"));
        assertThat(only(out, "AMC", 0).otherTickers()).isZero();
        assertThat(only(out, "AMC", 1).otherTickers()).isZero();
    }

    @Test
    void promoScoreBecomesAFlagAndStaysNullWithoutAModel() {
        var p = Json.fromJson(Fx.post(at(1, 0), "alice", "$GME buy now"), dev.pumpwatch.common.PostRecord.class);
        var hot = new dev.pumpwatch.common.PostRecord(p.schemaVersion(), p.eventTime(), p.ingestTime(), p.source(),
                p.postId(), p.authorId(), p.authorCreatedAt(), p.tickers(), p.simhash(), null, 0.9);
        var calm = new dev.pumpwatch.common.PostRecord(p.schemaVersion(), p.eventTime().plusSeconds(60),
                p.ingestTime().plusSeconds(60), p.source(), p.postId() + "b", p.authorId(), p.authorCreatedAt(),
                p.tickers(), p.simhash(), null, 0.1);
        var out = run(Json.toJson(hot), Json.toJson(calm), Fx.post(at(1, 5), "bob", "$GME"));
        assertThat(only(out, "GME", 0).promotional()).isTrue();
        assertThat(only(out, "GME", 1).promotional()).isFalse();
        assertThat(only(out, "GME", 2).promotional()).isNull();
    }
}
