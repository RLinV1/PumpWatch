# Public pump-and-dump data: what was usable and what it showed

December 2026. Stacked on #147. Goal: find labeled pump-and-dump data online, train on it, and check on held-out real
events whether a learned model detects pumps better than rules.

## Short answer

- **One public dataset was usable from the cloud machine:** 317 Telegram-coordinated crypto pumps on Binance from
  2018 to 2021, with real trade features and the start of each pump marked by the authors (La Morgia et al., ICCCN
  2020, MIT licence). It has real prices but no posts or news, and it is crypto, not US stocks.
- **On 124 held-out pumps from 2020 and 2021** (trained on 193 pumps from 2018 and 2019), a price + volume rule like
  the market half of rules-v1 caught 113 within a minute of the start at about 0.4 false alarm episodes per coin-day.
  A random forest or LightGBM caught 120. That is 5.6 points more (95% interval 0.8 to 11.3) on 25 second chunks, and
  not a clear gain on 15 or 5 second chunks.
- **The gain comes from one input, not from the model.** Adding "rush orders" (many buy orders landing in the same
  instant) to the rule caught 117, and no learned model beat that rule by more than noise. The rush-order count alone
  caught 119.
- **So this does not justify shipping LightGBM in place of rules-v1.** The open question it leaves for PumpWatch is
  whether a burst-of-buys input from the Alpaca trade stream helps on stocks. That needs real stock trades, which are
  only on your machine.
- Real stock pump labels with prices were not reachable here: sec.gov, FINRA, Yahoo, Stooq, Kaggle and Binance were
  all blocked from the cloud machine, as before.

## Datasets looked at

| Dataset | What it has | Licence | Reachable here | Used |
| --- | --- | --- | --- | --- |
| La Morgia et al. 2020, SystemsLab-Sapienza/pump-and-dump-dataset | 1,109 Telegram pump calls; labeled trade features for 317 Binance pumps (5, 15 and 25 second chunks, a day each side) | MIT | Yes (GitHub raw files) | **Yes** |
| Hugging Face Go3x3 and reb999 `pump_and_dump_dataset` | two zip files (97 MB), no description; same files in both | MIT tag, unknown origin | No: file host blocked | No |
| Hu et al. 2023 (SIGMOD), Bayi-Hu/Pump-and-Dump-Detection-on-Cryptocurrency | 1,335 pump calls with channel, coin and time (2019 to 2022) | No licence file | Yes | No: no prices, and no licence to reuse |
| Xu and Livshits 2019 (USENIX Security), xujiahuayz/pumpdump | pump list from PumpOlymp | not checked | Yes | No: no prices |
| NatSD, Reibel 2024, DRiXD/autoencoder_pd_detection (checked Dec 30) | 324 organic one-minute spikes and drawdowns on BTC, ETH, XRP (2020 to 2023), same chunk features | MIT | Yes (GitHub) | **Yes**, as hard negatives: [natural-spikes.md](natural-spikes.md) |
| SuuTTT/crosspump, Solid-Sea/pump-gold-dataset, Derposoft, hnghiem-nlp, xujiahuayz (checked Dec 30) | loaders for other sets, pump.fun token summaries, copies of La Morgia | none or unclear | Yes | No: no licence, or no time series |
| PumpSense (icbc_2026_reproducibility) | crypto pump-group chat | MIT | Yes | Already used for the promo model |
| Binance public trades and klines | raw trades to rebuild the features | free | No: blocked | No |
| SEC litigation releases and suspensions, FINRA OTC data, Yahoo, Stooq, Kaggle | stock labels and prices | public | No: blocked | Stock labels already in `data/labels/episodes.csv` |

## How it was measured

`python -m pumpml crypto-fetch` downloads the labeled features (17 MB) into the gitignored `ml/data/sapienza`, and
`python -m pumpml crypto-bench` runs the benchmark. The rules below were written into `pumpml/crypto_bench.py` before
any held-out number was read.

