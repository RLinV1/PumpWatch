package dev.pumpwatch.api.alerts;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import dev.pumpwatch.api.Views;
import dev.pumpwatch.api.Views.FlagView;
import dev.pumpwatch.common.Flag;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

class AlertServiceTest {
    static final String SECRET = "https://hooks.example.com/services/T000/B000/SECRETTOKEN";
    static final String SECRET2 = "https://hooks.example.com/services/T000/B000/SECONDTOKEN";
    static final Instant T = Instant.parse("2026-01-01T00:00:00Z");

    static FlagView flag(long id, String ticker, Instant at, double score) {
        var e = new Flag.Evidence(score, "rules-1", List.of(new Flag.Contributor("chatter", 20)), 5, 2,
                new Flag.CatalystCheck(false, at.minusSeconds(3600), at, List.of()));
        return new FlagView(id, ticker, at, e);
    }

    /** In-memory store with the same dedupe contract as the SQL one. */
    static class FakeStore implements AlertStore {
        final List<FlagView> flags = new ArrayList<>();
        final Set<String> ledger = new HashSet<>();
        final Map<String, Map<String, Instant>> last = new HashMap<>();
        final List<Due> outbox = new ArrayList<>();
        final Map<Long, Instant> nextAt = new HashMap<>();
        final Map<Long, Integer> attempts = new HashMap<>();
        final Set<Long> sent = new HashSet<>();
        final Set<Long> failed = new HashSet<>();
        final Map<Long, Instant> sending = new HashMap<>();
        final Map<Long, String> payloads = new HashMap<>();
        final List<Instant> singles = new ArrayList<>();
        final List<Instant> digests = new ArrayList<>();
        long seq;

        public List<FlagView> pendingFlags(String ch, Instant since, int limit) {
            return flags.stream().filter(f -> !ledger.contains(ch + f.id()) && !f.raisedAt().isBefore(since)).toList();
        }
        public Map<String, Instant> lastAlerted(String ch) { return last.getOrDefault(ch, Map.of()); }
        public int singlesSince(String ch, Instant since) { return (int) singles.stream().filter(i -> !i.isBefore(since)).count(); }
        public int digestsSince(String ch, Instant since) { return (int) digests.stream().filter(i -> !i.isBefore(since)).count(); }
        boolean decide(String ch, FlagView f, boolean alerted) {
            if (!ledger.add(ch + f.id())) return false;
            if (alerted) last.computeIfAbsent(ch, k -> new HashMap<>()).merge(f.ticker(), f.raisedAt(), (a, b) -> a.isAfter(b) ? a : b);
            return true;
        }
        void out(String ch, String payload, Instant now) {
            outbox.add(new Due(++seq, ch, payload, 0)); nextAt.put(seq, now); attempts.put(seq, 0);
        }
        public boolean enqueueSingle(String ch, FlagView f, String payload, Instant now) {
            if (!decide(ch, f, true)) return false;
            singles.add(now); out(ch, payload, now); return true;
        }
        public void enqueueDigest(String ch, List<FlagView> fs, String payload, Instant now) {
            boolean any = false;
            for (var f : fs) any |= decide(ch, f, true);
            if (any) { digests.add(now); out(ch, payload, now); }
        }
        public void suppress(String ch, List<FlagView> fs) { fs.forEach(f -> decide(ch, f, false)); }
        public List<Due> due(Instant now, int perChannel) {
            var taken = new java.util.HashMap<String, Integer>();
            return outbox.stream().filter(d -> !sent.contains(d.id()) && !failed.contains(d.id())
                    && !sending.containsKey(d.id()) && !nextAt.get(d.id()).isAfter(now))
                    .filter(d -> taken.merge(d.channel(), 1, Integer::sum) <= perChannel)
                    .map(d -> new Due(d.id(), d.channel(), payloads.getOrDefault(d.id(), d.payload()),
                            attempts.get(d.id()))).toList();
        }
        public boolean claim(long id, Instant now) {
            if (sent.contains(id) || failed.contains(id) || sending.containsKey(id)) return false;
            sending.put(id, now);
            return true;
        }
        public int recoverInterrupted(Instant staleBefore, Instant now, boolean resend, String note) {
            var cut = sending.entrySet().stream().filter(e -> e.getValue().isBefore(staleBefore)).map(Map.Entry::getKey)
                    .toList();
            for (long id : cut) {
                sending.remove(id);
                attempts.merge(id, 1, Integer::sum);
                if (resend) {
                    nextAt.put(id, now);
                    String p = payloads.getOrDefault(id, outbox.stream().filter(d -> d.id() == id).findFirst()
                            .orElseThrow().payload());
                    payloads.put(id, p.startsWith(note) ? p : note + p);
                } else {
                    failed.add(id);
                }
            }
            return cut.size();
        }
        public void markSent(long id, Instant now) { sending.remove(id); sent.add(id); }
        public void markFailed(long id, String err, Instant next) {
            sending.remove(id);
            attempts.merge(id, 1, Integer::sum);
            if (next == null) failed.add(id); else nextAt.put(id, next);
        }
    }

