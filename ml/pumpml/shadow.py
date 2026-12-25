"""Compare rules and a candidate on the same saved market windows without sending alerts."""

import hashlib
import json
from pathlib import Path

import numpy as np
import pandas as pd

from . import model
from .features import FEATURES
from .replay_bench import VIEWS, rules_shipped

MARKET_ZONE = "America/New_York"
COOLDOWN = pd.Timedelta(minutes=30)
REFLAG_MARGIN = 10
THRESHOLDS = tuple(range(0, 101, 5))
BUCKETS = ("liquidity", "session", "feed_coverage")
MIN_SLICE_EPISODES = 5
REQUIRED = {"episode_id", "ticker", "label", "window_end", *FEATURES}


def read_windows(path: Path) -> pd.DataFrame:
    frame = pd.read_csv(path, dtype={"episode_id": str, "ticker": str}, keep_default_na=False, na_values=[""])
    missing = REQUIRED - set(frame)
    if missing or frame.empty:
        raise ValueError(f"{path}: missing data or columns {sorted(missing)}")
    frame["window_end"] = pd.to_datetime(frame["window_end"], utc=True, errors="raise")
    if (frame["window_end"].isna().any() or not frame["label"].isin([0, 1]).all()
            or any(frame[key].fillna("").str.strip().eq("").any() for key in ("ticker", "episode_id"))):
        raise ValueError(f"{path}: each window needs an episode, ticker, time and binary label")
    if (frame.groupby("episode_id")[["ticker", "label"]].nunique() != 1).any().any():
        raise ValueError(f"{path}: each episode must have one ticker and one label")
    frame[FEATURES] = frame[FEATURES].apply(pd.to_numeric, errors="raise")
    if not np.isfinite(frame[FEATURES].to_numpy()).all():
        raise ValueError(f"{path}: model features must be finite")
    if frame.duplicated(["ticker", "window_end"]).any():
        raise ValueError(f"{path}: duplicate ticker windows")
    if "in_event" in frame:
        if not frame["in_event"].isin([0, 1]).all():
            raise ValueError(f"{path}: in_event must be 0 or 1")
    else:
        frame["in_event"] = frame["label"]
    local = frame["window_end"].dt.tz_convert(MARKET_ZONE)
    frame["ticker_day"] = local.dt.strftime("%Y-%m-%d")
    if "session" not in frame:
        minute = local.dt.hour * 60 + local.dt.minute
        frame["session"] = np.select([minute < 570, minute < 960], ["before-open", "regular-hours"], "after-close")
    for key in BUCKETS:
        if key not in frame:
            frame[key] = "unknown"
        else:
            frame[key] = frame[key].replace("", "unknown").fillna("unknown")
    return frame.sort_values(["ticker", "window_end"]).reset_index(drop=True)


def flags(frame: pd.DataFrame, scores: np.ndarray, threshold: float | None) -> np.ndarray:
    """Apply the live flagger's cooldown and reflag margin separately per ticker."""
    hits = np.zeros(len(frame), dtype=bool)
    if threshold is None:
        return hits
    history = {}
    window_ends = frame["window_end"].tolist()
    tickers = frame["ticker"].tolist()
    for i in np.flatnonzero(scores >= threshold):
        ticker, end, score = tickers[i], window_ends[i], scores[i]
        previous = history.get(ticker)
        if previous and end - previous[0] < COOLDOWN and score < previous[1] + REFLAG_MARGIN:
            continue
        hits[i] = True
        history[ticker] = (end, score)
    return hits


def metrics(frame: pd.DataFrame, hits: np.ndarray) -> dict:
    rows = frame.assign(flag=hits)
    positives = rows[rows["label"] == 1]
    first_window = positives[positives["in_event"] == 1].groupby("episode_id")["window_end"].min()
    first_flag = positives[(positives["in_event"] == 1) & positives["flag"]].groupby("episode_id")["window_end"].min()
    negatives = rows.loc[~rows["episode_id"].isin(positives["episode_id"])]
    days = len(negatives[["ticker", "ticker_day"]].drop_duplicates())
    alarms = int(negatives["flag"].sum())
    lag = (first_flag - first_window.reindex(first_flag.index)).dt.total_seconds() / 60
    positive_episodes = positives["episode_id"].nunique()
    return {
        "episodes": int(rows["episode_id"].nunique()),
        "pumps": int(positive_episodes),
        "caught": len(first_flag),
        "pump_recall": len(first_flag) / positive_episodes if positive_episodes else None,
        "median_minutes_after_first_event_window": float(lag.median()) if len(lag) else None,
        "negative_ticker_days": days,
        "false_alerts": alarms,
        "false_alerts_per_ticker_day": alarms / days if days else None,
    }


