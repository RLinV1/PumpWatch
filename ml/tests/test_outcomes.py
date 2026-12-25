"""outcomes-report: ordinary-stock base rates from bars, and the verdicts on the flags' track record."""
import io
import json

import pandas as pd

from pumpml import outcomes as O


def _days(ticker, closes):
    """One bar a day at 20:59 UTC (3:59 PM New York in January), from Jan 2 2024, on business days."""
    t = pd.bdate_range("2024-01-02", periods=len(closes)) + pd.Timedelta(hours=20, minutes=59)
    return pd.DataFrame({"ticker": ticker, "timestamp": t.tz_localize("UTC"), "close": closes})


def test_base_rates_measure_each_control_day_like_a_flag():
    # day 0 -> 10, day 1 -> 8.9 (fell 11%), then flat: only day 0's 1 day horizon fell, nothing gave back 25%
    bars = pd.concat([_days("CTRL", [10, 8.9, 8.9, 8.9, 8.9, 8.9, 8.9, 8.9]), _days("PUMP", [1, 5, 2, 2, 2, 2, 2, 2])])
    eps = [{"ticker": "CTRL", "class": "control", "start": "2024-01-02", "end": "2024-01-11"},
           {"ticker": "PUMP", "class": "pump", "start": "2024-01-02", "end": "2024-01-11"}]
    b = O.base_rates(bars, eps)
    assert b[1440] == {"days": 7, "dumped": 0, "fell": 1}  # the last day has no next bar to measure at
    assert b[7200]["days"] == 4 and b[7200]["fell"] == 1  # 5 calendar days ahead has a bar for Jan 2 to Jan 5
    assert O.base_rates(pd.DataFrame(columns=["ticker", "timestamp", "close"]), eps)[60]["days"] == 0


def band(h, name, flags, dumped, fell, med=0.0):
    return {"horizonMinutes": h, "band": name, "flags": flags, "dumped": dumped, "fellTenPercent": fell,
            "medianReturn": med, "medianPeakReturn": 0.1, "noTrade": 0}


BASE = {60: {"days": 1000, "dumped": 0, "fell": 5}, 1440: {"days": 1000, "dumped": 2, "fell": 20},
        7200: {"days": 1000, "dumped": 5, "fell": 60}}


def test_verdicts_read_the_five_day_bands():
    r = O.report({"days": 90, "bands": [band(7200, "60-79", 40, 4, 8), band(7200, "100+", 30, 10, 18)]}, BASE)
    assert r["verdicts"]["above_ordinary_stocks"].startswith("yes: in band 60-79, 100+")  # 8/40 vs 6%, 18/30 vs 6%
    assert r["verdicts"]["higher_bands_worse"].startswith("yes: band 100+")
    flat = O.report({"days": 90, "bands": [band(7200, "60-79", 40, 1, 3), band(7200, "80-99", 25, 1, 2)]}, BASE)
    assert flat["verdicts"]["above_ordinary_stocks"].startswith("no")
    assert flat["verdicts"]["higher_bands_worse"].startswith("not shown")


def test_verdicts_wait_for_enough_flags_and_for_bars():
    few = O.report({"days": 90, "bands": [band(7200, "60-79", 5, 3, 4)]}, BASE)
    assert few["verdicts"]["above_ordinary_stocks"].startswith("undecided")
    assert few["verdicts"]["higher_bands_worse"].startswith("undecided")
    young = O.report({"days": 90, "bands": [band(60, "60-79", 50, 0, 2)]}, BASE)
    assert young["verdicts"]["above_ordinary_stocks"].startswith("undecided: no flag has reached")
    nobars = O.report({"days": 90, "bands": [band(7200, "60-79", 40, 4, 8)]}, {})
    assert nobars["verdicts"]["above_ordinary_stocks"].startswith("undecided: no control bars")
    assert "n/a" in O.markdown(nobars)


def test_fetch_reads_the_summary_from_the_given_api_only():
    seen = []

    class R(io.BytesIO):
        def __enter__(self):
            return self

        def __exit__(self, *a):
            return False

    def opener(url, timeout):
        seen.append(url)
        return R(json.dumps({"notice": "x", "data": {"days": 30, "bands": []}}).encode())

    assert O.fetch_summary("http://127.0.0.1/", 30, opener) == {"days": 30, "bands": []}
    assert seen == ["http://127.0.0.1/api/v1/outcomes/summary?days=30"]
    try:
        O.fetch_summary("file:///etc/passwd", 30, opener)
    except SystemExit:
        pass
    else:
        raise AssertionError("expected SystemExit")


def test_run_writes_the_report_from_a_saved_summary(tmp_path):
    s = tmp_path / "summary.json"
    s.write_text(json.dumps({"notice": "x", "data": {"days": 90, "bands": [band(7200, "60-79", 40, 4, 8)]}}))
    out = tmp_path / "r.json"
    r = O.run("http://unused", 90, tmp_path / "missing.csv", [], out, s)
    assert json.loads(out.read_text())["rows"][0]["flags"] == 40 and r["rows"][0]["base_days"] == 0
