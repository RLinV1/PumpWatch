# Organic price spikes: do the crypto scorers tell them from pumps?

December 30, 2026. Command: `python -m pumpml natsd-fetch` then `python -m pumpml natsd-bench --chunk 25S` (also 15S and 5S).

## Short answer

- **New dataset:** NatSD (Reibel 2024, MIT licence, github.com/DRiXD/autoencoder_pd_detection, pinned commit
  fb9ed50 and checked by SHA-256). It lists 324 large one-minute moves on BTC, ETH and XRP against USDT on Binance from
  September 2020 to August 2023 that had no pump call behind them (121 spikes up, 203 drawdowns), with the same chunk
  features as the La Morgia pump set, cut from about 2 minutes before to 2 minutes after each move. None is a pump, so
  every alert on one is a false alarm on a real, sudden, organic move.
- **The price + volume rules hold up best.** At the main alert level (0.5 false alarm episodes per coin-day, set on
  the 2018 and 2019 training pumps), the price + volume rule alerted on 9 of the 52 organic moves from 2022 on at 25
  second chunks, and on almost no drawdowns. A learned logistic regression on the same inputs alerted on 43 of 52.
- **Rush orders alone alert on almost every organic move at short chunks**: 58 of 58 at 15 seconds and 58 of 59 at 5
  seconds. On liquid coins, many buy orders landing in the same instant is normal trading. This backs keeping
  PumpWatch's opt-in buy-burst input off until real stock trades are checked, and keeping it inside an AND with price
  and volume.
- **Organic moves as hard negatives fix most of the learned model's problem at 25 seconds** (43 of 52 down to 15 of
  52, a drop of 54 points, 95% interval 38 to 69) with no loss of pumps (121 against 119 of 124). It still does no
  better than the rush-order rule on organic moves (15 against 13 of 52) and much worse at 15 and 5 seconds, so it does
  not replace the rules. Nothing in PumpWatch's defaults changes.

## How it was measured

Fixed before any held-out number was read (the protocol is in the docstring of `pumpml/natsd.py`):

- The pump side is the crypto benchmark's: La Morgia pumps before 2020 train (193), pumps from 2020 on are held out
  (124). Every alert level is set on the training pumps (out-of-fold for learned models) to hit a target rate of false
  alarm episodes per coin-day, then used unchanged.
- An organic move counts as alerted when any of its chunks reaches the level.
- New arms: a class-weighted logistic regression on the 8 market columns, and the same model with the organic moves
  from before 2022 added to training as hard negatives (their total weight is a quarter of the negative half). The
  hard negative arm is judged only on organic moves from 2022 on, which no model saw, and on the held-out pumps.
  Its organic training moves (Sep 2020 to 2021) fall inside the held-out pump period (2020 on), so its paired pump
  comparison is also reported on pumps from 2022 on only (`pumps_caught_from_2022`).
- Random forest and LightGBM arms run too when scikit-learn and LightGBM are installed. The numbers below come from
  the cloud machine, which had neither, so those two arms are not in the tables.

## Results

Held-out pumps caught out of 124, organic moves alerted. "All" includes the moves the hard negative arm trained on,
so for that arm only the 2022 column is a fair test.

### 25 second chunks, 0.5 false alarms per coin-day

| Scorer | Pumps caught | Organic, all (spikes / drawdowns) | Organic from 2022 |
| --- | --- | --- | --- |
| floor: rush-order spread alone | 119 | 141/264 (63/128, 78/136) | 32/52 |
| rule: price + volume | 113 | 48/264 (40/128, 8/136) | 9/52 |
| rule: price + volume + rush orders | 117 | 53/264 (43/128, 10/136) | 13/52 |
| logistic: market columns | 119 | 164/264 (77/128, 87/136) | 43/52 |
| logistic + organic hard negatives | 121 | 68/264 (41/128, 27/136) | 15/52 |

### 15 and 5 second chunks, same level

