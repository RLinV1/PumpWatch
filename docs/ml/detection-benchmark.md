# Detection benchmark (synthetic replay)

This page measures how well each scorer separates pumps from ordinary volatile moves.
The numbers come from **synthetic** tapes, because no real minute bars were reachable
where the benchmark was run. Read them as a test of the detector logic, not as real-world
precision and recall.

## How to reproduce

```bash
# 1. Replay scenarios through the real Kafka Streams topology (TopologyTestDriver)
mvn -B -q -pl pipeline -am test -Dtest=DetectionBenchmarkTest \
  -Dbench.out=/tmp/replay.csv -Dbench.perKind=20 -Dbench.seed=1 -Dbench.threads=4

# 2. Score the replay with every rule scorer and learned model
cd ml && uv run python -m pumpml replay-bench --data /tmp/replay.csv --out /tmp/report.json
```

`DetectionBenchmarkTest` is skipped unless `-Dbench.out` is set, so `mvn verify` stays fast.
`-Dbench.kinds=PUMP_SLOW,MEME_HYPE` replays a subset with the same tapes as the full run.

## Scenarios

`MarketScenarios` builds a two-day tape per ticker: a 90 minute history day and a
300 minute event day, about 4 trades a minute with noisy sizes.

| Scenario | Label | What happens |
| --- | --- | --- |
| PUMP_FAST | pump | +30% to +150% over 10–45 min on 10–60x volume, then collapses |
| PUMP_SLOW | pump | +15% to +60% over 60–150 min on 4–15x volume |
| PUMP_SOCIAL | pump | a fast pump with a burst of posts from new accounts first |
| NEWS_MOVER | normal | a big move 1–5 min after an 8-K or news item, feeds on |
| NEWS_MOVER_NO_FEED | normal | the same move with the news and filing feeds off (the live default) |
| MEME_HYPE | normal | a rally with organic chatter from established accounts |
| EARNINGS_GAP | normal | an overnight gap with an earnings catalyst |
| VOLATILE_DAY | normal | a large cap having a choppy day |
| THIN_PRINT | normal | an illiquid name with sticky small prints |
| QUIET | normal | nothing happens |

A pump counts as caught if any window in its event span reaches the flag level.
A normal ticker counts as a false flag if any window on the event day does.
Lead is the first flag's time minus the price peak, in minutes. A negative number means the
flag came before the peak; rules-v1 flags caught pumps a median 22 minutes before the top.

## Results (200 episodes, 238,842 windows, seed 1)

Java and Python rules-v1 scores match on every window (parity 1.000).

| Scorer | Level | Recall | False flags | Precision | PR-AUC |
| --- | --- | --- | --- | --- | --- |
| rules-v1 (5 min, shipped) | 60 | 0.50 | 0.24 | 0.48 | 0.52 |
| anomaly-v1 (z-scores) | 60 | 0.85 | 0.35 | 0.51 | 0.46 |
| rules-v1 on the 30 min window | 60 | 0.80 | 0.29 | 0.55 | 0.51 |
| max(5 min, 30 min) | 60 | 0.80 | 0.29 | 0.55 | 0.52 |
| LightGBM (5-fold by episode) | 5% false flags | 0.98 | 0.05 | 0.89 | 0.99 |
| ExtraTrees (5-fold by episode) | 5% false flags | 0.97 | 0.05 | 0.89 | 0.99 |
| Logistic regression | 5% false flags | 0.47 | 0.05 | 0.80 | 0.79 |

rules-v1 by scenario: fast pumps 0.85 caught, social pumps 0.65, **slow pumps 0.00**.
It never flags news moves when the feeds are on, but flags 65% of them with the feeds off,
and flags every meme rally.

## What this shows

- **Slow pumps never flag under rules-v1.** On market data alone the 5 minute window can
  reach 40 without the price-jump term, below the flag level of 60. A 30 minute view
  catches 40% of slow pumps and every fast and social pump.
- **Catalyst feeds matter more than any model.** Every scorer, learned ones included,
  flags most news moves when the news and filing feeds are off, because on price and
  volume alone they look like pumps.
- **Meme rallies are the hardest negative.** Rules flag all of them; the learned models
  flag 10–25%.
- **anomaly-v1** catches more pumps but flags 40% of thin, illiquid names.

## Limits

- The tapes are synthetic. The learned models partly learn the generator, so their numbers
  are an upper bound, and the 5% false-flag levels were chosen on the same data.
- No real minute bars were used. Replaying the labelled episodes in `data/labels/episodes.csv`
  with recorded Alpaca bars is the next step to get real numbers.

## Mention-baseline fix

`FeatureStage` divided by a zero trailing mention rate when a ticker had an hour of trades
but no posts, so its first post scored as a mention surge of about 1e9 and added 35 points.
It now uses the configured mention baseline in that case, and keeps the volume ratio at 1
when there were posts but no trades. `FeatureStageTest` covers both cases. The replay
scenarios always have posts in the history day, so the table above is the same before and
after the fix; the bug shows on real tickers that trade all day with no chatter.
