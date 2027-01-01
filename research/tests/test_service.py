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
