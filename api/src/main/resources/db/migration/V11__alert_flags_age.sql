-- The nightly cleanup deletes old alert decisions by raised_at in batches; alert_flags_ticker starts with channel,
-- so without this index every batch scanned the whole table.
CREATE INDEX alert_flags_raised_at ON alert_flags (raised_at);
