package dev.pumpwatch.connectors.sec;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pumpwatch.common.Json;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;

/** CIK to ticker mapping kept in Postgres so a restart without network still maps filers. */
interface TickerStore {
    record Entry(String cik, String ticker, String title) {}

    /** @param cik without leading zeros, see {@link #normalize} */
    Optional<String> ticker(String cik);

    void saveAll(List<Entry> entries);

    static String normalize(String cik) {
        var s = cik.strip().replaceFirst("^0+", "");
        return s.isEmpty() ? "0" : s;
    }

    static List<Entry> parse(String json) throws IOException {
        return parse(json, java.util.Set.of());
    }

    /**
     * Parses company_tickers.json. A company with several tickers keeps the first usable one, unless another of its
     * tickers is on the watchlist (Alphabet lists GOOGL first; a watchlist with GOOG gets GOOG). SEC writes share
     * classes with a dash (BRK-B); the pipeline uses a dot (BRK.B), and a ticker that still does not fit is left
     * unmapped so the filing goes out with no ticker instead of being rejected.
     */
    static List<Entry> parse(String json, java.util.Set<String> watchlist) throws IOException {
        ObjectMapper m = Json.newMapper();
        var byCik = new LinkedHashMap<String, Entry>();
        for (var n : m.readTree(json)) {
            var cik = n.path("cik_str").asText("");
            var ticker = pipelineTicker(n.path("ticker").asText(""));
            if (cik.isEmpty() || ticker == null) continue;
            var e = new Entry(normalize(cik), ticker, n.path("title").asText(null));
            var kept = byCik.get(e.cik());
            if (kept == null || (watchlist.contains(ticker) && !watchlist.contains(kept.ticker()))) byCik.put(e.cik(), e);
        }
        return new ArrayList<>(byCik.values());
    }

    /** SEC's ticker in the pipeline's form, or null when it cannot be one. */
    static String pipelineTicker(String raw) {
        var t = raw.strip().toUpperCase(java.util.Locale.ROOT).replace('-', '.');
        return t.matches("[A-Z.]{1,10}") ? t : null;
    }
}
