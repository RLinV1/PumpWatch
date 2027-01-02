"""Pumpwatch private lookup and flag-assistant service. Only ``web/server.mjs`` talks to it; it publishes no port.

Run:  USE_MOCK_DATA=1 uvicorn api.service:app --host 0.0.0.0 --port 8090

The assistant explains Pumpwatch flags and risk. It is read-only and never gives buy or sell advice.
"""

from __future__ import annotations

import re
import threading
import time
from collections import deque

from fastapi import FastAPI, Header, HTTPException
from pydantic import BaseModel, Field

from portfolio_risk import config, tools
from portfolio_risk.agent.client import run_agent
from portfolio_risk.agent.guard import looks_like_advice
from portfolio_risk.data import market_data
from portfolio_risk.data.market_data import SOFT_ERRORS
from portfolio_risk.lookup import lookup

ASSISTANT_NOTICE = "Not investment advice. Pumpwatch is a non-commercial project."
MAX_QUESTION = 300
GLOBAL_PER_MINUTE = 30  # spend guard behind the web server's per-client limit: agent runs per minute in total
MAX_CONCURRENT_RUNS = 3  # each run is a ~110 MB subprocess; the per-minute cap limits starts, not how many live at once
MAX_SOURCES = 8
MAX_CONCURRENT_LOOKUPS = 8  # a cold lookup can hold a worker for seconds; the rest of the pool stays free
MISS_TTL = 600.0  # an unknown ticker is answered from memory for ten minutes instead of asking the provider again
OUTAGE_TTL = 30.0  # a miss while the provider itself is failing: a short pause, so real tickers come back soon
MAX_CONTEXT = 600

app = FastAPI(title="Pumpwatch lookup and flag assistant", docs_url=None, redoc_url=None, openapi_url=None)


@app.get("/healthz")
def healthz() -> dict:
    return {"ok": True}


_lookup_slots = threading.BoundedSemaphore(MAX_CONCURRENT_LOOKUPS)
_misses: dict[str, float] = {}  # ticker -> when the miss expires (monotonic); bounded below
_misses_lock = threading.Lock()


def _recent_miss(ticker: str, now: float) -> bool:
    with _misses_lock:
        until = _misses.get(ticker)
        if until is not None and until <= now:
            del _misses[ticker]
            return False
        return until is not None


def _remember_miss(ticker: str, now: float, ttl: float = MISS_TTL) -> None:
    with _misses_lock:
        if len(_misses) >= 1000:
            _misses.pop(next(iter(_misses)), None)
        _misses[ticker] = now + ttl


_provider_state = {"until": 0.0, "up": True}  # the last benchmark check, reused for PROVIDER_CHECK_TTL seconds
PROVIDER_CHECK_TTL = 30.0


_provider_check = threading.Lock()


def _provider_up() -> bool:
    now = time.monotonic()
    if now < _provider_state["until"]:
        return _provider_state["up"]
    # one check at a time: the others use the last answer rather than each asking Yahoo (with retries) at once
    if not _provider_check.acquire(blocking=False):
        return _provider_state["up"]
    try:
        up = _check_provider()
        _provider_state.update(until=time.monotonic() + PROVIDER_CHECK_TTL, up=up)
        return up
    finally:
        _provider_check.release()


def _check_provider() -> bool:
    """Whether the price provider answers for the benchmark, asked directly.

    Yahoo answers a rate limit with an empty frame, the same as for an unknown ticker. A miss only counts as an
    unknown ticker when the benchmark still loads; otherwise AAPL and every other real ticker would read as
    "No data" for ten minutes after a short outage. The check goes to the provider itself: every lookup caches the
    benchmark, so a cache read said "up" during the outage it was meant to detect. The answer is reused for
    PROVIDER_CHECK_TTL seconds.
    """
    if config.use_mock_data():
        return True
    try:
        return not market_data._download_yf([config.DEFAULT_BENCHMARK], 30).empty
    except SOFT_ERRORS:
        return False


