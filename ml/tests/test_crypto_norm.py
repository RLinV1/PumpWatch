"""crypto_norm on small made-up events (no network)."""
import gzip
import io

import numpy as np
import pandas as pd
import pytest

from pumpml import crypto_bench as C
from pumpml import crypto_norm as N


@pytest.fixture
def data_dir(tmp_path):
    rng = np.random.default_rng(2)
    parts = []
    for i in range(12):
        start = pd.Timestamp(f"{2019 if i < 8 else 2020}-0{1 + i % 6}-0{1 + i % 5} 17:00:00")
        t = pd.date_range(start - pd.Timedelta(hours=24), start + pd.Timedelta(hours=24), freq="60s")
        df = pd.DataFrame({"date": t, "pump_index": i, "symbol": f"C{i}", "gt": 0})
        for c in C.MARKET + C.TIME:
            df[c] = rng.normal(0, 0.01, len(t)) if c in C.MARKET else 0.0
        k = int(np.searchsorted(t, start))
        df.loc[k, "gt"] = 1
        df.loc[k, ["avg_price", "avg_volume", "avg_rush_order"]] = 1.0
        parts.append(df)
    d = tmp_path / "labeled_features"
    d.mkdir()
    buf = io.BytesIO()
    with gzip.GzipFile(fileobj=buf, mode="wb") as g:
        g.write(pd.concat(parts).to_csv(index=False).encode())
    (d / "features_25S.csv.gz").write_bytes(buf.getvalue())
    return tmp_path


def test_inputs_look_only_backwards_and_wait_for_history():
    t = pd.date_range("2024-01-01", periods=60, freq="60s")
    df = pd.DataFrame({"pump_index": 0, "date": t, "avg_price": 0.0, "avg_volume": 1.0, "avg_rush_order": 0.0})
    df.loc[59, "avg_price"] = 0.5
    z = N.self_normalized(df, {c: 0.1 for c in N.COLS})
    assert (z["avg_price"].iloc[:30] == 0).all()  # under 30 chunks of history
    assert z["avg_price"].iloc[59] == 5.0  # 0.5 above a flat past, over the 0.1 floor
    assert (z["avg_volume"] == 0).all()  # a steady input is never unusual
    df.loc[59, "avg_price"] = 0.0
    assert N.self_normalized(df, {c: 0.1 for c in N.COLS})["avg_price"].iloc[58] == 0.0  # a later chunk changes nothing


def test_floors_come_from_non_zero_training_values():
    tr = pd.DataFrame({"avg_price": [0, 0, 0.2, -0.4], "avg_volume": [0, 1, 3, 0], "avg_rush_order": [0, 0, 0, 0]})
    f = N.scale_floors(tr)
    assert np.isclose(f["avg_price"], 0.3) and f["avg_volume"] == 2.0 and f["avg_rush_order"] == N.FLOOR


def test_bench_reports_three_arms_and_paired_differences(data_dir):
    r = N.bench(data_dir)
    assert set(r["arms"]) == {N.BASE, N.NORM, N.EITHER}
    assert set(r["vs_baseline"]) == {str(t) for t in N.TARGETS}
    assert "_caught" not in r["arms"][N.BASE]["0.1"]
    assert N.markdown(r).count("\n| ") == 2 + 3 * len(N.TARGETS)
    assert r["arms"][N.BASE]["2.0"]["test"]["caught"] == 4  # the made-up spikes are easy
