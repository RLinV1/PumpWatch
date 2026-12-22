import io
import json
import urllib.parse

import numpy as np
import pandas as pd

from pumpml import bars as B
from pumpml import news as N


class FakeResponse(io.BytesIO):
    def __enter__(self):
        return self

    def __exit__(self, *a):
        return False


def minute_bars(ticker, start, minutes, price, volume):
    t = pd.date_range(start, periods=minutes, freq="1min", tz="America/New_York").tz_convert("UTC")
    return pd.DataFrame({"ticker": ticker, "timestamp": t, "open": price, "high": price, "low": price, "close": price,
                         "volume": volume})


def test_fetch_keeps_only_id_symbol_time_and_source(tmp_path):
    calls = []

    def opener(req, timeout=60):
        calls.append(req)
        url = urllib.parse.urlparse(req.full_url)
        q = urllib.parse.parse_qs(url.query)
        if url.path.endswith("/news"):
            if "page_token" not in q:
                body = {"news": [{"id": 1, "symbols": ["XYZ", "OTHER"], "created_at": "2024-03-05T15:00:00Z",
                                  "source": "benzinga", "headline": "secret headline", "summary": "text"}],
                        "next_page_token": "p2"}
            else:
                body = {"news": [{"id": 2, "symbols": ["XYZ"], "created_at": "2024-03-09T15:00:00Z",  # a Saturday
                                  "source": "benzinga", "headline": "weekend"}], "next_page_token": None}
        else:
            body = {"bars": [{"t": "2024-03-05T15:01:00Z", "o": 1, "h": 1, "l": 1, "c": 1, "v": 10}],
                    "next_page_token": None}
        return FakeResponse(json.dumps(body).encode())

    cov = N.fetch(["xyz"], tmp_path, days=10, key="K", secret="SECRETVALUE", today=pd.Timestamp("2024-03-10").date(),
                  opener=opener)
    assert all(c.get_header("Apca-api-key-id") == "K" for c in calls)
    text = (tmp_path / "news.csv").read_text()
    assert "secret headline" not in text and "OTHER" not in text
    assert text.splitlines() == ["id,ticker,created_at,source", "1,XYZ,2024-03-05T15:00:00Z,benzinga",
                                 "2,XYZ,2024-03-09T15:00:00Z,benzinga"]
    assert cov["stories"] == 2
    assert [d["day"] for d in cov["days"]] == ["2024-03-05"]  # the Saturday story has no market day to score
    for p in tmp_path.iterdir():
        assert "SECRETVALUE" not in p.read_text()  # the secret is never written


def test_catalyst_columns_follow_ctx():
    w = pd.DataFrame({"ticker": "XYZ", "window_end": pd.to_datetime(
        ["2024-03-05T15:00:00Z", "2024-03-05T15:05:00Z", "2024-03-05T15:30:00Z", "2024-03-06T16:00:00Z"])})
    news = pd.DataFrame({"ticker": "XYZ", "source": ["a", "b"],
                         "created_at": pd.to_datetime(["2024-03-05T15:02:00Z", "2024-03-05T15:04:00Z"])})
    c = N.catalyst_columns(w, news)
    assert c["newsOutlets6h"].tolist() == [0, 2, 2, 0]
    assert c["minutesSinceCatalyst"].tolist() == [1440, 1, 26, 1440]
    assert c["catalystPrecededMove"].tolist() == [0, 0, 1, 0]  # story at or before the window's start, within 24 h


def test_bench_counts_the_extra_flags_stale_news_adds_on_a_slow_climb(tmp_path):
    quiet = minute_bars("XYZ", "2024-03-05 08:00", 60 * 9, 100.0, 1_000)
    climb = quiet.copy()
    t = climb["timestamp"].dt.tz_convert("America/New_York")
    up = (t >= pd.Timestamp("2024-03-05 10:30", tz="America/New_York")) & (
        t < pd.Timestamp("2024-03-05 11:30", tz="America/New_York"))
    after = t >= pd.Timestamp("2024-03-05 11:30", tz="America/New_York")
    step = np.cumsum(up.to_numpy())
    climb["close"] = 100.0 * (1.006 ** step)
    climb.loc[up, "volume"] = 80_000
    climb.loc[after, "volume"] = 1_000
    flat = minute_bars("ABC", "2024-03-05 08:00", 60 * 9, 50.0, 1_000)
    pd.concat([climb, flat]).assign(timestamp=lambda d: d["timestamp"].dt.strftime("%Y-%m-%dT%H:%M:%SZ")).to_csv(
        tmp_path / "bars.csv", index=False)
    pd.DataFrame({"id": ["1", "2"], "ticker": ["XYZ", "ABC"], "created_at": ["2024-03-05T15:00:00Z"] * 2,
                  "source": ["wire", "wire"]}).to_csv(tmp_path / "news.csv", index=False)
    r = N.bench(tmp_path / "news.csv", tmp_path / "bars.csv")
    by = {x["ticker"]: x for x in r["rows"]}
    assert r["stories"] == 2
    assert by["XYZ"]["flag_on"] and not by["XYZ"]["flag_off"] and by["XYZ"]["climbing_20_to_60"]
    assert not by["ABC"]["flag_on"] and not by["ABC"]["flag_off"]
    assert r["extra_with_stale"] == 1 and r["decision"].startswith("keep off")
    assert "Decision: keep off" in N.markdown(r)


def test_rules_used_are_the_market_and_catalyst_rows_of_rules_v1():
    feats = {f for f, _, _ in N.RULES_USED}
    assert feats == {"return", "volume", "volumeRatio", "newsOutlets6h", "catalystPrecededMove"}
    assert set(B.MARKET_RULES) <= set(N.RULES_USED)
