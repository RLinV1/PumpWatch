-- When the API stored each row, so old replay runs can be cleaned up by age. Existing rows read as stored now, so
-- the first cleanup keeps them for the full retention period. Live flags and flag outcomes are never deleted: the
-- track record is built from them.
ALTER TABLE api_flags ADD COLUMN stored_at timestamptz NOT NULL DEFAULT now();
ALTER TABLE api_signals ADD COLUMN stored_at timestamptz NOT NULL DEFAULT now();
ALTER TABLE api_flag_outcomes ADD COLUMN stored_at timestamptz NOT NULL DEFAULT now();
CREATE INDEX api_scores_replay_age ON api_scores (ingest_time) WHERE run_id <> 'live';
CREATE INDEX api_flags_replay_age ON api_flags (stored_at) WHERE run_id <> 'live';
CREATE INDEX api_signals_age ON api_signals (stored_at);
CREATE INDEX api_flag_outcomes_replay_age ON api_flag_outcomes (stored_at) WHERE run_id <> 'live';
CREATE INDEX alert_outbox_done_age ON alert_outbox (created_at) WHERE status IN ('sent', 'failed');
