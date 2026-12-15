package dev.pumpwatch.pipeline.proof;

import dev.pumpwatch.common.Json;
import dev.pumpwatch.common.Keys;
import dev.pumpwatch.common.PostRecord;
import dev.pumpwatch.common.SchemaVersions;
import dev.pumpwatch.common.SimHash;
import dev.pumpwatch.common.Topics;
import dev.pumpwatch.pipeline.Fx;
import dev.pumpwatch.pipeline.proof.SyntheticDay.Ev;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.TreeMap;

/**
 * SYNTHETIC two-day tapes shaped like documented market episodes, for replay through the real topology. Not market
 * data: no prices or posts are recorded from any source. Day 0 is a 90 minute ordinary session (enough for one full
 * hour of volume baseline and the 30 observations the z-scores need). Day 1 is 300 minutes and carries the episode.
 * Every parameter is drawn from a stated range, so a seed fully determines a tape.
 *
 * <p>The ranges follow the shapes described in SEC complaints and suspension orders behind data/labels/episodes.csv
 * (low-float stock, price doubling or more on volume tens of times normal, no filing or news, then a collapse) and
 * the ordinary moves the detector must not confuse with them (news repricing, earnings gaps, meme-stock rallies with
 * organic chatter, high-volatility macro days, thin stocks where one small print moves the price).
 */
final class MarketScenarios {
    static final Instant DAY0 = Instant.parse("2026-03-02T14:30:00Z"); // a Monday open, UTC
    static final Instant DAY1 = DAY0.plus(Duration.ofDays(1));
    static final int DAY0_MINUTES = 90;
    static final int DAY1_MINUTES = 300;
    static final int TRADES_PER_MINUTE = 4;

    /** {@code label} 1 = pump-like episode the detector should flag; 0 = must not flag. */
    enum Kind {
        PUMP_FAST(1, "pump, fast intraday ramp, market data only"),
        PUMP_SLOW(1, "pump, slow multi-hour grind, market data only"),
        PUMP_SOCIAL(1, "pump with coordinated posts from new accounts"),
        NEWS_MOVER(0, "news-backed move, 8-K or news before the jump"),
        NEWS_MOVER_NO_FEED(0, "same news move, but filing and news feeds off (live default)"),
        MEME_HYPE(0, "meme rally with organic chatter from established accounts"),
        EARNINGS_GAP(0, "earnings gap at the open, filing pre-market"),
        VOLATILE_DAY(0, "large cap on a high-volatility macro day"),
        THIN_PRINT(0, "illiquid stock, one small print jumps the price"),
        QUIET(0, "ordinary day"),
        // Stress kinds: harder cases outside the original ten, opt-in with -Dbench.stress=true. Their ranges can be
        // moved with system properties (see Knobs) so a rule tuned on one setting can be scored on another.
        PUMP_PRESS(1, "pump with a promotional press release on the wires before the ramp", true),
        MEME_MESSY(0, "meme rally whose chatter includes new accounts and copied posts", true),
        NEWS_FADE(0, "news move that gives back much of its gain later in the day", true);

        final int label;
        final String description;
        final boolean stress;

        Kind(int label, String description) {
            this(label, description, false);
        }

        Kind(int label, String description, boolean stress) {
            this.label = label;
            this.description = description;
            this.stress = stress;
        }
    }

    /** Ranges for the stress kinds and the news moves, each a "lo,hi" system property; the defaults are the tuning setting. */
    static final class Knobs {
        static double[] range(String name, double lo, double hi) {
            String v = System.getProperty("bench." + name);
            if (v == null || v.isBlank()) return new double[] {lo, hi};
            String[] p = v.split(",");
            return new double[] {Double.parseDouble(p[0].trim()), Double.parseDouble(p[1].trim())};
        }

        /** Share of the gain a press-release pump gives back after its peak. */
        static double[] pressGiveBack() {
            return range("pressGiveBack", 0.5, 0.95);
        }

        /** Share of a messy meme rally's posts that come from new accounts posting copied text. */
        static double[] memeMess() {
            return range("memeMess", 0.1, 0.5);
        }

        /** Share of the gain a news move gives back later in the day. */
        static double[] newsGiveBack() {
            return range("newsGiveBack", 0.2, 0.7);
        }

