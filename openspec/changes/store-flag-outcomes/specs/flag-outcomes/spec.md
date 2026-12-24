# Spec Delta

## Purpose

A stored track record of what prices did after each flag, read per score band.

## ADDED Requirements

### Requirement: Outcomes are stored once
The API SHALL store each valid `FlagOutcome` from the live and replay `flag-outcomes` topics once per run, ticker, flag
time and horizon, and SHALL skip invalid records.

#### Scenario: Redelivered record
- **WHEN** the same outcome arrives twice at different offsets
- **THEN** one row is stored

### Requirement: Track record per score band
`GET /api/v1/outcomes/summary` SHALL return, per horizon and score band, the number of flags, how many dumped, how many
fell 10% or more, and the median return and peak return, for live flags raised in the last `days` days.

#### Scenario: Out of range
- **WHEN** `days` is below 1 or above 3650
- **THEN** the API answers 400
