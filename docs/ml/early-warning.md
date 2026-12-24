# Early warning before a pump starts (public crypto pumps)

December 2026. Question: can a detector see a coordinated pump coming before it starts, from trading alone? Pump
groups post countdowns ("pump in 1 hour", "30 minutes") and insiders buy early, so trading may pick up first. The start
detectors in [public-datasets.md](public-datasets.md) fire on the start chunk itself; this tests a separate early
warning on the same 317 Binance pumps (La Morgia et al. 2020, MIT licence).

## Short answer

- **There is a pre-pump signal, but it is weak.** At about one false alarm every two coin-days, the best early-warning
  rule warned on about 1 in 5 held-out pumps (24 to 27 of 124), most of them 10 or more minutes ahead. At about two false
  alarms a coin-day it reached about 2 in 5 (53 to 56 of 124), with a median lead of about 40 minutes.
- **It is not much better than the start detector read early.** At the same held-out false alarm rate, the existing
  price + volume + rush-order start rule already fires in the hour before 22 of 124 pumps (25 second chunks). The
  window rules add a few pumps on 25 and 15 second chunks and clearly more only on 5 second chunks (23 to 26 against 10).
- **A learned model did not help.** A logistic regression over all 12 window inputs warned on no more pumps than the
  best single rule (paired difference -0.8 points, -6.5 to +4.8).
- **Held-out false alarms ran above target.** Levels set on 2018 and 2019 gave 0.5 to 1.0 false alarms per coin-day on
  2020 and 2021 at the 0.5 target, and the held-out pumps had more pre-pump trading than the training pumps (about 20%
  warned against 9% on training). So the rate is not stable across years.
- **So nothing ships to the pipeline.** A stock version would also fire before ordinary news, at the open and around
  earnings, and this data cannot say how often. It stays a benchmark (`python -m pumpml crypto-warn`).

## How it was measured

Code: `ml/pumpml/early_warning.py`. The protocol below was written into the module before any held-out number was read.

- **Same time split as the start benchmark:** 193 pumps before 2020 train, 124 from 2020 on are held out.
- **Inputs, past only, within each event,** for windows of 10, 20 and 30 minutes ending at each chunk:
  - trading activity: how many chunks with buy trades fell in the window against the rate over the 6 hours before it
    (log ratio, with one chunk of smoothing on each side), since a chunk only exists when there were buys;
  - buying: the window sum of the positive part of `avg_volume`;
  - rush orders: the window sum of the positive part of `avg_rush_order`;
  - price drift: the window sum of `avg_price`.
- **Warned** means an alert from 60 minutes to 2 minutes before the labeled start (the authors say the label can be up
  to 2 minutes early, so the last 2 minutes do not count). 5 and 10 minutes ahead are also reported.
- **False alarm** means an alert more than 60 minutes before or more than 60 minutes after the start. Alerts less than
  10 minutes apart are one episode. Rates are per coin-day observed (236 held-out coin-days at 25 seconds).
- **Thresholds** are set on the training pumps only (out of fold for the logistic regression, folds grouped by pump)
  to hit 0.1, 0.5 and 2.0 false alarm episodes per coin-day, then used unchanged on the held-out pumps.
- **Arms:** three rank rules on the 20 minute window (activity alone, activity + buying, activity + price drift), a
  class-weighted logistic regression over all 12 inputs trained to mark chunks in the warning window, and as the
  baseline the start detector from the start benchmark (price + volume + rush orders) scored on the warning window.

## Results

### Held out, 25 second chunks, thresholds from training

