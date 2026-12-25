"""Early warning on public crypto pumps: can a scorer see a coordinated pump coming before it starts?

Same data as crypto_bench (La Morgia et al. 2020, MIT licence): 317 Telegram pumps on Binance with a day of buy-trade
chunks before each one. Pump groups post countdowns ("pump in 1 hour", "30 minutes") and insiders buy early, so trading
may pick up before the marked start. The start detectors in crypto_bench fire on the start chunk itself; this asks
whether a separate detector can fire earlier at a usable false alarm rate.

Protocol, fixed before any held-out number was read:
- Same time split as crypto_bench: events before 2020 train, events from 2020 on are held out.
- Each chunk sees only the past of its own event. Inputs, for windows of 10, 20 and 30 minutes ending at the chunk:
  how many chunks with buy trades landed in the window against the rate over the 6 hours before the window (log ratio,
  one chunk of smoothing on each side), and the window sums of the positive part of avg_volume and avg_rush_order and of
  avg_price (the authors' features are already moving changes, so these sums say how much buying, rushing and price
  drift the window held).
- Warned: an alert from 60 minutes to 2 minutes before the labeled start. Also reported: at least 5 and at least 10
  minutes before the start. False alarm: an alert more than 60 minutes before or more than 60 minutes after the start
  (the authors removed the half hour after each start, so that part has no chunks). Alerts less than 10 minutes apart
  count as one episode, per coin-day observed.
- Thresholds are set on training events only (out-of-fold for the learned arm, folds grouped by event) to hit 0.1, 0.5
  and 2.0 false alarm episodes per coin-day, then applied unchanged to the held-out events. Primary: 0.5.
- Arms: three rank rules (activity alone, activity + buying, activity + price drift), a class-weighted logistic
  regression over all 12 inputs trained to mark chunks in the warning window, and, as the baseline, the start detector
  from crypto_bench (price + volume + rush orders) scored on the same warning window.
"""
import json
from itertools import pairwise
from pathlib import Path

import numpy as np
import pandas as pd

from . import crypto_bench as C

WINDOWS = (600, 1200, 1800)  # seconds
BASE = 6 * 3600  # trailing baseline before each window
WARN = (-3600, -120)  # seconds from the labeled start
WARN_5, WARN_10 = (-3600, -300), (-3600, -600)
EXCLUDE = (-3600, 3600)
MERGE = 600
TARGETS = (0.1, 0.5, 2.0)
PRIMARY = 0.5
RULES = {
    "rule: trading activity (20 min)": ["act_1200"],
    "rule: activity + buying (20 min)": ["act_1200", "vol_1200"],
    "rule: activity + price drift (20 min)": ["act_1200", "ret_1200"],
}
LOGIT = "logistic over 12 window inputs"
START = "start detector: price + volume + rush orders"


def window_features(df: pd.DataFrame) -> pd.DataFrame:
    """Past-only window inputs per chunk. Rows must be sorted by event, then time (crypto_bench.load does this)."""
    n = len(df)
    out = {f"{p}_{w}": np.zeros(n) for w in WINDOWS for p in ("act", "vol", "rush", "ret")}
    ids = df["pump_index"].to_numpy()
    rel = df["rel"].to_numpy(float)
    vol = np.clip(df["avg_volume"].to_numpy(float), 0, None)
    rush = np.clip(df["avg_rush_order"].to_numpy(float), 0, None)
    ret = df["avg_price"].to_numpy(float)
    bounds = np.r_[0, np.flatnonzero(np.diff(ids)) + 1, n]
    for a, b in pairwise(bounds):
        t = rel[a:b]
        idx = np.arange(b - a)
        cv, cr, cp = (np.r_[0.0, np.cumsum(x[a:b])] for x in (vol, rush, ret))
        first = t[0] if len(t) else 0.0
        for w in WINDOWS:
            lo = np.searchsorted(t, t - w, side="right")  # chunks in (t - w, t]
            k = idx - lo + 1
            blo = np.searchsorted(t, t - w - BASE, side="right")  # chunks in (t - w - BASE, t - w]
            kb = lo - blo
            span = np.clip(np.minimum(BASE, t - w - first), 600, BASE)  # seconds of baseline actually observed
            out[f"act_{w}"][a:b] = np.log((k + 1) / w) - np.log((kb + 1) / span)
            out[f"vol_{w}"][a:b] = cv[idx + 1] - cv[lo]
            out[f"rush_{w}"][a:b] = cr[idx + 1] - cr[lo]
            out[f"ret_{w}"][a:b] = cp[idx + 1] - cp[lo]
    return pd.DataFrame(out, index=df.index)


class Warn(C.Events):
    """Events scored against the warning window instead of the start."""

    def __init__(self, df):
        super().__init__(df)
        days = 0.0
        for s in self.slices:
            r = self.rel[s]
            span = r.max() - r.min()
            overlap = max(0.0, min(r.max(), EXCLUDE[1]) - max(r.min(), EXCLUDE[0]))
            days += (span - overlap) / 86400
        self.coin_days = days

    def score(self, s: np.ndarray, thr: float) -> dict:
        alert = s >= thr
        starts = np.array([sl.start for sl in self.slices], dtype=int)
        eid = np.repeat(np.arange(len(starts)), np.diff(np.r_[starts, len(self.ids)]))
        n = len(starts)

        def hit(lo, hi):
            m = alert & (self.rel >= lo) & (self.rel < hi)
            return np.bincount(eid[m], minlength=n) > 0

        m = alert & (self.rel >= WARN[0]) & (self.rel < WARN[1])
        first = np.full(n, np.inf)
        np.minimum.at(first, eid[m], self.rel[m])
        idx = np.flatnonzero(alert & ((self.rel <= EXCLUDE[0]) | (self.rel > EXCLUDE[1])))
        e, t = eid[idx], self.secs[idx]
        fa = int(np.r_[True, (e[1:] != e[:-1]) | (np.diff(t) > MERGE)].sum()) if len(idx) else 0
        return {"caught": hit(*WARN), "late": hit(*WARN_5), "warn10": hit(*WARN_10),
                "delay": np.where(np.isinf(first), np.nan, first),
                "fa_episodes": fa, "fa_per_day": fa / self.coin_days if self.coin_days else 0.0}