- **Split by time.** Pumps that started before 2020 train (193), pumps from 2020 on are held out (124, 241 coin-days of
  trading around them). Ten pumps with no marked start were dropped.
- **Thresholds come from the training pumps only.** Each scorer's alert level is set on out-of-fold training scores
  (folds grouped by pump) to hit a false alarm rate, then used unchanged on the held-out pumps. The main rate is 0.5
  false alarm episodes per coin-day; 0.1 is also reported.
- **Caught** means an alert from 2 minutes before to 1 minute after the marked start. Alerts more than 10 minutes
  before or 1 hour after the start are false alarms, and alerts less than 10 minutes apart count as one episode.
- **Arms**, all given the same chunks:
  - floor: the single feature that did best on the training pumps (it picked the rush-order spread);
  - rule: price + volume, an AND rule that needs both the price change and the volume change in the top slice of
    training chunks (the market half of rules-v1: return and volumeRatio);
  - rule: price + volume + rush orders, the same with rush orders added;
  - random forest with the paper's settings, LightGBM, and LightGBM with time of day.
- Learned models ran on 3 seeds; the table shows seed 0 and the seed range. Intervals are Wilson intervals over held-out
  pumps; differences are paired, resampling pumps.
- **One change after the first run, made on training data only.** The first LightGBM setting (400 trees, 15 leaves)
  overfit: out of fold it caught 157 to 177 of the 193 training pumps depending on the seed, and its held-out results
  swung from 2% to 98% across seeds. A smaller setting (200 trees, 7 leaves, 100 rows per leaf) caught 191 on every
  seed out of fold and was kept. The held-out pumps were not used to choose it. The first run's numbers for the other
  arms were identical, since nothing else changed.

## Results

### Held out, 25 second chunks, 0.5 false alarm episodes per coin-day (main result)

| Scorer | Caught within 1 min | 95% interval | False alarms per coin-day (held out) | PR-AUC |
| --- | --- | --- | --- | --- |
| floor: rush-order spread alone | 119/124 | 91% to 98% | 0.54 | 0.88 |
| rule: price + volume | 113/124 | 85% to 95% | 0.44 | 0.78 |
| rule: price + volume + rush orders | 117/124 | 89% to 97% | 0.41 | 0.85 |
| random forest (paper settings) | 120/124 (all seeds 97%) | 92% to 99% | 0.55 | 0.94 |
| LightGBM | 120/124 (seeds 96% to 97%) | 92% to 99% | 0.54 | 0.93 |
| LightGBM + time of day | 120/124 (seeds 97% to 98%) | 92% to 99% | 0.57 | 0.96 |

For every scorer the median first alert was on the marked start chunk itself (0 seconds), and allowing 5 minutes
instead of 1 added no catches.

Paired differences in pumps caught, held out:

| Compared with | Random forest | LightGBM | LightGBM + time | Rush-order rule |
| --- | --- | --- | --- | --- |
| rule: price + volume | +5.6 points (0.8 to 11.3) | +5.6 (0.8 to 11.3) | +5.6 (0.8 to 11.3) | +3.2 (-0.8 to 8.1) |
| rule: price + volume + rush orders | +2.4 (-0.8 to 6.5) | +2.4 (-0.8 to 6.5) | +2.4 (-0.8 to 6.5) | |

### Other chunk sizes and a stricter alarm budget

| Scorer | 15 s, 0.5/day | 5 s, 0.5/day | 25 s, 0.1/day | 15 s, 0.1/day | 5 s, 0.1/day |
| --- | --- | --- | --- | --- | --- |
| floor: rush-order spread alone | 117 | 114 | 113 | 109 | 75 |
| rule: price + volume | 118 | 116 | 103 | 105 | 108 |
| rule: price + volume + rush orders | 119 | 116 | 104 | 108 | 111 |
| random forest | 121 | 119 | 114 | 112 | 105 |
| LightGBM | 120 | 116 | 114 | 110 | 102 |
| LightGBM + time of day | 123 | 122 | 119 | 119 | 111 |

