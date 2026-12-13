# Spec Delta

## Purpose

Lets the owner measure how well each scorer separates pumps from normal volatile moves, and see which kinds of pump or move it gets wrong.

## ADDED Requirements

### Requirement: Replay through the real topology
The benchmark SHALL replay each scenario through the same Kafka Streams topology the pipeline runs, and SHALL write one row per scored window with its features, its rules-v1 score and the scenario label.

#### Scenario: Benchmark not requested
- **WHEN** `mvn verify` runs without `-Dbench.out`
- **THEN** the replay test is skipped

#### Scenario: Same seed
- **WHEN** the replay runs twice with the same seed and scenarios
- **THEN** both CSV files hold the same windows and scores

### Requirement: Detection report
`pumpml replay-bench` SHALL report recall, false-flag rate, precision, PR-AUC and median lead for each scorer, overall and by scenario, and SHALL report the Java and Python rules-v1 parity.

#### Scenario: Learned models
- **WHEN** learned models are scored
- **THEN** they are trained and scored with folds grouped by episode, so no episode is in both

### Requirement: Missing baselines are neutral
Feature extraction SHALL use the configured mention baseline when the trailing hour has no posts, and SHALL set the volume ratio to 1 when the trailing hour has no trades.

#### Scenario: First post after a quiet hour
- **WHEN** a ticker that traded for an hour with no posts gets one post
- **THEN** its mention ratio is the post count over the configured baseline, not a huge number
