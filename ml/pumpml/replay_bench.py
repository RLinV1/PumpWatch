"""Detection benchmark on the Java replay (pipeline DetectionBenchmarkTest): episode-level recall, false flags and lead
time for the shipped scorers and for learned models, on the same windows.

The input is SYNTHETIC: two-day tapes generated from parameter ranges (MarketScenarios.java), replayed through the real
topology. Results say how the scorers behave on those shapes. They are not accuracy on real markets, and learned models
can pick up the generator's habits, so treat their numbers as an upper bound.

Scoring rule: a pump episode is caught when any window from the event start to the event end scores at or above the
level. A negative episode is a false flag when any window of its day 1 does (an analyst would have been alerted).
"""
import json
from pathlib import Path

import numpy as np
import pandas as pd
from sklearn.metrics import average_precision_score

from .features import RULES

ANOMALY_RULES = [  # RuleScorer.ANOMALY_TERMS
    ("z.mentionRatio", 3, 20), ("z.mentionRatio", 5, 35),
    ("z.distinctAuthors", 3, 5), ("z.distinctAuthors", 5, 10),
    ("z.newAccountShare", 3, 5), ("z.newAccountShare", 5, 10),
    ("z.duplicateShare", 3, 5), ("z.duplicateShare", 5, 10),
    ("z.return", 3, 20), ("z.return", 5, 35),
    ("z.volume", 3, 10), ("z.volume", 5, 20),
    ("z.volumeRatio", 3, 10), ("z.volumeRatio", 5, 20),
    ("newsOutlets6h", 1, -20), ("newsOutlets6h", 3, -30),
    ("filings24h", 1, -20),
    ("catalystPrecededMove", 1, -15),
    ("organicCrowd", 5, -65),
]
# Learned-model inputs. Price level, dollar volume, time of day and the volatility-model inputs are left out: in the
# generator they mostly encode which scenario made the tape, which a real model could not lean on.
LEARNED = ["return", "volume", "volumeRatio", "volatility", "filings24h", "newsOutlets6h", "catalystPrecededMove",
           "mentionRatio", "distinctAuthors", "newAccountShare", "duplicateShare",
           "z.return", "z.volume", "z.volumeRatio", "z.volatility", "z.mentionRatio",
           "return30", "volumeRatio30"]
LEVEL = 60.0
JAVA_VIEWS = [f"{f}{m}" for m in (30, 60) for f in ("return", "volumeRatio", "volume")] + ["organicCrowd"]
# rules-v1 before the organic crowd row, for the before/after rows of the report
RULES_BEFORE = [r for r in RULES if r[0] != "organicCrowd"]
CROWD_PARTS, MAX_SUSPECT_SHARE = 12, 0.1  # LongView


def table_score(df: pd.DataFrame, rules) -> np.ndarray:
    """Threshold table: per feature the last matching row counts; the sum is kept between 0 and 100 (RuleScorer)."""
    pts = {}
    for feat, at_least, p in rules:
        if feat in df:
            v = df[feat].fillna(-np.inf if feat.startswith("z.") else 0.0)
            pts[feat] = np.where(v >= at_least, p, pts.get(feat, 0))
    return np.clip(sum(pts.values()), 0, 100) if pts else np.zeros(len(df))


def load(path) -> pd.DataFrame:
    df = pd.read_csv(path, parse_dates=["window_end", "peak_time", "event_start", "event_end"])
    df = df.sort_values(["episode_id", "window_end"]).reset_index(drop=True)
    # newer replays carry the pipeline's own longer views; keep them apart to check them against add_long_views
    df = df.rename(columns={c: f"java_{c}" for c in JAVA_VIEWS if c in df})
    return add_long_views(df)


VIEWS = {30: 6, 60: 12}  # LongView.VIEWS: view minutes -> chained 5 minute windows


