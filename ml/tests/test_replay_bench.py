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


def _chatter(df, scenario, mentions, new_share=0.0):
    d = df.copy()
    on = d.scenario == scenario
    d.loc[on, "mentions"] = mentions
    d.loc[on, "newAccountShare"] = new_share
    d["mentions"] = d["mentions"].fillna(0)
    d["newAccountShare"] = d["newAccountShare"].fillna(0)
    return R.add_long_views(d.drop(columns=[c for c in R.JAVA_VIEWS if c in d]))


def test_organic_crowd_keeps_an_ordinary_chatter_move_under_the_level():
    plain = _frame()
    crowd = _chatter(plain, "PUMP_FAST", 3)
    fast = crowd[crowd.scenario == "PUMP_FAST"]
    # the hour's organic mentions add up window by window; the crowd row fires from 5
    assert list(fast["organicCrowd"]) == [3.0, 6.0, 9.0]
    assert R.rules_shipped(fast).max() < R.LEVEL <= R.rules_shipped(fast, R.RULES_BEFORE).max()


def test_new_accounts_lower_the_organic_crowd_without_turning_it_off():
    crowd = _chatter(_frame(), "PUMP_FAST", 3, new_share=0.34)
    fast = crowd[crowd.scenario == "PUMP_FAST"]
    assert np.allclose(fast["organicCrowd"], [1.98, 3.96, 5.94])
    assert (fast["organicCrowdFirstTry"] == 0).all()  # the first crowd row stopped counting at 10% marked
    everyone_new = _chatter(_frame(), "PUMP_FAST", 3, new_share=1.0)
    fast = everyone_new[everyone_new.scenario == "PUMP_FAST"]
    assert (fast["organicCrowd"] == 0).all()
    assert R.rules_shipped(fast).max() >= R.LEVEL


def test_price_path_matches_long_view():
    idx = pd.date_range("2026-03-03 15:00", periods=12, freq="5min", tz="UTC")
    ret = pd.Series([0] * 7 + [0.1, 0.1, 0.1, -0.1, -0.1], index=idx, dtype=float)
    p = R.price_path(ret, idx)
    assert np.isclose(p["runUp60"][-1], 0.331)
    assert np.isclose(p["giveBack60"][-1], (1.331 - 1.331 * 0.81) / 0.331)
    dip = pd.Series([0] * 10 + [-0.2, 0.5], index=idx, dtype=float)
    q = R.price_path(dip, idx)
    assert np.isclose(q["runUp60"][-1], 0.5) and q["giveBack60"][-1] == 0


def test_a_dump_after_a_run_up_turns_the_news_rows_off_when_the_setting_is_on():
    row = pd.DataFrame({"return30": [0.3], "volume30": [1e6], "volumeRatio30": [20.0], "return": [0.0], "volume": [0.0],
                        "volumeRatio": [1.0], "return60": [0.0], "volume60": [0.0], "volumeRatio60": [1.0],
                        "newsOutlets6h": [1.0], "catalystPrecededMove": [1.0], "runUp60": [0.4], "giveBack60": [0.4]})
    assert R.rules_shipped(row, dump=True)[0] == 40
    assert R.rules_shipped(row.assign(giveBack60=0.6), dump=True)[0] == 75
    assert R.rules_shipped(row.assign(giveBack60=0.6))[0] == 40  # off by default


def test_stale_news_drops_the_news_rows_per_view_like_the_java_scorer():
    row = pd.DataFrame({"return30": [0.3], "volume30": [1e6], "volumeRatio30": [20.0], "return": [0.0], "volume": [0.0],
                        "volumeRatio": [1.0], "return60": [0.0], "volume60": [0.0], "volumeRatio60": [1.0],
                        "newsOutlets6h": [1.0], "catalystPrecededMove": [1.0], "minutesSinceCatalyst": [49.0]})
    assert R.rules_shipped(row, stale=True)[0] == 40  # the 30 minute view still counts the story
    assert R.rules_shipped(row.assign(minutesSinceCatalyst=50.0), stale=True)[0] == 75
    assert R.rules_shipped(row.assign(minutesSinceCatalyst=50.0))[0] == 40  # off by default
    assert R.rules_shipped(row.drop(columns="minutesSinceCatalyst"), stale=True)[0] == 40
