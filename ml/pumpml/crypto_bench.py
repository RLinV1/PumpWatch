"""Real-event benchmark on public crypto pump-and-dump data (La Morgia et al., ICCCN 2020, MIT licence).

Source: github.com/SystemsLab-Sapienza/pump-and-dump-dataset. 317 Telegram-coordinated pumps on Binance (SYM/BTC pairs,
2018 to 2021), each with the day before and the day after, cut into 5, 15 or 25 second chunks of real buy trades. The
authors marked the one chunk where each pump started (`gt`). The chunk features are moving statistics of buy trades,
so this tests the market half of a detector on real manipulation. It has no posts and no news, and the features are
not the pipeline's (5 to 60 minute windows on US stocks), so results say which kind of scorer holds up on real pumps,
not what PumpWatch's own rates are.

Protocol, fixed before any held-out number was read:
- Split by time: events that started before 2020 train, events from 2020 on are held out. No event is in both.
- Thresholds are chosen on the training events only (out-of-fold scores, folds grouped by event) to hit a target rate
  of false alarm episodes per coin-day, then applied unchanged to the held-out events.
- An event is caught when an alert lands from 2 minutes before to 1 minute after the labeled start (the authors say the
  labeled chunk can be up to 2 minutes before the Telegram call). "Caught within 5 minutes" is also reported.
- A false alarm is an alert more than 10 minutes before or more than 1 hour after the start (the pump and its dump are
  left out). Alerts less than 10 minutes apart count as one episode. Rates are per day of chunks observed.
- Primary operating point: 0.5 false alarm episodes per coin-day on the training events.
"""
import json
import urllib.request
from pathlib import Path

import numpy as np
import pandas as pd

SOURCE = "https://raw.githubusercontent.com/SystemsLab-Sapienza/pump-and-dump-dataset/master/"
FILES = ["LICENSE", "README.md", "pump_telegram.csv"] + [f"labeled_features/features_{c}.csv.gz" for c in ("5S", "15S", "25S")]
DEFAULT_DIR = Path(__file__).resolve().parents[1] / "data" / "sapienza"
MAX_BYTES = 64 * 1024 * 1024  # all files together are about 17 MB

MARKET = ["std_rush_order", "avg_rush_order", "std_trades", "std_volume", "avg_volume", "std_price", "avg_price",
          "avg_price_max"]
TIME = ["hour_sin", "hour_cos", "minute_sin", "minute_cos"]
SPLIT = pd.Timestamp("2020-01-01")
CATCH, CATCH_LATE = (-120, 60), (-120, 300)  # seconds from the labeled start
EXCLUDE = (-600, 3600)  # alerts here are the pump itself, not false alarms
MERGE = 600  # alerts closer than this are one episode
TARGETS = (0.1, 0.5, 2.0)  # false alarm episodes per coin-day
PRIMARY = 0.5
# rules-v1 market-half analog: a price jump with a volume surge (return and volumeRatio), then with rush orders added
RULES = {
    "rule: price + volume": ["avg_price", "avg_volume"],
    "rule: price + volume + rush orders": ["avg_price", "avg_volume", "avg_rush_order"],
}


def fetch(out_dir=DEFAULT_DIR, opener=urllib.request.urlopen):
    """Download the labeled features (about 17 MB) into the gitignored ml/data/sapienza."""
    out_dir = Path(out_dir)
    for f in FILES:
        p = out_dir / f
        p.parent.mkdir(parents=True, exist_ok=True)
        with opener(SOURCE + f, timeout=120) as r:
            body = r.read(MAX_BYTES + 1)
        if len(body) > MAX_BYTES:  # a replaced or runaway upstream file must not fill the disk
            raise ValueError(f"{f}: larger than {MAX_BYTES} bytes")
        p.write_bytes(body)
    return out_dir


