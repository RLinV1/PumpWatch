# PumpWatch pump detection: findings and results

December 2026. Covers two pull requests: #145 (bug fix, replay benchmark, 30 minute view, SEC filings feed on by
default) and the follow-up #146 (60 minute view, promo score, cross-ticker campaigns, organic crowd rule, flag outcomes,
real-data tools, stress scenarios).

An independent check asked whether the first numbers were inflated. Partly they were: the fixes had been tuned and
scored on the same seed, and the synthetic pumps and meme rallies differed in a way that made the organic crowd rule
look perfect. The section "Independent check and fresh seeds" has the harder scenarios, the fixes, and their results on
three seeds that nothing was tuned on. Those numbers are the ones to quote.

## Summary

- **Does detection work?** On replayed synthetic markets, the original shipped scorer (rules-v1 on 5 minute windows)
  caught half of the pumps and missed every slow pump. It also flagged every meme-hype day and most news moves when the
  news feed was off.
- **What changed it most:** scoring longer views of the market. Adding the 30 minute view raised recall from 50% to
  80%; adding the 60 minute view on top raised it to 95%. False flags stayed about the same.
- **False flags cut:** a new "organic crowd" rule holds back a move that a crowd of ordinary accounts is talking
  about. On the tuning seed it removed every meme-rally false flag (29% to 14%). On fresh seeds with messier meme
  rallies, the first version still flagged all 60 of them; the fixed version flags 21 of 60, and 3 of 60 clean meme
  rallies. So "0% false flags with the feeds on" held only for the tuning seed's clean scenarios.
- **Fresh seeds, shipped rules (seeds 2 to 4):** the original three pump kinds are caught 173 of 180 times (96%, 92 to
  98%). With the feeds on, 24 of 480 normal days are flagged (5%, 3 to 7%), all of them meme rallies. Pumps that bring
  their own press release are caught 6 of 60 times; an opt-in setting raises that to 35 of 60, after the peak, at the
  cost of flagging 37 of 60 news moves that fade.
- **The news feed matters.** With the filings and news feeds on, real news moves were never flagged. With them off,
  65% to 100% of news moves were flagged. That is why the SEC filings feed is now on by default.
- **Best model:** LightGBM trained on the pipeline's own features reached 98% recall at a 5% false-flag rate. This is
  an upper bound on synthetic data, so it is not shipped as the default until it is checked on real episodes.
- **Not proven yet:** everything above uses synthetic replays. Real prices could not be fetched from the cloud
  machine, so the tools to record real bars and SEC suspensions run on your own computer (see "Next steps").

## Bugs found and fixed

1. **First post on a quiet ticker looked like a huge mention surge** (`FeatureStage.toFeatures`). When the trailing
   hour had trades but no posts, the mention baseline was 0, so the first post divided by almost nothing. The same
   happened to the volume ratio for a ticker with posts but no trades. Now a zero baseline counts as unknown: the
   configured mention baseline stands in and the volume ratio is 1. Two tests cover it.
2. **A missing SEC User-Agent stopped the whole connectors app** (`SourceRegistry`). With the filings feed on by
   default, that would have broken startup for anyone without `SEC_USER_AGENT`. Now the SEC source stays off with a
   warning until the User-Agent is set.

## How detection was measured

`DetectionBenchmarkTest` replays scripted episodes through the real Kafka Streams topology (the same code that runs
live) and writes every scored window. `python -m pumpml replay-bench` then scores those windows with each scorer.

- 10 scenario kinds, 20 episodes each, seed 1: 3 pump kinds (fast, slow, social) and 7 non-pump kinds (quiet day,
  volatile day, earnings gap, news mover with and without the news feed, meme hype, thin prints).
- A pump counts as caught when any window between its start and its price peak reaches the flag level (60). A
  non-pump counts as a false flag when any window reaches 60.
- Lead is the first flag's time minus the price peak, so a negative lead means the flag came before the top.
- Learned models are trained and scored in 5 folds grouped by episode, so no episode is in both training and test.
- The Java and Python versions of rules-v1 agree on every window (parity 1.000), and so do the 30 and 60 minute view
  values.

## Results