    static class MutableClock extends Clock {
        Instant now = T;
        public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(java.time.ZoneId z) { return this; }
        public Instant instant() { return now; }
    }

    static AlertProperties props(int maxPerMinute) {
        return props(maxPerMinute, List.of(SECRET), List.of());
    }

    static AlertProperties props(int maxPerMinute, List<String> urls, List<AlertProperties.ChannelFilter> filters) {
        return new AlertProperties(true, urls, "http://localhost:3000/", Duration.ofMinutes(30),
                maxPerMinute, 3, Duration.ofSeconds(5), Duration.ofMinutes(1), Duration.ofHours(1), filters, 10,
                Duration.ofMinutes(2), false);
    }

    /** A store whose markSent throws once, like a process that dies right after the webhook accepted the post. */
    static class CrashAfterSendStore extends FakeStore {
        boolean crash = true;
        @Override public void markSent(long id, Instant now) {
            if (crash) { crash = false; throw new IllegalStateException("stopped"); }
            super.markSent(id, now);
        }
    }

    @Test
    void aSendCutOffByACrashIsNeverPostedTwiceByDefault() {
        var store = new CrashAfterSendStore();
        store.flags.add(flag(1, "GME", T, 72));
        var clock = new MutableClock();
        var posts = new ArrayList<String>();
        var svc = new AlertService(store, (url, msg) -> { posts.add(msg); return 200; }, props(5), clock);

        svc.tick(); // posted, then the "crash" before it was recorded
        assertThat(posts).hasSize(1);
        svc.tick(); // still taken: not posted again inside the lease
        clock.now = T.plusSeconds(121);
        svc.tick(); // lease over: outcome unknown, marked failed instead of posted again
        clock.now = T.plusSeconds(600);
        svc.tick();
        assertThat(posts).hasSize(1);
        assertThat(store.failed).hasSize(1);
    }

    @Test
    void withResendOnACutOffSendGoesAgainMarkedAsAPossibleRepeat() {
        var store = new CrashAfterSendStore();
        store.flags.add(flag(1, "GME", T, 72));
        var clock = new MutableClock();
        var posts = new ArrayList<String>();
        var p = props(5);
        p = new AlertProperties(true, p.webhookUrls(), p.linkBase(), p.cooldown(), p.maxPerMinute(), p.maxAttempts(),
                p.backoffBase(), p.backoffMax(), p.maxFlagAge(), p.channelFilters(), p.escalationMargin(),
                p.claimLease(), true);
        var svc = new AlertService(store, (url, msg) -> { posts.add(msg); return 200; }, p, clock);

        svc.tick();
        clock.now = T.plusSeconds(121);
        svc.tick();
        svc.tick();
        assertThat(posts).hasSize(2);
        assertThat(posts.get(1)).startsWith(AlertService.RESENT_NOTE).endsWith(posts.get(0));
        assertThat(store.sent).hasSize(1);
    }

    @Test
    void aMessageAnotherInstanceTookIsNotPosted() {
        // This scheduler read the row as due just before another instance took it.
        var store = new FakeStore() {
            List<Due> seen;
            @Override public List<Due> due(Instant now, int perChannel) {
                return seen != null ? seen : super.due(now, perChannel);
            }
        };
        store.flags.add(flag(1, "GME", T, 72));
        var clock = new MutableClock();
        var posts = new ArrayList<String>();
        var svc = new AlertService(store, (url, msg) -> { posts.add(msg); return 200; }, props(5), clock);
        svc.plan();
        store.seen = store.due(T, 50);
        assertThat(store.claim(store.seen.get(0).id(), T)).isTrue();
        svc.deliver();
        assertThat(posts).isEmpty();
    }

