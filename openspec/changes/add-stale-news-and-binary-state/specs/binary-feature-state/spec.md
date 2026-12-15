# Spec Delta

## Purpose

Stores the feature stage's panes and windows in a smaller, faster format without changing any feature value.

## ADDED Requirements

### Requirement: Binary pane and window state

The feature stage SHALL serialize its pane and window aggregates with a versioned binary format that covers every
field of `Agg`, SHALL read values stored as JSON by earlier versions, and SHALL refuse a value with an unknown format
version.

#### Scenario: Same features as before

- **WHEN** the replay benchmark runs with the JSON format and with the binary format on the same seed
- **THEN** the two output files are byte-identical

#### Scenario: State written by an earlier version

- **WHEN** a stored pane or window value starts with `{`
- **THEN** it is read as JSON
