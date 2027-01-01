import json

import numpy as np
import pandas as pd
import pytest

from pumpml import vol


def test_target_is_log_range_of_next_60_bars():
    n = 1000
    i = np.arange(n)
    bars = pd.DataFrame({"ticker": "X", "timestamp": pd.date_range("2025-01-01", periods=n, freq="min"),
                         "open": 10.0, "close": 10 + 0.001 * i, "high": 10.0 + i * 0.001, "low": 10.0 - i * 0.001,
                         "volume": 1.0})
    d = vol.build(bars)
    row = d[d["timestamp"] == pd.Timestamp("2025-01-01 07:30")]  # bar 450; the window is bars 451..510
    assert len(row) == 1
    assert np.isclose(row["target"].iloc[0], np.log((10 + 510 * 0.001) / (10 - 510 * 0.001)))


def test_no_lookahead_in_features():
    bars = vol.synth_bars(("AAA",), days=4)
    full = vol.build(bars)
    cut = bars[bars["timestamp"] < bars["timestamp"].iloc[-200]]
    part = vol.build(cut)
    m = part.merge(full, on=["ticker", "timestamp"])
    for c in ("rv5", "rv30", "rvd", "naive"):
        assert np.allclose(m[c + "_x"], m[c + "_y"])


def test_split_is_ordered_with_gap():
    d = vol.build(vol.synth_bars())
    tr, va, te = vol.split(d)
    assert tr["timestamp"].max() + pd.Timedelta(minutes=vol.HORIZON) < va["timestamp"].min()
    assert va["timestamp"].max() + pd.Timedelta(minutes=vol.HORIZON) < te["timestamp"].min()
    # no target window crosses a cut, overnight included
    assert tr["target_end"].max() < va["timestamp"].min()
    assert va["target_end"].max() < te["timestamp"].min()
    assert min(len(tr), len(va), len(te)) > 0


def test_baselines_scored_and_har_beats_naive_on_clustered_vol(tmp_path):
    rep = vol.run(vol.synth_bars(), str(tmp_path / "r.json"))
    for m in ("har_rv", "naive_last_hour"):
        for part in ("validation", "test"):
            assert np.isfinite(rep[m][part]["qlike"]) and np.isfinite(rep[m][part]["mae_log_range"])
    assert (tmp_path / "r.json").exists()
    assert rep["har_rv"]["test"]["mae_log_range"] < rep["naive_last_hour"]["test"]["mae_log_range"]


def test_quantile_models_and_coverage_correction(tmp_path):
    bars = vol.synth_bars(days=30)
    info = vol.train(bars, tmp_path / "vol-t", "t")
    assert abs(info["validation_coverage_corrected"] - 0.9) < 0.02
    saved = json.loads((tmp_path / "vol-t" / "model.json").read_text())
    assert saved["format"] == 2 and abs(saved["har_band_shift"]) < 1
    assert saved["coverage_shift"] == info["coverage_shift"] and saved["features"] == vol.FEATURES
    _, _, te = vol.split(vol.build(bars))
    med_b = vol.lgb.Booster(model_file=str(tmp_path / "vol-t" / "median.txt"))
    up_b = vol.lgb.Booster(model_file=str(tmp_path / "vol-t" / "upper.txt"))
    med, up = vol.predict_band(med_b, up_b, info["coverage_shift"], te)
    assert (up >= med).all()


def test_shift_fitted_on_validation_only():
    tr, va, te = vol.split(vol.build(vol.synth_bars(days=30)))
    m, u = vol._fit_q(tr, 0.5), vol._fit_q(tr, 0.9)
    shift = vol.fit_shift(m, u, va)
    assert vol.coverage(va["target"], vol.predict_band(m, u, shift, va)[1]) >= 0.9
    shocked = te.assign(target=te["target"] + 5.0)  # a different test period cannot move a validation-fitted shift
    assert vol.coverage(shocked["target"], vol.predict_band(m, u, shift, shocked)[1]) < 0.5


def test_qlike_zero_for_perfect_forecast():
    assert vol.qlike([0.1, 0.2], [0.1, 0.2]) == 0.0


def test_onnx_export_matches_boosters_and_reference(tmp_path):
    import onnxruntime as ort

    info = vol.train(vol.synth_bars(days=30), tmp_path / "vol-t", "t")
    d = tmp_path / "vol-t"
    ref = json.loads((d / "reference.json").read_text())
    x = np.array([[ref["features"][f] for f in vol.FEATURES]], dtype=np.float32)
    med = ort.InferenceSession(str(d / "median.onnx")).run(None, {"input": x})[0].ravel()[0]
    up = ort.InferenceSession(str(d / "upper.onnx")).run(None, {"input": x})[0].ravel()[0]
    assert abs(med - ref["expected_median"]) < 1e-4
    assert abs(max(max(up, med) + info["coverage_shift"], med) - ref["expected_upper"]) < 1e-4
    assert len(info["har_coef"]) == 4 and np.isfinite(info["har_band_shift"])
    assert abs(info["har_band_shift"]) < 1  # a log-range shift (the old log(log-range) residual gave about 5)


def test_a_flat_hour_is_left_out_and_qlike_stays_finite():
    b = vol.synth_bars(tickers=("AAA",), days=3)
    flat = (b.index >= 400) & (b.index < 600)  # a halt: high == low == close for 200 minutes
    b.loc[flat, ["high", "low", "close", "open"]] = 10.0
    d = vol.build(b)
    assert (d["target"] > 0).all() and (d["naive"] > 0).all()
    assert np.isfinite(vol.qlike([0.01, 0.0], [0.0, 0.02]))


def test_tod_and_gap_use_new_york_time_like_the_jvm():
    # one UTC bar file across the March daylight-saving change: the open is 14:30Z in winter, 13:30Z in summer
    rows = []
    for day, open_utc in (("2025-03-07", "14:30"), ("2025-03-10", "13:30")):
        for i, ts in enumerate(pd.date_range(f"{day} {open_utc}", periods=3, freq="min", tz="UTC")):
            rows.append({"ticker": "AAA", "timestamp": ts, "open": 10.0 + i, "high": 11.0 + i, "low": 9.0 + i,
                         "close": 10.5 + i, "volume": 100.0})
    b = pd.DataFrame(rows)
    tod = vol.exchange_time(b["timestamp"]).dt.hour * 60 + vol.exchange_time(b["timestamp"]).dt.minute
    assert list(tod[b["timestamp"].dt.minute == 30]) == [570, 570]
    gap = vol._gap(b)
    assert gap.iloc[0] == 0.0 and gap.iloc[3] == pytest.approx(np.log(10.0 / 12.5))
