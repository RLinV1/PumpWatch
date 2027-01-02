package dev.pumpwatch.pipeline.extractor;

import dev.pumpwatch.common.Json;
import dev.pumpwatch.common.PostRecord;
import dev.pumpwatch.common.Topics;
import dev.pumpwatch.common.Validator;
import dev.pumpwatch.pipeline.EventTime;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.kafka.common.serialization.Serdes;
import org.apache.kafka.streams.KeyValue;
import org.apache.kafka.streams.StreamsBuilder;
import org.apache.kafka.streams.kstream.Consumed;
import org.apache.kafka.streams.kstream.Produced;
import org.apache.kafka.streams.kstream.Repartitioned;
import org.apache.kafka.streams.processor.PunctuationType;
import org.apache.kafka.streams.processor.api.FixedKeyProcessor;
import org.apache.kafka.streams.processor.api.FixedKeyProcessorContext;
import org.apache.kafka.streams.processor.api.FixedKeyRecord;
import org.apache.kafka.streams.state.KeyValueStore;
import org.apache.kafka.streams.state.Stores;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * raw-posts to mentions: one record per watchlist ticker linked at ingestion, keyed by ticker. Carries the SimHash,
 * a new-account flag, the promo flag and the author's other recent tickers; raw text is never forwarded.
 */
public final class MentionExtractor {
    private static final Logger log = LoggerFactory.getLogger(MentionExtractor.class);
    /** Accounts younger than this when they post count as new. */
    static final Duration NEW_ACCOUNT = Duration.ofDays(30);

    private static final com.fasterxml.jackson.databind.ObjectMapper MAPPER = Json.newMapper();

    private MentionExtractor() {}

    /** Per author: the watchlist tickers they posted about and when (epoch ms), for {@link #CAMPAIGN_WINDOW}. */
    public static final String AUTHOR_STORE = "author-tickers";
    /**
     * Per author: their newest post ids. A producer resend (at-least-once delivery) repeats a post with the same id;
     * counted twice it doubles the mentions and, with its own SimHash twice, reads as a copied post.
     */
    public static final String POST_STORE = "author-posts";
    static final int MAX_AUTHOR_POSTS = 64;
    /** How far back an author's other tickers count towards a cross-ticker campaign. */
    static final Duration CAMPAIGN_WINDOW = Duration.ofHours(24);
    /** Bound on tickers remembered per author, to keep state small for bots that post about everything. */
    static final int MAX_AUTHOR_TICKERS = 200;
    /** How often the author store drops authors who have been quiet for {@link #PURGE_AFTER}, by stream time. */
    static final Duration PURGE_EVERY = Duration.ofHours(1);
    /** Twice the campaign window, so a late post still finds the history it would have counted. */
    static final Duration PURGE_AFTER = CAMPAIGN_WINDOW.multipliedBy(2);

    /**
     * Posts are re-keyed by author so one task sees all of an author's posts, which lets each mention carry how many
     * other tickers the same author pushed in the day before. The mentions then go out keyed by ticker as before.
     */
    public static void build(StreamsBuilder b, Set<String> watchlist) {
        b.addStateStore(Stores.keyValueStoreBuilder(Stores.persistentKeyValueStore(AUTHOR_STORE), Serdes.String(),
                Serdes.String()));
        b.addStateStore(Stores.keyValueStoreBuilder(Stores.persistentKeyValueStore(POST_STORE), Serdes.String(),
                Serdes.String()));
        b.stream(Topics.RAW_POSTS, Consumed.with(Serdes.String(), Serdes.String()).withTimestampExtractor(new EventTime()))
                .flatMap((k, v) -> byAuthor(v, watchlist))
                .repartition(Repartitioned.with(Serdes.String(), Serdes.String()).withName("posts-by-author"))
                .processValues(() -> new Campaigns(), AUTHOR_STORE, POST_STORE)
                .flatMap((author, mentions) -> mentions)
                .to(Topics.MENTIONS, Produced.with(Serdes.String(), Serdes.String()));
    }

