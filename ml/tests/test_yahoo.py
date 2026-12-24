"""The keyless Yahoo path with a fake yfinance module (no network)."""
import datetime as dt

import pandas as pd

from pumpml import dump, news, yahoo

NOW = dt.datetime(2026, 12, 24, 21, 0, tzinfo=dt.UTC)


def _frame(start, periods, freq, closes=None):
    idx = pd.date_range(start, periods=periods, freq=freq, tz="America/New_York")
    c = closes or [10.0] * periods
    return pd.DataFrame({"Open": c, "High": c, "Low": c, "Close": c, "Volume": [1000] * periods}, index=idx)


class FakeTicker:
    def __init__(self, yf, sym):
        self.yf, self.sym = yf, sym

    def history(self, start, end, interval, **kw):
        self.yf.calls.append((self.sym, interval, start, end))
        if self.sym == "GONE":
            return pd.DataFrame()
        if self.sym == "BOOM":
            raise RuntimeError("yahoo said no")
        if interval == "1d":
            return _frame(start.date().isoformat(), 5, "B")
        return _frame(start.strftime("%Y-%m-%d %H:%M"), 3, "min")

    def get_news(self, count, tab):
        return [{"id": "a1", "content": {"pubDate": "2026-12-22T15:00:00Z", "provider": {"displayName": "Wire"},
                                         "title": "not kept"}},
                {"uuid": "b2", "providerPublishTime": int(dt.datetime(2026, 12, 21, 16, tzinfo=dt.UTC).timestamp()),
                 "publisher": "Old shape"},
                {"id": "old", "content": {"pubDate": "2026-10-01T15:00:00Z"}},  # before the window
                {"content": {"pubDate": "2026-12-22T15:00:00Z"}}]  # no id: dropped


class FakeYf:
    def __init__(self):
        self.calls = []

    def Ticker(self, sym):
        return FakeTicker(self, sym)


def test_bars_use_daily_for_every_episode_and_minutes_only_within_30_days(tmp_path):
    yf = FakeYf()
    eps = [{"id": "P1", "ticker": "OLD", "class": "pump", "start": "2019-03-01", "end": "2019-03-05"},
           {"id": "C1", "ticker": "NEW", "class": "control", "start": "2026-12-15", "end": "2026-12-18"},
           {"id": "X", "ticker": "GONE", "class": "pump", "start": "2019-03-01", "end": "2019-03-02"},
           {"id": "Y", "ticker": "BOOM", "class": "pump", "start": "2019-03-01", "end": "2019-03-02"}]
    cov = yahoo.fetch_bars(eps, tmp_path, yf=yf, now=NOW)
    by = {c["id"]: c for c in cov}
    assert by["P1"]["bars"] == 0 and by["P1"]["interval"] is None and by["P1"]["daily_bars"] == 5
    assert by["C1"]["interval"] == "1m" and by["C1"]["bars"] > 0
    assert by["X"]["daily_bars"] == 0 and by["Y"]["error"] == "RuntimeError"
    assert all(i != "1m" for s, i, *_ in yf.calls if s == "OLD")
    for s, i, a, b in yf.calls:
        if i == "1m":
            assert b - a <= dt.timedelta(days=7) and a >= NOW - dt.timedelta(days=30)
    d = pd.read_csv(tmp_path / "daily.csv")
    assert set(d["ticker"]) == {"OLD", "NEW"} and list(d.columns) == ["ticker", "timestamp", "open", "high", "low",
                                                                      "close", "volume"]
    assert (tmp_path / "coverage.json").exists()


def test_news_keeps_id_time_and_publisher_only_and_fetches_news_day_bars(tmp_path):
    yf = FakeYf()
    cov = yahoo.fetch_news(["gme"], tmp_path, days=30, yf=yf, now=NOW)
    n = news.load_news(tmp_path / "news.csv")
    assert sorted(n["id"]) == ["a1", "b2"] and set(n["source"]) == {"Wire", "Old shape"}
    assert list(n.columns) == news.NEWS_COLUMNS  # no headline or text
    assert cov["stories"] == 2 and {d["day"] for d in cov["days"]} == {"2026-12-21", "2026-12-22"}
    assert all(i == "1m" for _, i, *_ in yf.calls)


def test_dump_bench_runs_on_daily_bars(tmp_path):
    rows = pd.DataFrame({"ticker": "ABC", "timestamp": ["2024-01-04T05:00:00Z", "2024-01-05T05:00:00Z"],
                         "open": [10, 10], "high": [10, 14], "low": [10, 9], "close": [10, 10], "volume": [1000, 1000]})
    p = tmp_path / "daily.csv"
    rows.to_csv(p, index=False)
    r = dump.bench(p, [{"id": "P", "ticker": "ABC", "class": "pump", "start": "2024-01-05", "end": "2024-01-05"}])
    assert r["by_class"]["pump"]["fired"] == 1  # high +40% over the last close, close 29% under the high