def add_long_views(df: pd.DataFrame) -> pd.DataFrame:
    """30 and 60 minute views from 6 (12) back-to-back 5 minute windows ending 0, 5, 10, ... minutes earlier: chained
    return, mean volume ratio (= view volume over the view's baseline) and summed volume. Same numbers as the
    pipeline's LongView, which the replay CSV also carries for a parity check."""
    parts = []
    for _, g in df.groupby("episode_id", sort=False):
        g = g.set_index("window_end")
        ret, vr, vol = g["return"].fillna(0), g["volumeRatio"].fillna(1), g["volume"].fillna(0)
        cols = {}
        shares = [g[c].fillna(0) if c in g else 0.0 for c in ("newAccountShare", "duplicateShare", "promoShare", "campaignShare")]
        mentions = g["mentions"].fillna(0) if "mentions" in g else pd.Series(0.0, index=g.index)
        organic = mentions * (1 - shares[0]) * (1 - shares[1]) * (1 - shares[2]) * (1 - shares[3])
        m60, o60 = mentions.to_numpy().copy(), organic.to_numpy().copy()
        for k in range(1, CROWD_PARTS):
            lag = g.index - pd.Timedelta(minutes=5 * k)
            m60 = m60 + mentions.reindex(lag).fillna(0).to_numpy()
            o60 = o60 + organic.reindex(lag).fillna(0).to_numpy()
        cols["organicCrowd"] = np.where(m60 - o60 <= MAX_SUSPECT_SHARE * m60, o60, 0.0)
        for minutes, n in VIEWS.items():
            r, v_r, v = np.log1p(ret), vr.copy(), vol.copy()
            for k in range(1, n):
                lag = g.index - pd.Timedelta(minutes=5 * k)
                r = r + np.log1p(ret.reindex(lag).fillna(0).to_numpy())
                v_r = v_r + vr.reindex(lag).fillna(1).to_numpy()
                v = v + vol.reindex(lag).fillna(0).to_numpy()
            cols.update({f"return{minutes}": np.expm1(r), f"volumeRatio{minutes}": v_r / n, f"volume{minutes}": v})
        parts.append(g.assign(**cols).reset_index())
    return pd.concat(parts, ignore_index=True)


def rules_view(df: pd.DataFrame, minutes: int, rules=RULES) -> np.ndarray:
    """rules-v1 with the market terms read from the 30 or 60 minute view."""
    d = df.drop(columns=["return", "volumeRatio", "volume"]).rename(
        columns={f"return{minutes}": "return", f"volumeRatio{minutes}": "volumeRatio", f"volume{minutes}": "volume"})
    return table_score(d, rules)


def rules_shipped(df: pd.DataFrame, rules=RULES) -> np.ndarray:
    """RuleScorer: the highest of the 5 minute score and each longer view's score."""
    s = table_score(df, rules)
    for minutes in VIEWS:
        s = np.maximum(s, rules_view(df, minutes, rules))
    return s


def episode_table(df: pd.DataFrame, s: np.ndarray) -> pd.DataFrame:
    """One row per episode: the max score that counts (event span for pumps, all of day 1 otherwise) and the minutes
    from the peak to the first event-span window at the level (negative = before the peak)."""
    d = df.assign(_s=s)
    rows = []
    for eid, g in d.groupby("episode_id", sort=False):
        lab = int(g["label"].iloc[0])
        counted = g[g["in_event"] == 1] if lab == 1 else g
        rows.append({"episode_id": eid, "scenario": g["scenario"].iloc[0], "label": lab,
                     "max": float(counted["_s"].max()) if len(counted) else 0.0,
                     "event": g[g["in_event"] == 1], "peak": g["peak_time"].iloc[0]})
    return pd.DataFrame(rows)


def summarize(ep: pd.DataFrame, level: float) -> dict:
    hit = ep["max"] >= level
    pos, neg = ep["label"] == 1, ep["label"] == 0
    tp, fp = int((hit & pos).sum()), int((hit & neg).sum())
    leads = []
    for _, r in ep[pos & hit].iterrows():
        e = r["event"]
        first = e.loc[e["_s"] >= level, "window_end"].min()
        leads.append((first - r["peak"]) / pd.Timedelta(minutes=1))
    per = {}
    for sc, g in ep.groupby("scenario"):
        rate = float((g["max"] >= level).mean())
        per[sc] = {"episodes": len(g), ("recall" if g["label"].iloc[0] == 1 else "false_flag_rate"): round(rate, 3)}
    return {
        "level": level,
        "recall": round(tp / max(int(pos.sum()), 1), 3),
        "false_flag_rate": round(fp / max(int(neg.sum()), 1), 3),
        "precision": round(tp / max(tp + fp, 1), 3),
        "pr_auc": round(float(average_precision_score(ep["label"], ep["max"])), 3),
        "median_lead_minutes": round(float(np.median(leads)), 1) if leads else None,
        "by_scenario": per,
    }


def _learned(df: pd.DataFrame, make, folds: int = 5, seed: int = 0) -> np.ndarray:
    """Out-of-fold window scores (0-100). Episodes are kept whole inside a fold. Pump windows are trained on only
    inside the event span (before it the tape is ordinary trading); negatives on all of day 1."""
    from sklearn.model_selection import GroupKFold

    X = df[LEARNED].astype(float).fillna(0.0).to_numpy()
    y = df["label"].to_numpy()
    use = (df["label"] == 0) | (df["in_event"] == 1)
    out = np.zeros(len(df))
    for tr, te in GroupKFold(n_splits=folds).split(X, y, df["episode_id"]):
        tr = tr[use.to_numpy()[tr]]
        m = make()
        m.fit(X[tr], y[tr])
        out[te] = 100 * m.predict_proba(X[te])[:, 1]
    return out