def operating_point(frame: pd.DataFrame, scores: np.ndarray, budget: float) -> float | None:
    best = None
    best_key = (0, 0, -np.inf)
    for level in THRESHOLDS:
        at = metrics(frame, flags(frame, scores, level))
        rate = at["false_alerts_per_ticker_day"]
        if not at["caught"] or rate is None or rate > budget:
            continue
        key = (at["caught"], -at["false_alerts"], level)
        if key > best_key:
            best, best_key = level, key
    return best


def rules(frame: pd.DataFrame) -> tuple[str, np.ndarray]:
    full = {f"{name}{minutes}" for minutes in VIEWS for name in ("return", "volume", "volumeRatio")}
    if full <= set(frame) and "organicCrowd" in frame:
        return "rules-v1 (5/30/60 minute views)", rules_shipped(frame)
    if full & set(frame):
        raise ValueError("provide every 30- and 60-minute market feature and organicCrowd, or use a five-minute-only export")
    return "rules-v1 (five-minute inputs)", model.rule_score(frame)


def slices(frame: pd.DataFrame, detected: np.ndarray) -> dict:
    result = {}
    for key in BUCKETS:
        groups = {}
        for value, group in frame.groupby(key, sort=True):
            size = group["episode_id"].nunique()
            groups[str(value)] = metrics(group, detected[group.index]) if size >= MIN_SLICE_EPISODES else {
                "episodes": int(size), "metrics_suppressed": True,
            }
        result[key] = groups
    return result


def checksum(path: Path) -> str:
    with path.open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest()


def run(cal_path: Path, test_path: Path, candidate: Path, out: Path, budget: float) -> dict:
    if not np.isfinite(budget) or budget < 0:
        raise ValueError("false-alert budget must be a finite nonnegative number")
    cal, test = read_windows(cal_path), read_windows(test_path)
    if cal["window_end"].max() >= test["window_end"].min() or set(cal["episode_id"]) & set(test["episode_id"]):
        raise ValueError("calibration must end before evaluation and use disjoint episodes")
    if cal["label"].nunique() != 2:
        raise ValueError("calibration needs positive and negative episodes")
    booster, iso, meta = model.load(candidate)
    if meta["features"] != FEATURES:
        raise ValueError("candidate feature order differs from the scoring inputs")
    for key, first in (("fit_through", cal), ("calibrated_through", test)):
        if key in meta and pd.to_datetime(meta[key], utc=True) >= first["window_end"].min():
            raise ValueError(f"candidate {key} overlaps the next split")
    cal_rules_name, cal_rules = rules(cal)
    test_rules_name, test_rules = rules(test)
    if cal_rules_name != test_rules_name:
        raise ValueError("calibration and evaluation must have the same rule inputs")
    report = {
        "false_alert_budget_per_ticker_day": budget,
        "calibration": {
            "sha256": checksum(cal_path),
            "from": cal["window_end"].min().isoformat(), "to": cal["window_end"].max().isoformat(),
        },
        "evaluation": {
            "sha256": checksum(test_path),
            "from": test["window_end"].min().isoformat(), "to": test["window_end"].max().isoformat(),
        },
        "baseline": test_rules_name,
        "candidate": candidate.name,
        "candidate_booster_sha256": checksum(candidate / "model.txt"),
        "candidate_metadata_sha256": checksum(candidate / "model.json"),
        "candidate_features": meta["features"],
        "fit_through": meta.get("fit_through"),
        "calibrated_through": meta.get("calibrated_through"),
        "feature_version": 1,
        "cooldown_minutes": COOLDOWN.total_seconds() / 60,
        "reflag_margin": REFLAG_MARGIN,
        "arms": {},
    }
    export = test[["episode_id", "ticker", "label", "window_end", "in_event", *BUCKETS]].copy()
    episodes = test.groupby("episode_id")[["ticker", "label"]].first()
    eligible = test["label"].eq(0) | test["in_event"].eq(1)
    episodes["first_eligible_window"] = test[eligible].groupby("episode_id")["window_end"].min()
    for arm, train_scores, score in (
        ("rules", cal_rules, test_rules),
        ("candidate", model.score(booster, iso, cal), model.score(booster, iso, test)),
    ):
        level = operating_point(cal, train_scores, budget)
        cal_hits = flags(cal, train_scores, level)
        test_hits = flags(test, score, level)
        report["arms"][arm] = {
            "threshold": level, "calibration": metrics(cal, cal_hits),
            "evaluation": metrics(test, test_hits), "slices": slices(test, test_hits),
        }
        export[f"{arm}_score"] = score
        export[f"{arm}_flag"] = test_hits
        episodes[f"{arm}_first_flag"] = test[eligible & test_hits].groupby("episode_id")["window_end"].min()
    out.mkdir(parents=True, exist_ok=True)
    export.to_csv(out / "scores.csv", index=False)
    episodes.to_csv(out / "episodes.csv")
    (out / "report.json").write_text(json.dumps(report, indent=2), encoding="utf-8")
    return report