Pumps caught out of 124. At 15 and 5 seconds the learned models without time of day are within noise of the
price + volume rule (+2.4 points, -0.8 to 5.7, and +2.4, -1.6 to 6.5, for the random forest). The held-out false alarm
rates landed close to the targets (0.4 to 0.8 per coin-day at the 0.5 target), so levels set on 2018 and 2019 carried
over to 2020.

### The paper's protocol

The paper scores a random forest with stratified 5-fold cross-validation over chunks, so chunks from the same pump and
period sit in both training and test. Run here with the same forest:

| Chunks | Paper's protocol: precision / recall / F1 | Time split: precision / recall / F1 |
| --- | --- | --- |
| 25 s | 0.97 / 0.90 / 0.93 | 0.95 / 0.90 / 0.92 |
| 15 s | 0.97 / 0.85 / 0.91 | 0.94 / 0.86 / 0.90 |
| 5 s | 0.95 / 0.74 / 0.83 | 0.93 / 0.68 / 0.79 |

The leak adds little at 25 seconds and about 4 F1 points at 5 seconds. The published numbers mostly hold up.

## Sequence model (Dec 23, 2026)

Question: does a scorer that sees the chunks just before the current one (how much each market input jumped against
its last 20 chunks, and against 1, 2, 4 and 8 chunks back) catch more held-out pumps than the rush-order rule? It is a
class-weighted logistic regression over those 40 inputs, in plain numpy (`SeqLogit` in `crypto_bench.py`). The inputs,
the model and its settings were fixed before any held-out number was read, and thresholds came from out-of-fold
training scores, as for the other arms. 25 second chunks, 124 held-out pumps.

| False alarm target (training) | Sequence model caught | Rush-order rule caught | Difference, 95% interval | Held-out false alarms per coin-day (sequence / rule) |
| --- | --- | --- | --- | --- |
| 0.1 | 109 | 104 | +4.0 points (-3.2 to +10.5) | 0.10 / 0.06 |
| 0.5 | 119 | 117 | +1.6 points (-1.6 to +4.8) | 0.48 / 0.41 |
| 2.0 | 122 | 122 | 0 (-2.4 to +2.4) | 1.89 / 1.71 |

PR-AUC on held-out chunks: 0.90 for the sequence model, 0.85 for the rule. Every interval includes zero, and the
sequence model used a little more of its false alarm budget on the held-out events, so this is the same answer as for
the forest and LightGBM: short-term context does not beat the rule with the right input by more than noise on this set.
It stays a benchmark arm, not a scorer. 124 events is small: a real gain of a few points would need several hundred
more held-out pumps to show.

On shorter chunks it does no better and sometimes much worse, with the same inputs and settings:

| Chunks | Target | Sequence model caught | Difference from the rush-order rule, 95% interval | PR-AUC (sequence / rule) |
| --- | --- | --- | --- | --- |
| 15 s | 0.1 | 108 | 0 (-6.5 to +5.6) | 0.83 / 0.83 |
| 15 s | 0.5 | 118 | -0.8 points (-4.8 to +3.2) | |
| 5 s | 0.1 | 77 | -27.4 points (-36.3 to -18.5) | 0.59 / 0.70 |
| 5 s | 0.5 | 115 | -0.8 points (-5.6 to +4.0) | |

At 5 seconds, 20 chunks of context is under two minutes and the lags mostly measure noise, so at a strict false alarm
budget it misses far more pumps than the rule. That settles it for this set: keep the rule.

## Early warning (Dec 24, 2026)

A separate check asked whether trading in the hour before the start gives a usable warning. It does on about 1 in 5
held-out pumps at one false alarm every two coin-days, which is close to what the start detector already gives when
read early. Details and the negative results are in [early-warning.md](early-warning.md).

