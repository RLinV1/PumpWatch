import io
import json

import numpy as np
import pandas as pd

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
