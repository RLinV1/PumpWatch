package dev.pumpwatch.connectors.core;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Durable "have we published this already?" check backed by the {@code seen_items} table, so restarts and
 * re-polls never publish an item twice.
 */
@Component
public class SeenItems {
    private final JdbcTemplate jdbc;

    public SeenItems(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Cheap read-only check; the durable mark comes from {@link #markNew} once the item was accepted for publishing. */
    public boolean isSeen(String source, String itemId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM seen_items WHERE source = ? AND item_id = ?)", Boolean.class, source, itemId));
    }

    /** Records the item and returns true the first time it is seen, false on every later call. */
    public boolean markNew(String source, String itemId) {
        return jdbc.update(
                "INSERT INTO seen_items (source, item_id) VALUES (?, ?) ON CONFLICT DO NOTHING",
                source, itemId) == 1;
    }

    public static final int RETENTION_DAYS = 7; // gap fill reaches back 24h, news backfill less
    static final int BLUESKY_RETENTION_DAYS = 31;

    @Scheduled(cron = "0 23 3 * * *")
    public int purgeOld() {
        // two range deletes, so both can use the first_seen index (a CASE on source cannot)
        return jdbc.update("DELETE FROM seen_items WHERE source = 'bluesky' AND first_seen < now() - make_interval(days => ?)",
                BLUESKY_RETENTION_DAYS)
                + jdbc.update("DELETE FROM seen_items WHERE source <> 'bluesky' AND first_seen < now() - make_interval(days => ?)",
                RETENTION_DAYS);
    }
}