    @Test
    void temporaryFailureIsRetriedWithBackoffAndDeliveredExactlyOnce() {
        var store = new FakeStore();
        store.flags.add(flag(1, "GME", T, 72));
        var clock = new MutableClock();
        var posts = new ArrayList<String>();
        int[] calls = {0};
        WebhookSender sender = (url, msg) -> { posts.add(msg); return ++calls[0] == 1 ? 503 : 200; };
        var svc = new AlertService(store, sender, props(5), clock);

        svc.tick();
        assertThat(posts).hasSize(1);
        svc.tick(); // still inside backoff
        assertThat(posts).hasSize(1);
        clock.now = T.plusSeconds(6);
        svc.tick();
        svc.tick();
        svc.tick(); // flag already decided: no second message
        assertThat(posts).hasSize(2);
        assertThat(store.sent).hasSize(1);
        assertThat(store.outbox).hasSize(1);
    }

    @Test
    void anInterruptStopsDeliveryWithoutCountingAFailedAttempt() {
        var store = new FakeStore();
        store.flags.add(flag(1, "GME", T, 72));
        store.flags.add(flag(2, "AMC", T, 71));
        int[] calls = {0};
        WebhookSender sender = (url, msg) -> { calls[0]++; throw new InterruptedException("shutting down"); };
        try {
            new AlertService(store, sender, props(5), new MutableClock()).tick();
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted(); // clear the flag for the next test
        }
        assertThat(calls[0]).isEqualTo(1);
        assertThat(store.failed).isEmpty();
        assertThat(store.attempts.values()).containsOnly(0);
    }

    @Test
    void aReadTimeoutIsNotSentAgainByDefaultButAConnectTimeoutIs() {
        var store = new FakeStore();
        store.flags.add(flag(1, "GME", T, 72));
        var clock = new MutableClock();
        int[] calls = {0};
        WebhookSender slow = (url, msg) -> { calls[0]++; throw new java.net.http.HttpTimeoutException("request timed out"); };
        var svc = new AlertService(store, slow, props(5), clock);
        svc.tick();
        clock.now = T.plus(Duration.ofMinutes(5));
        svc.tick();
        assertThat(calls[0]).isEqualTo(1); // the receiver may already have posted it
        assertThat(store.failed).hasSize(1);

        var store2 = new FakeStore();
        store2.flags.add(flag(1, "GME", T, 72));
        var clock2 = new MutableClock();
        int[] calls2 = {0};
        WebhookSender down = (url, msg) -> {
            if (++calls2[0] == 1) throw new java.net.http.HttpConnectTimeoutException("connect timed out");
            return 200;
        };
        var svc2 = new AlertService(store2, down, props(5), clock2);
        svc2.tick();
        clock2.now = T.plus(Duration.ofMinutes(5));
        svc2.tick();
        assertThat(calls2[0]).isEqualTo(2); // nothing reached the receiver, so it is retried
        assertThat(store2.sent).hasSize(1);
    }

    @Test
    void givesUpAfterMaxAttempts() {
        var store = new FakeStore();
        store.flags.add(flag(1, "GME", T, 72));
        var clock = new MutableClock();
        var svc = new AlertService(store, (u, m) -> 500, props(5), clock);
        for (int i = 0; i < 5; i++) { svc.tick(); clock.now = clock.now.plus(Duration.ofMinutes(2)); }
        assertThat(store.failed).hasSize(1);
        assertThat(store.attempts.get(1L)).isEqualTo(3);
    }

    @Test
    void burstBecomesOneDigestAndCooldownSuppressesSameTicker() {
        var store = new FakeStore();
        store.flags.add(flag(1, "AAA", T, 70));
        store.flags.add(flag(2, "BBB", T, 71));
        store.flags.add(flag(3, "CCC", T, 72));
        store.flags.add(flag(4, "DDD", T, 73));
        store.flags.add(flag(5, "AAA", T.plusSeconds(60), 75)); // inside AAA cooldown, under the escalation margin
        var posts = new ArrayList<String>();
        new AlertService(store, (u, m) -> { posts.add(m); return 204; }, props(2), new MutableClock()).tick();
        assertThat(posts).hasSize(3); // 2 singles + 1 digest
        assertThat(posts.get(2)).contains("digest").contains("CCC 72").contains("DDD 73").doesNotContain("AAA 75");
    }

