"""Retries, page caps and file safety for the Alpaca fetchers the owner runs on real data."""
import datetime as dt
import io
import json
import urllib.error

import pandas as pd
import pytest

from pumpml import bars as B
from pumpml import news as N
from pumpml import trades as T


class FakeResponse(io.BytesIO):
    def __enter__(self):
        return self

    def __exit__(self, *a):
        return False


def _http(code, retry_after=None):
    headers = {"Retry-After": retry_after} if retry_after is not None else {}
    return urllib.error.HTTPError("https://data.alpaca.markets/x", code, "err", headers, None)


@pytest.fixture
def waits(monkeypatch):
    slept = []
    monkeypatch.setattr(B, "_sleep", slept.append)
    return slept


def test_a_rate_limit_is_retried_with_the_servers_delay_and_then_succeeds(waits):
    replies = [_http(429, "3"), _http(503), {"ok": 1}]

    def opener(req, timeout):
        r = replies.pop(0)
        if isinstance(r, Exception):
            raise r
        return FakeResponse(json.dumps(r).encode())

    assert B._get("https://x", {}, opener) == {"ok": 1}
    assert waits == [3.0, 2.0]  # Retry-After first, then 2 ** attempt


def test_a_client_error_is_not_retried(waits):
    def opener(req, timeout):
        raise _http(403)

    with pytest.raises(urllib.error.HTTPError):
        B._get("https://x", {}, opener)
    assert waits == []


def test_retries_give_up_after_the_limit_and_the_backoff_is_capped(waits):
    def opener(req, timeout):
        raise _http(429, "600")

    with pytest.raises(urllib.error.HTTPError):
        B._get("https://x", {}, opener)
    assert waits == [B.MAX_BACKOFF] * B.RETRIES


def test_the_pacer_spaces_requests_by_the_per_minute_limit(monkeypatch):
    monkeypatch.setenv("ALPACA_REQUESTS_PER_MINUTE", "120")
    now, slept = [100.0], []

    def sleep(s):
        slept.append(s)
        now[0] += s

    p = B._Pacer()
    p.wait(sleep, lambda: now[0])
    p.wait(sleep, lambda: now[0])
    assert slept == [pytest.approx(0.5)]


def test_a_bars_page_loop_that_never_ends_is_cut_off():
    def opener(req, timeout):
        return FakeResponse(json.dumps({"bars": [], "next_page_token": "same"}).encode())

    with pytest.raises(B.Truncated):
        B.fetch_symbol("ABC", "2024-01-01T00:00:00Z", "2024-01-02T00:00:00Z", "k", "s", opener=opener)


def test_a_crash_mid_fetch_keeps_the_previous_complete_files(tmp_path):
    (tmp_path / "bars.csv").write_text("previous\n")
    (tmp_path / "coverage.json").write_text("[]")

    class Stop(BaseException):
        """Like Ctrl-C: not caught by the per-symbol handler."""

    def opener(req, timeout):
        raise Stop()

    eps = [{"id": "P1", "ticker": "ABC", "class": "pump", "start": "2024-01-05", "end": "2024-01-06"}]
    with pytest.raises(Stop):
        B.fetch(eps, tmp_path, key="k", secret="s", feed="iex", opener=opener)
    assert (tmp_path / "bars.csv").read_text() == "previous\n"
    assert (tmp_path / "coverage.json").read_text() == "[]"
    assert not list(tmp_path.glob("*.tmp"))


def test_one_failed_news_chunk_does_not_lose_the_others(tmp_path):
    symbols = [f"S{i:02d}" for i in range(12)]  # two chunks: ten, then two

    def opener(req, timeout=60):
        if "S00" in req.full_url:
            raise OSError("boom")
        return FakeResponse(json.dumps({"news": [{"id": 9, "symbols": ["S10"], "created_at": "2024-03-09T15:00:00Z",
                                                  "source": "x"}], "next_page_token": None}).encode())

    cov = N.fetch(symbols, tmp_path, days=5, key="k", secret="s", today=dt.date(2024, 3, 10), opener=opener)
    assert cov["stories"] == 1
    assert cov["news_errors"] == [{"symbols": symbols[:10], "error": "OSError"}]


def test_trades_bench_leaves_out_days_the_fetch_cut_off(tmp_path):
    rows = []
    for day in ("2024-01-05", "2024-01-08"):
        t = pd.date_range(f"{day} 09:30", periods=60, freq="1min", tz="America/New_York").tz_convert("UTC")
        for m in t:
            rows.append({"ticker": "ABC", "minute": m.strftime("%Y-%m-%dT%H:%M:%SZ"), "open": 1, "high": 1, "low": 1,
                         "close": 1, "volume": 100, "trades": 2, "bursts": 0})
    pd.DataFrame(rows, columns=T.COLUMNS).to_csv(tmp_path / "minutes.csv", index=False)
    eps = [{"id": "C1", "ticker": "ABC", "class": "control", "start": "2024-01-05", "end": "2024-01-08"}]
    full = T.bench(tmp_path / "minutes.csv", eps, coverage=[])
    assert full["episodes"][0]["days"] == 2 and full["incomplete_days_left_out"] == 0
    (tmp_path / "coverage.json").write_text(json.dumps([{"id": "C1", "ticker": "ABC", "incomplete_days": ["2024-01-08"]}]))
    cut = T.bench(tmp_path / "minutes.csv", eps)  # reads coverage.json beside minutes.csv
    assert cut["episodes"][0]["days"] == 1 and cut["incomplete_days_left_out"] == 1
    assert "left out" in T.markdown(cut)


def test_bars_bench_counts_episode_days_in_new_york_time(tmp_path):
    # 8 pm New York on Jan 4 is 01:00 UTC on Jan 5: the evening before the episode, so it must not count
    evening = pd.date_range("2024-01-04 20:00", periods=30, freq="1min", tz="America/New_York").tz_convert("UTC")
    pd.DataFrame({"ticker": "ABC", "timestamp": evening, "open": 1.0, "high": 1.0, "low": 1.0, "close": 1.0,
                  "volume": 100}).to_csv(tmp_path / "bars.csv", index=False)
    eps = [{"id": "P1", "ticker": "ABC", "class": "pump", "start": "2024-01-05", "end": "2024-01-05"}]
    assert B.bench(tmp_path / "bars.csv", eps)["episodes_with_bars"] == 0
