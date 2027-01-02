from __future__ import annotations

import pytest
from fastapi.testclient import TestClient

from api import service


@pytest.fixture
def client():
    return TestClient(service.app)


def test_lookup_route(client):
    ok = client.get("/lookup/AAPL")
    assert ok.status_code == 200 and ok.json()["dataMode"] == "mock"
    assert client.get("/lookup/aapl").status_code == 400
    assert client.get("/healthz").json() == {"ok": True}


def test_a_share_class_ticker_is_looked_up(client):
    ok = client.get("/lookup/BRK.B")
    assert ok.status_code == 200 and ok.json()["ticker"] == "BRK.B"
    assert client.get("/lookup/BRK.BBB").status_code == 400


def test_an_unknown_ticker_is_remembered_and_not_looked_up_again(client, monkeypatch):
    calls = []

    def missing(ticker):
        calls.append(ticker)
        raise ValueError("no data")

    monkeypatch.setattr(service, "lookup", missing)
    monkeypatch.setattr(service, "_misses", {})
    assert client.get("/lookup/QQQQX").status_code == 404
    assert client.get("/lookup/QQQQX").status_code == 404
    assert calls == ["QQQQX"]


def test_a_miss_during_a_provider_outage_is_only_held_briefly(client, monkeypatch):
    def missing(ticker):
        raise ValueError("empty frame")

    monkeypatch.setattr(service, "lookup", missing)
    monkeypatch.setattr(service, "_misses", {})
    monkeypatch.setattr(service, "_provider_up", lambda: False)
    assert client.get("/lookup/AAPL").status_code == 404
    until = service._misses["AAPL"] - service.time.monotonic()
    assert 0 < until <= service.OUTAGE_TTL

    monkeypatch.setattr(service, "_provider_up", lambda: True)
    assert client.get("/lookup/QQQQX").status_code == 404
    assert service._misses["QQQQX"] - service.time.monotonic() > service.OUTAGE_TTL


def test_lookups_past_the_concurrency_cap_are_told_to_retry(client, monkeypatch):
    monkeypatch.setattr(service, "_lookup_slots", __import__("threading").BoundedSemaphore(1))
    service._lookup_slots.acquire()  # one lookup already running
    try:
        assert client.get("/lookup/AAPL").status_code == 429
    finally:
        service._lookup_slots.release()


def test_the_provider_check_asks_the_provider_not_the_cache(monkeypatch):
    # every lookup caches SPY, so a cache read said "up" during an outage and misses were held for ten minutes
    monkeypatch.setattr(service.config, "use_mock_data", lambda: False)
    monkeypatch.setattr(service.market_data, "get_prices", lambda *a, **k: (_ for _ in ()).throw(AssertionError("cache")))

    def empty(tickers, days):
        raise service.market_data.DataUnavailableError("yfinance returned an empty frame")

    monkeypatch.setattr(service.market_data, "_download_yf", empty)
    assert service._check_provider() is False
    import pandas as pd
    monkeypatch.setattr(service.market_data, "_download_yf", lambda t, d: pd.DataFrame({"SPY": [1.0]}))
    assert service._check_provider() is True


def test_the_askers_address_reaches_the_web_server_with_the_tools_calls(client, monkeypatch):
    seen = {}

    class Resp:
        def raise_for_status(self):
            pass

        def json(self):
            return {"data": {}, "mode": "mock"}

    def fake_get(url, timeout, headers):
        seen["headers"] = headers
        return Resp()

    import httpx
    monkeypatch.setattr(httpx, "get", fake_get)
    token = service.tools.ASKER.set("203.0.113.7")
    try:
        service.tools._pumpwatch_get("http://web:3000", "/api/v1/watchlist")
    finally:
        service.tools.ASKER.reset(token)
    assert seen["headers"] == {"X-Forwarded-For": "203.0.113.7"}
    token = service.tools.ASKER.set("evil\r\nX: y")
    try:
        service.tools._pumpwatch_get("http://web:3000", "/api/v1/watchlist")
    finally:
        service.tools.ASKER.reset(token)
    assert seen["headers"] == {}
