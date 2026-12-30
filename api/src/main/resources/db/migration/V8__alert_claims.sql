-- A message is taken ('sending') before it is posted. One still 'sending' after the claim lease was cut off by a
-- crash or stop, so its outcome is unknown and the scheduler decides it once instead of posting it again.
ALTER TABLE alert_outbox DROP CONSTRAINT alert_outbox_status_check;
ALTER TABLE alert_outbox ADD CONSTRAINT alert_outbox_status_check
    CHECK (status IN ('pending', 'sending', 'sent', 'failed'));
ALTER TABLE alert_outbox ADD COLUMN claimed_at timestamptz;
CREATE INDEX alert_outbox_sending ON alert_outbox (claimed_at) WHERE status = 'sending';
