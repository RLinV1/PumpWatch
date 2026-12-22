-- The daily purge deletes by age. Without this index it scans every row, and Alpaca writes one row per trade.
CREATE INDEX IF NOT EXISTS seen_items_first_seen ON seen_items (first_seen);
