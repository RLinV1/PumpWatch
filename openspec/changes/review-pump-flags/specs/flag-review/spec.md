## ADDED Requirements

### Requirement: Flag review
The terminal SHALL display evidence for the requested flag and identify mock data.

#### Scenario: A saved flag is opened
- **WHEN** the user opens a flag ID
- **THEN** the timeline ends at that flag and never substitutes a newer one
- **AND** missing source status is reported as unknown

#### Scenario: A post, trade or catalyst reaches the service after the window closes
- **WHEN** the first post, first trade or latest catalyst in the flag evidence
  arrived after the window end
- **THEN** the terminal shows event time, arrival time and a late arrival label
- **AND** the snapshot distinguishes observed counts from estimated organic posts

#### Scenario: Restoring an older activity window
- **WHEN** a legacy aggregate contains trades or posts without timestamps
- **THEN** the window preserves the counts and leaves the corresponding first time unknown

### Requirement: Shadow evaluation
The offline runner SHALL compare both scorers on the same windows without publishing alerts.

#### Scenario: Scoring the holdout
- **WHEN** selected calibration windows overlap the test period
- **THEN** the runner refuses to score the holdout

#### Scenario: A reviewed control has missing scores
- **WHEN** fewer windows are scored than expected
- **THEN** the pair is excluded and the report counts the coverage gap