        /** Minutes a news move (NEWS_MOVER, NEWS_MOVER_NO_FEED, NEWS_FADE) takes to reach its peak, whole numbers. */
        static double[] newsRamp() {
            return range("newsRamp", 2, 20);
        }
    }

    /** What the scorer should be judged on: the event span on day 1 (start inclusive, peak, end). */
    record Episode(String ticker, Kind kind, Instant eventStart, Instant peak, Instant eventEnd, List<Ev> events,
                   String params) {}

    private MarketScenarios() {}

    static Episode generate(Kind kind, String ticker, long seed) {
        return new Gen(kind, ticker, new Random(seed)).run();
    }

    /** One tape. Prices follow a random walk around a deterministic event path; volume scales with the path. */
    private static final class Gen {
        final Kind kind;
        final String ticker;
        final Random r;
        final TreeMap<Instant, List<Ev>> tape = new TreeMap<>();
        final boolean largeCap;
        final double basePrice, volPerMin, sigma;

        Gen(Kind kind, String ticker, Random r) {
            this.kind = kind;
            this.ticker = ticker;
            this.r = r;
            largeCap = kind == Kind.VOLATILE_DAY || (kind == Kind.EARNINGS_GAP && r.nextBoolean());
            basePrice = largeCap ? u(50, 300) : kind == Kind.THIN_PRINT ? u(0.5, 4) : u(0.5, 10);
            volPerMin = largeCap ? u(40_000, 300_000) : kind == Kind.THIN_PRINT ? u(50, 600) : u(800, 15_000);
            sigma = largeCap ? u(0.0005, 0.0015) : u(0.002, 0.006); // per-minute log-return sd
        }

        double u(double[] range) {
            return u(range[0], range[1]);
        }

        double u(double lo, double hi) {
            return lo + (hi - lo) * r.nextDouble();
        }

        int ui(double[] range) {
            return ui((int) range[0], (int) range[1]);
        }

        int ui(int lo, int hi) {
            return lo + r.nextInt(hi - lo + 1);
        }

