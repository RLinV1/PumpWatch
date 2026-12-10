# Proposal

## Why

No pump model has ever been trained on real data. The live scorer is the hand-set `rules-v1` table, and the LightGBM model has only been trained on synthetic fixtures. A measurement on 2026-12-09, using real 1-minute bars for the labeled episodes, showed what that costs:

- `rules-v1` flagged 0 of 20 quiet control periods and 4 of 6 approved pumps, but it also flagged 18 of 20 hype episodes. It rates hype as more pump-like than real pumps.
- It flagged 2 of 9 exchange-listed stocks in the four weeks before the SEC suspended them for social-media manipulation (2025-2026). Those stocks climbed over days in 5-10% steps, and a 5-minute window rarely reaches the flag level.
- A LightGBM model on the current features, tested one held-out ticker at a time on 18 pump-like episodes (including rows the owner excluded and the pre-suspension weeks below), ranked pumps above the other classes better than the rules: episode AUC 0.87 against 0.78 on IEX bars. Against hype alone it scored 0.68, the rules 0.43. That is a hint, not proof.

Three things block a real model:

1. Only 6 of the 28 approved pump episodes have market data: the owner's Alpaca plan has no OTC data, and most labeled pumps are OTC. Training needs at least 20.
2. Every approved pump is from 2021 or earlier, so the time split puts zero pumps in the calibration and test periods.
3. Nothing turns labeled episodes into the window CSV that `pumpml train --data` expects.

Those numbers used full-market (SIP) volume. The live feed is Alpaca IEX, which carries about 0.3-1.6% of full-market volume for these stocks. On IEX bars, `rules-v1` flagged 0 of 6 approved pumps, 0 of 9 pre-suspension stocks and 2 of 20 hype episodes: its `volume` thresholds (100,000 and 1,000,000 shares in 5 minutes) almost never fire on IEX, so market data alone tops out below the flag level. A model trained on full-market volume would also learn numbers it never sees live.

## What Changes

- Labels: add exchange-listed pump episodes from SEC and DOJ documents, recent ones first, and add a policy question for using the four weeks before an SEC social-media suspension as a pump window. The owner answers it.
- Labels also get matched controls (quiet weeks of the new pump tickers themselves) and a few more 2020+ negatives, so every class keeps 20 episodes with data.
- A local window builder, `python -m pumpml windows`, that turns approved episodes into the window CSV from Alpaca historical trades on the same feed the pipeline serves, computing features as the Java pipeline does, with SEC EDGAR 8-K filings as the catalyst source.
- The feature list stays as it is. `rv5`, `rv30`, `dollarVolume` and a new `price` feature are added only if held-out tests show they help; in the first test they did not.
- Evaluation: refuse to evaluate when the calibration or test period has too few pumps, and report per-class episode flag rates next to the window metrics.
- A report of the real-data result in `docs/ml/`, with class-level numbers only.

## Capabilities

### Modified Capabilities
- `labeled-pump-dataset`: new episodes and a new policy question; data coverage counts only episodes that have market data.
- `ticker-feature-extraction`: a `price` feature on every window, only if the feature test keeps it.
- `model-evaluation`: a minimum number of pumps per split, and episode-level flag rates by class.

## Impact

- `data/labels/` (new rows, `VERSION.json` 0.3.0), `ml/pumpml/` (new `windows.py`, changes to `features.py`, `synth.py`, `evaluate.py`, `__main__.py`), `docs/ml/`, and one line in the Java feature stage only if `price` is kept.
- Real bars, the window CSV and trained models stay on the owner's machine (`ml/data/` and `ml/models/` are gitignored). The public VM keeps mock data and `rules-v1`.
- If the labels still fall short of 20 pump episodes with data, training stays refused and the rules keep serving. The builder and the report still ship.
