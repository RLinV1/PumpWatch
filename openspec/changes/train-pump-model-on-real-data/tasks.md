# Train the pump model on real data: implementation plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Turn the labeled episodes into real IEX training windows, train and evaluate the pump model on them, and report the result honestly.

**Architecture:** Labels gain a `cik` column, a `pre_suspension_runup` policy and new rows. A new `ml/pumpml/windows.py` fetches Alpaca trades and EDGAR filings (cached, local) and computes the Java pipeline's window features from trades, checked against the JVM by a shared fixture. Training and evaluation get a per-class time split, a minimum of pumps per split, and live-style flag counting.

**Tech Stack:** Python 3.12+ with the pinned `ml/requirements.txt` (pandas, numpy, LightGBM, scikit-learn), `urllib` for HTTP, Java 21 + JUnit/AssertJ for the parity test.

**Spec:** `openspec/changes/train-pump-model-on-real-data/design.md` and `proposal.md` (owner approved 2026-12-09: `pre_suspension_runup` yes, 28 days).

## Global Constraints

- No code comments of any kind (inline, block, docstrings, TODOs). Keep existing comments.
- Conventional Commits with the messages given in each task. No `Co-Authored-By` or AI attribution lines.
- Write the failing test first, see it fail, then implement.
- No new dependencies. HTTP with `urllib.request`.
- Real trades, filings caches, window CSVs and models stay under `ml/data/` and `ml/models/` (gitignored). Never commit them, never print `.env` values or keys.
- Live parity: features follow the Java code in `pipeline/src/main/java/dev/pumpwatch/pipeline/features/` (`Agg`, `Ctx`, `Bars`, `FeatureStage.toFeatures`), the window grid is 5 minutes, and the flag rules are `pipeline.flag-level` 60, `cooldown` 30 minutes, `reflag-margin` 10.
- Feed: `--feed`, else `ALPACA_FEED` from the given `.env`, else `iex`.
- Catalyst forms: `8-K` and `8-K/A` only (what `SecConnector` ingests).
- Label rules from `data/labels/README.md` hold: metadata only, every non-control row cites an https source, a class change needs a new dataset version.
- Checks from `ml/`: `python -m pytest -q`. Java: `mvn -q -B -pl pipeline -am test`.

## Review Focus

- Alpaca fails mid-pagination (429 or 5xx after some pages): retry with backoff, and never cache a partial fetch, or an episode silently loses trades on every rerun. Test in Task 4.
- An episode with no trades in its window (IEX is thin for small caps): reported as skipped, no crash, and the gate counts only episodes with windows. Test in Task 4.
- EDGAR `acceptanceDateTime` with and without `Z` and fractional seconds: always parsed as UTC. Test in Task 4.
- A `.env` written on Windows (CRLF, quoted values, spaces around `=`, comments): values read cleanly. Test in Task 4.
- Label dates change after a fetch: the cache is keyed by symbol, feed and date range, so a changed range refetches. Test in Task 4.

---

### Task 1: Label schema: `cik`, `pre_suspension_runup`, quiet-fortnight rule

**Files:**
- Modify: `ml/pumpml/labels.py`
- Modify: `data/labels/README.md`
- Test: `ml/tests/test_labels.py`

**Interfaces:**
- Produces: `labels.POLICIES["pre_suspension_runup"]` with the text "Count the 28 days before an SEC trading suspension for potential manipulation of an exchange-listed stock as a pump window?"; optional `cik` column (digits only, may be empty); `quiet_fortnight(filing_days: set[date], trade_days: set[date], before: date) -> tuple[date, date] | None`.

- [ ] **Step 1: Write the failing tests** in `ml/tests/test_labels.py`:
  - `test_pre_suspension_policy_is_known`: a valid uncertain pump row with `policy` `pre_suspension_runup` validates with no errors.
  - `test_cik_is_optional_and_numeric`: a row with `cik` "" and one with `cik` "1971542" validate; `cik` "12a" gives the error `"<id>: cik must be digits"`.
  - `test_quiet_fortnight_picks_latest_clean_window`: with `before=date(2025,9,1)`, no filings and trades on every weekday, the result is `(date(2025,7,20), date(2025,8,2))` (14 days ending 30 days before `before`).
  - `test_quiet_fortnight_steps_back_past_filings`: a filing on 2025-07-25 moves the result back by 7-day steps to the latest fortnight containing no filing day.
  - `test_quiet_fortnight_needs_five_trading_days`: a fortnight with trades on only 4 dates is rejected; with no candidate in the 180 days before `before`, the result is `None`.
