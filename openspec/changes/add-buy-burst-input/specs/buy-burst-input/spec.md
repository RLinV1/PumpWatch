# Spec Delta

## Purpose

Adds an opt-in trade input: bursts of prints in one millisecond, against the hour before.

## ADDED Requirements

### Requirement: Burst count per window

The feature stage SHALL count, for each window, the milliseconds in which at least two trade prints of the ticker
landed, and SHALL emit that count as `bursts`. The count SHALL NOT depend on the order in which prints arrive.

#### Scenario: Several prints in one millisecond

- **WHEN** three prints land in the same millisecond, one print lands alone and two more land together in a later pane
- **THEN** the window covering them reports `trades` 6 and `bursts` 2

### Requirement: Burst ratio against the hour before

The long view SHALL emit `burstRatio`, the window's `bursts` divided by the larger of 1 and the sum of `bursts` over
the 12 windows before it divided by 12, and SHALL emit 1 while fewer than 6 of those 12 windows exist.

#### Scenario: Not enough history

- **WHEN** fewer than 6 of the previous 12 windows exist
- **THEN** `burstRatio` is 1

### Requirement: Opt-in burst rows

With `pipeline.buy-bursts: true` (default false), rules-v1 SHALL add 10 points when `burstRatio` is at least 5 and 20
points when it is at least 20, on the window's table and on the 30 and 60 minute tables, only while the 5 minute
window's `return` is above 0.

#### Scenario: Setting off

- **WHEN** `pipeline.buy-bursts` is false, the default
- **THEN** scores are the same as without the burst feature values

#### Scenario: Bursts while the price falls

- **WHEN** `burstRatio` is 30 and the 5 minute return is negative
- **THEN** the burst rows add no points
