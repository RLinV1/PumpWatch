import numpy as np
import pandas as pd
import pytest

from pumpml import shadow, synth
from pumpml.split import three_way


def test_shadow_uses_disjoint_calibration_and_saves_both_arms(tmp_path, monkeypatch):
    _, cal, test = three_way(synth.make_pump_dataset())
    cal_path, test_path = (tmp_path / f"{part}.csv" for part in ("cal", "test"))
    cal.to_csv(cal_path, index=False)
    test.to_csv(test_path, index=False)

    candidate = tmp_path / "candidate"
    candidate.mkdir()
    for file in ("model.txt", "model.json"):
        (candidate / file).write_text("fixture")
    monkeypatch.setattr(shadow.model, "load", lambda _: (None, None, {"features": shadow.FEATURES}))
    monkeypatch.setattr(shadow.model, "score", lambda _model, _iso, frame: np.where(frame["label"], 80., 30.))
    report = shadow.run(cal_path, test_path, candidate, tmp_path / "report", 0)
    assert report["arms"]["candidate"]["evaluation"]["pump_recall"] == 1
    assert report["arms"]["candidate"]["evaluation"]["false_alerts"] == 0
    scores = pd.read_csv(tmp_path / "report" / "scores.csv")
    assert len(scores) == len(test) and {"rules_flag", "candidate_flag"} <= set(scores)
    episodes = pd.read_csv(tmp_path / "report" / "episodes.csv")
    assert len(episodes) == test.episode_id.nunique()
    assert episodes.candidate_first_flag.notna().sum() == report["arms"]["candidate"]["evaluation"]["caught"]
    with pytest.raises(ValueError, match="disjoint"):
        shadow.run(cal_path, cal_path, candidate, tmp_path / "overlap", 0)
    monkeypatch.setattr(shadow.model, "load", lambda _: (None, None, {
        "features": shadow.FEATURES, "calibrated_through": test.window_end.min().isoformat(),
    }))
    with pytest.raises(ValueError, match="overlaps"):
        shadow.run(cal_path, test_path, candidate, tmp_path / "overlap", 0)


def test_shadow_rejects_ambiguous_episode_identity(tmp_path):
    frame = synth.make_pump_dataset().head(2)
    frame.loc[1, "ticker"] = "OTHER"
    frame.to_csv(tmp_path / "bad.csv", index=False)
    with pytest.raises(ValueError, match="one ticker"):
        shadow.read_windows(tmp_path / "bad.csv")


def test_shadow_cooldown_and_reflag_margin():
    at = pd.Timestamp("2026-01-01T09:00:00Z")
    times = [at + pd.Timedelta(minutes=offset) for offset in (0, 5, 10, 39, 40, 42)]
    windows = pd.DataFrame({"window_end": times, "ticker": ["ABC"] * 5 + ["XYZ"]})
    hits = shadow.flags(windows, np.array([60, 69, 70, 79, 60, 60]), 60)
    assert hits.tolist() == [True, False, True, False, True, True]