- [ ] **Step 2: Run them and see them fail**: `python -m pytest tests/test_labels.py -q` from `ml/`. Expected: failures on the new tests only.
- [ ] **Step 3: Implement.** Add the policy, validate `cik` when present (digits only), and add `quiet_fortnight`: candidate end dates start at `before - 30 days` and step back 7 days while the end is at least `before - 180 days`; a candidate `[end - 13 days, end]` is accepted when it contains no date in `filing_days` and at least 5 dates in `trade_days`. Update `README.md`: the `cik` column, and that controls may now also be quiet fortnights of pump tickers (`quiet_fortnight` rule, any filing form counts).
- [ ] **Step 4: Run the tests**: `python -m pytest tests/test_labels.py -q`. Expected: all pass.
- [ ] **Step 5: Commit**: `feat(labels): add cik column, pre-suspension policy and quiet-fortnight rule`

### Task 2: Pre-suspension pump rows and the owner's answer

**Files:**
- Modify: `data/labels/episodes.csv`, `data/labels/decisions.json`, `data/labels/DECISIONS.md`

**Interfaces:**
- Consumes: Task 1 policy and `cik` column.
- Produces: rows `P063`-`P078`, `decisions.json` `"pre_suspension_runup": true`.

- [ ] **Step 1: Add the `cik` header column** to `episodes.csv` (after `policy`), empty for existing rows for now.
- [ ] **Step 2: Add 16 pump rows**, `confidence` uncertain, `policy` pre_suspension_runup, `labeled_on` 2026-12-09, `start` = suspension start minus 28 days, `end` = suspension start minus 1 day, `source_urls` = the order URL, `cik` from the order. Note text: "<Company>; 28 days before the SEC suspension starting <date> (owner policy pre_suspension_runup); the window is assumed, not stated in the order." For MAMK add: "The order cites potential manipulation without naming social media."

  | id | ticker | suspension start | start | end | order | cik |
  | --- | --- | --- | --- | --- | --- | --- |
  | P063 | SDM | 2025-09-29 | 2025-09-01 | 2025-09-28 | 2025/34-104112.pdf | from order |
  | P064 | QMMM | 2025-09-29 | 2025-09-01 | 2025-09-28 | 2025/34-104113.pdf | 1971542 |
  | P065 | EFTY | 2025-10-06 | 2025-09-08 | 2025-10-05 | 2025/34-104163.pdf | from order |
  | P066 | PLTS | 2025-10-06 | 2025-09-08 | 2025-10-05 | 2025/34-104164.pdf | from order |
  | P067 | PTNM | 2025-10-06 | 2025-09-08 | 2025-10-05 | 2025/34-104165.pdf | from order |
  | P068 | MCTA | 2025-11-12 | 2025-10-15 | 2025-11-11 | 2025/34-104176.pdf | from order |
  | P069 | MAGH | 2025-12-05 | 2025-11-07 | 2025-12-04 | 2025/34-104317.pdf | from order |
  | P070 | HCHL | 2026-06-12 | 2026-05-15 | 2026-06-11 | 2026/34-105675.pdf | from order |
  | P071 | TJGC | 2026-10-15 | 2026-09-17 | 2026-10-14 | 2026/34-106668.pdf | from order |
  | P072 | EMPG | 2025-10-09 | 2025-09-11 | 2025-10-08 | 2025/34-104166.pdf | 2005569 |
  | P073 | NUTR | 2025-10-09 | 2025-09-11 | 2025-10-08 | 2025/34-104167.pdf | 2006468 |
  | P074 | PC | 2025-10-17 | 2025-09-19 | 2025-10-16 | 2025/34-104168.pdf | 1998056 |
  | P075 | LAWR | 2025-10-23 | 2025-09-25 | 2025-10-22 | 2025/34-104169.pdf | 2007599 |
  | P076 | MAMK | 2025-11-17 | 2025-10-20 | 2025-11-16 | 2025/34-104180.pdf | 2008007 |
  | P077 | JMG | 2026-01-15 | 2025-12-18 | 2026-01-14 | 2026/34-104613.pdf | 2049717 |
  | P078 | TCGL | 2026-02-02 | 2026-01-05 | 2026-02-01 | 2026/34-104763.pdf | 2047190 |

  Order URLs are `https://www.sec.gov/files/litigation/suspensions/<year>/34-<n>.pdf`. Read each "from order" CIK from the order PDF (each order states "CIK No."); also fill `cik` on P054-P062 with the same numbers.
