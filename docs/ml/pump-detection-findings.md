# PumpWatch pump detection: findings and results

December 2026. Covers two pull requests: #145 (bug fix, replay benchmark, 30 minute view, SEC filings feed on by
default) and the follow-up (60 minute view, promo score, cross-ticker campaigns, flag outcomes, real-data tools).

## Summary

- **Does detection work?** On replayed synthetic markets, the original shipped scorer (rules-v1 on 5 minute windows)
  caught half of the pumps and missed every slow pump. It also flagged every meme-hype day and most news moves when the
  news feed was off.
- **What changed it most:** scoring longer views of the market. Adding the 30 minute view raised recall from 50% to
  80%; adding the 60 minute view on top raised it to 95%. False flags stayed about the same.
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

All on the same 200-episode synthetic replay.

| Scorer | Recall | False flags | Precision | PR-AUC | Median lead |
| --- | --- | --- | --- | --- | --- |
| rules-v1, 5 min only (shipped before) | 50% | 24% | 48% | 0.52 | 22 min before peak |
| anomaly-v1 (z-scores) | 85% | 35% | 51% | 0.46 | 28 min before |
| rules-v1, 5 + 30 min (PR #145) | 80% | 29% | 55% | 0.52 | 24 min before |
| **rules-v1, 5 + 30 + 60 min (follow-up)** | **95%** | **29%** | **59%** | 0.53 | 26 min before |
| LightGBM, level 60 | 98% | 19% | 69% | 0.99 | 32 min before |
| LightGBM, set to 5% false flags | 98% | 5% | 89% | 0.99 | 25 min before |
| Extra trees, set to 5% false flags | 97% | 5% | 89% | 0.99 | 21 min before |
| Logistic regression, set to 5% false flags | 45% | 5% | 79% | 0.79 | 35 min before |

### By scenario

Pump rows show recall; the others show the false-flag rate.

| Scenario | 5 min only | 5 + 30 min | 5 + 30 + 60 min | anomaly-v1 | LightGBM at 5% |
| --- | --- | --- | --- | --- | --- |
| Fast pump (recall) | 85% | 100% | 100% | 100% | 100% |
| Slow pump (recall) | 0% | 40% | 85% | 60% | 95% |
| Social pump (recall) | 65% | 100% | 100% | 95% | 100% |
| Meme hype | 100% | 100% | 100% | 100% | 15% |
| News move, feeds on | 0% | 0% | 0% | 0% | 0% |
| News move, feeds off | 65% | 100% | 100% | 100% | 20% |
| Earnings gap | 0% | 0% | 0% | 0% | 0% |
| Volatile day | 0% | 0% | 0% | 5% | 0% |
| Thin prints | 0% | 0% | 0% | 40% | 0% |
| Quiet day | 0% | 0% | 0% | 0% | 0% |

### What the scenarios show

- **Slow pumps** were invisible to 5 minute windows: the price never rose 5% inside one window, so the price-jump rule
  never fired. The 30 minute view catches 40% of them and the 60 minute view 85%.
- **Meme hype** (lots of chatter and a big move with no promotion) is flagged by every rule table. It looks like a
  pump on every feature the rules read. LightGBM cut it to 15%, which suggests the difference is learnable, and the
  new promo and campaign features are aimed at it.
- **News moves** are handled only when the news and filings feeds are on. Keep them on.
- **Earnings gaps, quiet days, volatile days and thin prints** were never or rarely flagged by rules-v1.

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
| Flag outcomes | follow-up | New `flag-outcomes` topic: price at 1 h, 1 day and 5 days after a flag, and whether it fell 25% from its high | `OutcomeStageTest` |
| Minute-bar recorder | follow-up | `pumpml bars-fetch` and `bars-bench` for the labeled episodes, run on your machine | `test_bars.py` (fake Alpaca, synthetic bars) |
| SEC suspensions | follow-up | `pumpml suspensions` lists new suspension orders for label review | `test_suspensions.py` (fixture feed) |

## Limits

- **Synthetic data.** The scenarios are scripted, so the numbers show how the scorers behave on those shapes, not how
  they do on real markets. The learned models in particular fit the generator.
- **No real prices from the cloud machine.** Yahoo, Stooq and sec.gov were blocked there, and Alpaca needs your keys,
  which stay on your machine.
- **OTC stocks.** Most SEC pump cases are OTC tickers, and Alpaca's data covers US-listed stocks only. OTC prices need
  a paid feed, so that part was not built.
- **The promo model** was trained on crypto pump-group chat, not stock posts. Treat `promoShare` as a weak signal until
  it is checked on stock posts. It is off unless you point the connector at a model file.
- **The SEC suspensions feed address** could not be opened from the cloud machine. Check it in a browser first.
- **The promo and campaign rules** add points that were not measured on the replay, because the synthetic posts have
  no text and no cross-ticker authors. Their values (+10, +5 / +10) are starting points.

## Next steps (on your computer)

1. Record real bars and score them:
   `python -m pumpml bars-fetch` then `python -m pumpml bars-bench --out data/bars/report.json`
2. List new SEC suspension cases for the label set: `python -m pumpml suspensions`
3. Try the promo feature: `python -m pumpml promo-train --data <chat_data folder> --tfidf`, then set
   `BLUESKY_PROMO_MODEL` to the model.json it writes.
4. Once the label set has 20 real episodes per class, compare LightGBM with rules-v1 on them before shipping it.

## Reproduce

```
mvn -pl pipeline -am test -Dtest=DetectionBenchmarkTest -Dsurefire.failIfNoSpecifiedTests=false \
  -Dbench.out=$PWD/replay.csv -Dbench.perKind=20 -Dbench.seed=1
cd ml && python -m pumpml replay-bench --data ../replay.csv --out replay-report.json
```

## False flags: work in progress (paused Dec 13)

All of the 29% false-flag rate comes from two scenarios. Every other normal scenario is at 0%.

- **News moves with the feeds off (20 of 40 false flags).** On price and volume alone these look like pumps at flag
  time. With the filings and news feeds on, which is now the default, they are never flagged. Counted with the feeds
  on, the false-flag rate is 17% (meme rallies only).
- **Meme rallies (the other 20).** Most flagged meme windows hold only 2 to 4 posts, and many flag on market terms
  alone, so a deduction for organic chatter in the last hour (tried offline at 5 to 20 posts and 20 to 40 points)
  removed none of them. The next idea to try is scoring the chatter over the whole run-up, not per window, before
  touching the market terms.

No detection code changed for this yet.
