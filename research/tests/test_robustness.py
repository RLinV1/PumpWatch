"""Edge cases that used to turn a good request into an error: infinite returns, malformed flags, cache races."""

from __future__ import annotations

import json
import math
import threading
import time
from http.server import BaseHTTPRequestHandler, HTTPServer

import pytest

from evals import fixtures
from portfolio_risk import cache, tools
from portfolio_risk.lookup import _num


def test_num_maps_nan_and_infinity_to_none():
    assert _num(float("inf")) is None and _num(float("-inf")) is None and _num(math.nan) is None
    assert _num(None) is None and _num(1.23456, 2) == 1.23


@pytest.fixture
def messy_flags(monkeypatch):
    """A web server whose flag list holds rows that are not shaped like flags."""
    flags = [None, "x", {"ticker": "GME"}, {"ticker": "GME", "evidence": "bad"}, {"ticker": "GME", "evidence": {}}]
    flags += fixtures.FLAGS

    class Handler(BaseHTTPRequestHandler):
        def do_GET(self):
            path = self.path.split("?")[0]
            data = {"/api/v1/watchlist": [None, *fixtures.WATCHLIST], "/api/v1/flags": flags}.get(path, ["not", "a", "dict"])
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.end_headers()
            self.wfile.write(json.dumps({"notice": "n", "mode": "live", "data": data}).encode())

        def log_message(self, *args):
            pass

    server = HTTPServer(("127.0.0.1", 0), Handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    monkeypatch.setenv("PUMPWATCH_API_URL", f"http://127.0.0.1:{server.server_port}")
    yield
    server.shutdown()


def test_malformed_flags_are_skipped_not_fatal(messy_flags):
    r = tools.get_pump_risk("GME")
    assert "error" not in r and r["tracked"] is True and r["score"] == 74
    assert r["recent_flags"][0] == {"raised_at": None, "score": None, "posts": None, "trades": None,
                                    "top_contributors": [], "catalyst": None}
    assert any(f["score"] == 74 for f in r["recent_flags"])
    assert r["sentiment"]["available"] is False  # a sentiment body that is not an object reads as not collected


def test_cache_evicts_expired_entries_first(monkeypatch):
    monkeypatch.setattr(cache, "_local", {})
    monkeypatch.setattr(cache, "_MAX_KEYS", 3)
    cache.cache_set_json("keep", 1, 60)
    cache._local["old1"] = (time.monotonic() - 1, 0)
    cache._local["old2"] = (time.monotonic() - 1, 0)
    cache.cache_set_json("new", 2, 60)
    assert set(cache._local) == {"keep", "new"}


def test_cache_survives_concurrent_writers_at_its_cap(monkeypatch):
    monkeypatch.setattr(cache, "_local", {})
    monkeypatch.setattr(cache, "_MAX_KEYS", 50)
    errors = []

    def writer(n):
        try:
            for i in range(2000):
                cache.cache_set_json(f"{n}-{i}", i, 60)
                cache.cache_get_json(f"{n}-{i - 1}")
        except Exception as e:  # noqa: BLE001
            errors.append(e)

    threads = [threading.Thread(target=writer, args=(n,)) for n in range(8)]
    for t in threads:
        t.start()
    for t in threads:
        t.join()
    assert errors == [] and len(cache._local) <= 50
