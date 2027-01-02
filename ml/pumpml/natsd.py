"""Organic price spikes as hard negatives for the crypto pump benchmark (NatSD, Reibel 2024, MIT licence).

Source: github.com/DRiXD/autoencoder_pd_detection, pinned to one commit and checked by SHA-256. 324 natural spikes and
drawdowns on BTC, ETH and XRP against USDT on Binance (September 2020 to August 2023), the largest one-minute moves
the author found with no pump call behind them. Each comes as 5, 15 and 25 second chunks from about 2 minutes before to
2 minutes after the move, with the same features as La Morgia et al. (same code). None of them is a pump, so any alert
on them is a false alarm on a real, sudden, organic move: the case PumpWatch must not confuse with manipulation.

Protocol, fixed before any held-out number was read:
- Pump side as in crypto_bench: La Morgia pumps before 2020 train, pumps from 2020 on are held out, and every alert
  level is set on the training pumps (out-of-fold for learned models) to hit 0.1, 0.5 or 2.0 false alarm episodes per
  coin-day. Those levels are applied unchanged to the organic events.
- An organic event is "alerted" when any of its chunks scores at or above the level. Reported per event type
  (spike or drawdown) and overall.
- New arms: a class-weighted logistic regression on the 8 market columns, and the same model with organic events from
  before 2022 added to training as hard negatives (their total weight is a quarter of the negative half). The hard
  negative arm is judged on organic events from 2022 on, which no model saw, and on the held-out pumps.
"""
import hashlib
import json
import urllib.request
from pathlib import Path

import numpy as np
import pandas as pd

from . import crypto_bench as cb

COMMIT = "fb9ed5097ffb940dfd2d7883345271da2486b280"
SOURCE = f"https://raw.githubusercontent.com/DRiXD/autoencoder_pd_detection/{COMMIT}/"
FILES = {
    "LICENSE": "c0f462abceeb3c1908b04b7537d2513d4e94c19f6510ef13f569725044ba9a6c",
    "data/natural_sd/natural_spikes_drawdowns.csv": "9c2edde7f691c557316d2802b2670e9e13504604cd8fd6d47767a7a25505fcc9",
    "data/natural_sd/features_5S.csv": "d23d478d9894f39bea2bdf50416582858e3e8e972bb395c7cd125608128c322e",
    "data/natural_sd/features_15S.csv": "27cf761b1eec1a5f05e1d112e313ad8788c1263facb6fd7f0e21b0302a62c51b",
    "data/natural_sd/features_25S.csv": "f3a0bd44d3e7eb13c1ac95c5e22f69c53824ad21c144811ccd37a3de90b5b64c",
}
MAX_BYTES = 8 * 1024 * 1024  # the largest file is 1.3 MB
DEFAULT_DIR = Path(__file__).resolve().parents[1] / "data" / "natsd"
HARD_SPLIT = pd.Timestamp("2022-01-01")  # organic events before this may train, events from it on are held out
HARD_SHARE = 0.25  # share of the negative half of the training weight given to hard negatives


def fetch(out_dir=DEFAULT_DIR, opener=urllib.request.urlopen):
    """Download the five files (about 1.7 MB) into the gitignored ml/data/natsd, refusing any that does not match its
    pinned hash."""
    out_dir = Path(out_dir)
    for name, digest in FILES.items():
        with opener(SOURCE + name, timeout=120) as r:
            body = r.read(MAX_BYTES + 1)
        if len(body) > MAX_BYTES:
            raise ValueError(f"{name}: larger than {MAX_BYTES} bytes")
        if hashlib.sha256(body).hexdigest() != digest:
            raise ValueError(f"{name}: SHA-256 does not match the pinned file")
        p = out_dir / Path(name).name
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_bytes(body)
    return out_dir


def load(data_dir=DEFAULT_DIR, chunk="25S") -> pd.DataFrame:
    """One row per chunk, with the event's type (Spike or Drawdown), its one-minute return and its time."""
    data_dir = Path(data_dir)
    df = pd.read_csv(data_dir / f"features_{chunk}.csv", parse_dates=["date"])
    moves = pd.read_csv(data_dir / "natural_spikes_drawdowns.csv", parse_dates=["timestamp"])
    moves["coin"] = moves["symbol"].str.split("/").str[0]
    first = df.groupby("pump_index").agg(t=("date", "min"), coin=("symbol", "first"))
    mid = df.groupby("pump_index")["date"].agg(lambda d: d.min() + (d.max() - d.min()) / 2)
    rows = []
    for idx, ev in first.iterrows():
        cand = moves[moves["coin"] == ev["coin"]]
        gap = (cand["timestamp"] - mid[idx]).abs()
        if len(gap) and gap.min() <= pd.Timedelta(minutes=3):
            m = cand.loc[gap.idxmin()]
            rows.append((idx, m["Type"], float(m["return"]), m["timestamp"]))
    meta = pd.DataFrame(rows, columns=["pump_index", "type", "move_return", "t0"]).set_index("pump_index")
    df = df.join(meta, on="pump_index", how="inner")  # chunks we cannot tie to a listed move are dropped
    df["gt"] = 0
    return df.sort_values(["pump_index", "date"]).reset_index(drop=True)


