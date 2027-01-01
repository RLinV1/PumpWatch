package dev.pumpwatch.pipeline.features;

import dev.pumpwatch.common.SimHash;
import dev.pumpwatch.common.Flag.Observation;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Per-window running totals for one ticker, also the delta type that flows into the window aggregation. Stored in
 * the window state store as JSON. Every merge is order-independent, so a replay that delivers records in another
 * order inside the grace period gives the same totals.
 *
 * @param secs  last trade of each second (key = epoch second), used for return and realised volatility
 * @param ms    latest event time folded in
 * @param cats  catalyst events; only carried by catalyst deltas, never kept in a window total
 * @param scoredPosts      mentions whose post had a promo score
 * @param promoPosts       of those, the ones scored as promotional
 * @param campaignMentions mentions by an author who pushed at least {@link #CAMPAIGN_TICKERS} other tickers in the
 *                         24 hours before
 * @param prints  trade prints per millisecond (key = epoch ms); only inside a pane, {@link #closePane()} empties it
 * @param bursts  milliseconds with at least {@link #BURST_PRINTS} prints (one marketable order filling at several
 *                prices or venues at once, the "rush orders" of crypto pump studies), counted when a pane closes
 * @param prios   sampling priority of each kept hash, in the same order as {@code hashes}: a hash of the post's
 *                source and id, so the kept sample is a uniform random sample of posts. Empty in values stored
 *                before it existed; there a hash's own value is its priority (the old sample).
 */
public record Agg(long mentions, Set<String> authors, long newAccounts, List<Long> hashes, long trades, long volume,
                  long dollarMicros, Map<Long, Pt> secs, long ms, List<Cat> cats, long scoredPosts, long promoPosts,
                  long campaignMentions, Map<Long, Integer> prints, long bursts, Observation firstPost, Observation firstTrade,
                  List<Long> prios) {
    /** Prints in one millisecond that make it a burst. */
    public static final int BURST_PRINTS = 2;
    /** An author who pushed this many other tickers in the last 24 hours counts as running a campaign. */
    public static final int CAMPAIGN_TICKERS = 2;
    /**
     * Duplicate detection keeps 2000 posts per window, to bound state and the O(n^2) pass: the ones with the lowest
     * {@link #postPriority} (a bottom-k sample). Keeping the smallest SimHash values instead, as before, kept or
     * dropped a whole cluster of copies together, since copies share their hash, so in a rally past 2000 posts a
     * copy-paste campaign could read as 0% or 100% duplicates depending only on where its hash fell.
     */
    public static final int MAX_HASHES = 2000;
    /**
     * A window keeps at most this many author names, the ones with the lowest {@link #authorHash}. Below the cap the
     * distinct-author count is exact; at the cap it is estimated from the largest kept hash (a k-minimum-values sketch,
     * about 2% error), so a rally with a hundred thousand posters does not keep every name in state. The kept set does
     * not depend on merge order.
     */
    public static final int MAX_AUTHORS = 2048;
    public static final Agg EMPTY =
            new Agg(0, Set.of(), 0, List.of(), 0, 0, 0, Map.of(), Long.MIN_VALUE, List.of(), 0, 0, 0, Map.of(), 0, null, null,
                    List.of());

    // A legacy pane with activity but no timestamp makes the first time unknowable.
    static Observation earliest(long count, Observation a, long otherCount, Observation b) {
        if (count == 0) return b;
        if (otherCount == 0) return a;
        if (a == null || b == null) return null;
        if (!a.at().equals(b.at())) return a.at().isBefore(b.at()) ? a : b;
        if (a.receivedAt() == null) return b;
        if (b.receivedAt() == null) return a;
        return a.receivedAt().isBefore(b.receivedAt()) ? a : b;
    }

    /** Last trade seen inside one second. */
    public record Pt(long ms, double price) {}

    public Agg {
        authors = authors == null ? Set.of() : authors;
        hashes = hashes == null ? List.of() : hashes;
        secs = secs == null ? Map.of() : secs;
        cats = cats == null ? List.of() : cats;
        prints = prints == null ? Map.of() : prints;
        prios = prios == null ? List.of() : prios;
    }

    /** 64-bit FNV-1a of source and post id, then a SplitMix64 finish: stable across runs and JVMs, so replays match. */
    public static long postPriority(String source, String postId) {
        long h = 0xcbf29ce484222325L;
        String key = (source == null ? "" : source) + '\u0000' + (postId == null ? "" : postId);
        for (int i = 0; i < key.length(); i++) {
            h ^= key.charAt(i);
            h *= 0x100000001b3L;
        }
        h ^= h >>> 30;
        h *= 0xbf58476d1ce4e5b9L;
        h ^= h >>> 27;
        h *= 0x94d049bb133111ebL;
        return h ^ (h >>> 31);
    }

    public static Agg mention(long ms, String author, boolean newAccount, long hash) {
        return mention(ms, author, newAccount, hash, null, 0);
    }

    /** As the shorter forms, with the post's sampling priority (see {@link #postPriority}). */
    static Agg mention(long ms, String author, boolean newAccount, long hash, long prio, Boolean promotional,
                       int otherTickers, Instant receivedAt) {
        return new Agg(1, Set.of(author), newAccount ? 1 : 0, List.of(hash), 0, 0, 0, Map.of(), ms, List.of(),
                promotional == null ? 0 : 1, Boolean.TRUE.equals(promotional) ? 1 : 0,
                otherTickers >= CAMPAIGN_TICKERS ? 1 : 0, Map.of(), 0, new Observation(Instant.ofEpochMilli(ms), receivedAt),
                null, List.of(prio));
    }

    /** @param promotional null when the post had no promo score */
    public static Agg mention(long ms, String author, boolean newAccount, long hash, Boolean promotional,
                              int otherTickers) {
        return mention(ms, author, newAccount, hash, promotional, otherTickers, null);
    }

    static Agg mention(long ms, String author, boolean newAccount, long hash, Boolean promotional,
                       int otherTickers, Instant receivedAt) {
        return mention(ms, author, newAccount, hash, hash, promotional, otherTickers, receivedAt);
    }

    public static Agg trade(long ms, double price, long size) {
        return trade(ms, price, size, null);
    }

    static Agg trade(long ms, double price, long size, Instant receivedAt) {
        return new Agg(0, Set.of(), 0, List.of(), 1, size, Math.round(price * size * 1e6), Map.of(Math.floorDiv(ms, 1000), new Pt(ms, price)),
                ms, List.of(), 0, 0, 0, Map.of(ms, 1), 0, null, new Observation(Instant.ofEpochMilli(ms), receivedAt), List.of());
    }

    /** A delta with no activity, only a time: it moves stream time so quiet windows close. */
    public static Agg heartbeat(long ms) {
        return new Agg(0, Set.of(), 0, List.of(), 0, 0, 0, Map.of(), ms, List.of(), 0, 0, 0, Map.of(), 0, null, null,
                List.of());
    }

    /** True when it holds a mention, a trade or a catalyst; false for a heartbeat or a pane of heartbeats. */
    public boolean active() {
        return mentions > 0 || trades > 0 || !cats.isEmpty();
    }

    public static Agg catalyst(Cat c) {
        return new Agg(0, Set.of(), 0, List.of(), 0, 0, 0, Map.of(), c.ms(), List.of(c), 0, 0, 0, Map.of(), 0, null, null,
                List.of());
    }

    /** Folds a delta into a window total. Catalysts are ignored here; they live in {@link Ctx}. */
    public Agg merge(Agg o) {
        Set<String> a = new HashSet<>(authors);
        a.addAll(o.authors);
        if (a.size() > MAX_AUTHORS) a = lowestAuthors(a);
        // Bottom-k by (priority, hash): ties (a legacy value, or the same post twice) go by hash, so the kept set does
        // not depend on merge order. Both sides are kept sorted, so this is a linear merge, not a sort.
        int keep = Math.min(hashes.size() + o.hashes.size(), MAX_HASHES);
        List<Long> h = new ArrayList<>(keep), pr = new ArrayList<>(keep);
        int i = 0, j = 0;
        boolean sortedIn = isSorted() && o.isSorted();
        if (sortedIn) {
            while (h.size() < keep) {
                boolean left = j >= o.hashes.size() || (i < hashes.size() && before(prio(i), hashes.get(i), o.prio(j),
                        o.hashes.get(j)));
                if (left) {
                    pr.add(prio(i));
                    h.add(hashes.get(i++));
                } else {
                    pr.add(o.prio(j));
                    h.add(o.hashes.get(j++));
                }
            }
        } else { // a value stored in another order before priorities existed
            List<long[]> pairs = new ArrayList<>(hashes.size() + o.hashes.size());
            for (int k = 0; k < hashes.size(); k++) pairs.add(new long[] {prio(k), hashes.get(k)});
            for (int k = 0; k < o.hashes.size(); k++) pairs.add(new long[] {o.prio(k), o.hashes.get(k)});
            pairs.sort((x, y) -> before(x[0], x[1], y[0], y[1]) ? -1 : before(y[0], y[1], x[0], x[1]) ? 1 : 0);
            for (int k = 0; k < keep; k++) {
                pr.add(pairs.get(k)[0]);
                h.add(pairs.get(k)[1]);
            }
        }
        Map<Long, Pt> s = new TreeMap<>(secs);
        o.secs.forEach((k, p) -> s.merge(k, p, (x, y) -> y.ms() > x.ms() || (y.ms() == x.ms() && y.price() > x.price()) ? y : x));
        Map<Long, Integer> p = prints.isEmpty() && o.prints.isEmpty() ? Map.of() : new TreeMap<>(prints);
        o.prints.forEach((k, n) -> p.merge(k, n, Integer::sum));
        return new Agg(mentions + o.mentions, a, newAccounts + o.newAccounts, h, trades + o.trades, volume + o.volume,
                dollarMicros + o.dollarMicros, s, Math.max(ms, o.ms), List.of(), scoredPosts + o.scoredPosts,
                promoPosts + o.promoPosts, campaignMentions + o.campaignMentions, p, bursts + o.bursts,
                earliest(mentions, firstPost, o.mentions, o.firstPost),
                earliest(trades, firstTrade, o.trades, o.firstTrade), pr);
    }

    /** 64-bit FNV-1a of the author id with a SplitMix64 finish, as {@link #postPriority}: stable across runs. */
    static long authorHash(String author) {
        return postPriority("author", author);
    }

    /** The {@link #MAX_AUTHORS} names with the lowest unsigned hash; ties go by name, so the result is order-free. */
    private static Set<String> lowestAuthors(Set<String> all) {
        if (all.size() - MAX_AUTHORS <= 8) { // the usual case, one new post: drop the highest one or few
            while (all.size() > MAX_AUTHORS) {
                String worst = null;
                long worstHash = 0;
                for (String s : all) {
                    long h = authorHash(s);
                    int c = worst == null ? 1 : Long.compareUnsigned(h, worstHash);
                    if (c > 0 || (c == 0 && s.compareTo(worst) > 0)) {
                        worst = s;
                        worstHash = h;
                    }
                }
                all.remove(worst);
            }
            return all;
        }
        List<String> names = new ArrayList<>(all);
        names.sort((x, y) -> {
            int c = Long.compareUnsigned(authorHash(x), authorHash(y));
            return c != 0 ? c : x.compareTo(y);
        });
        return new HashSet<>(names.subList(0, MAX_AUTHORS));
    }

    /**
     * Distinct authors in the window: exact below {@link #MAX_AUTHORS}, otherwise the k-minimum-values estimate
     * (k - 1) / u, where u is the largest kept hash as a fraction of the hash range.
     */
    public double distinctAuthors() {
        if (authors.size() < MAX_AUTHORS) return authors.size();
        long max = 0;
        for (String s : authors) {
            long h = authorHash(s);
            if (Long.compareUnsigned(h, max) > 0) max = h;
        }
        double u = unsignedToDouble(max) / 0x1p64;
        return u <= 0 ? authors.size() : Math.max(authors.size(), (authors.size() - 1) / u);
    }

    private static double unsignedToDouble(long v) {
        double d = (double) (v >>> 1) * 2.0;
        return d + (v & 1L);
    }

    private static boolean before(long p1, long h1, long p2, long h2) {
        return p1 != p2 ? p1 < p2 : h1 < h2;
    }

    private boolean isSorted() {
        for (int k = 1; k < hashes.size(); k++) {
            if (before(prio(k), hashes.get(k), prio(k - 1), hashes.get(k - 1))) return false;
        }
        return true;
    }

    /** Priority of the i-th kept hash; a value stored before priorities existed uses the hash itself. */
    long prio(int i) {
        return prios.size() == hashes.size() ? prios.get(i) : hashes.get(i);
    }

    /**
     * Counts the pane's burst milliseconds into {@link #bursts} and drops the per-millisecond map, so windows carry a
     * count, not every print. All prints of one millisecond fall in the same pane, so the count does not depend on
     * how panes are cut.
     */
    public Agg closePane() {
        if (prints.isEmpty()) return this;
        long n = prints.values().stream().filter(c -> c >= BURST_PRINTS).count();
        return new Agg(mentions, authors, newAccounts, hashes, trades, volume, dollarMicros, secs, ms, cats, scoredPosts,
                promoPosts, campaignMentions, Map.of(), bursts + n, firstPost, firstTrade, prios);
    }

    private TreeMap<Long, Pt> sorted() {
        return new TreeMap<>(secs);
    }

    /** Price change from the first to the last traded second in the window; 0 without trades. */
    public double windowReturn() {
        if (secs.isEmpty()) return 0.0;
        TreeMap<Long, Pt> t = sorted();
        double first = t.firstEntry().getValue().price();
        return first <= 0 ? 0.0 : t.lastEntry().getValue().price() / first - 1.0;
    }

    /** Realised volatility: square root of the summed squared log returns between consecutive traded seconds. */
    public double realisedVolatility() {
        double prev = 0, sum = 0;
        for (Pt p : sorted().values()) {
            if (prev > 0) sum += Math.pow(Math.log(p.price() / prev), 2);
            prev = p.price();
        }
        return Math.sqrt(sum);
    }

    /** Share of scored posts that read as promotional; 0 when no post had a promo score. */
    public double promoShare() {
        return scoredPosts == 0 ? 0.0 : (double) promoPosts / scoredPosts;
    }

    /** Share of mentions from authors pushing several tickers at once. */
    public double campaignShare() {
        return mentions == 0 ? 0.0 : (double) campaignMentions / mentions;
    }

    public double newAccountShare() {
        return mentions == 0 ? 0.0 : (double) newAccounts / mentions;
    }

    /** Share of stored posts with another stored post within {@code SimHash.NEAR} bits. */
    public double duplicateShare() {
        int n = hashes.size(), dup = 0;
        for (int i = 0; i < n; i++) {
            for (int j = 0; j < n; j++) {
                if (i != j && SimHash.near(hashes.get(i), hashes.get(j))) {
                    dup++;
                    break;
                }
            }
        }
        return n == 0 ? 0.0 : (double) dup / n;
    }
}
