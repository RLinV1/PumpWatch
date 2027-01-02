package dev.pumpwatch.connectors.bluesky;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Keeps a post if it has a watchlist cashtag, or a watchlist ticker (upper case) plus a finance term. */
final class PostFilter {
    /** A cashtag with an optional share class, as TickerLinker reads it later: $BRK.B is BRK.B, not BRK. */
    // Unicode-wide letter tests, like TickerLinker: "MARAÑÓN" is one word, not MARA. No mark test before a symbol:
    // an emoji's variation selector (U+FE0F) is a mark, and "⚡️$GME" is a mention.
    private static final Pattern CASHTAG = Pattern.compile(
            "(?<![\\p{L}\\p{N}_$])\\$([A-Za-z]{1,5}(?:\\.[A-Za-z]{1,2})?)(?![\\p{L}\\p{M}\\p{N}])");
    private static final Pattern WORD = Pattern.compile(
            "(?<![\\p{L}\\p{N}_])[A-Z]{1,5}(?:\\.[A-Z]{1,2})?(?![\\p{L}\\p{M}\\p{N}])");

    private final Set<String> tickers;
    private final List<String> terms;

    PostFilter(List<String> watchlist, List<String> financeTerms) {
        this.tickers = Set.copyOf(watchlist.stream().map(t -> t.trim().toUpperCase(Locale.ROOT)).toList());
        this.terms = financeTerms.stream().map(t -> t.toLowerCase(Locale.ROOT)).toList();
    }

    boolean keep(String text) {
        var m = CASHTAG.matcher(text);
        while (m.find()) if (watched(m.group(1).toUpperCase(Locale.ROOT))) return true;
        var lower = text.toLowerCase(Locale.ROOT);
        if (terms.stream().noneMatch(lower::contains)) return false;
        var w = WORD.matcher(text);
        while (w.find()) if (watched(w.group())) return true;
        return false;
    }

    /** The symbol as written, or without its share class ("$GME.U" still reads as GME when only GME is watched). */
    private boolean watched(String symbol) {
        if (tickers.contains(symbol)) return true;
        int dot = symbol.indexOf('.');
        return dot > 0 && tickers.contains(symbol.substring(0, dot));
    }
}