def alerted(organic: pd.DataFrame, s: np.ndarray, thr: float) -> pd.Series:
    """Per organic event: did any chunk reach the level."""
    return pd.Series(s >= thr, index=organic.index).groupby(organic["pump_index"]).any()


class WeightedLogit(cb.SeqLogit):
    """The benchmark's class-weighted logistic regression with an extra weight per row for hard negatives."""

    def fit(self, X: pd.DataFrame, y, hard=None) -> "WeightedLogit":
        self.mu, self.sd = X.mean(), X.std().replace(0, 1).fillna(1)
        Z = self._z(X)
        y = np.asarray(y, float)
        hard = np.zeros(len(y), bool) if hard is None else np.asarray(hard, bool)
        npos, nneg, nhard = max(y.sum(), 1), max(((y == 0) & ~hard).sum(), 1), hard.sum()
        share = HARD_SHARE if nhard else 0.0
        sw = np.where(y > 0, 0.5 / npos, 0.5 * (1 - share) / nneg)
        if nhard:
            sw[hard] = 0.5 * share / nhard
        sw *= len(y)  # same scale as SeqLogit's weights so the step size and L2 mean the same
        self.w, self.b = np.zeros(Z.shape[1]), 0.0
        for _ in range(self.iters):
            p = 1 / (1 + np.exp(-(Z @ self.w + self.b)))
            g = sw * (p - y)
            self.w -= self.lr * (Z.T @ g / len(y) + self.l2 * self.w / len(y))
            self.b -= self.lr * g.mean()
        return self


def _logit_arm(train, organic_train=None):
    """Out-of-fold training-pump scores and a final model, optionally with hard negatives in every fold."""
    cols = cb.MARKET
    folds = cb.group_folds(train["pump_index"].to_numpy())
    extra_x = organic_train[cols] if organic_train is not None else train[cols].iloc[:0]
    extra_y = np.zeros(len(extra_x))

    def fit(x, y):
        X = pd.concat([x, extra_x], ignore_index=True)
        Y = np.r_[np.asarray(y, float), extra_y]
        hard = np.r_[np.zeros(len(x), bool), np.ones(len(extra_x), bool)]
        return WeightedLogit().fit(X, Y, hard)

    oof = np.zeros(len(train))
    for k in range(folds.max() + 1):
        tr, va = folds != k, folds == k
        oof[va] = fit(train[cols][tr], train["gt"][tr]).score(train[cols][va])
    return oof, fit(train[cols], train["gt"])


def _organic_summary(hit: pd.Series, types: pd.Series) -> dict:
    out = {"alerted": int(hit.sum()), "events": int(len(hit)), "share": round(float(hit.mean()), 3) if len(hit) else 0.0,
           "share_ci": cb.wilson(int(hit.sum()), len(hit))}
    for t in ("Spike", "Drawdown"):
        h = hit[types == t]
        out[t.lower()] = f"{int(h.sum())}/{len(h)}"
    return out