    @Test
    void aLongBurstGetsOneDigestAMinuteNotOneEveryTick() {
        var store = new FakeStore();
        var clock = new MutableClock();
        var posts = new ArrayList<String>();
        var svc = new AlertService(store, (u, m) -> { posts.add(m); return 204; }, props(2), clock);
        for (int i = 0; i < 2; i++) store.flags.add(flag(i + 1, "T" + i, clock.now, 70));
        svc.tick(); // the minute's two singles
        for (int i = 0; i < 12; i++) { // then a new flag every 5 seconds for a minute
            clock.now = clock.now.plusSeconds(5);
            store.flags.add(flag(10 + i, "N" + i, clock.now, 70));
            svc.tick();
        }
        assertThat(posts.stream().filter(p -> p.contains("digest"))).hasSize(1); // at 5 s, not one every tick
        assertThat(posts).hasSize(3);
        clock.now = clock.now.plusSeconds(10); // past the minute: two singles again, and one digest for the rest
        svc.tick();
        var digests = posts.stream().filter(p -> p.contains("digest")).toList();
        assertThat(digests).hasSize(2);
        assertThat(digests.get(0)).contains("N0 70").doesNotContain("N1 70");
        assertThat(posts.subList(3, 5)).allSatisfy(p -> assertThat(p).doesNotContain("digest"));
        assertThat(digests.get(1)).contains("N3 70").contains("N11 70").doesNotContain("N1 70");
        assertThat(store.pendingFlags(AlertProperties.channel(0), clock.now.minus(Duration.ofHours(1)), 100)).isEmpty();
    }

    @Test
    void everyMessageCarriesNoticeAndModelVersion() {
        var store = new FakeStore();
        store.flags.add(flag(1, "GME", T, 72));
        store.flags.add(flag(2, "AMC", T, 71));
        store.flags.add(flag(3, "SNDL", T, 70));
        var posts = new ArrayList<String>();
        new AlertService(store, (u, m) -> { posts.add(m); return 200; }, props(2), new MutableClock()).tick();
        assertThat(posts).hasSize(3).allSatisfy(m -> assertThat(m).contains(Views.NOTICE).contains("rules-1"));
        assertThat(posts.get(0)).contains("GME").contains("72").contains("http://localhost:3000/api/v1/tickers/GME/timeline")
                .containsPattern("Open flag: http://localhost:3000/live/flag\\?id=\\d+");
    }