Scoring each coin against its own last 6 hours instead of the global scale drifted less but missed more pumps (94
against 104 at the strict budget), so the global scale stays: [self-normalized.md](self-normalized.md).

## Organic spikes (Dec 30, 2026)

A second MIT set, NatSD, gives 324 large organic moves on BTC, ETH and XRP with the same features. Levels set on the
training pumps were applied to them: the price + volume rule alerted on 9 of 52 held-out organic moves, rush orders
alone on 32 of 52 (and on nearly all of them at 15 and 5 seconds), a logistic regression on 43 of 52, and the same
logistic trained with older organic moves as hard negatives on 15 of 52. Rules stay; details in
[natural-spikes.md](natural-spikes.md).

## What it means for PumpWatch

- **Real coordinated pumps are easy on their own trades.** Every scorer caught 90% or more within a minute. These are
  Telegram pumps that move thin coins tens of percent in seconds at an announced time. Stock pumps build over days and
  ride promotion and press releases, which is where PumpWatch struggles (press-release pumps 6 of 60). This data says
  nothing about that gap.
- **Learned models: a small edge, not a reason to switch.** On real data the learned models beat the price + volume
  rule by a few points at best, and not at all once the rule has the right input. The synthetic replay's LightGBM
  lead (98% against 95%) is in the same direction and similarly small. Keep rules-v1 as the default.
- **Time of day is a trap for stocks.** LightGBM with time of day did best because these pumps start on the hour by
  design. Stock pumps have no announced start, so that input would not carry over.
- **Candidate input: buy bursts.** The rush-order count did most of the work. PumpWatch already reads Alpaca trades in
  15 second panes, so a "many prints in the same millisecond at rising prices" input is possible. On stocks, sweeps by
  trading firms also look like that, so it needs checking on real stock trades before it is turned on. It is now in
  the pipeline as an opt-in input, off by default, with a command to test it on your machine; see
  [buy-bursts.md](buy-bursts.md).

## Negative results to keep

- The first LightGBM setting overfit the small number of real pumps and was unstable across seeds. With about 200
  positives, keep learned models small.
- Rush orders alone beat price + volume at 25 seconds but were the worst arm at 5 seconds with a strict alarm budget
  (75 of 124), so no single input is enough at every resolution.
- No public stock pump data with prices was reachable from here.

## Limits

- Crypto, Binance, BTC pairs, 2018 to 2021. Not stocks, not today's market.
- Market data only: the social and news half of PumpWatch is untested here.
- The authors' features are moving statistics of buy trades, not PumpWatch's 5 to 60 minute features, so no PumpWatch
  rule was scored directly; the rules here are analogs.
- The held-out set is 124 pumps around which only a day each side was kept, so false alarm rates are on trading near
  pumps, not on a whole market.

## Next steps (on your computer)

1. Run `python -m pumpml bars-fetch` and `bars-bench` on the stock label set, as listed in pump-detection-findings.md.
2. To test buy bursts on stocks: `python -m pumpml trades-fetch` then `trades-bench`, as in
   [buy-bursts.md](buy-bursts.md).
3. With Binance reachable, the authors' `downloader.py` rebuilds the raw trades, which would let rules-v1's own market
   terms run on these pumps.

## Reproduce

```
cd ml
python -m pumpml crypto-fetch                                   # 17 MB into ml/data/sapienza (gitignored)
python -m pumpml crypto-bench --chunk 25S --out data/crypto-bench-25S.json   # about 3 minutes on 4 CPUs
python -m pumpml crypto-bench --chunk 15S --out data/crypto-bench-15S.json
python -m pumpml crypto-bench --chunk 5S --out data/crypto-bench-5S.json
```

Source: M. La Morgia, A. Mei, F. Sassi, J. Stefa, "Pump and Dumps in the Bitcoin Era: Real Time Detection of
Cryptocurrency Market Manipulations", ICCCN 2020. Data under the MIT licence; it is downloaded, not committed.