| Scorer | 15 s pumps | 15 s organic from 2022 | 5 s pumps | 5 s organic from 2022 |
| --- | --- | --- | --- | --- |
| floor: rush-order spread alone | 117 | 58/58 | 114 | 58/59 |
| rule: price + volume | 118 | 20/58 | 116 | 24/59 |
| rule: price + volume + rush orders | 119 | 15/58 | 116 | 30/59 |
| logistic: market columns | 119 | 54/58 | 117 | 57/59 |
| logistic + organic hard negatives | 121 | 38/58 | 120 | 52/59 |

### Paired differences, hard negative arm

| Compared with | Chunks | Pumps caught | Organic from 2022 alerted |
| --- | --- | --- | --- |
| logistic, no hard negatives | 25 s | +1.6 points (-1.6 to +4.8) | -53.8 points (-69.2 to -38.5) |
| logistic, no hard negatives | 15 s | +1.6 (-1.6 to +4.8) | -27.6 (-39.7 to -15.5) |
| logistic, no hard negatives | 5 s | +2.4 (0.0 to +5.6) | -8.5 (-16.9 to 0.0) |
| rule: price + volume + rush orders | 25 s | +3.2 (0.0 to +7.3) | +3.8 (-9.6 to +17.3) |
| rule: price + volume + rush orders | 15 s | +1.6 (0.0 to +4.0) | +39.7 (+25.9 to +53.4) |
| rule: price + volume + rush orders | 5 s | +3.2 (+0.8 to +6.5) | +37.3 (+25.4 to +49.2) |

The hard negative arm also spent more of its false alarm budget on the held-out pump days than it was set to: 0.75
episodes per coin-day at 25 seconds against 0.41 for the rush-order rule. Part of its extra pumps are that budget.

At the strict level (0.1 per coin-day, 25 seconds) the rules alerted on 7 of 52 organic moves and caught 103 to 104
pumps, and the hard negative arm alerted on 8 and caught 115, again with a higher held-out false alarm rate (0.15
against 0.06 for the rush-order rule).

## What it means for PumpWatch

- **AND rules are what keep organic moves out.** A single surge input, or a learned model trained only on pumps and
  quiet trading, reads any sharp move as a pump. Requiring price and volume together cut organic alerts by a factor of
  three to five here, and drawdowns almost never pass because the price term needs a rise.
- **Buy bursts stay off by default.** The crypto rush-order input, PumpWatch's nearest analog, alerts on liquid coins'
  ordinary sharp moves at short chunks. `pipeline.buy-bursts` stays opt-in until `trades-bench` on real stock trades
  says otherwise (rule in [buy-bursts.md](buy-bursts.md)).
- **Any learned model should train on organic moves as negatives.** It is the cheapest large gain measured here. If a
  learned scorer is ever tried on stocks, large news-driven moves (the stale-news check's stories, or the control days
  in `episodes.csv`) should be in its training negatives.

## Limits

- The organic moves are on the three most liquid coins, and the pumps are on thin BTC pairs. Features are percentage
  changes of moving statistics, so scale matters less, but trading on liquid coins looks different. A thin-coin organic
  set would be a better test and is not public.
- Only about 4 minutes around each move are in the set, so this counts alerts on the move, not false alarm rates over
  a day.
- One author chose the moves (the largest one-minute returns with no known pump). The set is small: 52 to 59 held-out
  moves, so differences under about 15 points are within noise.
- Crypto only. Says nothing directly about press-release or promotion pumps on stocks.

## Reproduce

```
cd ml
python -m pumpml crypto-fetch        # La Morgia pumps, 17 MB into ml/data/sapienza
python -m pumpml natsd-fetch         # NatSD, 1.7 MB into ml/data/natsd, hash-checked
python -m pumpml natsd-bench --chunk 25S --out data/natsd-25S.json   # about 25 seconds
python -m pumpml natsd-bench --chunk 15S --out data/natsd-15S.json
python -m pumpml natsd-bench --chunk 5S --out data/natsd-5S.json
```

Source: D. Reibel, "Unmasking Cryptocurrency Pump and Dump Schemes: An Autoencoder Approach for Detection", master
thesis, 2024. Data under the MIT licence; it is downloaded, not committed.
