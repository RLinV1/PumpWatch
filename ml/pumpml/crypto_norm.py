"""Does scoring each coin against its own recent trading hold up better across years than one global scale?

On the public crypto pumps (crypto_bench), alert levels set on 2018 and 2019 drifted on 2020 and 2021: the early-warning
rules used up to twice their false alarm budget (docs/ml/early-warning.md). One likely cause is that the rules rank each
chunk against all training chunks, so a coin that is busier or calmer than the training coins sits higher or lower on
that scale all day. This tests a self-normalized version of the start rule.

Protocol, fixed before any held-out number was read:
- Same data, split and scoring as crypto_bench: train on pumps before 2020, hold out pumps from 2020 on; levels set on
  training pumps to hit 0.1, 0.5 and 2.0 false alarm episodes per coin-day; caught means an alert from 2 minutes before
  to 1 minute after the start.
- Self-normalized inputs: for avg_price, avg_volume and avg_rush_order, how far the chunk is from the median of the same
  coin's chunks over the previous 6 hours, in units of their median absolute deviation (past only, within the event).
  With fewer than 30 chunks of history the value is 0.
- One change after the first run, disclosed in docs/ml/self-normalized.md: the first version floored the scale at
  1e-6. About half of every input is exactly 0, so the past deviation was often 0 and any non-zero chunk scored as
  extreme; it caught 30 of 193 training pumps (against 168 for the baseline) and 17 of 124 held-out pumps. The scale
  is now floored at the input's typical size on the training chunks (the median of its non-zero absolute values),
  set from training data only. The held-out numbers of the first run had been printed by then.
- Arms: the price + volume + rush-order rule from crypto_bench (global ranks, the baseline); the same AND rule on the
  self-normalized inputs; and the higher of the two scores. Paired differences against the baseline, resampling pumps.
- Primary result: the 0.1 target (the strict budget, where arms differed most in crypto_bench), at 25 second chunks.
"""
import json
from pathlib import Path

import numpy as np
import pandas as pd

from . import crypto_bench as C

COLS = ["avg_price", "avg_volume", "avg_rush_order"]
HISTORY = "6h"
MIN_HISTORY = 30
FLOOR = 1e-6
TARGETS = (0.1, 0.5, 2.0)
PRIMARY = 0.1
BASE = "rule: price + volume + rush orders (global ranks)"
NORM = "rule: same, against the coin's own last 6 hours"
EITHER = "higher of the two"


def scale_floors(train: pd.DataFrame) -> dict:
    """Per input, the median absolute value of its non-zero training chunks: the smallest scale a coin is given."""
    out = {}
    for c in COLS:
        x = np.abs(train[c].to_numpy(float))
        x = x[x != 0]
        out[c] = float(np.median(x)) if len(x) else FLOOR
    return out


def self_normalized(df: pd.DataFrame, floors: dict | None = None) -> pd.DataFrame:
    """Robust z-score of each column against the same event's previous 6 hours (rows sorted by event, then time)."""
    floors = floors or {c: FLOOR for c in COLS}
    out = {}
    for c in COLS:
        z = np.zeros(len(df))
        for _, g in df.groupby("pump_index", sort=False):
            s = pd.Series(g[c].to_numpy(float), index=pd.DatetimeIndex(g["date"]))
            roll = s.rolling(HISTORY, closed="left")
            med = roll.median().to_numpy()
            n = roll.count().to_numpy()
            mad = (s - med).abs()  # deviation of each chunk from its own past median
            # MAD of the past: median of past deviations, approximated by the rolling median of |x - past median|
            past_mad = mad.rolling(HISTORY, closed="left").median().to_numpy()
            val = (s.to_numpy() - med) / np.maximum(np.nan_to_num(past_mad, nan=0.0), floors[c])
            val[(n < MIN_HISTORY) | ~np.isfinite(val)] = 0.0
            z[df.index.get_indexer(g.index)] = val
        out[c] = z
    return pd.DataFrame(out, index=df.index)


def evaluate(ev_tr, ev_te, s_tr, s_te):
    out = {}
    for t in TARGETS:
        thr = C.pick_threshold(ev_tr, s_tr, t)
        r_tr, r_te = ev_tr.score(s_tr, thr), ev_te.score(s_te, thr)
        out[str(t)] = {"threshold": thr, "train": C._summary(r_tr, len(ev_tr.slices)),
                       "test": C._summary(r_te, len(ev_te.slices)), "_caught": r_te["caught"].tolist()}
    return out


def bench(data_dir=C.DEFAULT_DIR, chunk="25S") -> dict:
    df = C.load(data_dir, chunk)
    train, test = df[df["t0"] < C.SPLIT].reset_index(drop=True), df[df["t0"] >= C.SPLIT].reset_index(drop=True)
    ev_tr, ev_te = C.Events(train), C.Events(test)
    floors = scale_floors(train)
    z_tr, z_te = self_normalized(train, floors), self_normalized(test, floors)
    base = C.rank_rule(train, COLS)
    norm = C.rank_rule(z_tr, COLS)
    scores = {BASE: (base(train), base(test)), NORM: (norm(z_tr), norm(z_te))}
    scores[EITHER] = (np.maximum(*[scores[k][0] for k in (BASE, NORM)]), np.maximum(*[scores[k][1] for k in (BASE, NORM)]))
    r = {"chunk": chunk, "scale_floors": floors, "train_events": len(ev_tr.slices), "test_events": len(ev_te.slices),
         "test_coin_days": round(ev_te.coin_days, 1), "arms": {}}
    for name, (s_tr, s_te) in scores.items():
        r["arms"][name] = evaluate(ev_tr, ev_te, s_tr, s_te)
    r["vs_baseline"] = {t: {n: C.paired_diff(r["arms"][n][t]["_caught"], r["arms"][BASE][t]["_caught"])
                            for n in (NORM, EITHER)} for t in map(str, TARGETS)}
    for a in r["arms"].values():
        for t in a.values():
            t.pop("_caught")
    return r


def markdown(r: dict) -> str:
    lines = [f"Self-normalized start rule, {r['chunk']} chunks, {r['test_events']} held-out pumps.", "",
             "| Scorer | Target | Caught | 95% interval | Held-out false alarms per coin-day | vs baseline |",
             "| --- | --- | --- | --- | --- | --- |"]
    for name, a in r["arms"].items():
        for t, x in a.items():
            s = x["test"]
            d = r["vs_baseline"][t].get(name)
            diff = f"{d['diff']:+.1%} ({d['ci'][0]:+.1%} to {d['ci'][1]:+.1%})" if d else ""
            lines.append(f"| {name} | {t} | {s['caught']}/{s['events']} | {s['recall_ci'][0]:.0%} to {s['recall_ci'][1]:.0%} "
                         f"| {s['fa_per_day']} | {diff} |")
    return "\n".join(lines)


def run(data_dir, chunk, out):
    r = bench(data_dir, chunk)
    Path(out).parent.mkdir(parents=True, exist_ok=True)
    Path(out).write_text(json.dumps(r, indent=2))
    print(markdown(r))
    return r
