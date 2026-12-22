# Proposal

## Why

The two opt-in settings (`pipeline.buy-bursts`, `pipeline.stale-news`) stay off until the owner runs three real-data
checks on his machine. That is six commands, and only `news-bench` printed a verdict: `trades-bench` left the decision
rule in docs/ml/buy-bursts.md for the reader to apply by hand.

## What Changes

- `trades-bench` applies its documented rule and prints "turn on" or "keep off" with the counts behind it. The rule
  also needs at least one newly flagged pump, so a run that gains nothing keeps the setting off.
- `pumpml real-fetch` runs bars-fetch, trades-fetch and news-fetch in order. A step that fails is reported and the next
  one still runs.
- `pumpml real-bench` runs the three benches on whatever was fetched and writes `ml/data/real-bench/report.md` and
  `report.json`, opening with one line per setting.

## Impact

- No scoring change. The single-step commands are unchanged and still work on their own.
- Keys are read from the environment as before and never printed. Output stays in the gitignored `ml/data/`.
