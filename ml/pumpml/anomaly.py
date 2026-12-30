"""Unsupervised anomaly scorers on the crypto pump benchmark: do they find pumps without labels, and do they confuse
organic spikes with pumps?

Reibel (2024) argues for autoencoders trained on ordinary trading only. Two label-free scorers in plain numpy stand in
for that family, plus one domain gate. All settings were fixed before any held-out number was read:
- PCA reconstruction error: the 8 market columns standardized on training chunks (mean and standard deviation, then
  clipped to +-20, as the logistic arms do), 3 components fit on the training chunks, score = squared error. This is
  a linear autoencoder.
- Isolation forest (Liu, Ting and Zhou 2008, the paper's default settings): 100 trees, 256 chunks per tree, depth
  limit 8, on the same standardized columns. Score = 2 ** (-mean path length / c(256)).
- Isolation forest, rising only: the same score, but chunks whose avg_price did not rise score lowest. Pumps are rises.
Labels are used only to set alert levels, exactly as in crypto_bench: out-of-fold scores on the training pumps (folds
by event), levels for 0.1, 0.5 and 2.0 false alarm episodes per coin-day, applied unchanged to the held-out pumps
(2020 on) and, when NatSD is fetched, to the organic moves.
"""
import json
from pathlib import Path

import numpy as np
import pandas as pd

from . import crypto_bench as cb

N_TREES, SAMPLE, DEPTH = 100, 256, 8
N_COMPONENTS = 3


def _c(n):
    """Average path length of an unsuccessful search in a binary search tree of n points."""
    n = np.asarray(n, float)
    return np.where(n > 2, 2 * (np.log(np.maximum(n - 1, 1)) + 0.5772156649) - 2 * (n - 1) / np.maximum(n, 1),
                    np.where(n == 2, 1.0, 0.0))


class Scaler:
    def fit(self, X: np.ndarray) -> "Scaler":
        self.mu, self.sd = X.mean(axis=0), X.std(axis=0)
        self.sd[self.sd == 0] = 1
        return self

    def __call__(self, X: np.ndarray) -> np.ndarray:
        return np.nan_to_num(np.clip((X - self.mu) / self.sd, -20, 20))


class PCAError:
    def fit(self, X: np.ndarray) -> "PCAError":
        self.scale = Scaler().fit(X)
        Z = self.scale(X)
        self.mean = Z.mean(axis=0)
        _, _, vt = np.linalg.svd(Z - self.mean, full_matrices=False)
        self.v = vt[:N_COMPONENTS].T
        return self

    def score(self, X: np.ndarray) -> np.ndarray:
        Z = self.scale(X) - self.mean
        return ((Z - Z @ self.v @ self.v.T) ** 2).sum(axis=1)


class IsolationForest:
    """Array-backed isolation trees. Each tree is a full binary tree of depth DEPTH stored level by level: node i has
    children 2i+1 and 2i+2. A node that cannot split (one point or all values equal) becomes a leaf."""

    def __init__(self, seed=0):
        self.rng = np.random.default_rng(seed)

    def fit(self, X: np.ndarray) -> "IsolationForest":
        self.scale = Scaler().fit(X)
        Z = self.scale(X)
        n_nodes = 2 ** (DEPTH + 1) - 1
        self.feat = np.full((N_TREES, n_nodes), -1)
        self.thr = np.zeros((N_TREES, n_nodes))
        self.size = np.zeros((N_TREES, n_nodes))  # points in a leaf, for the c(n) correction
        for t in range(N_TREES):
            idx = self.rng.choice(len(Z), size=min(SAMPLE, len(Z)), replace=False)
            stack = [(0, Z[idx], 0)]
            while stack:
                node, pts, depth = stack.pop()
                lo, hi = pts.min(axis=0), pts.max(axis=0)
                can = np.flatnonzero(hi > lo)
                if depth >= DEPTH or len(pts) <= 1 or not len(can):
                    self.size[t, node] = len(pts)
                    continue
                f = int(self.rng.choice(can))
                v = self.rng.uniform(lo[f], hi[f])
                self.feat[t, node], self.thr[t, node] = f, v
                left = pts[:, f] < v
                stack.append((2 * node + 1, pts[left], depth + 1))
                stack.append((2 * node + 2, pts[~left], depth + 1))
        return self

    def score(self, X: np.ndarray) -> np.ndarray:
        Z = self.scale(X)
        rows = np.arange(len(Z))
        total = np.zeros(len(Z))
        for t in range(N_TREES):
            node = np.zeros(len(Z), dtype=int)
            depth = np.zeros(len(Z))
            for _ in range(DEPTH):
                f = self.feat[t, node]
                inner = f >= 0
                if not inner.any():
                    break
                go_right = Z[rows, np.maximum(f, 0)] >= self.thr[t, node]
                node = np.where(inner, 2 * node + 1 + go_right, node)
                depth += inner
            total += depth + _c(self.size[t, node])
        return 2 ** (-(total / N_TREES) / _c(SAMPLE))


