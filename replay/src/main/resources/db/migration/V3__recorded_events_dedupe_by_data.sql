-- Dedupe by the data as well as the Kafka position: offsets restart at 0 if Kafka is wiped and Postgres kept, and
-- with (topic, partition, offset) alone every new record at an old offset was skipped for the whole retention window.
-- A redelivered record has the same position, time and payload, so it is still skipped once.
ALTER TABLE recorded_events DROP CONSTRAINT recorded_events_dedupe;
CREATE UNIQUE INDEX recorded_events_dedupe
    ON recorded_events (topic, kafka_partition, kafka_offset, event_time, md5(payload));