def _summary(r, n):
    k = int(r["caught"].sum())
    d = r["delay"][~np.isnan(r["delay"])]
    return {"warned": k, "events": n, "rate": round(k / n, 3) if n else 0.0, "rate_ci": C.wilson(k, n),
            "warned_5min_ahead": int(r["late"].sum()), "warned_10min_ahead": int(r["warn10"].sum()),
            "median_first_warning_min_before": round(-float(np.median(d)) / 60, 1) if len(d) else None,
            "fa_episodes": r["fa_episodes"], "fa_per_day": round(r["fa_per_day"], 3)}


def evaluate_arm(ev_tr, ev_te, s_tr, s_te):
    out = {}
    for tgt in TARGETS:
        thr = C.pick_threshold(ev_tr, s_tr, tgt)
        r_tr, r_te = ev_tr.score(s_tr, thr), ev_te.score(s_te, thr)
        out[str(tgt)] = {"threshold": thr, "train": _summary(r_tr, len(ev_tr.slices)),
                         "test": _summary(r_te, len(ev_te.slices)), "_warned": r_te["caught"].tolist()}
    return out


def warn_label(df):
    return ((df["rel"] >= WARN[0]) & (df["rel"] < WARN[1])).astype(int)


def logit_oof(train, X, y, folds=5):
    f = C.group_folds(train["pump_index"].to_numpy(), folds)
    s = np.zeros(len(train))
    for k in range(folds):
        tr, va = f != k, f == k
        s[va] = C.SeqLogit().fit(X[tr], y[tr]).score(X[va])
    return s


def bench(data_dir=C.DEFAULT_DIR, chunk="25S") -> dict:
    df = C.load(data_dir, chunk)
    train, test = df[df["t0"] < C.SPLIT].reset_index(drop=True), df[df["t0"] >= C.SPLIT].reset_index(drop=True)
    ev_tr, ev_te = Warn(train), Warn(test)
    x_tr, x_te = window_features(train), window_features(test)
    report = {"chunk": chunk, "train_events": len(ev_tr.slices), "test_events": len(ev_te.slices),
              "train_coin_days": round(ev_tr.coin_days, 1), "test_coin_days": round(ev_te.coin_days, 1),
              "warning_window_min": [WARN[0] / 60, WARN[1] / 60], "arms": {}}
    for name, cols in RULES.items():
        sc = C.rank_rule(x_tr, cols)
        report["arms"][name] = evaluate_arm(ev_tr, ev_te, sc(x_tr), sc(x_te))
    y = warn_label(train).to_numpy()
    report["arms"][LOGIT] = evaluate_arm(ev_tr, ev_te, logit_oof(train, x_tr, y), C.SeqLogit().fit(x_tr, y).score(x_te))
    sc = C.rank_rule(train, C.RULES["rule: price + volume + rush orders"])
    report["arms"][START] = evaluate_arm(ev_tr, ev_te, sc(train), sc(test))

    warned = {n: a[str(PRIMARY)]["_warned"] for n, a in report["arms"].items()}
    best_rule = max(RULES, key=lambda n: report["arms"][n][str(PRIMARY)]["train"]["warned"])
    report["best_rule_on_training"] = best_rule
    report["vs_start_detector_at_primary"] = {n: C.paired_diff(w, warned[START]) for n, w in warned.items() if n != START}
    report["logit_vs_best_rule_at_primary"] = C.paired_diff(warned[LOGIT], warned[best_rule])
    for a in report["arms"].values():
        for t in a.values():
            t.pop("_warned")
    return report


def markdown(r: dict) -> str:
    lines = [f"Early warning, {r['chunk']} chunks: {r['test_events']} held-out pumps, {r['test_coin_days']} coin-days.", "",
             "| Scorer | Target | Warned (60 to 2 min before) | 95% interval | 5+ min ahead | 10+ min ahead | Median lead (min) | False alarms per coin-day |",
             "| --- | --- | --- | --- | --- | --- | --- | --- |"]
    for name, a in r["arms"].items():
        for tgt, t in a.items():
            s = t["test"]
            lines.append(f"| {name} | {tgt} | {s['warned']}/{s['events']} | {s['rate_ci'][0]:.0%} to {s['rate_ci'][1]:.0%} "
                         f"| {s['warned_5min_ahead']} | {s['warned_10min_ahead']} | {s['median_first_warning_min_before']} "
                         f"| {s['fa_per_day']} |")
    return "\n".join(lines)


def run(data_dir, chunk, out):
    r = bench(data_dir, chunk)
    Path(out).parent.mkdir(parents=True, exist_ok=True)
    Path(out).write_text(json.dumps(r, indent=2))
    print(markdown(r))
    return r
