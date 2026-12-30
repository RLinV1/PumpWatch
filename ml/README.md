# ml

Offline training side of Pumpwatch (the streaming side is Java). Python 3.12+ (required by the pinned NumPy version).

```
pip install -r requirements-dev.txt
python -m pytest
python -m pumpml train --synthetic --out models --version v1      # LightGBM + isotonic calibration + flag level
python -m pumpml evaluate --synthetic --out models --version v1   # time split, CIs, baselines, gate, model card
python -m pumpml vol-baseline --synthetic                         # HAR-RV and naive last-hour baselines
python -m pumpml vol-train --synthetic                            # quantile models + coverage shift -> models/vol-dev/
# owner, real bars (stays local): python -m pumpml vol-train --bars bars.csv --watchlist A B --version 1
```

Volatility models trained before `model.json` got `"format": 2` (and the `har_band_shift` fix) are refused by the JVM,
which serves the default baseline instead. Retrain them with `vol-train`.

Replay benchmark (scores the real Java topology's output on generated market episodes; see `docs/ml/detection-benchmark.md`):

```
# from the repo root, after mvn install: replays 10 scenario kinds x 20 episodes, a few minutes per batch
mvn -pl pipeline test -Dtest=DetectionBenchmarkTest -Dbench.out=$PWD/replay.csv -Dbench.perKind=20 -Dsurefire.failIfNoSpecifiedTests=false
python -m pumpml replay-bench --data ../replay.csv --out replay-report.json   # rules, anomaly, 30 and 60 min views, learned models
```

Use `--data labels.csv` (columns: `episode_id, ticker, kind, label, window_end, peak_time`, then the feature names in
`pumpml/features.py`) once the labeled dataset exists (issue #34), and `--bars bars.csv --watchlist A B` for volatility
(one-minute bars: `ticker, timestamp, open, high, low, close, volume`).

Real data needs no keys: bars and news come from Yahoo Finance through yfinance (`pip install -r
requirements-yahoo.txt`; see docs/ml/keyless-data.md for what Yahoo serves and its terms). Output goes to the
gitignored `ml/data/`. Alpaca is optional (`--source alpaca`, keys from your environment, never printed) and is the only
source of the trade prints the buy-burst check needs.

```
# the checks in two commands: fetch everything, then one report with a verdict per opt-in setting
WATCHLIST=GME,AMC python -m pumpml real-fetch   # Yahoo daily and minute bars, then watchlist news; no keys
python -m pumpml real-bench                  # prints and writes data/real-bench/report.md and report.json
# once PumpWatch has run live for a few weeks: the flags' track record against ordinary stocks (docs/ml/flag-outcomes.md)
python -m pumpml outcomes-report             # reads /api/v1/outcomes/summary from the local proxy
# or step by step:
# bars around every labeled episode, then the market-rule score per label class
python -m pumpml bars-fetch                 # Yahoo: data/bars/daily.csv (every episode), bars.csv (last 30 days only)
python -m pumpml bars-bench --out data/bars/report.json
python -m pumpml dump-bench --daily         # the opt-in dump signal on the daily bars, with its on/off verdict
# optional, Alpaca keys: trade prints for a few days of each episode, with and without the buy-burst rows
python -m pumpml trades-fetch --days 5        # writes data/trades/minutes.csv and data/trades/coverage.json
python -m pumpml trades-bench --out data/trades/report.json
# 30 days of watchlist news and the bars of each news day, then real news moves with and without stale news
python -m pumpml news-fetch --days 30         # writes data/news/news.csv, bars.csv and coverage.json
python -m pumpml news-bench --out data/news/report.json
# SEC trading suspensions not yet in data/labels/episodes.csv, for review (needs SEC_USER_AGENT)
python -m pumpml suspensions
```

The Alpaca fetchers space requests to stay under Alpaca's limit (`ALPACA_REQUESTS_PER_MINUTE`, default 180) and retry a
rate limit, server error or dropped connection up to five times with backoff. Each output file is written beside
itself as `.tmp` and moved into place only when the step finishes, so stopping a fetch keeps the last complete files.
trades-bench leaves out days that trades-fetch cut off at its page cap or that failed part way, and says how many.

```
# promo model for the Bluesky connector (set BLUESKY_PROMO_MODEL to the model.json it writes)
python -m pumpml promo-train --data <PumpSense chat_data folder> --tfidf --version promo-tfidf
```

Alpaca serves US-listed stocks only, so most SEC pump cases (OTC tickers, many from 2017 to 2019) come back with no
bars; `coverage.json` lists them. Bars carry no posts, so `bars-bench` measures the market half of the detector.

`--synthetic` data is made up: it proves the code runs, not that a model works. Outputs go to `models/` (gitignored).
For episodes with uneven window counts, train an experimental candidate with
`--episode-balanced`. This gives each episode equal total influence during
training. Calibration still uses the natural distribution of windows. Train
both versions on the same labeled input and evaluate the candidate with
`--current` pointing to the default model. Compare pump episode recall and
the share of negative episodes flagged alongside PR-AUC before promoting it.

For a read-only shadow comparison, run:

```sh
python -m pumpml shadow-eval --calibration data/calibration.csv --data data/holdout.csv \
  --candidate models/episode-balanced --false-alerts 0.25 --out data/shadow
```

Use earlier labeled calibration windows and later, disjoint held-out episodes.
The runner applies the flagger's cooldown to the rules and candidate. It
selects both thresholds against the same calibration budget and saves paired
scores and flags locally. Include both sets of longer views for the full rule
baseline. Supply optional `liquidity`, `session` and `feed_coverage` columns
from the data export. Missing classifications are reported as unknown, and
small slices show their sample sizes. Each episode must use a single ticker
and label. The local `episodes.csv` records each scorer's first eligible alert
alongside the first eligible window. A blank alert means the episode was missed.
Newly trained models record their fit and calibration cutoffs. The comparison
rejects overlapping dates. Older models report null cutoffs and need a manual
check of their training dates.

The model card is written only when the promotion gate passes, and `report.json` is written last. The gate fails when no
flag level reaches the target precision, and it scores the current model (`model.json` in the current directory) on the
same test split as the candidate instead of trusting its old report.

Public crypto pump benchmark (real trades, held out by time; see `docs/ml/public-datasets.md`). The data is MIT licensed
and downloaded into the gitignored `ml/data/sapienza`, not committed:

```
python -m pumpml crypto-fetch                                  # 317 labeled Binance pumps, 2018 to 2021 (17 MB)
python -m pumpml crypto-bench --chunk 25S --out data/crypto-bench-25S.json   # 5S and 15S also work
python -m pumpml crypto-warn --chunk 25S --out data/early-warning-25S.json   # early warning before the start (docs/ml/early-warning.md)
python -m pumpml crypto-norm --chunk 25S --out data/crypto-norm-25S.json     # each coin against its own last 6 hours (docs/ml/self-normalized.md)
python -m pumpml natsd-fetch && python -m pumpml natsd-bench --chunk 25S    # alerts on organic spikes, NatSD (docs/ml/natural-spikes.md)
python -m pumpml anomaly-bench --chunk 25S                                  # label-free PCA error and isolation forest (docs/ml/anomaly-models.md)
```

Promotional-language classifier (offline only, nothing serves it yet):

```
pip install -r requirements-embed.txt   # default and --finetune; --tfidf needs only requirements.txt
# download the MIT-licensed PumpSense corpus yourself (github.com/AhmedMahrous00/icbc_2026_reproducibility, chat_data/), keep it out of git
python -m pumpml promo-train --data <chat_data folder> --version v1   # -> models/promo-v1/{model.json,model-card.md}
```

It separates pump-announcement messages from other chatter in crypto pump groups, with a time split and bootstrap intervals. It is not
validated on stock posts. The default model is 384 coefficients and stores no text. See the model card for licenses.

Add `--tfidf` for TF-IDF word 1-2 grams + logistic regression instead (CPU, base `requirements.txt` only; vocabulary saved as JSON).
That vocabulary can hold one- or two-word messages verbatim, so keep the TF-IDF `model.json` local like the corpus. It excludes `--finetune`.

Add `--finetune` to fine-tune the MiniLM encoder with a linear head instead (training needs a CUDA GPU and exits rather than fall back to CPU; scoring uses CPU when no GPU is present).
It saves the weights under `models/promo-<v>/encoder/` (gitignored) and `model.json` gets `"kind": "finetuned"`; `score()` loads either kind.

Embedding 170k messages takes about 40 minutes on CPU. sentence-transformers uses the GPU when PyTorch sees one, so install the
CUDA build of torch from download.pytorch.org (pick the wheel for your driver) before `requirements-embed.txt` to cut that to minutes.
