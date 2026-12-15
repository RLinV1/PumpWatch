# Proposal

## Why

On public crypto pumps, the count of buys filled in the same millisecond did most of the detecting
(docs/ml/public-datasets.md). The owner asked to try the same idea on stock trades. PumpWatch already reads Alpaca
trades, so the input can be built now, but it cannot be tested on stocks from the cloud machine: stock trades need the
owner's keys, and the synthetic replay's tapes never put two prints in one millisecond.

## What Changes

- `Agg` keeps per-millisecond print counts inside a 15 second pane and, when the pane closes, counts the milliseconds
  with two or more prints as `bursts`. `FeatureStage` emits `bursts` per window.
- `LongView` emits `burstRatio`: the window's bursts against the mean per window over the 12 windows before, at least
  1, and 1 until 6 of those windows exist.
- `RuleScorer` gains opt-in rows (`pipeline.buy-bursts`, default false): `burstRatio` 5 or more adds 10 points, 20 or
  more adds 20, on every table, only while the 5 minute return is above 0.
- `pumpml trades-fetch` (owner's machine, owner's keys) pulls Alpaca trade prints for a few days of each labeled
  episode and keeps only per-minute summaries with burst counts; `pumpml trades-bench` scores them with and without the
  burst rows per label class.
- docs/ml/buy-bursts.md explains the input, how to run the test and a decision rule written before any stock data.

## Impact

- Default behaviour is unchanged: the rows are off, and `bursts` and `burstRatio` are extra feature values.
- Feature messages carry two more values. Stored windows without them still read (missing counts as zero).