def models():
    import lightgbm as lgb
    from sklearn.ensemble import ExtraTreesClassifier
    from sklearn.linear_model import LogisticRegression
    from sklearn.pipeline import make_pipeline
    from sklearn.preprocessing import StandardScaler

    mono = [-1 if f in ("filings24h", "newsOutlets6h", "catalystPrecededMove") else 0 for f in LEARNED]
    return {
        "lightgbm": lambda: lgb.LGBMClassifier(n_estimators=300, learning_rate=0.05, num_leaves=15, min_child_samples=20,
                                               monotone_constraints=mono, random_state=0, n_jobs=4, verbose=-1),
        "logistic": lambda: make_pipeline(StandardScaler(), LogisticRegression(max_iter=2000, C=1.0)),
        "extra_trees": lambda: ExtraTreesClassifier(n_estimators=300, min_samples_leaf=5, random_state=0, n_jobs=4),
    }


def level_for_false_flags(ep: pd.DataFrame, max_rate: float) -> float:
    """Lowest level whose false-flag rate on negatives stays at or below max_rate."""
    neg = np.sort(ep.loc[ep["label"] == 0, "max"].to_numpy())
    if not len(neg):
        return LEVEL
    k = int(np.floor(max_rate * len(neg)))
    return float(neg[len(neg) - k - 1] + 1e-6) if k < len(neg) else 0.0


def run(path, out: Path | None = None, learned: bool = True) -> dict:
    df = load(path)
    java = df["java_score"].to_numpy()
    py = table_score(df, RULES_BEFORE)
    s30 = np.maximum(py, rules_view(df, 30, RULES_BEFORE))
    s60 = rules_shipped(df, RULES_BEFORE)
    shipped = rules_shipped(df)
    # replays made before the longer views scored the 5 minute window alone; the first long-view replays had 30 only,
    # and replays before the organic crowd row had no organicCrowd column
    if "java_organicCrowd" in df:
        expected = shipped
    elif "java_return60" in df:
        expected = s60
    elif "java_return30" in df:
        expected = s30
    else:
        expected = py
    long_view = "java_return30" in df
    ok = ~np.isnan(java)
    report = {
        "data": f"SYNTHETIC replay: {df['episode_id'].nunique()} episodes, {len(df)} windows (MarketScenarios.java)",
        "parity_rules_java_vs_python": float(np.mean(np.abs(java[ok] - expected[ok]) < 1e-6)),
        "scorers": {},
    }
    if long_view:
        same = np.ones(len(df), dtype=bool)
        for c in [c for c in JAVA_VIEWS if f"java_{c}" in df]:
            same &= np.isclose(df[f"java_{c}"].to_numpy(), df[c].to_numpy(), rtol=1e-4, atol=1e-5)  # the replay CSV keeps 6 significant digits
        report["parity_long_views_java_vs_python"] = float(same.mean())
    scorers = {"rules-v1, 5 min only": py, "anomaly-v1 (z-scores)": table_score(df, ANOMALY_RULES),
               "rules-v1, 5 + 30 min": s30,
               "rules-v1, 5 + 30 + 60 min": s60,
               "rules-v1, 5 + 30 + 60 min + organic crowd (shipped)": shipped}
    if learned:
        for name, make in models().items():
            scorers[f"learned: {name} (5-fold, by episode)"] = _learned(df, make)
    for name, s in scorers.items():
        ep = episode_table(df, s)
        entry = {"at_60": summarize(ep, LEVEL)}
        if name.startswith("learned"):
            # learned scores are not on the rule scale; also report the level that keeps false flags at or under 5%
            entry["at_5pct_false_flags"] = summarize(ep, level_for_false_flags(ep, 0.05))
        report["scorers"][name] = entry
    if out:
        out.write_text(json.dumps(report, indent=2))
    return report


def markdown(report: dict) -> str:
    lines = ["| Scorer | Level | Recall | False flags | Precision | PR-AUC | Median lead (min) |",
             "| --- | --- | --- | --- | --- | --- | --- |"]
    for name, e in report["scorers"].items():
        for key, m in e.items():
            lvl = "60" if key == "at_60" else f"{m['level']:.1f} (5% false flags)"
            lines.append(f"| {name} | {lvl} | {m['recall']:.2f} | {m['false_flag_rate']:.2f} | {m['precision']:.2f} | "
                         f"{m['pr_auc']:.2f} | {m['median_lead_minutes']} |")
    return "\n".join(lines)