@app.get("/lookup/{ticker}")
def get_lookup(ticker: str) -> dict:
    if not re.fullmatch(r"[A-Z]{1,5}(?:\.[A-Z]{1,2})?", ticker):
        raise HTTPException(status_code=400, detail="A ticker is 1 to 5 capital letters, with an optional class such as BRK.B.")
    if _recent_miss(ticker, time.monotonic()):
        raise HTTPException(status_code=404, detail=f"No data for {ticker}.")
    if not _lookup_slots.acquire(blocking=False):
        raise HTTPException(status_code=429, detail="Lookups are busy. Try again shortly.")
    try:
        return lookup(ticker)
    except SOFT_ERRORS:  # never leak provider or stack details
        _remember_miss(ticker, time.monotonic(), MISS_TTL if _provider_up() else OUTAGE_TTL)
        raise HTTPException(status_code=404, detail=f"No data for {ticker}.") from None
    finally:
        _lookup_slots.release()


# --- Research assistant. Read-only tools only; the web server validates and rate-limits before anything reaches here. ---
class Ask(BaseModel):
    question: str = Field(min_length=1, max_length=MAX_QUESTION)
    context: str | None = Field(default=None, max_length=MAX_CONTEXT)  # the flag on screen: ticker, score, evidence


_calls: deque[float] = deque()
_lock = threading.Lock()
_slots = threading.BoundedSemaphore(MAX_CONCURRENT_RUNS)


def _allow(now: float) -> bool:
    with _lock:
        while _calls and now - _calls[0] > 60:
            _calls.popleft()
        if len(_calls) >= GLOBAL_PER_MINUTE:
            return False
        _calls.append(now)
        return True


def _sources(calls: list[dict], data_mode: str) -> list[dict]:
    """What the answer rests on: knowledge files, headlines, Pumpwatch, the sentiment model, plus a line per other tool."""
    out: list[dict] = []
    seen: set[str] = set()

    def add(kind: str, title: str, url: str | None = None) -> None:
        if title and title not in seen and len(out) < MAX_SOURCES:
            seen.add(title)
            out.append({"kind": kind, "title": title[:140], "url": url if url and url.startswith(("http://", "https://")) else None})

    for call in calls:
        name, res = call["name"], call.get("output")
        res = res if isinstance(res, dict) else {}
        if "error" in res:
            continue
        if name == "search_knowledge":
            for r in res.get("results", []):
                add("knowledge", str(r.get("source", "")))
        elif name == "get_pump_risk":
            add("pumpwatch", f"Pumpwatch rules-v1 risk score ({res.get('data_mode', 'live')} data)")
            if (res.get("sentiment") or {}).get("available"):
                add("sentiment", "FinTwitBERT sentiment (context only)")
        elif name == "get_sentiment":
            if res.get("available"):
                add("sentiment", "FinTwitBERT sentiment (context only)")
        elif "articles" in res:
            for a in res["articles"]:
                title = str(a.get("title", ""))
                if looks_like_advice(title):  # the answer withholds it, so the source list must too
                    add("news", "[headline withheld: it reads as buy or sell advice]", None)
                else:
                    add("news", title, a.get("url"))
        else:
            add("data", f"{name} ({data_mode} market data)")
    return out


@app.post("/assistant/ask")
def ask(body: Ask, x_pumpwatch_client: str | None = Header(default=None)) -> dict:
    tools.ASKER.set(x_pumpwatch_client)  # this worker thread's context; asyncio.run in the agent copies it
    question = body.question.strip()
    if not question:
        raise HTTPException(status_code=422, detail="Empty question.")
    if not _slots.acquire(blocking=False):
        raise HTTPException(status_code=429, detail="Assistant is busy. Try again shortly.")
    try:
        if not _allow(time.monotonic()):
            raise HTTPException(status_code=429, detail="Busy. Try again in a minute.")
        result = run_agent(question, (body.context or "").strip())
    except HTTPException:
        raise
    except Exception:  # noqa: BLE001  (never leak provider or stack details to the browser)
        raise HTTPException(status_code=502, detail="The assistant could not answer. Try again.") from None
    finally:
        _slots.release()
    answer = result.answer.strip()
    if "not investment advice" not in answer.lower():
        answer += f"\n\n{ASSISTANT_NOTICE}"
    data_mode = "mock" if config.use_mock_data() else "live"
    return {
        "answer": answer, "tools_used": result.tool_names(), "sources": _sources(result.tool_calls, data_mode),
        "mode": {"data": data_mode, "llm": result.llm}, "note": result.note, "notice": ASSISTANT_NOTICE,
    }
