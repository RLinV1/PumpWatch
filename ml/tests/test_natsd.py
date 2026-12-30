"""natsd on small made-up files (no network)."""
import hashlib
import io

import numpy as np
import pandas as pd
import pytest

from pumpml import crypto_bench as C
from pumpml import natsd as N
from tests.test_crypto_bench import data_dir  # noqa: F401  (the made-up pump set)


def _organic(tmp_path, n=8, rng=None):
    rng = rng or np.random.default_rng(1)
    feats, moves = [], []
    for i in range(n):
        t0 = pd.Timestamp(f"{2021 if i < n // 2 else 2022}-0{1 + i % 6}-1{i % 9} 12:00:00")
        t = pd.date_range(t0 - pd.Timedelta(minutes=2), t0 + pd.Timedelta(minutes=2), freq="25s")
        df = pd.DataFrame({"date": t, "pump_index": i, "symbol": "XRP"})
        for c in C.MARKET + C.TIME:
            df[c] = rng.normal(0, 0.01, len(t))
        df.loc[len(t) // 2, ["avg_price", "avg_volume"]] = 1.0 if i % 2 == 0 else -1.0
        df["gt"] = 0
        feats.append(df)
        moves.append({"timestamp": t0, "open": 1, "high": 1, "low": 1, "close": 1, "volume": 1, "symbol": "XRP/USDT",
                      "return": 5.0 if i % 2 == 0 else -5.0, "Type": "Spike" if i % 2 == 0 else "Drawdown"})
    d = tmp_path / "natsd"
    d.mkdir()
    pd.concat(feats).to_csv(d / "features_25S.csv", index=False)
    pd.DataFrame(moves).to_csv(d / "natural_spikes_drawdowns.csv", index=False)
    return d


def test_load_ties_each_event_to_its_move(tmp_path):
    org = N.load(_organic(tmp_path))
    types = org.groupby("pump_index")["type"].first()
    assert len(types) == 8
    assert list(types) == ["Spike", "Drawdown"] * 4
    assert (org["gt"] == 0).all()


def test_alerted_is_any_chunk_per_event(tmp_path):
    org = N.load(_organic(tmp_path))
    s = np.zeros(len(org))
    s[org.index[org["pump_index"] == 3][0]] = 1
    hit = N.alerted(org, s, 0.5)
    assert hit.sum() == 1 and hit[3]


def test_hard_negatives_lower_scores_on_organic_rows():
    rng = np.random.default_rng(0)
    X = pd.DataFrame(rng.normal(0, 1, (2000, 2)), columns=["a", "b"])
    y = np.zeros(2000)
    y[:40] = 1
    X.loc[:39, "a"] += 3  # pumps: high a and high b
    X.loc[:39, "b"] += 3
    hard = np.zeros(2000, bool)
    hard[40:140] = True
    X.loc[40:139, "a"] += 3  # organic moves: high a only
    plain = N.WeightedLogit().fit(X, y)
    with_hard = N.WeightedLogit().fit(X, y, hard)
    organic = X.loc[40:139]
    assert with_hard.score(organic).mean() < plain.score(organic).mean()
    assert with_hard.w[1] > with_hard.w[0]  # it leans on the input the organic moves lack


def test_bench_runs_numpy_arms(tmp_path, data_dir):  # noqa: F811
    r = N.bench(data_dir, _organic(tmp_path), "25S")
    assert r["organic_events"] == 8 and r["organic_held_out"] == 4
    for name in ("rule: price + volume", "logistic: market columns", "logistic + organic hard negatives (before 2022)"):
        t = r["arms"][name]["targets"]["0.5"]
        assert t["organic_held_out"]["events"] == 4
        assert 0 <= t["pumps"]["caught"] <= t["pumps"]["events"]
    assert "pumps_caught" in r["hard_negatives_vs_rush_rule_at_primary"]
    assert "Held-out pumps caught" in N.markdown(r)


class _Resp(io.BytesIO):
    def __enter__(self):
        return self

    def __exit__(self, *a):
        return False


def test_fetch_checks_hashes(tmp_path, monkeypatch):
    bodies = {name: name.encode() for name in N.FILES}
    monkeypatch.setattr(N, "FILES", {n: hashlib.sha256(b).hexdigest() for n, b in bodies.items()})
    out = N.fetch(tmp_path, opener=lambda url, timeout: _Resp(bodies[url[len(N.SOURCE):]]))
    assert (out / "features_25S.csv").read_bytes() == b"data/natural_sd/features_25S.csv"
    with pytest.raises(ValueError, match="SHA-256"):
        N.fetch(tmp_path, opener=lambda url, timeout: _Resp(b"tampered"))


def test_fetch_refuses_oversized_files(tmp_path, monkeypatch):
    monkeypatch.setattr(N, "MAX_BYTES", 4)
    with pytest.raises(ValueError, match="larger"):
        N.fetch(tmp_path, opener=lambda url, timeout: _Resp(b"0123456789"))
