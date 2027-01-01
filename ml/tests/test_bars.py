import io
import json

import numpy as np
import pandas as pd
import pytest

from pumpml import bars as B


class FakeResponse(io.BytesIO):
    def __enter__(self):
        return self

    def __exit__(self, *a):
        return False


def test_fetch_follows_pages_sends_keys_as_headers_and_records_coverage(tmp_path):
    calls = []

    def opener(req, timeout):
        calls.append(req)
        if "NOPE" in req.full_url:
            raise OSError("not found")
        page2 = "page_token=abc" in req.full_url
        body = {"bars": [{"t": f"2024-01-0{2 if page2 else 1}T15:00:00Z", "o": 1, "h": 1, "l": 1, "c": 1, "v": 100}],
                "next_page_token": None if page2 else "abc"}
        return FakeResponse(json.dumps(body).encode())

    eps = [{"id": "P1", "ticker": "ABC", "class": "pump", "start": "2024-01-05", "end": "2024-01-06"},
           {"id": "P2", "ticker": "NOPE", "class": "pump", "start": "2024-01-05", "end": "2024-01-06"}]
    cov = B.fetch(eps, tmp_path, key="k", secret="s", feed="iex", opener=opener)
    assert [c["bars"] for c in cov] == [2, 0] and cov[1]["error"] == "OSError"
    assert calls[0].get_header("Apca-api-key-id") == "k"
    query = dict(kv.split("=", 1) for kv in calls[0].full_url.split("?")[1].split("&"))
    assert "k" not in query.values() and "s" not in query.values()  # keys travel only in headers
    assert "feed=iex" in calls[0].full_url and "timeframe=1Min" in calls[0].full_url
    df = pd.read_csv(tmp_path / "bars.csv")
    assert list(df.columns) == B.COLUMNS and len(df) == 2


def test_fetch_needs_keys(monkeypatch, tmp_path):
    monkeypatch.delenv("ALPACA_KEY_ID", raising=False)
    monkeypatch.delenv("ALPACA_SECRET_KEY", raising=False)
    try:
        B.fetch([], tmp_path)
    except SystemExit as e:
        assert "ALPACA_KEY_ID" in str(e)
    else:
        raise AssertionError("expected SystemExit")


def _bars(ticker, closes, vols, start="2024-01-05T14:30:00Z"):
    t = pd.date_range(start, periods=len(closes), freq="1min")
    return pd.DataFrame({"ticker": ticker, "timestamp": t, "open": closes, "high": closes, "low": closes,
                         "close": closes, "volume": vols})


def test_a_slow_climb_flags_on_the_long_views_and_a_flat_day_does_not(tmp_path):
    n = 240
    calm = [10.0] * 120
    climb = list(10 * 1.008 ** np.arange(1, n - 120 + 1))  # +0.8% a minute: about 3% per 5 minutes, 20% per 30
    pump = _bars("PUMP", calm + climb, [2_000] * 120 + [40_000] * (n - 120))
    flat = _bars("FLAT", [10.0] * n, [2_000] * n)
    path = tmp_path / "bars.csv"
    pd.concat([pump, flat]).to_csv(path, index=False)
    eps = [{"id": "P1", "ticker": "PUMP", "class": "pump", "start": "2024-01-05", "end": "2024-01-05"},
           {"id": "C1", "ticker": "FLAT", "class": "control", "start": "2024-01-05", "end": "2024-01-05"},
           {"id": "X1", "ticker": "NONE", "class": "pump", "start": "2024-01-05", "end": "2024-01-05"}]
    r = B.bench(path, eps)
    assert r["episodes_with_bars"] == 2
    got = {e["id"]: e for e in r["episodes"]}
    assert got["P1"]["flagged"] and not got["C1"]["flagged"]
    w = B.windows(pd.read_csv(path, parse_dates=["timestamp"]))
    pumpw = w[w.ticker == "PUMP"]
    assert pumpw["return"].max() < 0.05  # no single 5 minute window would flag
    assert "Episodes with bars" in B.markdown(r)


def test_the_open_is_not_a_surge_every_morning():
    # flat 1,000 shares a minute over two sessions: every window reads as normal volume, at the open too
    day1 = _bars("FLAT", [10.0] * 390, [1_000] * 390, start="2024-01-04T14:30:00Z")
    day2 = _bars("FLAT", [10.0] * 390, [1_000] * 390, start="2024-01-05T14:30:00Z")
    w = B.windows(pd.concat([day1, day2]))
    second = w[w.window_end > pd.Timestamp("2024-01-05T00:00:00Z")]
    # the trailing sixty minutes read 12 at 09:35; the pipeline's baseline reads 1 all day, since each 09:30 open
    # hour holds 30 minutes and counts as half an hour (Ctx.sessionCover)
    assert np.allclose(second["volumeRatio"], 1.0)
    old = B.windows(pd.concat([day1, day2]), opening_half=False)
    old = old[old.window_end > pd.Timestamp("2024-01-05T00:00:00Z")]
    assert old["volumeRatio"].between(1.0, 1.1).all() and old["volumeRatio"].max() > 1.05


def _rate(vol, at):
    prior, known = B.hourly_baseline(vol, pd.DatetimeIndex([pd.Timestamp(at)]), 1)
    assert known[0]
    return prior[0]