    /** Valid posts with at least one watchlist mention, keyed by author. */
    static List<KeyValue<String, String>> byAuthor(String json, Set<String> watchlist) {
        List<KeyValue<String, String>> m = extract(json, watchlist);
        if (m.isEmpty()) return List.of();
        String author = Json.fromJson(m.get(0).value, Mention.class).authorId();
        String mentions = Json.toJson(m.stream().map(kv -> kv.value).toList());
        return List.of(KeyValue.pair(author, mentions));
    }

    /** Counts each mention's other tickers from the author's recent history, then remembers this post's tickers. */
    static final class Campaigns implements FixedKeyProcessor<String, String, List<KeyValue<String, String>>> {
        private FixedKeyProcessorContext<String, List<KeyValue<String, String>>> ctx;
        private KeyValueStore<String, String> store;
        private KeyValueStore<String, String> posts;

        @Override
        public void init(FixedKeyProcessorContext<String, List<KeyValue<String, String>>> context) {
            ctx = context;
            store = context.getStateStore(AUTHOR_STORE);
            posts = context.getStateStore(POST_STORE);
            // without this an author who posted once stays in the store and its changelog for good
            context.schedule(PURGE_EVERY, PunctuationType.STREAM_TIME, now -> purgeQuietAuthors(store, posts, now));
        }

        @Override
        public void process(FixedKeyRecord<String, String> r) {
            List<Mention> ms = new ArrayList<>();
            for (String j : Json.fromJson(r.value(), String[].class)) ms.add(Json.fromJson(j, Mention.class));
            if (ms.isEmpty()) return;
            String postId = ms.get(0).postId();
            // A replay republishes posts already counted live, on purpose, so its ids are kept apart, per run: a resend
            // the recorder kept twice then counts once in the replay too, as it did live.
            var run = r.headers().lastHeader(dev.pumpwatch.common.Headers.RUN_ID);
            boolean replay = r.headers().lastHeader(dev.pumpwatch.common.Headers.REPLAY) != null;
            if (postId != null && replay) {
                postId = (run == null || run.value() == null ? "replay"
                        : new String(run.value(), java.nio.charset.StandardCharsets.UTF_8)) + ":" + postId;
            }
            // replay ids get their own list, so a long replay never pushes the author's live ids out
            String postsKey = replay ? r.key() + REPLAY_POSTS : r.key();
            String seenPosts = postId == null ? null : posts.get(postsKey);
            List<String> ids = seenPosts == null ? new ArrayList<>()
                    : new ArrayList<>(List.of(Json.fromJson(seenPosts, String[].class)));
            if (postId != null) {
                if (ids.contains(postId)) return; // a resend of a post already counted
                ids.add(postId);
                if (ids.size() > MAX_AUTHOR_POSTS) ids = new ArrayList<>(ids.subList(ids.size() - MAX_AUTHOR_POSTS, ids.size()));
                posts.put(postsKey, Json.toJson(ids));
            }
            String seen = store.get(r.key());
            Map<String, Long> history = seen == null ? new HashMap<>() : history(seen);
            List<KeyValue<String, String>> out = new ArrayList<>();
            for (Mention m : ms) {
                int other = otherTickers(history, ms, m.eventTime().toEpochMilli());
                out.add(KeyValue.pair(m.ticker(), Json.toJson(m.withOtherTickers(other))));
            }
            store.put(r.key(), Json.toJson(remember(history, ms)));
            ctx.forward(r.withValue(out));
        }
    }

    /** Deletes authors whose newest remembered post is older than {@link #PURGE_AFTER} before {@code now}; returns them. */
    /** Suffix of the post-id entry that holds an author's replayed post ids (NUL never occurs in an author id). */
    static final String REPLAY_POSTS = "\u0000replay";

    static List<String> purgeQuietAuthors(KeyValueStore<String, String> store, long now) {
        return purgeQuietAuthors(store, null, now);
    }