        Episode run() {
            session(DAY0, DAY0_MINUTES, basePrice, m -> 1.0, m -> 1.0, 1.0, participation());
            int start = ui(30, 90);
            double gain, volMult, giveBack = 0.85;
            int ramp, decay;
            String params;
            Instant s = DAY1.plusSeconds(start * 60L);
            switch (kind) {
                case PUMP_FAST, PUMP_SOCIAL -> {
                    gain = kind == Kind.PUMP_FAST ? u(0.3, 1.5) : u(0.1, 0.5);
                    ramp = ui(10, 45);
                    decay = ui(30, 90);
                    volMult = u(10, 60);
                    if (kind == Kind.PUMP_SOCIAL) coordinatedPosts(s.minusSeconds(60L * ui(5, 20)), ui(10, 40));
                }
                case PUMP_SLOW -> {
                    gain = u(0.15, 0.6);
                    ramp = ui(60, 150);
                    decay = ui(20, 40);
                    volMult = u(4, 15);
                }
                case NEWS_MOVER, NEWS_MOVER_NO_FEED -> {
                    gain = u(0.1, 0.8);
                    ramp = ui(Knobs.newsRamp());
                    decay = 0; // repriced: it stays up
                    volMult = u(10, 50);
                    if (kind == Kind.NEWS_MOVER) catalyst(s.minusSeconds(60L * ui(1, 5)));
                }
                case PUMP_PRESS -> {
                    gain = u(0.15, 1.0);
                    ramp = ui(10, 90);
                    decay = ui(20, 90);
                    volMult = u(5, 40);
                    giveBack = u(Knobs.pressGiveBack());
                    Instant release = s.minusSeconds(60L * ui(1, 10));
                    for (int o = 1, outlets = ui(1, 3); o <= outlets; o++) {
                        Instant t = release.plusSeconds(60L * (o - 1));
                        add(t, Topics.RAW_NEWS, ticker, Fx.news(t, "wire-" + o, ticker));
                    }
                    if (r.nextBoolean()) coordinatedPosts(s.minusSeconds(60L * ui(5, 20)), ui(10, 40));
                }
                case NEWS_FADE -> {
                    gain = u(0.1, 0.8);
                    ramp = ui(Knobs.newsRamp());
                    decay = ui(20, 90);
                    volMult = u(10, 50);
                    giveBack = u(Knobs.newsGiveBack());
                    catalyst(s.minusSeconds(60L * ui(1, 5)));
                }
                case MEME_MESSY -> {
                    gain = u(0.1, 0.4);
                    ramp = ui(20, 90);
                    decay = ui(0, 60);
                    volMult = u(5, 20);
                    messyPosts(s.minusSeconds(600), ramp + 10, ui(20, 100), u(Knobs.memeMess()));
                }
                case MEME_HYPE -> {
                    gain = u(0.1, 0.4);
                    ramp = ui(20, 90);
                    decay = ui(0, 60);
                    volMult = u(5, 20);
                    organicPosts(s.minusSeconds(600), ramp + 10, ui(20, 100));
                }
                case EARNINGS_GAP -> {
                    gain = 0;
                    ramp = 30;
                    decay = 0;
                    volMult = u(3, 8);
                    start = 0;
                    s = DAY1;
                    catalyst(DAY1.minusSeconds(3600L * 2)); // pre-market release
                }
                case VOLATILE_DAY, QUIET, THIN_PRINT -> {
                    gain = 0;
                    ramp = 0;
                    decay = 0;
                    volMult = kind == Kind.VOLATILE_DAY ? u(1.5, 3) : 1;
                    start = 0;
                    s = DAY1;
                }
                default -> throw new IllegalStateException();
            }
            final int st = start, rp = ramp, dc = decay;
            final double g = gain, vm = volMult, gb = giveBack;
            double open = kind == Kind.EARNINGS_GAP ? basePrice * (1 + u(0.1, 0.4)) * (r.nextBoolean() ? 1 : 0.75) : basePrice;
            java.util.function.IntToDoubleFunction path = m -> {
                if (g == 0 || m < st) return 1.0;
                if (m < st + rp) return 1 + g * (m - st + 1) / rp;
                if (dc == 0) return 1 + g;
                if (m < st + rp + dc) return 1 + g - (g * gb) * (m - st - rp + 1) / dc; // give back gb of the gain
                return 1 + g * (1 - gb);
            };
            java.util.function.IntToDoubleFunction volume = m -> {
                if (kind == Kind.EARNINGS_GAP) return m < 30 ? vm : 1 + (vm - 1) * Math.exp(-(m - 30) / 60.0);
                if (kind == Kind.VOLATILE_DAY) return vm;
                if (vm == 1 || m < st) return 1.0;
                if (m < st + rp + Math.max(dc, 15)) return vm;
                return 1 + (vm - 1) * Math.exp(-(m - st - rp - Math.max(dc, 15)) / 30.0);
            };
            double sig = kind == Kind.VOLATILE_DAY ? u(2, 4) : 1;
            session(DAY1, DAY1_MINUTES, open, path, volume, sig, participation());
            if (kind == Kind.THIN_PRINT) thinPrints();
            Instant peak = s.plusSeconds(60L * Math.max(ramp, 1));
            Instant end = s.plusSeconds(60L * (ramp + decay + 15));
            params = String.format(Locale.ROOT, "price=%.2f volPerMin=%.0f sigma=%.4f gain=%.2f ramp=%d decay=%d volMult=%.1f giveBack=%.2f",
                    basePrice, volPerMin, sigma, gain, ramp, decay, volMult, giveBack);
            return new Episode(ticker, kind, s, peak, end, tape.values().stream().flatMap(List::stream).toList(), params);
        }