- [ ] **Step 3: Record the answer**: `decisions.json` gets `"pre_suspension_runup": true`; `DECISIONS.md` gets a table row: `pre_suspension_runup` | 16 | yes, 28 days (owner, 2026-12-09) | the climb before a suspension is the likely pump; the length is assumed, not stated in the orders.
- [ ] **Step 4: Validate**: `python -m pumpml.labels validate` from `ml/`. Expected: `ok: 143 episodes`.
- [ ] **Step 5: Commit**: `feat(labels): add pre-suspension pump windows for 16 SEC suspensions`

### Task 3: Window features from trades, checked against the JVM

**Files:**
- Create: `ml/pumpml/windows.py`, `ml/tests/test_windows.py`
- Create: `pipeline/src/test/resources/onnx-model/make_trades_fixture.py`, `pipeline/src/test/resources/onnx-model/trades-features-fixture.json`
- Create: `pipeline/src/test/java/dev/pumpwatch/pipeline/features/TradesParityTest.java`

**Interfaces:**
- Produces: `episode_windows(trades: list[tuple[int, float, int]], filings_ms: list[int], first_day: date, last_day: date) -> list[dict]`. `trades` are `(epoch_ms, price, size)` sorted by time; `filings_ms` are 8-K acceptance times. Each dict has `window_end` (UTC `pd.Timestamp`, naive) and the floats `return`, `volatility`, `volume`, `dollarVolume`, `trades`, `volumeRatio`, `rv5`, `rv30`, `price`, `filings24h`, `newsOutlets6h`, `catalystPrecededMove`. `WINDOW_MS = 300_000`, `PANE_MS = 15_000`.

