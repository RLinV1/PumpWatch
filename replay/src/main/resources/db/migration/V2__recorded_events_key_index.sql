-- A deleted post removes its recorded copies with
--   DELETE FROM recorded_events WHERE topic = ? AND record_key = ?
-- which otherwise reads every raw-posts row of the retention window inside the Kafka listener.
CREATE INDEX IF NOT EXISTS recorded_events_key ON recorded_events (topic, record_key);