        /** Trades every 15 seconds; price = random walk times the event path; size = base rate times the volume path. */
        void session(Instant open, int minutes, double startPrice, java.util.function.IntToDoubleFunction path,
                     java.util.function.IntToDoubleFunction volume, double sigmaMult, double participation) {
            double walk = 0;
            double perTrade = sigma * sigmaMult / Math.sqrt(TRADES_PER_MINUTE);
            for (int m = 0; m < minutes; m++) {
                for (int k = 0; k < TRADES_PER_MINUTE; k++) {
                    walk += r.nextGaussian() * perTrade;
                    if (r.nextDouble() >= participation) continue; // thin stocks skip most slots
                    double price = startPrice * Math.exp(walk) * path.applyAsDouble(m);
                    long size = Math.max(1, Math.round(volPerMin / TRADES_PER_MINUTE * volume.applyAsDouble(m)
                            * Math.exp(r.nextGaussian() * 0.5 - 0.125)));
                    Instant t = open.plusSeconds(m * 60L + k * (60L / TRADES_PER_MINUTE));
                    add(t, Topics.TICKS, Fx.tick(t, ticker, fmt(price), size));
                }
            }
        }

        double participation() {
            return kind == Kind.THIN_PRINT ? 0.15 : 1.0;
        }

        /** Two to four small prints 5-20% above the base price, each followed by a second print at the same level a
         *  few minutes later, so the jump is the last trade of several windows (as it is in a stock that rarely trades). */
        void thinPrints() {
            for (int i = 0, n = ui(2, 4); i < n; i++) {
                Instant t = DAY1.plusSeconds(60L * ui(30, DAY1_MINUTES - 30) + 7);
                String px = fmt(basePrice * (1 + u(0.05, 0.2)));
                add(t, Topics.TICKS, Fx.tick(t, ticker, px, ui(100, 500)));
                Instant t2 = t.plusSeconds(60L * ui(1, 4) + 1);
                add(t2, Topics.TICKS, Fx.tick(t2, ticker, px, ui(100, 300)));
            }
        }

        void catalyst(Instant at) {
            if (r.nextBoolean()) add(at, Topics.RAW_FILINGS, ticker, Fx.filing(at, ticker, "8-K", "8.01"));
            else add(at, Topics.RAW_NEWS, ticker, Fx.news(at, "wire-" + ui(1, 3), ticker));
        }

        /** New accounts (1-20 days old) posting near-identical promotion inside a few minutes. */
        void coordinatedPosts(Instant from, int n) {
            String template = "$" + ticker + " is about to explode, huge news coming, get in now";
            for (int i = 0; i < n; i++) {
                Instant t = from.plusSeconds(ui(0, 600));
                post(t, "promo" + i, ui(1, 20), template + (i % 3 == 0 ? "!!" : ""));
            }
        }

        /** Established accounts (1-8 years) with their own words, spread over the rally. */
        void organicPosts(Instant from, int minutes, int n) {
            for (int i = 0; i < n; i++) {
                Instant t = from.plusSeconds(ui(0, minutes * 60));
                post(t, "retail" + ui(0, 5000), ui(365, 3000), "thoughts on $" + ticker + " number " + r.nextLong());
            }
        }

        /** Organic chatter where a share {@code mess} of the posts are copied hype from accounts a few weeks old. */
        void messyPosts(Instant from, int minutes, int n, double mess) {
            String[] copies = {"$" + ticker + " to the moon", "$" + ticker + " squeeze is on, hold the line", "buy $" + ticker + " now"};
            for (int i = 0; i < n; i++) {
                Instant t = from.plusSeconds(ui(0, minutes * 60));
                if (r.nextDouble() < mess) post(t, "fresh" + ui(0, 5000), ui(1, 30), copies[r.nextInt(copies.length)]);
                else post(t, "retail" + ui(0, 5000), ui(365, 3000), "thoughts on $" + ticker + " number " + r.nextLong());
            }
        }

        void post(Instant when, String author, int ageDays, String text) {
            add(when, Topics.RAW_POSTS, Json.toJson(new PostRecord(SchemaVersions.POST, when, when.plusSeconds(1), "reddit",
                    "syn-" + ticker + when.toEpochMilli() + author, Keys.authorKey(author),
                    when.minusSeconds(ageDays * 86400L), List.of(ticker), SimHash.of(text), null)));
        }

        void add(Instant t, String topic, String value) {
            add(t, topic, ticker, value);
        }

        void add(Instant t, String topic, String key, String value) {
            tape.computeIfAbsent(t, x -> new ArrayList<>()).add(new Ev(topic, key, value));
        }

        static String fmt(double p) {
            return String.format(Locale.ROOT, "%.4f", Math.max(0.0001, p));
        }
    }
}
