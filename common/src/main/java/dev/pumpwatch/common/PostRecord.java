package dev.pumpwatch.common;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.List;

/**
 * A social post reduced to derived fields (schema 2). eventTime is the post creation time; ingestTime is the fetch
 * time. authorId is a one-way key from {@link Keys#authorKey}, tickers are the watchlist symbols linked at ingestion
 * and simhash is {@link SimHash#of}. {@code text} is null unless a source is explicitly configured to retain it.
 * {@code promo} is the {@link PromoModel} probability that the text is promotional, or null when no model is set.
 */
public record PostRecord(int schemaVersion, Instant eventTime, Instant ingestTime, String source, String postId,
                         String authorId, Instant authorCreatedAt, List<String> tickers, long simhash,
                         @JsonInclude(JsonInclude.Include.NON_NULL) String text,
                         @JsonInclude(JsonInclude.Include.NON_NULL) Double promo) {
    public PostRecord {
        tickers = tickers == null ? List.of() : List.copyOf(tickers);
    }

    public PostRecord(int schemaVersion, Instant eventTime, Instant ingestTime, String source, String postId,
                      String authorId, Instant authorCreatedAt, List<String> tickers, long simhash, String text) {
        this(schemaVersion, eventTime, ingestTime, source, postId, authorId, authorCreatedAt, tickers, simhash, text, null);
    }
}