| Scorer | Target | Warned (60 to 2 min before) | 95% interval | 10+ min ahead | Median lead (min) | Held-out false alarms per coin-day |
| --- | --- | --- | --- | --- | --- | --- |
| rule: trading activity | 0.5 | 14/124 | 7% to 18% | 13 | 36 | 0.96 |
| rule: activity + buying | 0.5 | 27/124 | 15% to 30% | 20 | 23 | 0.54 |
| rule: activity + price drift | 0.5 | 32/124 | 19% to 34% | 23 | 28 | 0.83 |
| logistic over 12 window inputs | 0.5 | 26/124 | 15% to 29% | 20 | 24 | 0.61 |
| start detector (price + volume + rush orders) | 0.5 | 19/124 | 10% to 23% | 13 | 17 | 0.37 |
| rule: activity + buying | 0.1 | 12/124 | 6% to 16% | 8 | 18 | 0.20 |
| rule: activity + price drift | 0.1 | 14/124 | 7% to 18% | 13 | 36 | 0.23 |
| start detector | 0.1 | 5/124 | 2% to 9% | 3 | 12 | 0.05 |
| rule: activity + buying | 2.0 | 54/124 | 35% to 52% | 47 | 45 | 1.86 |
| rule: activity + price drift | 2.0 | 56/124 | 37% to 54% | 50 | 43 | 2.61 |
| logistic over 12 window inputs | 2.0 | 53/124 | 34% to 52% | 45 | 40 | 2.36 |
| start detector | 2.0 | 45/124 | 28% to 45% | 33 | 22 | 1.57 |

The rule picked on the training pumps was activity + buying. Against the start detector at the 0.5 target it warned on
6.5 more points of pumps (-0.8 to +13.7), and activity + price drift on 10.5 more (+2.4 to +18.5), but both spent more
of their false alarm budget on the held-out years, so that gap overstates them.

### Same held-out false alarm rate

To compare arms fairly, each arm's level was read off the held-out pumps at the same false alarm rate. These are not
levels anyone could have set in advance; they only line the arms up.

| Chunks | Scorer | Warned at 0.5 per coin-day | Warned at 1.0 per coin-day |
| --- | --- | --- | --- |
| 25 s | rule: activity + buying | 26 | 37 |
| 25 s | rule: activity + price drift | 24 | 36 |
| 25 s | logistic over 12 window inputs | 24 | 37 |
| 25 s | start detector | 22 | 29 |
| 15 s | rule: activity + buying | 25 | 35 |
| 15 s | rule: activity + price drift | 26 | 39 |
| 15 s | start detector | 17 | 27 |
| 5 s | rule: activity + buying | 23 | 33 |
| 5 s | rule: activity + price drift | 26 | 39 |
| 5 s | start detector | 10 | 23 |

Trading activity alone was the weakest arm everywhere (10 to 21 at these rates): more chunks before the start is
common on ordinary days too. What separates the pre-pump hour is buying and price creeping up together with it.

## Also checked: repeat targets

The Telegram call list (1,110 calls, 2017 to 2021) shows that groups come back to the same coins: 40% of the 2020 and
2021 Binance calls were on a coin called on Binance in the previous 90 days, and 23% in the previous 30 days. Without the
full list of coins trading on each exchange there is no base rate to say how much that beats chance, so this is a note,
not a detector. For PumpWatch the matching idea would be to keep a closer watch on tickers that were flagged and then
dumped (the outcome stage already marks those); that needs PumpWatch's own flag history to measure.

## What it means for PumpWatch

- The start detectors remain the right tool for coordinated pumps: on their own trades these pumps are caught within a
  minute 90% of the time or more, and a separate early warning adds a 20 to 40 minute head start on only a small share
  of them at a usable alarm rate.
- On stocks the analog (more prints, buying and a slow price creep before a promotion) is unmeasured. It would collide
  with pre-news and opening activity, so nothing was added to the pipeline.

## Negative results to keep

- Trading activity alone is a poor early signal: it rises before ordinary busy periods too.
- A learned model over the window inputs matched but did not beat the best single rule.
- Alarm rates set on 2018 and 2019 did not hold for 2020 and 2021 (up to twice the target), so any early-warning level
  would need recalibrating on recent data.

## Reproduce

```
cd ml
python -m pumpml crypto-fetch                                    # once, 17 MB into ml/data/sapienza (gitignored)
python -m pumpml crypto-warn --chunk 25S --out data/early-warning-25S.json   # about 20 seconds, numpy and pandas only
python -m pumpml crypto-warn --chunk 15S --out data/early-warning-15S.json
python -m pumpml crypto-warn --chunk 5S --out data/early-warning-5S.json
```
