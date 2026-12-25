"""early_warning on small made-up events (no network)."""
import gzip
import io

import numpy as np
import pandas as pd
import pytest

from pumpml import crypto_bench as C
from pumpml import early_warning as W


def _event(idx, start, rng, ramp=True):
    """A day each side of the start at one chunk a minute, plus extra chunks in the 30 minutes before a ramped start."""
    t = pd.date_range(start - pd.Timedelta(hours=24), start + pd.Timedelta(hours=24), freq="60s")
    if ramp:
        extra = pd.date_range(start - pd.Timedelta(minutes=30), start - pd.Timedelta(seconds=30), freq="20s")
        t = t.union(extra)
    df = pd.DataFrame({"date": t, "pump_index": idx, "symbol": f"C{idx}"})
    for c in C.MARKET:
        df[c] = rng.normal(0, 0.001, len(t))
    for c in C.TIME:
        df[c] = 0.0
    df["gt"] = 0
    df.loc[int(np.searchsorted(t, start)), "gt"] = 1
    if ramp:
        pre = (df["date"] >= start - pd.Timedelta(minutes=30)) & (df["date"] < start)
        df.loc[pre, "avg_volume"] += 0.05
        df.loc[pre, "avg_price"] += 0.002
    return df


@pytest.fixture
def data_dir(tmp_path):
    rng = np.random.default_rng(1)
    parts = [_event(i, pd.Timestamp(f"{2019 if i < 10 else 2020}-0{1 + i % 6}-0{1 + i % 5} 17:00:00"), rng, ramp=i % 3 != 2)
             for i in range(15)]
    d = tmp_path / "labeled_features"
    d.mkdir()
    buf = io.BytesIO()
    with gzip.GzipFile(fileobj=buf, mode="wb") as g:
        g.write(pd.concat(parts).to_csv(index=False).encode())
    (d / "features_25S.csv.gz").write_bytes(buf.getvalue())
    return tmp_path


def test_window_inputs_look_only_backwards():
    df = pd.DataFrame({"pump_index": [0] * 4 + [1] * 2, "rel": [0.0, 30, 60, 4000, 0, 10],
                       "avg_volume": [1.0, -2.0, 3.0, 4.0, 5.0, 6.0], "avg_rush_order": 0.0, "avg_price": 0.0})
    x = W.window_features(df)
    # 10 minute window at rel 60 holds the chunks at 0, 30 and 60; the negative volume counts as 0
    assert x["vol_600"].tolist()[:3] == [1.0, 1.0, 4.0]
    assert x["vol_600"].iloc[3] == 4.0  # 4000 s: the earlier chunks are out of the window
    assert x["vol_600"].iloc[4] == 5.0  # a new event starts from nothing
    # more chunks in the window than in the (empty) baseline reads as a rise
    assert x["act_600"].iloc[2] > x["act_600"].iloc[0]


def test_warning_window_and_false_alarms(data_dir):
    df = C.load(data_dir)
    one = df[df["pump_index"] == 0].reset_index(drop=True)
    ev = W.Warn(one)
    s = np.zeros(len(one))
    s[one.index[(one["rel"] >= -900) & (one["rel"] < -840)][:1]] = 1  # 15 minutes ahead
    s[one.index[one["rel"] < -5 * 3600][:2]] = 1  # two alerts next to each other far before: one episode
    s[one.index[one["rel"] == 0]] = 1  # at the start: neither a warning nor a false alarm
    r = ev.score(s, 0.5)
    assert r["caught"].tolist() == [True] and r["late"].tolist() == [True] and r["warn10"].tolist() == [True]
    assert r["fa_episodes"] == 1
    assert 1.85 < ev.coin_days < 1.95  # two days minus the excluded two hours
    s2 = np.zeros(len(one))
    s2[one.index[(one["rel"] >= -60) & (one["rel"] < 0)][:1]] = 1  # under 2 minutes ahead is not a warning
    assert not W.Warn(one).score(s2, 0.5)["caught"].any()


def test_bench_reports_every_arm_and_target(data_dir):
    r = W.bench(data_dir)
    assert r["train_events"] == 10 and r["test_events"] == 5
    assert set(r["arms"]) == set(W.RULES) | {W.LOGIT, W.START}
    for a in r["arms"].values():
        assert set(a) == {str(t) for t in W.TARGETS}
        assert "_warned" not in a["0.5"]
    # the made-up ramp is easy: the activity + buying rule warns on the held-out ramped events
    assert r["arms"]["rule: activity + buying (20 min)"]["2.0"]["test"]["warned"] >= 3
    assert r["best_rule_on_training"] in W.RULES
    assert W.markdown(r).count("\n| ") == 2 + len(r["arms"]) * len(W.TARGETS)
