# Proposal

## Why

The pipeline already measures what a flagged ticker's price did 1 hour, 1 day and 5 days after each flag (the
`flag-outcomes` topic), but nothing stores or reads it. Without that record there is no way to see on real data how
often a flag is followed by a dump, which is the one measure of the detector that no synthetic replay can give.

## What Changes

- API: `api_flag_outcomes` table (V7), ingest of live and replay `flag-outcomes` records, deduped by run, ticker, flag
  time and horizon.
- `GET /api/v1/outcomes?ticker=&limit=&runId=`: recent outcomes, newest flag first, one row per horizon.
- `GET /api/v1/outcomes/summary?days=&runId=`: per horizon and score band (60 to 79, 80 to 99, 100 or more), how many
  flags, how many dumped (gave back 25% from the post-flag high), how many fell 10% or more, and the median return and
  peak. Live covers the last `days` days (default 90, up to 3650); a replay run is summarised whole.
- `Validator.validate(FlagOutcome)`.
- Out of scope: a web panel, and any change to how flags are scored.

## Capabilities

### New Capabilities
- `flag-outcomes`: storing and reading the flags' track record.

## Impact

- One new table, a few rows per flag. No new topic: `flag-outcomes` already exists.