def load(data_dir=DEFAULT_DIR, chunk="25S") -> pd.DataFrame:
    df = pd.read_csv(Path(data_dir) / "labeled_features" / f"features_{chunk}.csv.gz", parse_dates=["date"])
    starts = df.loc[df["gt"] == 1].groupby("pump_index")["date"].min().rename("t0")
    df = df.join(starts, on="pump_index", how="inner")  # events with no labeled start are dropped
    df["rel"] = (df["date"] - df["t0"]).dt.total_seconds()
    return df.sort_values(["pump_index", "date"]).reset_index(drop=True)


class Events:
    """Per-event arrays so a threshold can be scored quickly."""

    def __init__(self, df: pd.DataFrame):
        self.ids = df["pump_index"].to_numpy()
        self.rel = df["rel"].to_numpy()
        self.secs = (df["date"] - df["date"].min()).dt.total_seconds().to_numpy()
        bounds = np.flatnonzero(np.diff(self.ids)) + 1
        self.slices = [slice(a, b) for a, b in zip(np.r_[0, bounds], np.r_[bounds, len(self.ids)])]
        self.event_ids = self.ids[np.r_[0, bounds]] if len(self.ids) else np.array([])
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
        win = alert & (self.rel >= CATCH[0]) & (self.rel <= CATCH[1])
        late = alert & (self.rel >= CATCH_LATE[0]) & (self.rel <= CATCH_LATE[1])
        n = len(starts)
        caught = np.bincount(eid[win], minlength=n) > 0
        first = np.full(n, np.inf)
        np.minimum.at(first, eid[win], self.rel[win])
        idx = np.flatnonzero(alert & ((self.rel < EXCLUDE[0]) | (self.rel > EXCLUDE[1])))
        e, t = eid[idx], self.secs[idx]
        fa = int(np.r_[True, (e[1:] != e[:-1]) | (np.diff(t) > MERGE)].sum()) if len(idx) else 0
        return {"caught": caught, "late": np.bincount(eid[late], minlength=n) > 0,
                "delay": np.where(np.isinf(first), np.nan, first),
                "fa_episodes": fa, "fa_per_day": fa / self.coin_days if self.coin_days else 0.0}


def pick_threshold(ev: Events, s: np.ndarray, target: float) -> float:
    """Lowest threshold whose false alarm rate is at or under target (scanning down from the top scores)."""
    cand = np.unique(np.quantile(s, 1 - np.geomspace(1e-6, 0.2, 400)))[::-1]
    best = float(cand[0]) + 1e-9
    for c in cand:
        if ev.score(s, c)["fa_per_day"] <= target:
            best = float(c)
        else:
            break
    return best


def wilson(k, n, z=1.96):
    if n == 0:
        return (0.0, 0.0)
    p = k / n
    d = 1 + z * z / n
    c = (p + z * z / (2 * n)) / d
    h = z * np.sqrt(p * (1 - p) / n + z * z / (4 * n * n)) / d
    return (round(c - h, 3), round(c + h, 3))


def rank_rule(train: pd.DataFrame, cols):
    """AND rule: a chunk's score is its lowest training percentile across the columns, so a threshold q means every
    column is in the top (1 - q) of training chunks."""
    ref = {c: np.sort(train[c].to_numpy()) for c in cols}

    def score(df):
        return np.min([np.searchsorted(ref[c], df[c].to_numpy(), side="right") / len(ref[c]) for c in cols], axis=0)
    return score


# Sequence arm: each chunk also sees how it differs from the chunks just before it, so a scorer can tell a sudden
# jump from a level that has been high for a while. Fixed before any held-out number was read: the 8 market columns,
# each minus its mean over the previous 20 chunks, and minus its value 1, 2, 4 and 8 chunks back (40 inputs), into a
# class-weighted logistic regression. Plain numpy, so it needs no extra package.
SEQ_LAGS = (1, 2, 4, 8)
SEQ_CONTEXT = 20


