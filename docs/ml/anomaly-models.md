# Label-free anomaly models on real crypto pumps

December 30, 2026. Command: `python -m pumpml anomaly-bench --chunk 25S` (also 15S and 5S). Plain numpy.

## Short answer

- **Question:** can a model that never sees a pump label, trained only to spot unusual trading, find pumps as well as
  the rules, and does it confuse organic spikes with pumps? Reibel (2024) argues for this family (autoencoders trained
  on ordinary trading).
- **No.** A linear autoencoder (PCA reconstruction error) caught 106 of 124 held-out pumps against 117 for the
  rush-order rule, and alerted on 51 of 52 organic moves. A plain isolation forest caught 110 and alerted on 40.
- **"Rising only" is what makes it usable.** Letting the isolation forest alert only when price is rising brought it
  level with the rule on pumps (117 of 124, difference 0.0, 95% interval -3.2 to +3.2 points) and cut organic alerts
  to 18 of 52, still more than the rule's 13. At 15 and 5 seconds it is again level on pumps and worse on organic moves.
- **Nothing changes in PumpWatch.** Rules stay. The one lesson that carries over: an anomaly score needs a direction
  gate. An unusual move is not a pump unless it is a rise, which PumpWatch's rules already require.

## Arms

Settings were fixed before any held-out number was read (docstring of `pumpml/anomaly.py`):

- **PCA reconstruction error:** the 8 market columns standardized on training chunks and clipped to plus or minus 20,
  3 components, score = squared reconstruction error. A linear autoencoder.
- **Isolation forest** (Liu, Ting and Zhou 2008, default settings): 100 trees, 256 chunks per tree, depth limit 8.
- **Isolation forest, rising only:** the same score where avg_price rose, lowest score elsewhere.
- Labels are used only to set the alert level, as in every crypto arm: out-of-fold scores on the 193 training pumps
  (before 2020), levels for 0.1, 0.5 and 2.0 false alarm episodes per coin-day, applied unchanged to the 124 held-out
  pumps and to the NatSD organic moves from 2022 on ([natural-spikes.md](natural-spikes.md)).

## Results, 0.5 false alarms per coin-day

| Scorer | 25 s pumps | 25 s organic | 15 s pumps | 15 s organic | 5 s pumps | 5 s organic |
| --- | --- | --- | --- | --- | --- | --- |
| rule: price + volume | 113 | 9/52 | 118 | 20/58 | 116 | 24/59 |
| rule: price + volume + rush orders | 117 | 13/52 | 119 | 15/58 | 116 | 30/59 |
| PCA reconstruction error | 106 | 51/52 | 101 | 58/58 | 89 | 59/59 |
| isolation forest | 110 | 40/52 | 113 | 56/58 | 107 | 58/59 |
| isolation forest, rising only | 117 | 18/52 | 117 | 28/58 | 117 | 39/59 |

Pumps caught out of 124 (within 1 minute of the start), organic moves alerted out of those from 2022 on.

Held-out pump catches against the rush-order rule, paired, 95% intervals:

| Scorer | 25 s | 15 s | 5 s |
| --- | --- | --- | --- |
| PCA reconstruction error | -8.9 points (-15.3 to -3.2) | -14.5 (-21.8 to -8.1) | -21.8 (-30.6 to -13.7) |
| isolation forest | -5.6 (-9.7 to -2.4) | -4.8 (-9.7 to -0.8) | -7.3 (-12.1 to -2.4) |
| isolation forest, rising only | 0.0 (-3.2 to +3.2) | -1.6 (-5.6 to +2.4) | +0.8 (-3.2 to +4.8) |

Held-out false alarm rates on pump days were 0.84 to 0.91 per coin-day for PCA error (above the 0.5 target, so levels
set on 2018 and 2019 did not carry over) and 0.30 to 0.68 for the isolation forests. At the strict level (0.1 per
coin-day, 25 seconds) the rising-only forest caught 100 pumps with 7 organic alerts, against 104 and 7 for the rule.

## Limits

- Crypto pumps on thin BTC pairs, organic moves on BTC, ETH and XRP. The same limits as the other crypto benchmarks.
- One seed for the isolation forest. Its trees are random, but with 100 trees the score barely moves between seeds.
- These are stand-ins for the autoencoder family, not Reibel's trained networks, which need TensorFlow and their
  weights.

## Reproduce

```
cd ml
python -m pumpml crypto-fetch
python -m pumpml natsd-fetch          # optional: adds the organic-move column
python -m pumpml anomaly-bench --chunk 25S --out data/anomaly-25S.json   # about 15 seconds
```
