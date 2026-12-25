# Scoring each coin against its own recent trading (public crypto pumps)

December 2026. Question: would the start rule hold up better across years if each chunk were scored against the same
coin's last 6 hours instead of against all training chunks? Alert levels set on 2018 and 2019 drifted on 2020 and 2021
in the early-warning test ([early-warning.md](early-warning.md)), and a coin that is always busier or calmer than the
training coins sits high or low on a global scale all day.

## Short answer

- **No. Keep the global scale.** On 124 held-out pumps (25 second chunks), the self-normalized rule caught 94 at the
  strict budget against 104 for the current rule (-8.1 points, -12.9 to -4.0), and 109 against 117 at the main budget
  (-6.5 points, -11.3 to -2.4). It was behind on 15 and 5 second chunks too, by 2 to 4 points.
- **It did drift less.** Its held-out false alarm rate stayed under its target (0.04 per coin-day at the 0.1 target,
  against 0.06 for the current rule), so the drift idea was partly right. It paid for that with missed pumps.
- **Taking the higher of the two scores added nothing:** within one pump of the current rule at every budget.
- Nothing changes in the pipeline. `python -m pumpml crypto-norm` keeps the test.

## How it was measured

Code: `ml/pumpml/crypto_norm.py`. Same data, split and scoring as the start benchmark ([public-datasets.md](public-datasets.md)):
193 training pumps before 2020, 124 held out from 2020 on, levels set on the training pumps for 0.1, 0.5 and 2.0 false
alarm episodes per coin-day, caught means an alert from 2 minutes before to 1 minute after the start.

Inputs: for `avg_price`, `avg_volume` and `avg_rush_order`, how far each chunk is from the median of the same coin's
chunks over the previous 6 hours, in units of the median deviation over those 6 hours (past only; 0 until 30 chunks of
history). The rule is the same AND of training ranks as the baseline price + volume + rush-order rule.

**One change after the first run.** The first version floored the scale at 1e-6. About half of each input is exactly
0 (54% to 60% of training chunks), so the past deviation was often 0 and any non-zero chunk scored as extreme. It
caught 30 of 193 training pumps against 168 for the baseline, and 17 of 124 held out. The scale is now floored at the
input's typical size on the training chunks (the median of its non-zero absolute values). That fix was chosen from the
training failure, but the first run's held-out numbers had been printed by then, so this is not a clean single look.
The result points the same way either way.

## Results, held out

| Chunks | Target | Current rule | Self-normalized | Difference, 95% interval | Higher of the two |
| --- | --- | --- | --- | --- | --- |
| 25 s | 0.1 | 104 | 94 | -8.1 points (-12.9 to -4.0) | 103 |
| 25 s | 0.5 | 117 | 109 | -6.5 points (-11.3 to -2.4) | 117 |
| 25 s | 2.0 | 122 | 118 | -3.2 points (-6.5 to -0.8) | 122 |
| 15 s | 0.1 | 108 | 105 | -2.4 points (-5.6 to 0.0) | 108 |
| 15 s | 0.5 | 119 | 114 | -4.0 points (-8.1 to -0.8) | 118 |
| 5 s | 0.1 | 111 | 107 | -3.2 points (-6.5 to -0.8) | 110 |
| 5 s | 0.5 | 116 | 113 | -2.4 points (-5.6 to 0.0) | 116 |

Pumps caught out of 124. Held-out false alarms per coin-day at the 0.1 target: 0.06 current, 0.04 self-normalized
(25 s).

## Negative results to keep

- A pump's chunk stands out on the global scale, not only against its own coin's day: coordinated pumps are large even
  for thin coins, so normalizing per coin throws away part of the signal.
- Zero-inflated inputs need a scale floor from data; a tiny constant floor breaks a robust z-score.

## Reproduce

```
cd ml
python -m pumpml crypto-norm --chunk 25S --out data/crypto-norm-25S.json   # seconds, numpy and pandas only
```