def seq_features(df: pd.DataFrame) -> pd.DataFrame:
    """Per chunk, within its own event only (rows must be sorted by event, then time)."""
    out = {}
    g = df.groupby("pump_index", sort=False)
    for c in MARKET:
        x = df[c].astype(float)
        out[c] = x
        before = g[c].transform(lambda s: s.shift(1).rolling(SEQ_CONTEXT, min_periods=1).mean())
        out[f"{c}_vs_recent"] = (x - before).fillna(0.0)
        for lag in SEQ_LAGS:
            out[f"{c}_d{lag}"] = (x - g[c].shift(lag)).fillna(0.0)
    return pd.DataFrame(out, index=df.index)


class SeqLogit:
    """Class-weighted logistic regression by full-batch gradient descent on standardized inputs."""

    def __init__(self, l2=1.0, iters=400, lr=0.5):
        self.l2, self.iters, self.lr = l2, iters, lr

    def fit(self, X: pd.DataFrame, y) -> "SeqLogit":
        self.mu, self.sd = X.mean(), X.std().replace(0, 1).fillna(1)
        Z = self._z(X)
        y = np.asarray(y, float)
        pos = min(max(y.mean(), 1e-9), 1 - 1e-9)
        sw = np.where(y > 0, 0.5 / pos, 0.5 / (1 - pos))
        self.w, self.b = np.zeros(Z.shape[1]), 0.0
        for _ in range(self.iters):
            p = 1 / (1 + np.exp(-(Z @ self.w + self.b)))
            g = sw * (p - y)
            self.w -= self.lr * (Z.T @ g / len(y) + self.l2 * self.w / len(y))
            self.b -= self.lr * g.mean()
        return self

    def _z(self, X):
        return ((X - self.mu) / self.sd).clip(-20, 20).fillna(0).to_numpy()

    def score(self, X: pd.DataFrame) -> np.ndarray:
        return self._z(X) @ self.w + self.b


def group_folds(ids, folds=5):
    """Fold number per row, every row of one event in the same fold (events dealt round robin in id order)."""
    order = {e: i % folds for i, e in enumerate(np.unique(ids))}
    return np.array([order[e] for e in ids])


def seq_oof(train: pd.DataFrame, X: pd.DataFrame, folds=5) -> np.ndarray:
    f = group_folds(train["pump_index"].to_numpy(), folds)
    s = np.zeros(len(train))
    for k in range(folds):
        tr, va = f != k, f == k
        s[va] = SeqLogit().fit(X[tr], train["gt"][tr]).score(X[va])
    return s


def average_precision(y, s) -> float:
    """Area under the precision-recall steps, as scikit-learn computes it (ties form one step)."""
    y = np.asarray(y, float)
    if y.sum() == 0:
        return 0.0
    order = np.argsort(-np.asarray(s), kind="mergesort")
    y, s = y[order], np.asarray(s)[order]
    last = np.r_[np.flatnonzero(np.diff(s)), len(s) - 1]
    tp = np.cumsum(y)[last]
    precision, recall = tp / (last + 1), tp / y.sum()
    return float(np.sum(np.diff(np.r_[0.0, recall]) * precision))


def make_model(kind, seed):
    if kind == "rf":
        from sklearn.ensemble import RandomForestClassifier
        return RandomForestClassifier(n_estimators=200, max_depth=5, random_state=seed, n_jobs=-1)
    from lightgbm import LGBMClassifier
    # Chosen on the training events only (out-of-fold, folds by event): the first setting tried (400 trees, 15 leaves,
    # 20 rows per leaf) overfit the 193 starts and caught 157 to 177 of them out of fold; this one caught 191 on every
    # seed. The held-out events were not used to choose it.
    return LGBMClassifier(n_estimators=200, learning_rate=0.05, num_leaves=7, min_child_samples=100, reg_lambda=5,
                          subsample=0.8, subsample_freq=1, colsample_bytree=0.8, random_state=seed, verbose=-1, n_jobs=-1)


def oof_scores(train: pd.DataFrame, cols, kind, seed, folds=5):
    from sklearn.model_selection import GroupKFold
    s = np.zeros(len(train))
    for tr, va in GroupKFold(n_splits=folds).split(train, groups=train["pump_index"]):
        m = make_model(kind, seed).fit(train.iloc[tr][cols], train.iloc[tr]["gt"])
        s[va] = m.predict_proba(train.iloc[va][cols])[:, 1]
    return s