- [ ] **Step 1: Write the failing tests** in `ml/tests/test_windows.py` (hand-built trades, no network):
  - `test_windows_are_epoch_aligned_and_end_exclusive`: a trade at exactly `k*300_000` ms starts window `k`; rows exist only for windows with a trade.
  - `test_return_and_volatility_use_last_trade_per_second`: two trades in the same second keep the later one (equal ms: the higher price), matching `Agg.merge`; `return` = last/first - 1; `volatility` = sqrt of summed squared log changes between consecutive seconds.
  - `test_dollar_volume_matches_micros_rounding`: `dollarVolume` = sum of `round(price*size*1e6)` / 1e6.
  - `test_volume_ratio_baseline`: with no trade in the 168 hours before window start, `volumeRatio` is 1.0; with 600 shares in one earlier complete hour and nothing else, a 50-share window gives 50 / max(1, 600/60*5) = 1.0, and a 500-share window gives 10.0; an hour bucket that ends after window start is ignored.
  - `test_rv5_absent_is_zero`: fewer than 6 complete minute bars at window end gives `rv5` 0.0 (the JVM's `getOrDefault(..., 0.0)`).
  - `test_catalyst_lookbacks`: a filing at exactly `end - 24h` is not counted, one at `end` is; a filing at or before window start sets `catalystPrecededMove` 1; `newsOutlets6h` is always 0.
  - `test_future_trade_never_changes_a_past_window`: appending a trade after a window's end leaves that window's row unchanged.
  - `test_episode_days_use_new_york_dates`: across the 2025-11-02 DST change, only windows whose New York start date is within `[first_day, last_day]` are returned.
- [ ] **Step 2: Run them and see them fail**: `python -m pytest tests/test_windows.py -q`. Expected: import error for `pumpml.windows`.
- [ ] **Step 3: Implement `episode_windows`** following the Java definitions: per-second last trade (`Agg.trade`/`merge`), `windowReturn`, `realisedVolatility`, `Ctx.add` hour buckets and `Ctx.baseline` (active hours with volume > 0), `Bars.add` over 15-second panes in time order (drop a pane older than the newest bar, keep the last 421 bars) and `Bars.features` for `rv5`/`rv30` from panes that end at or before window end, `Ctx.catalystFeatures` for filings, `price` = last per-second price.
- [ ] **Step 4: Run the tests**: `python -m pytest tests/test_windows.py -q`. Expected: all pass.
- [ ] **Step 5: Add the shared fixture.** `make_trades_fixture.py` (same style as `make_vol_bars_fixture.py`, synthetic only, seed 11): two trading days of sparse trades for `AAA` (about 1 to 3 trades a minute, 13:30-21:00 UTC) and one 8-K at 14:05 UTC on day 2; it writes `trades-features-fixture.json` with `trades`, `filings_ms` and the `expected` rows from `episode_windows`. Run it from the repo root.
- [ ] **Step 6: Write `TradesParityTest`**: replay the fixture through `Agg.trade`/`merge` per window, `Ctx.add` for every trade and the filing (`Agg.catalyst(new Cat(ms, Cat.FILING, "sec", List.of()))`), `Bars.add` for each 15-second pane ending at or before the window end, then `FeatureStage.toFeatures(...)` plus `Bars.features(end)`; assert every expected feature within 1e-9 and that more than 100 windows were checked.
- [ ] **Step 7: Run it**: `mvn -q -B -pl pipeline -am test -Dtest=TradesParityTest -Dsurefire.failIfNoSpecifiedTests=false`. Expected: PASS. A mismatch means the Python side is wrong: fix Python, regenerate, rerun.
- [ ] **Step 8: Commit**: `feat(ml): compute pipeline window features from trades, with JVM parity test`

### Task 4: Fetchers, cache and the `windows` command

**Files:**
- Modify: `ml/pumpml/windows.py`, `ml/pumpml/__main__.py`
- Test: `ml/tests/test_windows.py`

**Interfaces:**
- Consumes: `episode_windows` (Task 3), `labels.load`, `labels.load_decisions`, `labels.apply_decisions`, `labels.KIND_TO_CLASS`.
- Produces: `read_env(path: Path) -> dict[str, str]`; `fetch_trades(symbol: str, start: date, end: date, feed: str, env: dict, cache: Path) -> list[tuple[int, float, int]]`; `fetch_filings(cik: int, env: dict, cache: Path) -> list[tuple[str, int]]` (form, acceptance epoch ms, every form); `resolve_cik(row: dict, tickers: dict[str, int]) -> int | None`; `build(rows: list[dict], env: dict, feed: str, cache: Path) -> pd.DataFrame` with columns `episode_id, ticker, kind, label, window_end, peak_time` then the Task 3 features; CLI `python -m pumpml windows --env PATH [--out ml/data/windows.csv] [--feed iex|sip] [--cache ml/data/cache]`.

- [ ] **Step 1: Write the failing tests** (monkeypatch `urllib.request.urlopen`, no network):
  - `test_read_env_handles_windows_files`: CRLF, `KEY = "v"`, `KEY='v'`, comment lines and blank lines.
  - `test_fetch_trades_pages_and_caches`: two pages via `next_page_token` are joined; trades with price or size not above 0 are dropped; a second call makes no request.
  - `test_failed_fetch_writes_no_cache`: a 503 after page one (retries exhausted) raises and leaves no cache file; a later successful call fetches all pages.
  - `test_cache_key_includes_range_and_feed`: changing `end` or `feed` triggers a new request.
  - `test_acceptance_times_parse_as_utc`: `2025-10-08T16:05:12.000Z` and `2025-10-08T16:05:12` give the same epoch ms.
  - `test_unknown_cik_skips_episode`: a row with no `cik` whose ticker is not in the EDGAR ticker map is skipped and reported, not given zero filings.
  - `test_episode_without_trades_is_skipped`: `build` returns no rows for it and reports it; other episodes still build.
  - `test_peak_time_only_for_pumps`: `peak_time` is the `window_end` of the highest `price` for `label` 1 rows and empty for others.
- [ ] **Step 2: Run them and see them fail**: `python -m pytest tests/test_windows.py -q`. Expected: failures on the new tests.
- [ ] **Step 3: Implement.** Trades from `https://data.alpaca.markets/v2/stocks/trades` (`symbols`, `start` 8 days before the episode, `end` the day after, `feed`, `limit` 10000, `page_token`), headers from `ALPACA_KEY_ID`/`ALPACA_SECRET_KEY`; filings from `https://data.sec.gov/submissions/CIK##########.json` plus its `filings.files` pages, `User-Agent` from `SEC_USER_AGENT`, at most 10 requests a second; tickers from `https://www.sec.gov/files/company_tickers.json`. Retry 429 and 5xx up to 4 times with growing waits. Cache each completed fetch as gzip JSON named by symbol, feed and range (trades) or CIK (filings); write to a temporary name and rename when complete. Filter forms to `8-K`/`8-K/A` before `episode_windows`. `kind` is the inverse of `KIND_TO_CLASS`. The command prints skipped episodes with the reason and the episodes-with-windows count per class, and never prints keys.
- [ ] **Step 4: Run the tests**: `python -m pytest -q`. Expected: all pass.
- [ ] **Step 5: Commit**: `feat(ml): add the windows command that builds training windows from Alpaca trades`

### Task 5: Matched controls, more news movers, company numbers

**Files:**
- Modify: `data/labels/episodes.csv`, `data/labels/VERSION.json`, `data/labels/DECISIONS.md`, `data/labels/REPORT.md`, `data/labels/REVIEW.md`

**Interfaces:**
- Consumes: `quiet_fortnight` (Task 1), `fetch_trades`, `fetch_filings`, `read_env` (Task 4), the owner's `.env` at `C:/Users/rlin7/OneDrive/Documents/Projects/CompexApp/.env`.

- [ ] **Step 1: Fill `cik`** for every existing row whose ticker is not in EDGAR's current ticker list (for example ARQL, CVRS, CMRX, RETA, ALPN, SCX, CYBE, BBBY, EXPR, WISH, GNUS), from EDGAR company search. Check: `python -m pumpml.labels validate` passes.
- [ ] **Step 2: Add matched controls.** With a throwaway script in the session scratchpad (not committed), for each of P063-P078: `filing_days` = New York dates of every EDGAR filing (any form), `trade_days` = New York dates with at least one trade on the configured feed in the 210 days before the pump start, then `quiet_fortnight(filing_days, trade_days, pump start)`. Add one `control` row per result: ids from `C021`, `confidence` high, empty `source_urls`, `cik`, note "Quiet fortnight of pump ticker <T> before its run-up (no EDGAR filing of any form, trades on at least 5 days). Quiet weeks before a ramp can include quiet buying by the promoters." Tickers with no result get no row; list them in `DECISIONS.md`.
- [ ] **Step 3: Add at least 3 news movers from 2020 or later** (ids from `N026`, `high`, the company's press release or 8-K exhibit 99.1 as the source, a one-day move of at least 30% stated by a news summary, exchange-listed, IEX trades present). Same rules as the existing news movers.
- [ ] **Step 4: Version and reports**: `VERSION.json` 0.3.0 dated 2026-12-09 with the reason (new `cik` column, 16 pre-suspension pumps, N matched controls, M news movers, no class changes); `DECISIONS.md` describes the matched-control rule; run `python -m pumpml.labels report`. Expected: `REPORT.md` and `REVIEW.md` regenerate, `validate` passes.
- [ ] **Step 5: Build the windows**: `python -m pumpml windows --env C:/Users/rlin7/OneDrive/Documents/Projects/CompexApp/.env` from `ml/`. Expected: every class has at least 20 episodes with windows. If one does not, add rows for that class (Step 2 or 3 rules) before continuing.
- [ ] **Step 6: Commit** (labels only, never `ml/data/`): `feat(labels): add matched controls, news movers and company numbers (0.3.0)`

### Task 6: Per-class time split and a minimum of pumps per split

**Files:**
- Modify: `ml/pumpml/split.py`, `ml/pumpml/model.py`, `ml/pumpml/evaluate.py`
- Test: `ml/tests/test_pump.py`

**Interfaces:**
- Produces: `three_way(df, fracs=(0.6, 0.8))` and `time_folds(df, k=3)` split within each `kind` (or `label` when there is no `kind`); `model.MIN_SPLIT_PUMPS = 4`; `model.check_splits(cal: pd.DataFrame, test: pd.DataFrame) -> None` raising `SystemExit` naming the split and its pump count.

- [ ] **Step 1: Write the failing tests**:
  - Replace `test_split_is_time_ordered_and_keeps_episodes_whole` with `test_split_is_time_ordered_within_each_kind`: for every `kind`, train ends before calibration begins and calibration before test; no episode is on two sides; every kind appears in test.
  - `test_split_with_clustered_pumps_keeps_pumps_in_every_split`: synthetic data where every pump starts after every negative still puts pumps in train, calibration and test.
  - `test_train_and_evaluate_refuse_few_test_pumps`: a dataset with 3 pump episodes in the test split makes `M.train` raise `SystemExit` whose message contains "test" and "3".
- [ ] **Step 2: Run them and see them fail**: `python -m pytest tests/test_pump.py -q`.
- [ ] **Step 3: Implement**: cut points per class from that class's episode starts; episodes straddling their class's cut are dropped as today; `train` and `evaluate` call `check_splits` right after `three_way`.
- [ ] **Step 4: Run the tests**: `python -m pytest -q`. Expected: all pass.
- [ ] **Step 5: Commit**: `feat(ml): split by time within each class and refuse splits with too few pumps`

### Task 7: Live-style flag counting and per-class rates

**Files:**
- Modify: `ml/pumpml/evaluate.py`, `ml/pumpml/card.py`
- Test: `ml/tests/test_pump.py`

**Interfaces:**
- Produces: `evaluate.simulate_flags(df: pd.DataFrame, score: np.ndarray, level: float, cooldown_min: float = 30, margin: float = 10) -> np.ndarray` (bool per row); `report["by_kind"][scorer][level_name][kind] = {"episodes", "flagged", "flag_rate", "flags_per_day"}` for scorers `model`, `rules`, `volume` and level names `chosen` and `live` (60).

- [ ] **Step 1: Write the failing tests**:
  - `test_flags_follow_flagstage_rules`: one ticker, level 60, scores 70 at t=0, 75 at t=10 min, 85 at t=20 min, 70 at t=31 min, 61 at t=51 min, 50 at t=90 min. Assert `[True, False, True, False, True, False]` (t=10 cools and is below 70+10; t=20 reaches 80; t=31 cools after t=20 and is below 95; t=51 is 31 minutes after the last flag; t=90 is below the level).
  - `test_flags_are_per_ticker`: a flag on one ticker does not cool another.
  - `test_report_has_rates_by_kind`: on synthetic data, `report["by_kind"]["rules"]["live"]["control"]["flag_rate"]` exists and is between 0 and 1, and every kind present in the test split appears.
  - `test_card_prints_flag_level_setting`: a promoted synthetic model's card contains `PIPELINE_FLAGLEVEL=` followed by the chosen level rounded to 1 decimal.
- [ ] **Step 2: Run them and see them fail**: `python -m pytest tests/test_pump.py -q`.
- [ ] **Step 3: Implement**: rows ordered by `window_end` per ticker; a row flags when `score >= level` and, if the ticker has a previous flag less than `cooldown_min` earlier, only when `score >= last_score + margin`. Episode flagged = any flagged row; flags per day = flags / distinct New York dates of the episode's windows, summed per kind. Add a "Flags by class" table to the card, and the line "Set `PIPELINE_FLAGLEVEL=<level>` so the live flagger uses this level (it defaults to 60)."
- [ ] **Step 4: Run the tests**: `python -m pytest -q`. Expected: all pass.
- [ ] **Step 5: Commit**: `feat(ml): count flags like the live flagger and report rates by class`

### Task 8: Candidate feature check

**Files:**
- Modify: `ml/pumpml/model.py`, `ml/pumpml/__main__.py`
- Test: `ml/tests/test_pump.py`

**Interfaces:**
- Produces: `model.CANDIDATES = ["rv5", "rv30", "dollarVolume", "price"]`; `model.ticker_cv_auc(df: pd.DataFrame, features: list[str]) -> float` (leave one ticker out, LightGBM with the `_fit` settings and catalyst constraints, episode score = 99th percentile of window probabilities, ROC AUC of pumps against all other episodes); CLI `python -m pumpml features-check --data PATH` printing the base AUC and, per candidate, the AUC with it added and `keep` when the gain is at least 0.02.

- [ ] **Step 1: Write the failing tests**: `test_ticker_cv_auc_separates_synthetic_pumps` (synthetic data, base `FEATURES`, AUC above 0.8); `test_features_check_marks_keep` (a synthetic extra column equal to the label times noise is marked `keep`, a pure-noise column is not).
- [ ] **Step 2: Run them and see them fail**.
- [ ] **Step 3: Implement**. `_fit` takes an optional feature list (default `FEATURES`).
- [ ] **Step 4: Run the tests**: `python -m pytest -q`. Expected: all pass.
- [ ] **Step 5: Commit**: `feat(ml): add a leave-one-ticker-out check for candidate features`

### Task 9: Train and evaluate on the real windows

**Files:**
- Modify (only if a candidate is kept): `ml/pumpml/features.py`, `ml/pumpml/synth.py`; if `price` is kept also `pipeline/src/main/java/dev/pumpwatch/pipeline/features/FeatureStage.java`, `Agg.java` and `FeatureStageTest.java`.

- [ ] **Step 1: Check candidates**: `python -m pumpml features-check --data data/windows.csv` from `ml/`. Record the printed table for the report.
- [ ] **Step 2: If any candidate prints `keep`**: add it to `FEATURES` (`MARKET`), make `synth.py` produce it, and run `python -m pytest -q`. If `price` is kept: write a failing `FeatureStageTest` case asserting `price` equals the last trade price of the window (0 with no trades), add it in `toFeatures`, run `mvn -q -B -pl pipeline -am test`. Commit: `feat(ml): add <names> to the pump model features`.
- [ ] **Step 3: Train**: `python -m pumpml train --data data/windows.csv --version real-v1`. Expected: it trains, or refuses with a stated reason (record it).
- [ ] **Step 4: Evaluate**: `python -m pumpml evaluate --data data/windows.csv --version real-v1`. Record the gate, the metrics and `by_kind` from `models/real-v1/report.json`.
- [ ] **Step 5: Leave the artifacts local**: `git status` shows nothing under `ml/data/` or `ml/models/`.

### Task 10: Report, specs and docs

**Files:**
- Create: `docs/ml/real-data-evaluation-2026-12.md`
- Create: `openspec/changes/train-pump-model-on-real-data/specs/labeled-pump-dataset/spec.md`, `.../specs/model-evaluation/spec.md` (and `.../specs/ticker-feature-extraction/spec.md` only if `price` was kept)
- Modify: `ml/README.md`, `data/labels/README.md`

- [ ] **Step 1: Write the report** from Task 9's output: dataset version and per-class episodes with windows, the feed (IEX), the split rule, the gate result and reasons, the metric table with 95% intervals, flags by class for the model (chosen level and 60), `rules-v1` (60) and the volume baseline, the candidate-feature table, the `PIPELINE_FLAGLEVEL` setting if promoted, and the limits (caught pumps only, no social features, 8-K-only catalysts, tumbling-window subset of the live 15-second grid, small samples, the pre-suspension window is assumed). Class-level numbers only: no tickers' prices, bars or per-window values.
- [ ] **Step 2: Spec deltas** (`## MODIFIED Requirements` / `## ADDED Requirements`): the split is time-ordered within each class; train and evaluate refuse a calibration or test split with fewer than 4 pumps; the report gives per-class episode flag rates and flags per day under the live flag rules; the dataset has the optional `cik` column and the `pre_suspension_runup` policy; the gate counts only episodes with market data.
- [ ] **Step 3: Docs**: `ml/README.md` gets the `windows` and `features-check` commands and replaces "once the labeled dataset exists (issue #34)" with the real flow; `data/labels/README.md` notes that training uses only rows with IEX trades.
- [ ] **Step 4: Validate**: `openspec validate train-pump-model-on-real-data` from the repo root. Expected: valid.
- [ ] **Step 5: Commit**: `docs(ml): report the pump model on real data`

### Task 11: Final checks and PR

- [ ] **Step 1: Run every affected check**: from `ml/`: `python -m pytest -q`; from the repo root: `mvn -q -B test` (Docker-dependent tests may skip; say which). Expected: all pass.
- [ ] **Step 2: Check for leaks**: `git diff origin/main --stat` lists no file under `ml/data/` or `ml/models/` and no `.env`; `git grep -n "ALPACA_SECRET\|APCA-API-SECRET" -- ':!*.md' ':!*.example'` shows only header-name constants.
- [ ] **Step 3: Push and open the PR** against `main` from `feat/real-data-pump-model`, with what changed, the headline results, what was verified and what was not.
