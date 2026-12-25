package dev.pumpwatch.pipeline.features;

import java.util.List;
import java.time.Instant;

/** One catalyst: an 8-K filing (kind "filing", items = item codes) or a news article (kind "news", source = outlet). */
public record Cat(long ms, String kind, String source, List<String> items, Instant receivedAt) {
    public Cat(long ms, String kind, String source, List<String> items) {
        this(ms, kind, source, items, null);
    }

    public static final String FILING = "filing";
    public static final String NEWS = "news";

    public Cat {
        items = items == null ? List.of() : items;
    }
}
