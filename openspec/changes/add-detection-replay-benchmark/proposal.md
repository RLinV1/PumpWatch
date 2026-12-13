# Proposal

## Why

There was no way to measure whether pump detection works. The only model results came from a synthetic day scored outside the pipeline, and a scoring bug turned the first post on a quiet ticker into a large mention surge.

## What Changes

- Add a replay benchmark that runs scripted pump and non-pump scenarios through the real Kafka Streams topology and writes every window's features and score.
- Add `pumpml replay-bench`, which scores that replay with rules-v1, anomaly-v1, a 30 minute view and cross-validated learned models, and reports recall, false-flag rate, precision, PR-AUC and lead time by scenario.
- Fix the mention and volume ratios when the trailing hour has no posts or no trades.
- rules-v1 also scores a 30 minute view of the market (`pipeline.long-view`, default on) and keeps the higher score; the owner approved this after seeing the benchmark.
- Turn the SEC filings feed on by default; it starts only once `SEC_USER_AGENT` is set, and a missing User-Agent no longer stops startup.
- Out of scope: thresholds, the flag level and the scoring window.

## Capabilities

### New Capabilities
- `detection-benchmark`: Reproducible measurement of detection quality on replayed scenarios.

### Modified Capabilities
<!-- None. -->

## Impact

- Test-only Java code in `pipeline/src/test/.../proof`, a new Python module in `ml/pumpml`, and a one-function change in `FeatureStage`.
- No new services, keys or paid APIs.