    /** As above, and drops the same authors' post ids first, so a stop between the two never strands an entry. */
    static List<String> purgeQuietAuthors(KeyValueStore<String, String> store, KeyValueStore<String, String> posts,
                                          long now) {
        long before = now - PURGE_AFTER.toMillis();
        List<String> quiet = new ArrayList<>();
        try (var it = store.all()) {
            while (it.hasNext()) {
                var kv = it.next();
                long newest = history(kv.value).values().stream().mapToLong(Long::longValue).max().orElse(Long.MIN_VALUE);
                if (newest < before) quiet.add(kv.key);
            }
        }
        if (posts != null) quiet.forEach(a -> { posts.delete(a); posts.delete(a + REPLAY_POSTS); });
        quiet.forEach(store::delete);
        return quiet;
    }

    private static final com.fasterxml.jackson.core.type.TypeReference<Map<String, Long>> HISTORY =
            new com.fasterxml.jackson.core.type.TypeReference<>() {};

    private static Map<String, Long> history(String json) {
        try {
            return new HashMap<>(MAPPER.readValue(json, HISTORY));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            log.warn("resetting unreadable author history: {}", e.getMessage());
            return new HashMap<>();
        }
    }

    /** Tickers other than this post's that the author mentioned in the {@link #CAMPAIGN_WINDOW} up to {@code at}. */
    static int otherTickers(Map<String, Long> history, List<Mention> post, long at) {
        Set<String> own = new java.util.HashSet<>();
        for (Mention m : post) own.add(m.ticker());
        long from = at - CAMPAIGN_WINDOW.toMillis();
        int n = 0;
        for (var e : history.entrySet()) {
            if (!own.contains(e.getKey()) && e.getValue() >= from && e.getValue() <= at) n++;
        }
        return n;
    }

    /** Adds the post's tickers, then drops ones older than the window and the oldest beyond the size bound. */
    static Map<String, Long> remember(Map<String, Long> history, List<Mention> post) {
        Map<String, Long> h = new HashMap<>(history);
        long latest = Long.MIN_VALUE;
        for (Mention m : post) {
            long ms = m.eventTime().toEpochMilli();
            h.merge(m.ticker(), ms, Math::max);
        }
        for (long v : h.values()) latest = Math.max(latest, v);
        long from = latest - CAMPAIGN_WINDOW.toMillis();
        h.values().removeIf(v -> v < from);
        if (h.size() > MAX_AUTHOR_TICKERS) {
            List<Map.Entry<String, Long>> keep = h.entrySet().stream()
                    .sorted(Map.Entry.<String, Long>comparingByValue().reversed()).limit(MAX_AUTHOR_TICKERS).toList();
            h = new HashMap<>();
            for (var e : keep) h.put(e.getKey(), e.getValue());
        }
        return h;
    }

    /** A post counts as promotional when its promo score reaches this probability. */
    static final double PROMO_LEVEL = 0.5;

    /** Posts arrive already reduced to tickers and a SimHash (schema 2); deletion markers are not mentions. */
    static List<KeyValue<String, String>> extract(String json, Set<String> watchlist) {
        PostRecord p;
        try {
            if (MAPPER.readTree(json).path("deleted").asBoolean(false)) return List.of();
            p = Json.fromJson(json, PostRecord.class);
        } catch (IllegalArgumentException | com.fasterxml.jackson.core.JsonProcessingException e) {
            log.warn("dropping unparseable post: {}", e.getMessage());
            return List.of();
        }
        if (!Validator.validate(p).isEmpty()) {
            log.warn("dropping invalid post {}: {}", p.postId(), Validator.validate(p));
            return List.of();
        }
        boolean fresh = p.authorCreatedAt() != null && p.authorCreatedAt().isAfter(p.eventTime().minus(NEW_ACCOUNT));
        List<KeyValue<String, String>> out = new ArrayList<>();
        for (String t : new java.util.TreeSet<>(p.tickers())) {
            if (!watchlist.contains(t)) continue;
            out.add(KeyValue.pair(t, Json.toJson(new Mention(Mention.VERSION, p.eventTime(), p.ingestTime(), t,
                    p.source(), p.postId(), p.authorId(), fresh, p.simhash(),
                    p.promo() == null ? null : p.promo() >= PROMO_LEVEL, 0))));
        }
        return out;
    }
}