All on the same 200-episode synthetic replay (seed 1, the seed the rules were tuned on; see "Independent check and
fresh seeds" for seeds nothing was tuned on).

| Scorer | Recall | False flags | Precision | PR-AUC | Median lead |
| --- | --- | --- | --- | --- | --- |
| rules-v1, 5 min only (shipped before) | 50% | 24% | 48% | 0.52 | 22 min before peak |
| anomaly-v1 (z-scores), with the organic crowd row | 85% | 21% | 64% | 0.64 | 28 min before |
| rules-v1, 5 + 30 min (PR #145) | 80% | 29% | 55% | 0.52 | 24 min before |
| rules-v1, 5 + 30 + 60 min (follow-up) | 95% | 29% | 59% | 0.53 | 26 min before |
| **rules-v1, 5 + 30 + 60 min + organic crowd (shipped, seed 1)** | **95%** | **14%** | **74%** | 0.77 | 26 min before |
| LightGBM, level 60 | 98% | 19% | 69% | 0.99 | 32 min before |
| LightGBM, set to 5% false flags | 98% | 5% | 89% | 0.99 | 25 min before |
| Extra trees, set to 5% false flags | 97% | 5% | 89% | 0.99 | 21 min before |
| Logistic regression, set to 5% false flags | 45% | 5% | 79% | 0.79 | 35 min before |

### By scenario

Pump rows show recall; the others show the false-flag rate.

| Scenario | 5 min only | 5 + 30 min | 5 + 30 + 60 min | + organic crowd (shipped) | anomaly-v1 | LightGBM at 5% |
| --- | --- | --- | --- | --- | --- | --- |
| Fast pump (recall) | 85% | 100% | 100% | 100% | 100% | 100% |
| Slow pump (recall) | 0% | 40% | 85% | 85% | 60% | 95% |
| Social pump (recall) | 65% | 100% | 100% | 100% | 95% | 100% |
| Meme hype | 100% | 100% | 100% | 0% | 0% | 15% |
| News move, feeds on | 0% | 0% | 0% | 0% | 0% | 0% |
| News move, feeds off | 65% | 100% | 100% | 100% | 100% | 20% |
| Earnings gap | 0% | 0% | 0% | 0% | 0% | 0% |
| Volatile day | 0% | 0% | 0% | 0% | 5% | 0% |
| Thin prints | 0% | 0% | 0% | 0% | 40% | 0% |
| Quiet day | 0% | 0% | 0% | 0% | 0% | 0% |

### What the scenarios show

- **Slow pumps** were invisible to 5 minute windows: the price never rose 5% inside one window, so the price-jump rule
  never fired. The 30 minute view catches 40% of them and the 60 minute view 85%.
- **Meme hype** (lots of chatter and a big move with no promotion) was flagged by every rule table, because on price
  and volume it looks like a pump and the chatter itself added points. What sets it apart is who is talking: only
  established accounts, in their own words, with no new accounts, copied posts, promotion or multi-ticker pushers.
  The organic crowd rule reads exactly that and takes meme false flags from 100% to 0% on this seed without missing a
  pump; on fresh seeds with messier rallies it still flags some (see below).
- **News moves** are handled only when the news and filings feeds are on. Keep them on.
- **Earnings gaps, quiet days, volatile days and thin prints** were never or rarely flagged by rules-v1.

## Independent check and fresh seeds

### What the check found

A separate review reran the benchmark and got the same numbers, so nothing was miscounted. It found three ways the
numbers flattered the rules:

1. **The organic crowd rule split the classes by construction.** Synthetic pumps had no ordinary posters and meme
   rallies had only ordinary posters, so the rule could not miss. Its 65 points were also chosen on the same seed it
   was scored on. With 15 to 35% new or copied posts mixed into a meme rally, 18 of 20 rallies were flagged again.
2. **No synthetic pump had a press release.** One wire story before the ramp took caught pumps from 20 of 20 to 0 of
   20, because the news rows take a 75 point pump down to 40.
3. **Most negatives were easy.** 80 of the 140 normal days never reach the flag level on market terms alone. On the 40
   that do, half were flagged. And with 20 episodes per scenario, a rate like 17 of 20 means anything from 64% to 95%.

### What was tested

- **Three stress scenarios** were added to the replay (`-Dbench.stress=true`, see docs/ml/detection-benchmark.md): a
  pump with its own wire story (PUMP_PRESS), a meme rally with 10 to 50% of its posts from new accounts with copied
  hype (MEME_MESSY), and a news move that gives back part of its gain (NEWS_FADE).
- **Fixes were tuned on seed 1 only** (the original 200 episodes plus 60 stress episodes), then scored once on seeds
  2, 3 and 4 (260 episodes each). Seed 4 also makes the stress cases harder: messier meme rallies (30 to 60% copied
  posts), press-release pumps that give back less (40 to 80%), and news moves that fade more (30 to 80%).
- A pump counts as caught if any window from its start to the end of its event (which runs past the price peak)
  reaches 60, so a flag after the top still counts as caught. The lead times below show when.

### Fixes tried

| Version | What changes |
| --- | --- |
| PR 146 as first pushed | organic crowd only when at most 10% of the hour's chatter is pump-marked; new-account and copied-post rows at 0.3 / 0.6 |
| **Shipped now** | organic crowd counts ordinary posters whatever the share; new-account and copied-post rows at 0.5 / 0.8 |
| + pump-and-dump shape, 20% / 50% (opt-in `pipeline.dump-shape`) | once the last hour ran up 20% and gave back half, news and filings stop lowering the score |
| + pump-and-dump shape, 30% / 60% | the same with a 30% run-up and 60% give-back |
| + pump-and-dump shape, 8-K still counts | the 20% / 50% version, but an 8-K filing still lowers the score |

### Results on fresh seeds (2 to 4 pooled, 95% intervals)

| Version | Pumps caught | Normal days flagged | Pump-like normal days flagged |
| --- | --- | --- | --- |
| PR 146 as first pushed | 179/240 (69-80%) | 122/540 (19-26%) | 108/276 (34-45%) |
| **Shipped now** | **179/240 (69-80%)** | **83/540 (13-19%)** | 77/276 (23-33%) |
| + pump-and-dump shape, 20% / 50% | 208/240 (82-90%) | 120/540 (19-26%) | 114/276 (36-47%) |
| + pump-and-dump shape, 30% / 60% | 201/240 (79-88%) | 102/540 (16-22%) | 96/276 (29-41%) |
| + pump-and-dump shape, 8-K still counts | 208/240 (82-90%) | 97/540 (15-21%) | 91/276 (28-39%) |

"Normal days" include the 60 news moves with the feeds off, which every version flags (59 of 60). Without them, the
shipped rules flag 24 of 480 normal days (3-7%), against 63 of 480 (10-16%) for PR 146 as first pushed. "Pump-like"
normal days are the ones that reach the flag level on market terms alone.

Per seed, the shipped rules caught 61, 58, 61 and 60 of 80 pumps (seed 1, then 2 to 4) and flagged 24, 24, 27 and 32
of 180 normal days, so the tuning seed was not better than the fresh ones.

### By scenario (fresh seeds pooled)

| Scenario | PR 146 as first pushed | Shipped now | + dump shape 20% / 50% | + dump shape 30% / 60% |
| --- | --- | --- | --- | --- |
| Fast pump (caught) | 60/60 | 60/60 | 60/60 | 60/60 |
| Slow pump (caught) | 53/60 (78-94%) | 53/60 | 53/60 | 53/60 |
| Social pump (caught) | 60/60 | 60/60 | 60/60 | 60/60 |
| Pump with press release (caught) | 6/60 (5-20%) | 6/60 | 35/60 (46-70%) | 28/60 (35-59%) |
| Meme rally (flagged) | 3/60 (2-14%) | 3/60 | 3/60 | 3/60 |
| Messy meme rally (flagged) | 60/60 | 21/60 (24-48%) | 21/60 | 21/60 |
| News move that fades (flagged) | 0/60 | 0/60 | 37/60 (49-73%) | 19/60 (21-44%) |
| News move, feeds on (flagged) | 0/60 | 0/60 | 0/60 | 0/60 |
| News move, feeds off (flagged) | 59/60 | 59/60 | 59/60 | 59/60 |
| Earnings gap, volatile day, thin prints, quiet day (flagged) | 0/240 | 0/240 | 0/240 | 0/240 |

### What this means

- **The messy meme fix holds up.** Counting ordinary posters whatever the share, and raising the new-account and
  copied-post rows to half the posts, took messy meme flags from 60 of 60 to 21 of 60 on fresh data and missed no
  extra pump. It is on.
- **Press-release pumps are the open gap.** By default only 6 of 60 are caught. The pump-and-dump shape catches up to
  35 of 60, but every pump it adds is flagged after the top (a median 17 to 27 minutes after the peak, depending on
  the seed), and it flags 37 of 60 news moves that fade. Those numbers trade about one false flag for each extra
  catch, so it ships as a setting, `pipeline.dump-shape`, off by default. Turn it on if a late warning on a
  press-release pump is worth more to you than the extra news false flags.
- **The 8-K version looks best but is partly an artifact.** Synthetic press-release pumps never file an 8-K, while the
  fading news moves do, so letting 8-Ks still count separates them by construction, the same trap as the first
  organic crowd rule. It is not shipped.
- **Lead time** for the other pumps on fresh seeds: fast pumps about 24 to 30 minutes before the peak, slow pumps
  about 49 to 61 minutes before, social pumps 18 to 26 minutes before.
- **Still synthetic.** Every number here comes from the project's own generator, including the stress cases. Real bars and
  labeled real episodes are the only way to know the real rates.

### Reproduce

```
# tuning seed, then a fresh one (about 23 minutes each on 4 CPUs)
mvn -B -q -pl pipeline -am test -Dtest=DetectionBenchmarkTest -Dsurefire.failIfNoSpecifiedTests=false \
  -Dbench.out=$PWD/held-s2.csv -Dbench.stress=true -Dbench.perKind=20 -Dbench.seed=2 "-DargLine=-Xmx11g"
# harder stress cases
  ... -Dbench.seed=4 -Dbench.memeMess=0.3,0.6 -Dbench.pressGiveBack=0.4,0.8 -Dbench.newsGiveBack=0.3,0.8
# replay with the pump-and-dump shape on: add -Dbench.dumpShape=true; with stale news on: -Dbench.staleNews=true
# longer news moves: -Dbench.newsRamp=2,60
cd ml && python -m pumpml replay-bench --data ../held-s2.csv --out held-s2.json
```

## What was built

| Change | PR | What it does | Tested by |
| --- | --- | --- | --- |
| Baseline fix | #145 | Zero baselines count as unknown | `FeatureStageTest` |
| Replay benchmark | #145 | Real topology replay plus `pumpml replay-bench` | `DetectionBenchmarkTest`, `test_replay_bench.py` |
| 30 minute view | #145 | rules-v1 also scores the last 30 minutes of the market | `RuleScorerTest`, parity in the bench |
| SEC filings on by default | #145 | Filings feed starts once `SEC_USER_AGENT` is set | `SourceRegistryTest`, `CoreWiringTest` |
| 60 minute view | follow-up | Adds the last hour to the views | `LongViewTest`, `RuleScorerTest` |
| Promo score | follow-up | Optional local promo model scores Bluesky posts; `promoShare` and a +10 rule | `PromoModelTest` (Java matches Python to 1e-9), `BlueskyConnectorTest`, `MentionExtractorTest` |
| Cross-ticker campaigns | follow-up | Counts the other tickers each author pushed in 24 h; `campaignShare` and +5 / +10 rules | `MentionExtractorTest`, `AggTest` |
| Organic crowd | follow-up | 5 or more organic mentions in the last hour take 65 points off, whatever share of the chatter is pump-marked | `LongViewTest`, `RuleScorerTest`, `FeatureStageTest`, `test_replay_bench.py`, parity in the bench |
| Stricter promo shares | follow-up | New-account and copied-post rows start at 0.5 and 0.8 of the window's posts (were 0.3 and 0.6) | `RuleScorerTest`, `test_rule_table_matches_docs` |
| Pump-and-dump shape | follow-up | Opt-in `pipeline.dump-shape`: once the last hour ran up 20% and gave half back, news and filings stop lowering the score | `LongViewTest`, `RuleScorerTest`, `test_replay_bench.py` |
| Stress scenarios | follow-up | `-Dbench.stress=true` adds press-release pumps, messy meme rallies and fading news moves | the replays in this file |
| Flag outcomes | follow-up | New `flag-outcomes` topic: price at 1 h, 1 day and 5 days after a flag, and whether it fell 25% from its high | `OutcomeStageTest` |
| Minute-bar recorder | follow-up | `pumpml bars-fetch` and `bars-bench` for the labeled episodes, run on your machine | `test_bars.py` (fake Alpaca, synthetic bars) |
| SEC suspensions | follow-up | `pumpml suspensions` lists new suspension orders for label review | `test_suspensions.py` (fixture feed) |

## Market signals (follow-up)

Separate from pump flags, the pipeline now raises market signals: `hype` for meme rallies (a crowd of ordinary
accounts plus a 10% hour), `unusual-volume`, `block-trade`, run-ups over a day, a week and a month, and
`unusual-options` from Alpaca option data (free feed, 15 minutes delayed). Signals never change a score or a flag. On
fresh seeds 2 to 4, hype fired on 58 of 60 meme rallies and on none of the other 330 episodes. Unusual volume and day
run-ups fire on nearly every big move, pumps and news alike. Details, thresholds and limits are in
[market-signals.md](market-signals.md).

## Public data check (follow-up)

The only public labeled pump data with real prices that the cloud machine could reach was a set of 317 Telegram crypto
pumps on Binance (La Morgia et al. 2020, MIT). Trained on 2018 and 2019 and scored on 124 pumps from 2020 and 2021, a
price + volume rule caught 113 within a minute of the start at about 0.4 false alarm episodes per coin-day, and a
random forest or LightGBM caught 120 (+5.6 points, 95% interval 0.8 to 11.3). Adding rush orders (many buys in the same
instant) to the rule caught 117, and no learned model beat that rule by more than noise. So the real-data check does not
support replacing rules-v1 with LightGBM; it points to a buy-burst input as the thing to test on real stock trades. It
says nothing about stock pumps that come with press releases. Details, the dataset survey and the negative results are
in [public-datasets.md](public-datasets.md).

## Buy bursts (follow-up)

The pipeline now counts trade bursts (milliseconds with two or more prints) and compares each window with the hour
before. An opt-in rule, `pipeline.buy-bursts`, adds up to 20 points while the price is up. It is off by default
because it is untested on stocks: the synthetic replay cannot exercise it (one print per 15 second slot, so zero bursts
in all 47,666 windows of a check replay, and identical results with it on and off), and stock trades need your Alpaca
keys. `pumpml trades-fetch` and `trades-bench` run the test on your machine; how to run them and how to read the
result is in [buy-bursts.md](buy-bursts.md).

## Stale news and a faster feature stage (follow-up)

Two changes, both measured on data reachable from the cloud machine.

**Stale news (opt-in, `pipeline.stale-news`).** Pumps with their own press release were the weakest scenario: the news
rows take 35 points off for the whole day, so a pump that climbs 20 minutes after its wire story stays under the
level. With the setting on, a 5, 30 or 60 minute view that began 20 or more minutes after the latest story stops
counting the news rows (docs/ml/rule-scorer.md). The 20 minutes was picked on seed 1 from 10, 15, 20, 30 and 45, then
scored once on seeds 5 and 6 (default settings) and seed 7 (harder: messier meme rallies, smaller dumps, and news moves
that take 2 to 60 minutes to peak instead of 2 to 20, from the new `bench.newsRamp` knob). 95% intervals in brackets.

| Seeds 5 and 6 pooled | Shipped | Stale news | Dump shape |
| --- | --- | --- | --- |
| Press-release pumps caught | 11/40 (16-43%) | 32/40 (65-90%) | 23/40 (42-71%) |
| ... of those, before the peak | 11 | 28 | 11 |
| All pumps caught | 126/160 | 147/160 | 138/160 |
| News moves flagged | 0/40 | 3/40 | 0/40 |
| Fading news moves flagged | 0/40 | 1/40 | 20/40 |
| Normal days flagged, feeds on | 16/320 (3-8%) | 20/320 (4-9%) | 36/320 |

| Seed 7, harder | Shipped | Stale news | Dump shape |
| --- | --- | --- | --- |
| Press-release pumps caught | 4/20 | 15/20 | 11/20 |
| News moves flagged | 0/20 | 12/20 | 0/20 |
| Fading news moves flagged | 0/20 | 7/20 | 11/20 |
| Normal days flagged, feeds on | 12/160 | 31/160 | 23/160 |

So it catches most press-release pumps before the top, at little cost while news moves finish within 20 minutes. When
news moves keep climbing for up to an hour, it flags more than half of them. How long real stocks keep rising after
real news is the open question, which is why it stays off. Watch the flag outcomes on real data, or count how often
news-driven moves on your watchlist are still rising 20 minutes after the story, before turning it on
(`pumpml news-bench`, [stale-news.md](stale-news.md)).

Ideas that did not make it: counting organic posters by overlap instead of by multiplying shares (messy meme false
flags 4 to 3 of 20 on seed 1) and letting promotional chatter cancel the news rows (press pumps 4 to 6 of 20). Both
moved too little to be worth a rule fitted to the generator.

**Faster feature stage.** The feature stage reads its 15 second pane and writes it back on every trade, and merges each
closed pane into 144 windows, all stored as JSON. It now stores them in a binary format (`AggSerde`) that still reads
the old JSON. Timing just that state work on one ticker (`FeatureStagePerfTest`): 6,300 to 17,300 trades per second at
400 trades per pane, and 930 to 2,800 at 50 per pane, about 3 times faster. Replays with the old and new format gave
byte-identical output. The replay's own run time did not change (6 minutes either way), because the test harness spends
its time flushing RocksDB after every record, so the gain shows up in a live pipeline's CPU, not in the benchmark.

## Limits

- **Synthetic data.** The scenarios are scripted, so the numbers show how the scorers behave on those shapes, not how
  they do on real markets. The learned models in particular fit the generator.
- **No real prices from the cloud machine.** Yahoo, Stooq and sec.gov were blocked there. The real-data checks now
  run on any computer without keys, from Yahoo Finance ([keyless-data.md](keyless-data.md)).
- **OTC stocks.** Most SEC pump cases are OTC tickers, and Alpaca's data covers US-listed stocks only. OTC prices need
  a paid feed, so that part was not built.
- **The promo model** was trained on crypto pump-group chat, not stock posts. Treat `promoShare` as a weak signal until
  it is checked on stock posts. It is off unless you point the connector at a model file.
- **The SEC suspensions feed address** could not be opened from the cloud machine. Check it in a browser first.
- **The organic crowd rule is a trade-off.** A pump that draws 5 or more ordinary posters in an hour, or is
  coordinated off the platform while ordinary accounts talk about it, is held under the flag level while that chatter
  lasts. The replay's pumps have no ordinary posters at all, which is why the rule separates them perfectly there;
  that split is a property of the generator, not evidence about real pumps. Watch the flag outcomes topic for missed
  dumps once it runs on real data.
- **Press-release pumps are mostly missed by default** (6 of 60 on fresh seeds, 11 of 40 on later ones). The opt-in
  stale-news setting catches most of them before the top, but flags news moves that keep rising for more than 20
  minutes; the opt-in pump-and-dump shape catches fewer, after the top, and flags news moves that fade.
- **Small samples.** 20 episodes per scenario per seed means a rate like 17 of 20 is somewhere between 64% and 95%.
  The fresh-seed tables pool three seeds and give 95% intervals.
- **The promo and campaign rules** add points that were not measured on the replay, because the synthetic posts have
  no text and no cross-ticker authors. Their values (+10, +5 / +10) are starting points.

## Next steps (on your computer)

1. Run the real-data checks, no keys needed (Yahoo Finance, see [keyless-data.md](keyless-data.md)):
   `pip install -r requirements-yahoo.txt`, then `python -m pumpml real-fetch` and `python -m pumpml real-bench`
2. List new SEC suspension cases for the label set: `python -m pumpml suspensions`
3. Try the promo feature: `python -m pumpml promo-train --data <chat_data folder> --tfidf`, then set
   `BLUESKY_PROMO_MODEL` to the model.json it writes.
4. Once the label set has 20 real episodes per class, compare LightGBM with rules-v1 on them before shipping it.
5. Optional, needs Alpaca keys: test the buy-burst input on real trades with `python -m pumpml trades-fetch` then
   `python -m pumpml trades-bench --out data/trades/report.json` (see [buy-bursts.md](buy-bursts.md)).
6. Before turning on `pipeline.stale-news`, check what it costs on real news (no keys): `python -m pumpml news-fetch`
   then `python -m pumpml news-bench --out data/news/report.json` (see [stale-news.md](stale-news.md)).

## Reproduce

```
mvn -pl pipeline -am test -Dtest=DetectionBenchmarkTest -Dsurefire.failIfNoSpecifiedTests=false \
  -Dbench.out=$PWD/replay.csv -Dbench.perKind=20 -Dbench.seed=1
cd ml && python -m pumpml replay-bench --data ../replay.csv --out replay-report.json
```


## False flags

On the tuning seed, before the organic crowd rule, all of the 29% false-flag rate came from two scenarios:

- **Meme rallies (20 of 40 false flags):** fixed by the organic crowd rule, now 0%.
- **News moves with the feeds off (the other 20):** on price and volume alone these look like pumps at flag time, and
  no rule in the table can tell them apart without a news or filing feed. With the feeds on, which is now the default
  once `SEC_USER_AGENT` is set, they are never flagged. Keep the feeds on.

So on the tuning seed the rules flag 14% of normal days with the feeds off and 0% with them on, and still catch 95% of
pumps. On fresh seeds with the stress scenarios added, meme rallies with some copied hype are most of the false flags
left (21 of 60 messy rallies, 3 of 60 clean ones); see "Independent check and fresh seeds".
A first try that only took 20 to 40 points off for an hour of organic chatter left most meme rallies flagged, because
the chatter's own points and strong market terms added up to more than 100; 65 points is enough to keep any move that
only ordinary accounts talk about under the flag level.
