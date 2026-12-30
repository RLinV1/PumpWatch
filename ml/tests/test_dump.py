"""The dump signal replayed on minute bars, its decision rule, and its match with the Java defaults."""
import re
from pathlib import Path

import numpy as np
import pandas as pd

from pumpml import dump as D

JAVA = Path(__file__).resolve().parents[2] / "pipeline/src/main/java/dev/pumpwatch/pipeline/signals/SignalConfig.java"


def _day(ticker, day, closes, vols=None, highs=None):
    """Minute bars from 14:30 UTC (9:30 New York in January)."""
    t = pd.date_range(f"{day}T14:30:00Z", periods=len(closes), freq="1min")
    vols = vols if vols is not None else [1_000] * len(closes)
    return pd.DataFrame({"ticker": ticker, "timestamp": t, "open": closes, "high": highs or closes, "low": closes,
                         "close": closes, "volume": vols})


def test_defaults_match_signal_config():
    src = JAVA.read_text()

    def default(name):
        return float(re.search(r'@DefaultValue\("([\d.]+)"\) double ' + name + r"\b", src).group(1))
    assert (D.RUN_UP, D.DRAWDOWN, D.MIN_TRADE_DOLLARS) == (default("dumpRunUp"), default("dumpDrawdown"),
                                                           default("runUpMinTradeDollars"))


def test_fires_once_after_a_run_up_and_a_25_percent_fall():
    prev = _day("ABC", "2024-01-04", [10.0] * 5)
    pump = _day("ABC", "2024-01-05", [10, 12, 14, 13, 10.4, 10.0, 9.0], [1_000] * 7)  # high 14 (+40%), 10.4 is -26%
    f = D.fires(pd.concat([prev, pump]))
    assert len(f) == 1
    row = f.iloc[0]
    assert str(row["day"]) == "2024-01-05" and round(row["high_over_close"], 2) == 0.40
    assert row["from_high"] <= -0.25 and row["at"] == pump["timestamp"].iloc[4]


def test_no_fire_without_a_prior_day_a_big_enough_trade_or_a_big_enough_run_up():
    alone = _day("A", "2024-01-05", [10, 14, 10.0])  # no previous close to compare with
    small = pd.concat([_day("B", "2024-01-04", [10.0]), _day("B", "2024-01-05", [10, 14, 10.0], [1_000, 1_000, 100])])
    mild = pd.concat([_day("C", "2024-01-04", [10.0]), _day("C", "2024-01-05", [10, 12.5, 9.0])])  # +25% only
    assert D.fires(pd.concat([alone, small, mild])).empty


def test_bench_counts_episodes_and_control_days_and_decides(tmp_path):
    rng = np.random.default_rng(0)
    parts = [_day("PUMP", "2024-01-04", [10.0] * 5), _day("PUMP", "2024-01-05", [10, 13, 15, 11, 10])]
    for i, d in enumerate(pd.bdate_range("2024-01-02", periods=20)):
        parts.append(_day("CTRL", d.date().isoformat(), list(10 + rng.normal(0, 0.05, 5))))
    path = tmp_path / "bars.csv"
    pd.concat(parts).to_csv(path, index=False)
    eps = [{"id": "P1", "ticker": "PUMP", "class": "pump", "start": "2024-01-05", "end": "2024-01-05"},
           {"id": "C1", "ticker": "CTRL", "class": "control", "start": "2024-01-02", "end": "2024-01-25"},
           {"id": "X1", "ticker": "NONE", "class": "pump", "start": "2024-01-05", "end": "2024-01-05"}]
    r = D.bench(path, eps)
    assert r["episodes_with_bars"] == 2
    assert r["by_class"]["pump"] == {"episodes": 1, "fired": 1, "fire_rate": 1.0, "days": 1, "fires": 1,
                                     "fires_per_day": 1.0}
    assert r["by_class"]["control"]["fired"] == 0 and r["by_class"]["control"]["days"] == 20
    assert r["decision"].startswith("undecided")  # passes the rule, but on one pump and 20 control days
    big = {"pump": {"episodes": 6, "fired": 3, "fire_rate": 0.5, "days": 6, "fires": 3, "fires_per_day": 0.5},
           "control": {"episodes": 10, "fired": 0, "fire_rate": 0.0, "days": 200, "fires": 0, "fires_per_day": 0.0}}
    assert D.decision({"by_class": big}).startswith("turn on")
    assert "Decision: undecided" in D.markdown(r)


def by_class(pump_fired, pumps, neg_fired, negs, control_days=1000, control_fires=0):
    return {"by_class": {"pump": {"episodes": pumps, "fired": pump_fired, "fire_rate": pump_fired / pumps},
                         "control": {"episodes": negs, "fired": neg_fired, "days": control_days,
                                     "fires_per_day": control_fires / control_days}}}


def test_decision_rule():
    assert D.decision(by_class(4, 10, 1, 10)).startswith("turn on")
    assert D.decision(by_class(3, 10, 2, 10)).startswith("keep off")  # 30% < 2 x 20%
    assert D.decision(by_class(0, 10, 0, 10)).startswith("keep off")  # never fires on a pump
    assert D.decision(by_class(5, 10, 1, 10, 1000, 11)).startswith("keep off")  # 1.1% of control days
    assert D.decision({"by_class": {}}).startswith("undecided")
    assert D.decision({"by_class": {"pump": {"episodes": 1, "fired": 1, "fire_rate": 1.0}}}).startswith("undecided")