def _summary(r, n):
    k = int(r["caught"].sum())
    d = r["delay"][~np.isnan(r["delay"])]
    return {"caught": k, "events": n, "recall": round(k / n, 3) if n else 0.0, "recall_ci": wilson(k, n),
            "caught_5min": int(r["late"].sum()), "fa_episodes": r["fa_episodes"],
            "fa_per_day": round(r["fa_per_day"], 3), "median_delay_s": float(np.median(d)) if len(d) else None}


def evaluate_arm(train, test, ev_tr, ev_te, s_tr, s_te):
    """s_tr: training-event scores used to set thresholds (out-of-fold for learned models)."""
    out = {"pr_auc_test_chunks": round(average_precision(test["gt"], s_te), 3), "targets": {}}
    for tgt in TARGETS:
        thr = pick_threshold(ev_tr, s_tr, tgt)
        r_tr, r_te = ev_tr.score(s_tr, thr), ev_te.score(s_te, thr)
        out["targets"][str(tgt)] = {"threshold": thr, "train": _summary(r_tr, len(ev_tr.slices)),
                                    "test": _summary(r_te, len(ev_te.slices)), "_caught": r_te["caught"].tolist()}
    return out


def paired_diff(a, b, n_boot=4000, seed=0):
    """Held-out recall of a minus b with a 95% interval from resampling events (both arms on the same events)."""
    a, b = np.asarray(a, float), np.asarray(b, float)
    rng = np.random.default_rng(seed)
    idx = rng.integers(0, len(a), size=(n_boot, len(a)))
    d = (a[idx] - b[idx]).mean(axis=1)
    return {"diff": round(float(a.mean() - b.mean()), 3),
            "ci": (round(float(np.quantile(d, 0.025)), 3), round(float(np.quantile(d, 0.975)), 3))}


def leaky_replication(df: pd.DataFrame, seed=1):
    """The paper's protocol: random forest, stratified 5-fold over chunks (chunks of one pump land in several folds),
    precision and recall at 0.5. Run next to the same forest on the time split to show how much the protocol adds."""
    from sklearn.metrics import f1_score, precision_score, recall_score
    from sklearn.model_selection import StratifiedKFold, cross_val_predict
    feats = MARKET + TIME
    y = df["gt"].astype(int).to_numpy()
    pred = cross_val_predict(make_model("rf", seed), df[feats], y, cv=StratifiedKFold(n_splits=5))
    train, test = df[df["t0"] < SPLIT], df[df["t0"] >= SPLIT]
    m = make_model("rf", seed).fit(train[feats], train["gt"])
    pt = (m.predict_proba(test[feats])[:, 1] >= 0.5).astype(int)
    f = lambda yt, yp: {"precision": round(precision_score(yt, yp, zero_division=0), 3),
                        "recall": round(recall_score(yt, yp), 3), "f1": round(f1_score(yt, yp), 3)}
    return {"paper_protocol_stratified_cv": f(y, pred), "time_split_same_forest": f(test["gt"], pt)}


