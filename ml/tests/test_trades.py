import datetime as dt
import io
import json

import numpy as np
import pandas as pd

from pumpml import trades as T


class FakeResponse(io.BytesIO):
    def __enter__(self):
        return self

    def __exit__(self, *a):
        return False


def test_ms_reads_nanoseconds_offsets_and_whole_seconds():
    c = {}
    base = int(dt.datetime(2024, 1, 5, 14, 30, tzinfo=dt.UTC).timestamp()) * 1000
    assert T._ms("2024-01-05T14:30:00.123456789Z", c) == base + 123
    assert T._ms("2024-01-05T14:30:00.5Z", c) == base + 500
    assert T._ms("2024-01-05T14:30:00Z", c) == base
    assert T._ms("2024-01-05T09:30:00-05:00", c) == base


def test_minute_book_counts_milliseconds_with_two_or_more_prints():
    b = T.MinuteBook("ABC")
    for t, p in [("2024-01-05T14:30:01.100000001Z", 10), ("2024-01-05T14:30:01.100999Z", 11),  # same ms: burst
                 ("2024-01-05T14:30:01.100500Z", 12),  # still the same burst
                 ("2024-01-05T14:30:02.000Z", 9),  # alone
                 ("2024-01-05T14:31:00.007Z", 10), ("2024-01-05T14:31:00.007Z", 10)]:  # next minute's burst
        b.add(t, p, 100)
    rows = b.finish()
    assert [(r["minute"], r["trades"], r["bursts"]) for r in rows] == [
        ("2024-01-05T14:30:00Z", 4, 1), ("2024-01-05T14:31:00Z", 2, 1)]
    first = rows[0]
    assert (first["open"], first["high"], first["low"], first["close"], first["volume"]) == (10, 12, 9, 9, 400)


def test_fetch_follows_pages_keeps_a_burst_split_across_pages_and_sends_keys_as_headers(tmp_path):
    calls = []

    def opener(req, timeout):
        calls.append(req)
        if "NOPE" in req.full_url:
            raise OSError("not found")
        page2 = "page_token=abc" in req.full_url
        t = "2024-01-05T14:30:00.001Z"
        body = {"trades": [{"t": t, "p": 2.0, "s": 5}] if page2 else [{"t": t, "p": 1.0, "s": 5}],
                "next_page_token": None if page2 else "abc"}
        return FakeResponse(json.dumps(body).encode())

    eps = [{"id": "P1", "ticker": "ABC", "class": "pump", "start": "2024-01-05", "end": "2024-01-08"},
           {"id": "P2", "ticker": "ABC", "class": "pump", "start": "2024-01-05", "end": "2024-01-05"},
           {"id": "P3", "ticker": "NOPE", "class": "pump", "start": "2024-01-05", "end": "2024-01-05"}]
    cov = T.fetch(eps, tmp_path, key="k", secret="s", feed="iex", days=2, bars_csv=None, opener=opener)
    assert cov[0]["days"] == ["2024-01-05", "2024-01-08"]  # weekend skipped
    assert cov[1]["prints"] == 2 and cov[2]["errors"] == 1 and cov[2]["error"] == "OSError"
    assert len([c for c in calls if "ABC" in c.full_url]) == 4  # 2 days x 2 pages; P2's day was not fetched again
    assert calls[0].get_header("Apca-api-key-id") == "k"
    assert "k" not in calls[0].full_url.split("?")[1].split("=") and "s" not in calls[0].full_url.split("?")[1].split("=")
    assert "start=2024-01-05T09%3A00%3A00Z" in calls[0].full_url  # 4 am New York in winter
    m = pd.read_csv(tmp_path / "minutes.csv")
    assert list(m.columns) == T.COLUMNS and m["bursts"].tolist() == [1, 1] and m["trades"].tolist() == [2, 2]


def test_page_cap_marks_the_day_truncated():
    def opener(req, timeout):
        return FakeResponse(json.dumps({"trades": [{"t": "2024-01-05T14:30:00Z", "p": 1, "s": 1}],
                                        "next_page_token": "more"}).encode())
    rows, prints, cut = T.fetch_day("ABC", dt.date(2024, 1, 5), "k", "s", max_pages=3, opener=opener)
    assert cut and prints == 3 and rows[0]["bursts"] == 1


