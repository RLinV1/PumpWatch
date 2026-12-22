package dev.pumpwatch.connectors.core;

import dev.pumpwatch.common.ArticleRecord;
import dev.pumpwatch.common.Topics;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;

/** What a {@link NewsSource} publishes through: drops items already seen (source + item id) and keys by item id. */
public final class NewsSink {
    private final ConnectorPublisher publisher;
    private final BiPredicate<String, String> isSeen;
    private final BiPredicate<String, String> markNew;
    private final BooleanSupplier stopped;

    public NewsSink(ConnectorPublisher publisher, BiPredicate<String, String> isSeen,
                    BiPredicate<String, String> markNew, BooleanSupplier stopped) {
        this.publisher = publisher;
        this.isSeen = isSeen;
        this.markNew = markNew;
        this.stopped = stopped;
    }

    /** Waits while the buffer is full. True if the record was new and queued. */
    public synchronized boolean publish(ArticleRecord a) {
        try {
            while (!publisher.isAcceptingRecords() && !stopped.getAsBoolean()) Thread.sleep(50);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        if (stopped.getAsBoolean() || isSeen.test(a.source(), a.itemId())) return false;
        // mark only after the record is queued, so a refused offer is retried instead of lost
        if (!publisher.offer(Topics.RAW_NEWS, a.itemId(), a)) return false;
        markNew.test(a.source(), a.itemId());
        return true;
    }

    /** True once the scheduler is stopping (or this thread was interrupted): later publishes are refused. */
    public boolean stopping() {
        return stopped.getAsBoolean() || Thread.currentThread().isInterrupted();
    }

    public void fetched() {
        publisher.markFetched();
    }
}