def bench(data_dir=DEFAULT_DIR, chunk="25S", seeds=(0, 1, 2), replicate=True) -> dict:
    df = load(data_dir, chunk)
    train, test = df[df["t0"] < SPLIT].reset_index(drop=True), df[df["t0"] >= SPLIT].reset_index(drop=True)
    ev_tr, ev_te = Events(train), Events(test)
    report = {"chunk": chunk, "train_events": len(ev_tr.slices), "test_events": len(ev_te.slices),
              "train_coin_days": round(ev_tr.coin_days, 1), "test_coin_days": round(ev_te.coin_days, 1),
              "train_period": [str(train["t0"].min().date()), str(train["t0"].max().date())],
              "test_period": [str(test["t0"].min().date()), str(test["t0"].max().date())], "arms": {}}

    # floor: the single market feature that does best on the training events at the primary target
    best, best_k = None, -1
    for c in MARKET:
        sc = rank_rule(train, [c])
        k = ev_tr.score(sc(train), pick_threshold(ev_tr, sc(train), PRIMARY))["caught"].sum()
        if k > best_k:
            best, best_k = c, k
    sc = rank_rule(train, [best])
    report["arms"][f"floor: {best} alone"] = evaluate_arm(train, test, ev_tr, ev_te, sc(train), sc(test))
    for name, cols in RULES.items():
        sc = rank_rule(train, cols)
        report["arms"][name] = evaluate_arm(train, test, ev_tr, ev_te, sc(train), sc(test))

    x_tr, x_te = seq_features(train), seq_features(test)
    report["arms"]["sequence: logistic over the last 20 chunks"] = evaluate_arm(
        train, test, ev_tr, ev_te, seq_oof(train, x_tr), SeqLogit().fit(x_tr, train["gt"]).score(x_te))

    for name, kind, cols in (("random forest (paper settings)", "rf", MARKET),
                             ("LightGBM", "lgbm", MARKET),
                             ("LightGBM + time of day", "lgbm", MARKET + TIME)):
        runs = []
        for seed in seeds:
            s_tr = oof_scores(train, cols, kind, seed)
            m = make_model(kind, seed).fit(train[cols], train["gt"])
            runs.append(evaluate_arm(train, test, ev_tr, ev_te, s_tr, m.predict_proba(test[cols])[:, 1]))
        arm = runs[0]
        arm["seeds"] = list(seeds)
        arm["seed_range_test_recall"] = {t: [min(r["targets"][t]["test"]["recall"] for r in runs),
                                             max(r["targets"][t]["test"]["recall"] for r in runs)] for t in arm["targets"]}
        arm["seed_range_test_fa_per_day"] = {t: [min(r["targets"][t]["test"]["fa_per_day"] for r in runs),
                                                 max(r["targets"][t]["test"]["fa_per_day"] for r in runs)] for t in arm["targets"]}
        report["arms"][name] = arm

    caught = {n: a["targets"][str(PRIMARY)]["_caught"] for n, a in report["arms"].items()}
    report["vs_rule_at_primary"] = {n: paired_diff(c, caught["rule: price + volume"])
                                    for n, c in caught.items() if n != "rule: price + volume"}
    report["vs_rush_rule_at_primary"] = {n: paired_diff(c, caught["rule: price + volume + rush orders"])
                                         for n, c in caught.items() if n not in RULES}
    for a in report["arms"].values():
        for t in a["targets"].values():
            t.pop("_caught")
    if replicate:
        report["leakage"] = leaky_replication(df)
    return report


def markdown(r: dict) -> str:
    p = str(PRIMARY)
    lines = [(f"Real crypto pumps, {r['chunk']} chunks. Train {r['train_events']} events "
             f"({r['train_period'][0]} to {r['train_period'][1]}), held out {r['test_events']} events "
             f"({r['test_period'][0]} to {r['test_period'][1]}, {r['test_coin_days']} coin-days)."), "",
             "| Scorer | Held-out caught (within 1 min) | 95% interval | Within 5 min | False alarms per coin-day | PR-AUC |",
             "| --- | --- | --- | --- | --- | --- |"]
    for name, a in r["arms"].items():
        t = a["targets"][p]["test"]
        rng = a.get("seed_range_test_recall", {}).get(p)
        seeds = f" (seeds {rng[0]:.0%} to {rng[1]:.0%})" if rng else ""
        lines.append(f"| {name} | {t['caught']}/{t['events']}{seeds} | {t['recall_ci'][0]:.0%} to {t['recall_ci'][1]:.0%} "
                     f"| {t['caught_5min']}/{t['events']} | {t['fa_per_day']} | {a['pr_auc_test_chunks']} |")
    return "\n".join(lines)


def run(data_dir, chunk, out, seeds=(0, 1, 2)):
    r = bench(data_dir, chunk, seeds)
    Path(out).write_text(json.dumps(r, indent=2))
    print(markdown(r))
    return r
