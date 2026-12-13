import numpy as np
import pandas as pd

from pumpml import replay_bench as R


def _episode(eid, scenario, label, rets, vols, ratios, filings=0):
    start = pd.Timestamp("2026-03-03T15:00:00Z")
    rows = []
    for i, (r, v, vr) in enumerate(zip(rets, vols, ratios)):
        end = start + pd.Timedelta(minutes=5 * (i + 1))
        rows.append({"episode_id": eid, "ticker": f"T{eid}", "scenario": scenario, "kind": "x", "label": label,
                     "window_end": end, "peak_time": start + pd.Timedelta(minutes=5 * len(rets)) if label else pd.NaT,
                     "event_start": start, "event_end": start + pd.Timedelta(minutes=5 * len(rets)), "in_event": 1,
                     "flagged_java": 0, "java_score": np.nan, "return": r, "volume": v, "volumeRatio": vr,
                     "filings24h": filings, "newsOutlets6h": 0, "catalystPrecededMove": int(filings > 0)})
    return rows


def _frame():
    rows = []
    rows += _episode(0, "PUMP_FAST", 1, [0.02, 0.2, 0.1], [5e4, 2e6, 1e6], [2, 30, 10])        # 35+20+20 = 75
    rows += _episode(1, "PUMP_SLOW", 1, [0.03] * 6, [2e5] * 6, [8] * 6)                     # 5 min: 10+10 = 20
    rows += _episode(2, "NEWS_MOVER", 0, [0.2, 0.05], [2e6, 1e6], [30, 10], filings=1)       # 75-20-15 = 40
    rows += _episode(3, "QUIET", 0, [0.0, 0.01], [1e4, 1e4], [1, 1])
    return R.add_long_views(pd.DataFrame(rows).sort_values(["episode_id", "window_end"]).reset_index(drop=True))


def test_rule_table_matches_the_documented_points():
    df = _frame()
    s = R.table_score(df, R.RULES)
    assert s.max() == 75
    assert R.table_score(df[df.scenario == "NEWS_MOVER"], R.RULES).max() == 40


def test_thirty_minute_view_chains_six_windows():
    df = _frame()
    slow = df[df.scenario == "PUMP_SLOW"]
    assert np.isclose(slow["return30"].iloc[-1], 1.03 ** 6 - 1)
    assert np.isclose(slow["volumeRatio30"].iloc[-1], 8)
    # 19.4% over 30 minutes earns the 0.15 price-jump row, which the 5 minute view never reaches
    assert R.rules_view(slow, 30).max() > R.table_score(slow, R.RULES).max()
    # only six windows exist, so the 60 minute view counts the six missing ones as flat
    assert np.isclose(slow["return60"].iloc[-1], 1.03 ** 6 - 1)
    assert np.isclose(slow["volumeRatio60"].iloc[-1], (8 * 6 + 6) / 12)
    assert (R.rules_shipped(slow) >= R.rules_view(slow, 30)).all()


def test_episode_metrics_count_pumps_caught_and_negatives_flagged():
    df = _frame()
    ep = R.episode_table(df, R.table_score(df, R.RULES))
    m = R.summarize(ep, 60)
    assert m["recall"] == 0.5 and m["false_flag_rate"] == 0.0 and m["precision"] == 1.0
    assert m["by_scenario"]["PUMP_SLOW"]["recall"] == 0.0
    assert m["median_lead_minutes"] == -5.0  # first window at 60+ ends 5 minutes before the peak
