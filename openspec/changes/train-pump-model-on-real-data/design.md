# Design: train the pump model on real data

## Intent

The owner asked whether the pump model is good enough and to improve it if not. It is not: no model has been trained on real data, and the live `rules-v1` scorer barely flags anything on the IEX feed the app uses (see `proposal.md`). This change makes a real, honestly evaluated model possible and either promotes it or reports plainly why not.

## Goals

- At least 20 approved episodes with IEX market data in every class (the existing gate), with at least 4 pumps in each of the calibration and test splits.
- One local command that turns approved episodes into the window CSV that `pumpml train --data` and `pumpml evaluate --data` already accept.
- Training features that the live pipeline computes the same way on the same feed.
- A model trained and evaluated on that CSV through the existing gate (beats `rules-v1` and the volume baseline on PR-AUC, catalyst monotonicity holds, a flag level reaches 60% precision), plus episode-level flag rates by class.
- A committed report with class-level results, whatever the gate decides.

## Non-goals

- Social features. There is no history of Bluesky or Reddit chatter for past episodes; the model stays market and catalyst only (as `add-pump-scoring-model` 5.2b already decided).
- OTC data. It needs a paid Alpaca plan.
- Recalibrating `rules-v1` for IEX volume. That is a separate decision; the report states the problem.
- Serving a model on the public VM. It keeps mock data and `rules-v1`.

## Anti-goals

- A model that looks good because of a confound: pumps from one era or one kind of company, negatives from another. The time split and per-class flag rates exist to catch this; the report names any confound it sees.
- Train/serve skew: features computed from full-market volume, per-minute prices standing in for per-second ones, or catalysts the live pipeline would not see.
- Committing market data, window CSVs, trained models, keys or `.env` values.
- Claiming more than the evidence shows. With about 20 pumps the intervals are wide, and the report says so.

## Constraints