def bench(pump_dir=cb.DEFAULT_DIR, natsd_dir=DEFAULT_DIR, chunk="25S", seeds=(0,)) -> dict:
    df = cb.load(pump_dir, chunk)
    train, test = df[df["t0"] < cb.SPLIT].reset_index(drop=True), df[df["t0"] >= cb.SPLIT].reset_index(drop=True)
    ev_tr, ev_te = cb.Events(train), cb.Events(test)
    org = load(natsd_dir, chunk)
    types = org.groupby("pump_index")["type"].first()
    late = org.groupby("pump_index")["t0"].first() >= HARD_SPLIT
    org_train = org[~org["pump_index"].map(late)].reset_index(drop=True)

    scorers = {}  # name -> (training-pump scores for levels, held-out pump scores, organic scores)
    best, best_k = None, -1
    for c in cb.MARKET:
        sc = cb.rank_rule(train, [c])
        k = ev_tr.score(sc(train), cb.pick_threshold(ev_tr, sc(train), cb.PRIMARY))["caught"].sum()
        if k > best_k:
            best, best_k = c, k
    for name, cols in {f"floor: {best} alone": [best], **cb.RULES}.items():
        sc = cb.rank_rule(train, cols)
        scorers[name] = (sc(train), sc(test), sc(org))
    oof, m = _logit_arm(train)
    scorers["logistic: market columns"] = (oof, m.score(test[cb.MARKET]), m.score(org[cb.MARKET]))
    oof, m = _logit_arm(train, org_train)
    scorers["logistic + organic hard negatives (before 2022)"] = (oof, m.score(test[cb.MARKET]), m.score(org[cb.MARKET]))
    try:
        for name, kind in (("random forest (paper settings)", "rf"), ("LightGBM", "lgbm")):
            s_tr = cb.oof_scores(train, cb.MARKET, kind, seeds[0])
            mdl = cb.make_model(kind, seeds[0]).fit(train[cb.MARKET], train["gt"])
            scorers[name] = (s_tr, mdl.predict_proba(test[cb.MARKET])[:, 1], mdl.predict_proba(org[cb.MARKET])[:, 1])
    except ImportError:  # scikit-learn and LightGBM are optional here; the numpy arms still run
        pass

    report = {"chunk": chunk, "train_pumps": len(ev_tr.slices), "test_pumps": len(ev_te.slices),
              "organic_events": int(len(types)), "organic_held_out": int(late.sum()),
              "organic_types": types.value_counts().to_dict(), "arms": {}}
    caught = {}
    for name, (s_tr, s_te, s_org) in scorers.items():
        arm = {"targets": {}}
        for tgt in cb.TARGETS:
            thr = cb.pick_threshold(ev_tr, s_tr, tgt)
            r_te = ev_te.score(s_te, thr)
            hit = alerted(org, s_org, thr)
            arm["targets"][str(tgt)] = {"pumps": cb._summary(r_te, len(ev_te.slices)),
                                        "organic_all": _organic_summary(hit, types),
                                        "organic_held_out": _organic_summary(hit[late], types[late])}
            if tgt == cb.PRIMARY:
                caught[name] = (r_te["caught"], hit[late].to_numpy())
        report["arms"][name] = arm
    base = "logistic: market columns"
    hn = "logistic + organic hard negatives (before 2022)"
    rush = "rule: price + volume + rush orders"
    # The hard negative arm trained on market data from Sep 2020 to 2021, inside the held-out pump period: only the
    # pumps from 2022 on are a clean paired comparison against the other arms.
    pump_t0 = test.groupby("pump_index")["t0"].first().reindex(ev_te.event_ids)
    clean = (pump_t0 >= HARD_SPLIT).to_numpy()
    report["test_pumps_from_2022"] = int(clean.sum())
    for key, other in (("hard_negatives_vs_plain_at_primary", base), ("hard_negatives_vs_rush_rule_at_primary", rush)):
        report[key] = {"pumps_caught": cb.paired_diff(caught[hn][0], caught[other][0]),
                       "pumps_caught_from_2022": (cb.paired_diff(caught[hn][0][clean], caught[other][0][clean])
                                                   if clean.any() else None),
                       "organic_held_out_alerted": cb.paired_diff(caught[hn][1], caught[other][1])}
    return report


def markdown(r: dict) -> str:
    p = str(cb.PRIMARY)
    lines = [f"{r['chunk']} chunks, levels set on {r['train_pumps']} training pumps at {p} false alarms per coin-day. "
             f"{r['organic_events']} organic moves ({r['organic_held_out']} from 2022 on).", "",
             "| Scorer | Held-out pumps caught | Organic moves alerted (all) | Spikes | Drawdowns | Organic from 2022 |",
             "| --- | --- | --- | --- | --- | --- |"]
    for name, a in r["arms"].items():
        t = a["targets"][p]
        o, h = t["organic_all"], t["organic_held_out"]
        lines.append(f"| {name} | {t['pumps']['caught']}/{t['pumps']['events']} | {o['alerted']}/{o['events']} "
                     f"| {o['spike']} | {o['drawdown']} | {h['alerted']}/{h['events']} |")
    return "\n".join(lines)


def run(pump_dir, natsd_dir, chunk, out):
    r = bench(pump_dir, natsd_dir, chunk)
    Path(out).write_text(json.dumps(r, indent=2, default=str))
    print(markdown(r))
    return r