def test_pick_days_takes_the_busiest_days_from_bars(tmp_path):
    t = pd.to_datetime(["2024-01-02T15:00:00Z", "2024-01-03T15:00:00Z", "2024-01-04T15:00:00Z",
                        "2024-01-10T15:00:00Z"])
    pd.DataFrame({"ticker": "ABC", "timestamp": t, "open": 1, "high": 1, "low": 1, "close": 1.0,
                  "volume": [10, 300, 200, 999]}).to_csv(tmp_path / "bars.csv", index=False)
    eps = [{"id": "P1", "ticker": "ABC", "class": "pump", "start": "2024-01-02", "end": "2024-01-05"},
           {"id": "C1", "ticker": "ZZZ", "class": "control", "start": "2024-01-02", "end": "2024-01-05"}]
    got = T.pick_days(eps, tmp_path / "bars.csv", days=2)
    assert got["P1"] == [dt.date(2024, 1, 3), dt.date(2024, 1, 4)]  # the 10th is outside the window
    assert got["C1"] == [dt.date(2024, 1, 2), dt.date(2024, 1, 3)]  # no bars: first days


def _minutes(ticker, day, closes, vols, bursts, start="14:30"):
    t = pd.date_range(f"{day}T{start}:00Z", periods=len(closes), freq="1min")
    return pd.DataFrame({"ticker": ticker, "minute": t, "open": closes, "high": closes, "low": closes,
                         "close": closes, "volume": vols, "trades": 10, "bursts": bursts})


def test_volume_baseline_uses_completed_active_hours_within_seven_days():
    old = _minutes("ABC", "2023-12-29", [10.0], [1200], [0], start="15:00")  # 10:00 in New York: a full first hour
    recent = _minutes("ABC", "2024-01-05", [10.0], [2400], [0], start="14:30")
    latest = _minutes("ABC", "2024-01-08", [10.0], [2400], [0], start="14:30")
    ratios = T.windows(pd.concat([old, recent, latest]))["volumeRatio"]
    # A quiet weekend adds no hours. The December 29 bucket is outside the January 8 window's seven-day lookback, and
    # January 5's 9:30 opening hour counts as half an hour (Ctx.sessionCover): 2,400 over 30 minutes, 400 a window.
    np.testing.assert_allclose(ratios, [1.0, 24.0, 6.0])


def test_burst_ratio_follows_long_view():
    n = 90
    m = _minutes("ABC", "2024-01-05", [10.0] * n, [1000] * n, [1] * n)
    w = T.windows(m)["burstRatio"].tolist()
    # 1 burst a minute, 5 a window. Neutral until 6 earlier windows exist; the mean is over 12 windows, a missing one
    # counting as none (as in LongView), so 5 / (30 / 12) = 2, and 1 once the whole hour is there
    assert w[:6] == [1.0] * 6 and w[6] == 2.0
    assert np.allclose(w[12:], 1.0)


def test_bursts_with_a_rising_price_lift_a_borderline_window_over_the_flag_level(tmp_path):
    calm = 60
    up = list(10 * 1.021 ** np.arange(1, 6))  # about +11% in the last window: 20 points
    pump = _minutes("PUMP", "2024-01-05", [10.0] * calm + up, [20_000] * calm + [150_000] * 5,
                    [0] * calm + [20] * 5)  # 100 bursts against none before: ratio 100, +20
    sweep = _minutes("FLAT", "2024-01-05", [10.0] * (calm + 5), [20_000] * (calm + 5),
                     [0] * calm + [20] * 5)  # same bursts, flat price: no points
    path = tmp_path / "minutes.csv"
    pd.concat([pump, sweep]).to_csv(path, index=False)
    eps = [{"id": "P1", "ticker": "PUMP", "class": "pump", "start": "2024-01-05", "end": "2024-01-05"},
           {"id": "C1", "ticker": "FLAT", "class": "control", "start": "2024-01-05", "end": "2024-01-05"}]
    r = T.bench(path, eps)
    got = {e["id"]: e for e in r["episodes"]}
    # return 20, volume 750k 10, volume ratio 7.5 10; the 30 and 60 minute views also reach 40; bursts add 20
    assert got["P1"]["max_score"] == 40 and got["P1"]["max_score_bursts"] == 60
    assert got["P1"]["flagged_bursts"] and not got["P1"]["flagged"]
    assert not got["C1"]["flagged_bursts"] and got["C1"]["burst_windows"] == 0
    assert r["by_class"]["pump"]["newly_flagged"] == 1
    assert "Flagged with" in T.markdown(r)
