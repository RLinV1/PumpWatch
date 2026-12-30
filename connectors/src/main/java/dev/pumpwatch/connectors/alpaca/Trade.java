package dev.pumpwatch.connectors.alpaca;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.Instant;

/** One Alpaca trade, from either the stream ({@code S} holds the symbol) or the historical endpoint. */
record Trade(String symbol, BigDecimal price, long size, Instant time, String exchange, String id) {
    static Trade parse(JsonNode n, String symbol) {
        return new Trade(symbol, n.get("p").decimalValue(), n.path("s").asLong(), Instant.parse(n.get("t").asText()),
                n.path("x").asText(null), n.path("i").asText());
    }

    /**
     * What makes a print unique across a reconnect and the seven days {@code seen_items} keeps it. On the SIP feed a
     * trade id is only unique per exchange and day, so the key carries both; keyed by symbol and id alone, a real
     * print from another venue or a later day that reused an id was dropped as already seen. A print with no id is
     * keyed by its own time, venue, price and size instead of sharing one empty id with every other such print.
     */
    String dedupeKey() {
        String day = time.toString().substring(0, 10);
        String venue = exchange == null ? "" : exchange;
        if (id == null || id.isEmpty()) return symbol + ":" + venue + ":" + time + ":" + price.toPlainString() + ":" + size;
        return symbol + ":" + venue + ":" + day + ":" + id;
    }
}
