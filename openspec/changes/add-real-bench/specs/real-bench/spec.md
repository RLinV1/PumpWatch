# Spec Delta

## Purpose

Runs the three real-data checks in two commands and reports one verdict per opt-in setting.

## ADDED Requirements

### Requirement: Buy-burst verdict

`trades-bench` SHALL print "turn on" only when newly flagged pump episodes are at least one and at least twice the
newly flagged control and hype episodes combined, and control flag windows a day rise by less than 0.1. Otherwise it
SHALL print "keep off", or "undecided" when no pump or no control episode had trades.

### Requirement: One-step real benchmark

`pumpml real-bench` SHALL run each of bars-bench, trades-bench and news-bench whose input exists, and SHALL write
`report.md` and `report.json` that list the verdict for `pipeline.buy-bursts` and `pipeline.stale-news` first. A check
with no input SHALL be reported as "not measured" with the command to run.

#### Scenario: Nothing fetched

- **WHEN** `real-bench` runs before `real-fetch`
- **THEN** both settings read "not measured" and no bench runs
