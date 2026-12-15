# Proposal

## Why

Every detection number so far comes from synthetic replays. The owner asked whether public labeled pump-and-dump data
can train or check the model. The only such data with real prices reachable from the cloud machine is a set of 317
Telegram-coordinated crypto pumps on Binance (La Morgia et al. 2020, MIT licence), so it is used to check, on held-out
real events, whether a learned scorer beats rules.

## What Changes

- `pumpml crypto-fetch` downloads the labeled features into the gitignored `ml/data/sapienza`.
- `pumpml crypto-bench` trains on pumps before 2020, sets alert levels on training pumps only, and reports held-out
  catches within a minute of the start, false alarm episodes per coin-day, paired differences and the paper's own
  protocol next to the time split.
- docs/ml/public-datasets.md records the dataset survey, results and negative results.
- Out of scope: any pipeline or scorer change. A buy-burst input is a candidate for later, after a check on real stock
  trades.

## Impact

- Offline tooling and docs only. No new runtime dependency; the data is not committed.
