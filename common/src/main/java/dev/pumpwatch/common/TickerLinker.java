package dev.pumpwatch.common;

import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Links post text to watchlist tickers. A cashtag ($GME, any case) links any known symbol. A bare upper-case symbol
 * links when it is not a common word; a common-word symbol (ON, IT, ALL) links only with confirming context.
 */
public final class TickerLinker {
    // A dot belongs to the symbol only before a one or two letter class (BRK.B); a sentence-ending dot does not.
    // Letter and digit tests are Unicode-wide: "MARAÑÓN" or "AMC" with a combining accent after it is one word. Marks are
    // not tested before a symbol: an emoji's variation selector (U+FE0F) is a mark, and "⚠️GME" is a mention, not a ticker.
    private static final Pattern CASHTAG =
            Pattern.compile("\\$([A-Za-z]{1,8}(?:\\.[A-Za-z]{1,2})?)(?![\\p{L}\\p{M}])");
    private static final Pattern BARE =
            Pattern.compile("(?<![\\p{L}\\p{N}$.])([A-Z]{1,5})(?![\\p{L}\\p{M}\\p{N}]|\\.[\\p{L}\\p{N}])");
    private static final Pattern BEFORE =
            Pattern.compile("(?i)(?:\\b(?:nyse|nasdaq|amex)\\s*:\\s*|\\b(?:ticker|symbol)\\s+)$");
    private static final Pattern AFTER = Pattern.compile("(?i)^\\s+(?:stock|shares|calls?|puts?|ticker)\\b");
    private static final int CONTEXT_CHARS = 16;

    private TickerLinker() {}

    public static Set<String> link(String text, SymbolList symbols, Set<String> watchlist) {
        Set<String> found = new TreeSet<>();
        Matcher c = CASHTAG.matcher(text);
        while (c.find()) {
            String sym = Keys.tickerKey(c.group(1));
            // "$GME.I think" with no space: GME.I is no symbol, so the dot ended a sentence and GME is meant
            int dot = sym.indexOf('.');
            if (dot > 0 && !symbols.known().contains(sym)) sym = sym.substring(0, dot);
            add(found, sym, symbols, watchlist);
        }
        Matcher m = BARE.matcher(text);
        while (m.find()) {
            String sym = m.group(1);
            if (symbols.commonWords().contains(sym) && !confirmed(text, m.start(), m.end())) continue;
            add(found, sym, symbols, watchlist);
        }
        return found;
    }

    private static void add(Set<String> out, String sym, SymbolList symbols, Set<String> watchlist) {
        if (symbols.known().contains(sym) && watchlist.contains(sym)) out.add(sym);
    }

    private static boolean confirmed(String text, int start, int end) {
        String before = text.substring(Math.max(0, start - CONTEXT_CHARS), start);
        String after = text.substring(end, Math.min(text.length(), end + CONTEXT_CHARS));
        return BEFORE.matcher(before).find() || AFTER.matcher(after).find();
    }
}
