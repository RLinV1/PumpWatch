package dev.pumpwatch.pipeline.extractor;

import java.time.Instant;

/**
 * One watchlist ticker found in one post; eventTime is the post's creation time. Carries a SimHash and a
 * new-account flag instead of the post text, so raw text never leaves the extractor. {@code promotional} is null when
 * the post had no promo score. {@code otherTickers} counts the other watchlist tickers the same author posted about in
 * the 24 hours before (filled in by {@code CampaignStage}; 0 straight out of the extractor).
 */
public record Mention(int schemaVersion, Instant eventTime, Instant ingestTime, String ticker, String source,
                      String postId, String authorId, boolean newAccount, long simhash, Boolean promotional,
                      int otherTickers) {
    public static final int VERSION = 1;

    public Mention(int schemaVersion, Instant eventTime, Instant ingestTime, String ticker, String source,
                   String postId, String authorId, boolean newAccount, long simhash) {
        this(schemaVersion, eventTime, ingestTime, ticker, source, postId, authorId, newAccount, simhash, null, 0);
    }

    public Mention withOtherTickers(int n) {
        return new Mention(schemaVersion, eventTime, ingestTime, ticker, source, postId, authorId, newAccount, simhash,
                promotional, n);
    }
}