def _minutes(start, n, size):
    return pd.Series([float(size)] * n, index=pd.date_range(start, periods=n, freq="1min"))


def test_the_opening_hour_counts_as_half_an_hour_as_ctx_does():
    # CtxOpeningHourTest: Jan 2, 9:30 New York is 14:30 UTC; 10 shares a minute from the open read 10 a minute
    vol = _minutes("2026-01-02T14:30:00Z", 90, 10)
    assert _rate(vol, "2026-01-02T16:00:00Z") == pytest.approx(10.0)


def test_summer_time_moves_the_opening_hour():
    vol = _minutes("2026-07-01T13:30:00Z", 30, 10)
    assert _rate(vol, "2026-07-01T15:00:00Z") == pytest.approx(10.0)  # 13:30 UTC is 9:30 in New York in July
    winter = _minutes("2026-01-02T13:30:00Z", 30, 10)  # 8:30 in New York in January: pre-market
    _, known = B.hourly_baseline(winter, pd.DatetimeIndex([pd.Timestamp("2026-01-02T15:00:00Z")]), 1)
    assert not known[0]


def test_pre_market_and_after_hours_bars_stay_out_of_the_baseline():
    # CtxOpeningHourTest.preMarketAndAfterHoursTradesStayOutOfTheBaseline
    vol = pd.concat([_minutes("2026-01-02T12:00:00Z", 1, 50_000), _minutes("2026-01-02T14:10:00Z", 1, 100),
                     _minutes("2026-01-02T14:31:00Z", 1, 300), _minutes("2026-01-02T15:00:00Z", 1, 600),
                     _minutes("2026-01-02T21:30:00Z", 1, 9_000)])
    # data began at 14:31 in the session: the 14:00 hour counts for 29 minutes (its cover), then 15:00 a full hour
    assert _rate(vol, "2026-01-02T22:00:00Z") == pytest.approx(900 / (29 / 60 + 1) / 60)
    assert B.regular_session(pd.DatetimeIndex(pd.to_datetime(["2026-01-02T14:29:00Z", "2026-01-02T14:30:00Z",
                                                                "2026-01-02T21:00:00Z", "2026-01-03T15:00:00Z"],
                                                               utc=True))).tolist() == [False, True, False, False]


def test_half_days_close_at_one_like_the_pipeline():
    # Session.closeMinute: Dec 24, 2026 (Thursday) and Nov 27, 2026 close at 13:00; Dec 24, 2027 is a Friday holiday
    idx = pd.DatetimeIndex(pd.to_datetime(["2026-12-24T17:59:00Z", "2026-12-24T18:00:00Z", "2026-11-27T18:30:00Z",
                                           "2026-11-20T18:30:00Z", "2025-07-03T18:30:00Z"], utc=True))
    assert B.regular_session(idx).tolist() == [True, False, False, True, False]
    assert B.close_minute(pd.Timestamp("2027-12-24").date()) == 16 * 60
    assert B.close_minute(pd.Timestamp("2027-11-26").date()) == 13 * 60


def test_bench_reports_the_opening_hour_baseline_beside_the_old_one(tmp_path):
    # a pump that starts at the open on its second day: both baselines see it, and the report says so
    rows = []
    for day in ("2024-01-04", "2024-01-05"):
        start = pd.Timestamp(f"{day}T14:30:00Z")
        for m in range(390):
            pump = day == "2024-01-05" and 5 <= m < 40
            price = 1.0 * (1 + 0.02 * (m - 4)) if pump else (1.7 if day == "2024-01-05" and m >= 40 else 1.0)
            rows.append({"ticker": "PMP", "timestamp": start + pd.Timedelta(minutes=m), "open": price, "high": price,
                         "low": price, "close": price * (1.02 if pump else 1.0), "volume": 50_000 if pump else 1_000})
    pd.DataFrame(rows).to_csv(tmp_path / "bars.csv", index=False)
    eps = [{"id": "P1", "ticker": "PMP", "class": "pump", "start": "2024-01-05", "end": "2024-01-05"}]
    r = B.bench(tmp_path / "bars.csv", eps)
    o = r["opening_hour"]
    assert o["full_hour_by_class"]["pump"]["flagged"] == r["by_class"]["pump"]["flagged"] == 1
    assert o["flag_changed"] == [] and o["decision"].endswith(": keep")
    assert "Opening hour in the volume baseline" in B.markdown(r)


def test_the_opening_decision_only_asks_to_revisit_when_the_old_baseline_does_strictly_better():
    half = {"pump": {"episodes_with_bars": 5, "flagged": 3}, "control": {"episodes_with_bars": 4, "flagged": 1}}
    more_pumps = {"pump": {"flagged": 4}, "control": {"flagged": 1}}
    assert B.opening_decision(half, more_pumps).endswith("revisit, the old baseline caught more pumps at no "
                                                         "false-flag cost")
    more_both = {"pump": {"flagged": 4}, "control": {"flagged": 1}, "news_mover": {"flagged": 1}}
    assert B.opening_decision(half, more_both).endswith(": keep")
    assert B.opening_decision(half, half).endswith(": keep")
    assert B.opening_decision({"control": {"episodes_with_bars": 2, "flagged": 0}}, {}).startswith("not measured")
