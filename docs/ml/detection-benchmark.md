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
| NEWS_MOVER_NO_FEED | normal | the same move with the news and filing feeds off (the live default before the filings feed was turned on) |
| MEME_HYPE | normal | a rally with organic chatter from established accounts |
| EARNINGS_GAP | normal | an overnight gap with an earnings catalyst |
| VOLATILE_DAY | normal | a large cap having a choppy day |
| THIN_PRINT | normal | an illiquid name with sticky small prints |
| QUIET | normal | nothing happens |

### Stress scenarios

`-Dbench.stress=true` adds three harder kinds, written after an independent check found gaps the 10 kinds above
cannot show. They replay after the original kinds, so a seed's original tapes stay the same with or without them.

| Scenario | Label | What happens |
| --- | --- | --- |
| PUMP_PRESS | pump | a pump with its own wire news story from 1 to 3 outlets, 1 to 10 min before the ramp; half also get coordinated posts |
| MEME_MESSY | normal | a meme rally where a share of the posts come from new accounts with copied hype |
| NEWS_FADE | normal | a news move that gives back part of its gain later in the day |

Four knobs set how hard they are, each as `lo,hi` for a uniform draw:

| Property | Default | Meaning |
| --- | --- | --- |
| `bench.pressGiveBack` | `0.5,0.95` | share of the run-up a press-release pump gives back |
| `bench.memeMess` | `0.1,0.5` | share of a messy meme rally's posts from new accounts with copied text |
| `bench.newsGiveBack` | `0.2,0.7` | share of its gain a fading news move gives back |
| `bench.newsRamp` | `2,20` | minutes a news move (with or without feeds, fading or not) takes to reach its peak |

A stress replay of 260 episodes needs about 11 GB of heap:

```bash
mvn -B -q -pl pipeline -am test -Dtest=DetectionBenchmarkTest -Dsurefire.failIfNoSpecifiedTests=false \
  -Dbench.out=/tmp/stress.csv -Dbench.stress=true -Dbench.perKind=20 -Dbench.seed=2 "-DargLine=-Xmx11g"
```

A pump counts as caught if any window in its event span reaches the flag level.
A normal ticker counts as a false flag if any window on the event day does.
Lead is the first flag's time minus the price peak, in minutes. A negative number means the
flag came before the peak; rules-v1 flags caught pumps a median 22 minutes before the top.

## Results (200 episodes, 238,842 windows, seed 1)

The replay runs the shipped rules-v1, which scores each 5 minute window with its own market terms and with the 30
and 60 minute views and keeps the highest score. Java and Python agree on every window: the rules-v1 score matches,
and the 30 and 60 minute view values match to the 6 digits the CSV keeps (parity 1.000 for both).

| Scorer | Level | Recall | False flags | Precision | PR-AUC | Median lead |
| --- | --- | --- | --- | --- | --- | --- |
| rules-v1, 5 min only (shipped before) | 60 | 0.50 | 0.24 | 0.48 | 0.52 | 22 min before peak |
| anomaly-v1 (z-scores), with the organic crowd row | 60 | 0.85 | 0.21 | 0.64 | 0.64 | 28 min before |
| rules-v1, 5 + 30 min | 60 | 0.80 | 0.29 | 0.55 | 0.52 | 24 min before |
| rules-v1, 5 + 30 + 60 min | 60 | 0.95 | 0.29 | 0.59 | 0.53 | 26 min before |
| **rules-v1, 5 + 30 + 60 min + organic crowd (shipped)** | 60 | **0.95** | **0.14** | **0.74** | 0.77 | 26 min before |
| LightGBM (5-fold by episode) | 5% false flags | 0.98 | 0.05 | 0.89 | 0.99 | 25 min before |
| ExtraTrees (5-fold by episode) | 5% false flags | 0.97 | 0.05 | 0.89 | 0.99 | 21 min before |
| Logistic regression | 5% false flags | 0.45 | 0.05 | 0.79 | 0.79 | 35 min before |

By scenario, the 5 minute rules caught fast pumps 0.85, social pumps 0.65 and **slow pumps 0.00**. With the 30
minute view: fast 1.00, social 1.00, slow 0.40; adding the 60 minute view raises slow pumps to 0.85. All three never
flag news moves when the feeds are on, flag every meme rally, and flag news moves with the feeds off (0.65 for 5
minutes only, 1.00 with the longer views).

## What this shows

- **Slow pumps never flagged on 5 minute windows.** On market data alone the 5 minute window can
  reach 40 without the price-jump term, below the flag level of 60. The 30 and 60 minute
  views, now shipped, catch 85% of slow pumps and every fast and social pump.
- **Catalyst feeds matter more than any model.** Every scorer, learned ones included,
  flags most news moves when the news and filing feeds are off, because on price and
  volume alone they look like pumps. The SEC filings feed is now on by default; it starts
  once `SEC_USER_AGENT` is set.
- **Meme rallies were the hardest negative.** Rules flagged all of them until the organic crowd row
  (only established accounts talking, no pump markers in the last hour); with it, none are flagged.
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