- Real Alpaca data and keys stay on the owner's machine. The builder reads keys from a `.env` path the owner gives it; outputs go to `ml/data/` and `ml/models/` (both gitignored).
- The owner's plan returns IEX and SIP history for exchange-listed stocks, nothing for OTC, and no Alpaca news before 2026-04-29.
- SEC EDGAR needs the `SEC_USER_AGENT` from `.env` and at most 10 requests a second.
- Label rows are metadata only (ticker, dates, URLs, notes), every pump row cites an SEC or DOJ document, and changing a row's class needs a new dataset version.
- Python 3.12+, the pinned `ml/requirements.txt`; no new dependency (the standard library's `urllib` does the HTTP).

## Approaches considered

1. **Labels and a real model (chosen by the owner).** Add labels where market data exists, build the window CSV, train, evaluate, gate. The biggest option; the label calls are the owner's; the model may still fail the gate.
2. **Tooling and report only.** Ship the builder and the report, leave the labels alone. Small, but the model stays untrained because only 6 pumps have data.
3. **Retune `rules-v1` on the measured numbers.** Quick, but it fits 6 to 18 episodes. A 3-day price-rise rule caught 3 more of the 9 pre-suspension stocks and multiplied hype flags tenfold.

## Design

### 1. Labels (`data/labels/`, version 0.3.0)

- New policy `pre_suspension_runup`: "Count the 28 days before an SEC trading suspension for potential manipulation of an exchange-listed stock as a pump window?" For each such suspension, add a pump row: the ticker, the order URL, `start` = suspension start minus 28 days, `end` = suspension start minus 1 day, `confidence` uncertain, `policy` pre_suspension_runup. The existing suspension rows (P054-P062) stay as they are.
- The SEC list has 16 such suspensions since September 2025, all exchange-listed: the 9 already labeled (SDM, QMMM, EFTY, PLTS, PTNM, MCTA, MAGH, HCHL, TJGC) and 7 not yet labeled (EMPG, NUTR, PC, LAWR, MAMK, JMG, TCGL). Their orders give the ticker, exchange, company number and suspension dates. Fifteen cite recommendations by unknown persons via social media; MaxsMaking (MAMK) cites potential manipulation without saying how, and its note says so. With this policy answered yes, 6 + 16 = 22 approved pumps have market data.
- On IEX, only 18 controls and 18 news movers have bars (the four 2018-2019 rows have none), below the 20-per-class gate. Add at least 3 controls and 3 news movers from 2020 or later, following the existing rules (controls: a quiet fortnight of a news-mover ticker with no 8-K, 10-K, 10-Q, S-1, prospectus or deal filing on EDGAR; news movers: the company release or 8-K for the event). The old rows stay; they simply have no windows.
- Optionally research more exchange-listed pump episodes from SEC complaints, litigation releases and DOJ press releases, 2020-2026, to widen the margin over 20. Same rules as 0.1.0: dates from the document, `high` only when the document states the trading window, otherwise `uncertain` with a covering policy.
- Matched controls (my call): the new pumps are small foreign IPOs, while today's controls are quiet periods of US biotech and deal tickers. A model could learn "foreign tiny-cap" instead of "pump". So each pre-suspension pump ticker also gets a control row where its history allows: the latest fortnight that ends at least 30 days before its pump window, has trades, and has no filing of any form on EDGAR (this covers 6-K, 20-F, F-1 and 424B for foreign issuers). A ticker with no such fortnight gets no control, and the note says so. Caveat in the notes: quiet weeks before a ramp can include quiet buying by the promoters.
- Add a `cik` column (the SEC company number), filled for every row whose ticker is no longer in EDGAR's current ticker list (delisted or renamed companies such as ARQL, CVRS, CMRX, BBBY), so filings can be looked up. The validator accepts it empty for tickers EDGAR still lists.
- `REVIEW.md` and `REPORT.md` are regenerated; `VERSION.json` gets 0.3.0 with the reason. The owner answers the new policy and any new one-off rows in `decisions.json` before training.

### 2. Window builder (`ml/pumpml/windows.py`, `python -m pumpml windows`)

`python -m pumpml windows --env <path to .env> [--out ml/data/windows.csv] [--feed iex|sip]`

- Reads `episodes.csv` and `decisions.json`, keeps approved rows only.
- For each row, fetches historical trades from Alpaca `/v2/stocks/trades` (the endpoint the connector's `HttpTradeHistory` already backfills from) from 8 calendar days before `start` to the day after `end`, on the feed from `--feed`, else `ALPACA_FEED` in the `.env`, else `iex`. Trades, not minute bars, because the pipeline builds every market feature from trades; on IEX all episodes together are about 2.6 million trades. Trades with price or size not above 0 are dropped, as `Validator` does. Responses are cached under `ml/data/cache/` so reruns make no calls.
- Fetches 8-K and 8-K/A acceptance times from EDGAR (`data.sec.gov/submissions`, including the older pages), using the row's `cik` or EDGAR's current ticker list. These are the forms the live `SecConnector` ingests; foreign issuers file 6-K instead, so their `filings24h` is 0 in training exactly as it is live. A row whose company number cannot be found is reported and skipped, not given zero filings, because zero would look like "no catalyst". Alpaca news is not used for any period, so every year gets the same catalyst source.
- Window grid: live `FeatureStage` scores 5-minute windows that advance every 15 seconds. The builder keeps the subset that starts on 5-minute boundaries (each is one of the live windows), one row per window with at least one trade whose New York date falls inside the episode. Twenty times fewer rows, less correlated, same definitions. Live flags can therefore fire somewhat more often than the builder's windows show, and the report says so.
- Features follow the Java code, reproduced from trades:
  - `return`, `volatility`: `Agg.windowReturn` and `Agg.realisedVolatility` over the last trade of each second.
  - `volume`, `dollarVolume`, `trades`: sums over the window.
  - `volumeRatio`: `Ctx.baseline` (volume in complete hour buckets in the 168 hours before window start, divided by active hours times 60, times 5; 1 with no history).
  - `rv5`, `rv30`: `Bars.features` at window end, with bars built from 15-second panes as `Bars.add` does.
  - `filings24h`, `newsOutlets6h`, `catalystPrecededMove`: `Ctx.catalystFeatures` with the EDGAR filings (news outlets are always 0).
  - `price`: last trade price in the window (only used if kept, see 3).
- Output columns: `episode_id, ticker, kind, label, window_end, peak_time`, then the features. `peak_time` is the time of the highest price in a pump episode; it is only used for the lead-time metric, never as a feature.
- Prints episodes skipped for no trades or no company number, and the per-class count of episodes with windows, which is what the existing gate counts.
- Tests use fixture trades and filings with no network: the 5-minute grid, per-second return and volatility, the baseline (including hours with no trades), the bar and `rv5` build, catalyst lookbacks at the 6- and 24-hour edges, the `catalystPrecededMove` boundary, that a trade after a window's end never changes that window, and the refusal for an unknown company number. One fixture's expected values are produced by the Java `FeatureStage` test code so both sides are checked against the same numbers.

### 3. Features and model (`ml/pumpml/features.py`, `model.py`, `synth.py`)

- The feature list stays as it is (`return`, `volume`, `volumeRatio`, `volatility` plus the three monotone-decreasing catalyst features), since trades reproduce all of them.
- `rv5`, `rv30`, `dollarVolume` and `price` are candidates. A small comparison on the real windows (leave one ticker out, episode-level AUC against all negatives) decides: a candidate is kept only if it improves the AUC by at least 0.02. If `price` is kept, `FeatureStage.toFeatures` adds it (last traded price in the window, 0 with no trades) with a Java test, and `docs/ml` lists it. The others already reach the scorer.
- If a candidate is kept, `synth.py` produces it so the synthetic tests and fixture training keep working. The Java fixture models need no change: `OnnxScorer` reads feature names from each model's `model.json`.

### 4. Evaluation (`ml/pumpml/evaluate.py`, `model.py`)

- The split becomes time-ordered within each class: each class's episodes are sorted by start, and the earliest 60% train, the next 20% calibrate and the latest 20% test. A single global time cut does not work here, because pumps cluster in 2021 and late 2025-2026 while negatives spread over 2018-2026: one cut would leave about 6 pumps to train on and a test period that is nearly all pumps. Within each class, every training episode ends before any test episode of that class begins, and episodes never straddle splits. The cost: a training episode of one class can be later than a test episode of another (for example an October 2025 pump in training and a July 2025 hype episode in test), so the model may see a slightly later market. The report states the split rule. (My call; the spec's "every training episode ends before any test episode begins" changes to "within each class".)
- `train` and `evaluate` refuse, with a message naming the split, when the calibration or test split has fewer than 4 pump episodes. Today they would silently compute nothing.
- The report adds, for the model and each baseline, the share of episodes flagged at least once and flags per day, by `kind`. Flags per day apply the live `FlagStage` rules: one flag per ticker per 30-minute cooldown, and a re-flag inside it only when the score rises 10 points. The model is reported at its own flag level and at the live default of 60.
- Everything else stays: bootstrap intervals, the gate, the model card written only on promotion.

### 5. Report (`docs/ml/real-data-evaluation-<date>.md`)

Dataset version and class counts with data, the feed, the gate outcome and reasons, the metric table with intervals, per-class flag rates for the model, `rules-v1` and the volume baseline, and known limits (survivorship of caught pumps, no social features, EDGAR-only catalysts, small samples). Class-level numbers only: no prices, bars or per-window values.

### 6. After the gate

If the model is promoted, the owner can point the local pipeline at it with `PIPELINE_MODEL_DIR=ml/models/<version>`. `FlagStage` flags at `pipeline.flag-level` (60) and never reads the model's chosen level, so the report and model card print the matching setting, `PIPELINE_FLAGLEVEL=<level>`. Then the owner can repeat the model-versus-rules replay (`add-pump-scoring-model` 6.4). If it is not promoted, `rules-v1` keeps serving and the report says why.

## Left to the builder

- Which SEC and DOJ documents to use, as long as each row cites one and follows the label rules.
- The cache layout, retry and backoff details, and the order of HTTP calls.
- How the comparison in section 3 is run, as long as it is leave-one-ticker-out and reported.

## Open questions for the owner

- Should `pre_suspension_runup` be yes? Without it only 6 approved pumps have data, all from 2021, and training stays refused.
- Is 28 days the right length for that window?