def _oof(train: pd.DataFrame, make, folds=5) -> np.ndarray:
    X = train[cb.MARKET].to_numpy(float)
    f = cb.group_folds(train["pump_index"].to_numpy(), folds)
    s = np.zeros(len(train))
    for k in range(folds):
        s[f == k] = make().fit(X[f != k]).score(X[f == k])
    return s


def _rising_only(df: pd.DataFrame, s: np.ndarray) -> np.ndarray:
    return np.where(df["avg_price"].to_numpy() > 0, s, -1.0)


def bench(pump_dir=cb.DEFAULT_DIR, natsd_dir=None, chunk="25S", seed=0) -> dict:
    from . import natsd
    df = cb.load(pump_dir, chunk)
    train, test = df[df["t0"] < cb.SPLIT].reset_index(drop=True), df[df["t0"] >= cb.SPLIT].reset_index(drop=True)
    ev_tr, ev_te = cb.Events(train), cb.Events(test)
    org = None
    natsd_dir = Path(natsd_dir) if natsd_dir else natsd.DEFAULT_DIR
    if (natsd_dir / f"features_{chunk}.csv").exists():
        org = natsd.load(natsd_dir, chunk)
        types = org.groupby("pump_index")["type"].first()
        late = org.groupby("pump_index")["t0"].first() >= natsd.HARD_SPLIT

    X_tr = train[cb.MARKET].to_numpy(float)
    scorers = {}
    for name, cols in cb.RULES.items():
        sc = cb.rank_rule(train, cols)
        scorers[name] = (sc(train), sc(test), sc(org) if org is not None else None)
    pca = PCAError().fit(X_tr)
    scorers["PCA reconstruction error (linear autoencoder)"] = (
        _oof(train, PCAError), pca.score(test[cb.MARKET].to_numpy(float)),
        pca.score(org[cb.MARKET].to_numpy(float)) if org is not None else None)
    iso = IsolationForest(seed).fit(X_tr)
    s_tr = _oof(train, lambda: IsolationForest(seed))
    s_te = iso.score(test[cb.MARKET].to_numpy(float))
    s_org = iso.score(org[cb.MARKET].to_numpy(float)) if org is not None else None
    scorers["isolation forest"] = (s_tr, s_te, s_org)
    scorers["isolation forest, rising only"] = (_rising_only(train, s_tr), _rising_only(test, s_te),
                                                _rising_only(org, s_org) if org is not None else None)

    report = {"chunk": chunk, "train_pumps": len(ev_tr.slices), "test_pumps": len(ev_te.slices),
              "organic_held_out": int(late.sum()) if org is not None else 0, "arms": {}}
    caught = {}
    for name, (a, b, c) in scorers.items():
        arm = {"pr_auc_test_chunks": round(cb.average_precision(test["gt"], b), 3), "targets": {}}
        for tgt in cb.TARGETS:
            thr = cb.pick_threshold(ev_tr, a, tgt)
            r = ev_te.score(b, thr)
            row = {"pumps": cb._summary(r, len(ev_te.slices))}
            if org is not None:
                hit = natsd.alerted(org, c, thr)
                row["organic_held_out"] = natsd._organic_summary(hit[late], types[late])
                row["organic_all"] = natsd._organic_summary(hit, types)
            arm["targets"][str(tgt)] = row
            if tgt == cb.PRIMARY:
                caught[name] = r["caught"]
        report["arms"][name] = arm
    rush = "rule: price + volume + rush orders"
    report["vs_rush_rule_at_primary"] = {n: cb.paired_diff(c, caught[rush]) for n, c in caught.items() if n != rush}
    return report


def markdown(r: dict) -> str:
    p = str(cb.PRIMARY)
    lines = [f"{r['chunk']} chunks, levels set on {r['train_pumps']} training pumps at {p} false alarms per coin-day.", "",
             "| Scorer | Held-out pumps caught | False alarms per coin-day | PR-AUC | Organic from 2022 alerted |",
             "| --- | --- | --- | --- | --- |"]
    for name, a in r["arms"].items():
        t = a["targets"][p]
        o = t.get("organic_held_out")
        organic = f"{o['alerted']}/{o['events']}" if o else "not fetched"
        lines.append(f"| {name} | {t['pumps']['caught']}/{t['pumps']['events']} | {t['pumps']['fa_per_day']} "
                     f"| {a['pr_auc_test_chunks']} | {organic} |")
    return "\n".join(lines)


def run(pump_dir, natsd_dir, chunk, out):
    r = bench(pump_dir, natsd_dir, chunk)
    Path(out).write_text(json.dumps(r, indent=2, default=str))
    print(markdown(r))
    return r
