"""crypto_bench on a small made-up feature file (no network)."""
import gzip
import io

import numpy as np
import pandas as pd
import pytest

from pumpml import crypto_bench as C


def _event(idx, start, sym, rng, spike=True):
    t = pd.date_range(start - pd.Timedelta(hours=24), start + pd.Timedelta(hours=24), freq="60s")
    df = pd.DataFrame({"date": t, "pump_index": idx, "symbol": sym})
    for c in C.MARKET:
        df[c] = rng.normal(0, 0.01, len(t))
    for c in C.TIME:
        df[c] = 0.0
    df["gt"] = 0
    i = int(np.searchsorted(t, start))
    df.loc[i, "gt"] = 1
    if spike:
        for c in ("avg_price", "avg_volume", "avg_rush_order", "std_rush_order"):
            df.loc[i, c] = 1.0
    return df


@pytest.fixture
def data_dir(tmp_path):
    rng = np.random.default_rng(0)
    parts = [_event(i, pd.Timestamp(f"{2019 if i < 12 else 2020}-0{1 + i % 6}-0{1 + i % 5} 17:00:00"), f"C{i}", rng)
             for i in range(18)]
    no_label = _event(99, pd.Timestamp("2019-03-03 17:00:00"), "X", rng)
    no_label["gt"] = 0
    df = pd.concat(parts + [no_label])
    d = tmp_path / "labeled_features"
    d.mkdir()
    buf = io.BytesIO()
    with gzip.GzipFile(fileobj=buf, mode="wb") as g:
        g.write(df.to_csv(index=False).encode())
    (d / "features_25S.csv.gz").write_bytes(buf.getvalue())
    return tmp_path


def test_load_drops_events_without_a_start(data_dir):
    df = C.load(data_dir)
    assert 99 not in set(df["pump_index"])
    assert (df.loc[df["gt"] == 1, "rel"] == 0).all()


def test_events_count_catches_and_merge_false_alarms(data_dir):
    df = C.load(data_dir)
    one = df[df["pump_index"] == 0].reset_index(drop=True)
    ev = C.Events(one)
    s = np.zeros(len(one))
    s[one.index[one["rel"] == 0]] = 1  # the start
    far = one.index[(one["rel"] > 7200)][:3]  # three alerts in a row, one episode
    s[far] = 1
    s[one.index[one["rel"] < -7200][0]] = 1  # one more, far from the others
    r = ev.score(s, 0.5)
    assert r["caught"].tolist() == [True]
    assert r["fa_episodes"] == 2
    assert 1.8 < ev.coin_days < 2.0  # two days minus the excluded 70 minutes
    s2 = np.zeros(len(one))
    s2[one.index[one["rel"] == 240][:1]] = 1  # 4 minutes late: caught within 5 minutes, not within 1
    r2 = ev.score(s2, 0.5)
    assert r2["caught"].tolist() == [False] and r2["late"].tolist() == [True]


def test_threshold_respects_target(data_dir):
    df = C.load(data_dir)
    ev = C.Events(df)
    s = C.rank_rule(df, ["avg_price", "avg_volume"])(df)
    thr = C.pick_threshold(ev, s, 0.5)
    assert ev.score(s, thr)["fa_per_day"] <= 0.5


def test_bench_splits_by_time_and_reports_arms(data_dir):
    r = C.bench(data_dir, seeds=(0,), replicate=False)
    assert r["train_events"] == 12 and r["test_events"] == 6
    assert r["test_period"][0] >= "2020-01-01" and r["train_period"][1] < "2020-01-01"
    rule = r["arms"]["rule: price + volume"]["targets"][str(C.PRIMARY)]["test"]
    assert rule["caught"] == 6  # the made-up spikes are easy
    assert "LightGBM" in r["arms"] and "LightGBM" in r["vs_rule_at_primary"]
    assert "price + volume" in C.markdown(r)


def test_wilson_and_paired_diff():
    assert C.wilson(0, 0) == (0.0, 0.0)
    lo, hi = C.wilson(5, 10)
    assert lo < 0.5 < hi
    d = C.paired_diff([1, 1, 0, 0], [1, 0, 0, 0])
    assert d["diff"] == 0.25 and d["ci"][0] <= 0.25 <= d["ci"][1]


def test_average_precision_matches_the_step_definition():
    # ranks: 1 (pos), 0.8 (neg), 0.8 (pos), 0.1 (neg); the tie is one step: precision 1/1 at recall .5, 2/3 at recall 1
    assert C.average_precision([1, 0, 1, 0], [1.0, 0.8, 0.8, 0.1]) == pytest.approx(0.5 * 1 + 0.5 * 2 / 3)
    assert C.average_precision([0, 0], [0.3, 0.2]) == 0.0


def test_sequence_features_stay_inside_one_event_and_the_model_finds_the_jump(data_dir):
    df = C.load(data_dir)
    x = C.seq_features(df)
    assert x.shape[1] == len(C.MARKET) * (2 + len(C.SEQ_LAGS))
    first = df.groupby("pump_index").head(1).index
    assert (x.loc[first, "avg_price_d1"] == 0).all()  # no lag reaches into the previous event
    s = C.SeqLogit().fit(x, df["gt"]).score(x)
    assert s[df["gt"].to_numpy() == 1].min() > np.quantile(s[df["gt"].to_numpy() == 0], 0.99)
    folds = C.group_folds(df["pump_index"].to_numpy())
    assert all(len(set(folds[df["pump_index"].to_numpy() == e])) == 1 for e in df["pump_index"].unique())


def test_fetch_refuses_a_file_past_the_size_cap(tmp_path, monkeypatch):
    import io

    import pytest

    from pumpml import crypto_bench as cb

    monkeypatch.setattr(cb, "MAX_BYTES", 10)
    with pytest.raises(ValueError, match="larger than"):
        cb.fetch(tmp_path, opener=lambda url, timeout: io.BytesIO(b"x" * 11))
    assert cb.fetch(tmp_path, opener=lambda url, timeout: io.BytesIO(b"small")) == tmp_path
    assert (tmp_path / "LICENSE").read_bytes() == b"small"