    @Test
    void webhookUrlNeverReachesLogsOrStoredRecords() {
        var logger = (Logger) LoggerFactory.getLogger("dev.pumpwatch.api");
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            var store = new FakeStore();
            store.flags.add(flag(1, "GME", T, 72));
            // a transport error whose message contains the URL, as URI/IO exceptions do
            WebhookSender sender = (url, msg) -> { throw new IllegalArgumentException("bad uri " + url); };
            var svc = new AlertService(store, sender, props(5), new MutableClock());
            svc.tick();
            svc.tick();
            assertThat(props(5).toString()).doesNotContain("SECRETTOKEN");
            var logged = appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
            assertThat(logged).isNotEmpty().noneMatch(l -> l.contains("SECRETTOKEN") || l.contains("hooks.example.com"));
            assertThat(store.outbox).noneMatch(d -> d.payload().contains("SECRETTOKEN") || d.channel().contains("hooks"));
            assertThat(store.ledger).noneMatch(k -> k.contains("SECRETTOKEN"));
        } finally {
            logger.detachAppender(appender);
        }
    }

    @Test
    void filteredFlagsAreSuppressedOnlyOnTheirChannel() {
        var store = new FakeStore();
        store.flags.add(flag(1, "GME", T, 80));
        store.flags.add(flag(2, "TSLA", T, 90));
        store.flags.add(flag(3, "AMC", T, 60));
        var posts = new ArrayList<String[]>();
        WebhookSender sender = (url, msg) -> { posts.add(new String[] {url, msg}); return 200; };
        var props = props(5, List.of(SECRET, SECRET2),
                List.of(new AlertProperties.ChannelFilter(List.of("GME", "AMC"), "75")));
        var svc = new AlertService(store, sender, props, new MutableClock());
        svc.tick();
        var first = posts.stream().filter(p -> p[0].equals(SECRET)).map(p -> p[1]).toList();
        var second = posts.stream().filter(p -> p[0].equals(SECRET2)).map(p -> p[1]).toList();
        assertThat(first).hasSize(1);
        assertThat(first.get(0)).contains("GME");
        assertThat(second).hasSize(3);
        assertThat(store.ledger).contains("webhook-1" + 2, "webhook-1" + 3);
        assertThat(store.pendingFlags("webhook-1", T.minusSeconds(3600), 200)).isEmpty();
        svc.tick();
        assertThat(posts.stream().filter(p -> p[0].equals(SECRET)).count()).isEqualTo(1);
        assertThat(posts.stream().filter(p -> p[0].equals(SECRET2)).count()).isEqualTo(3);
    }

    @Test
    void filterValuesNeverReachLogs() {
        var logger = (Logger) LoggerFactory.getLogger("dev.pumpwatch.api");
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            var store = new FakeStore();
            store.flags.add(flag(1, "ZZZZ", T, 90));
            store.flags.add(flag(2, "QQQQ", T, 95));
            WebhookSender sender = (url, msg) -> { throw new IllegalArgumentException("bad uri " + url); };
            var props = props(5, List.of(SECRET), List.of(new AlertProperties.ChannelFilter(List.of("ZZZZ"), "88")));
            var svc = new AlertService(store, sender, props, new MutableClock());
            svc.tick();
            svc.tick();
            var logged = appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
            assertThat(logged).isNotEmpty().noneMatch(l -> l.contains("ZZZZ") || l.contains("QQQQ") || l.contains("88"));
        } finally {
            logger.detachAppender(appender);
        }
    }

    @Test
    void aBigDigestNamesTheTopTickersAndCountsTheRest() {
        var flags = new ArrayList<FlagView>();
        for (int i = 0; i < 150; i++) flags.add(flag(i, "T" + i, T, 60 + (i % 40)));
        flags.add(flag(999, "TOPX", T, 99));
        String msg = AlertMessages.digest(flags, "http://localhost:3000/");
        assertThat(msg).hasSizeLessThan(2000).contains("151 more flags").contains("TOPX 99")
                .contains("and " + (151 - AlertMessages.DIGEST_LIST) + " more");
    }

    @Test
    void aWebhookThatIsGoneIsNotRetried() {
        var store = new FakeStore();
        store.flags.add(flag(1, "GME", T, 72));
        int[] calls = {0};
        WebhookSender sender = (url, msg) -> { calls[0]++; return 404; };
        var clock = new MutableClock();
        var svc = new AlertService(store, sender, props(5), clock);
        svc.tick();
        clock.now = T.plusSeconds(3600);
        svc.tick();
        assertThat(calls[0]).isEqualTo(1);
        assertThat(store.failed).hasSize(1);
    }

    @Test
    void aRateLimitIsStillRetried() {
        var store = new FakeStore();
        store.flags.add(flag(1, "GME", T, 72));
        int[] calls = {0};
        WebhookSender sender = (url, msg) -> ++calls[0] == 1 ? 429 : 200;
        var clock = new MutableClock();
        var svc = new AlertService(store, sender, props(5), clock);
        svc.tick();
        clock.now = T.plusSeconds(6);
        svc.tick();
        assertThat(store.sent).hasSize(1);
    }

    @Test
    void anUnreachableWebhookDefersItsOtherMessagesWithoutHoldingOtherChannels() {
        var store = new FakeStore();
        store.flags.add(flag(1, "GME", T, 80));
        store.flags.add(flag(2, "AMC", T, 81));
        var posts = new ArrayList<String>();
        WebhookSender sender = (url, msg) -> {
            posts.add(url);
            if (url.equals(SECRET)) throw new java.net.http.HttpConnectTimeoutException("timed out");
            return 200;
        };
        var svc = new AlertService(store, sender, props(5, List.of(SECRET, SECRET2), List.of()), new MutableClock());
        svc.tick();
        assertThat(posts.stream().filter(SECRET::equals).count()).isEqualTo(1); // the second waits for the next run
        assertThat(posts.stream().filter(SECRET2::equals).count()).isEqualTo(2);
        assertThat(store.attempts.values()).containsOnly(0, 1);
        assertThat(store.attempts.values().stream().filter(a -> a == 1).count()).isEqualTo(1);
    }

    @Test
    void aLongQueueOnADeadWebhookDoesNotStarveTheOtherChannel() {
        var store = new FakeStore();
        for (int i = 0; i < 120; i++) store.out(AlertProperties.channel(0), "{}", T); // older, all due
        store.out(AlertProperties.channel(1), "{}", T);
        var posts = new ArrayList<String>();
        WebhookSender sender = (url, msg) -> {
            posts.add(url);
            if (url.equals(SECRET)) throw new java.net.ConnectException("refused");
            return 200;
        };
        var svc = new AlertService(store, sender, props(5, List.of(SECRET, SECRET2), List.of()), new MutableClock());
        svc.deliver();
        assertThat(posts).containsExactly(SECRET, SECRET2);
        assertThat(store.sent).containsExactly(121L);
    }
}
