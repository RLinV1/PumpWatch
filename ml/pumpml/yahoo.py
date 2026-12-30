"""Keyless market data from Yahoo Finance through yfinance, so the real-data checks need no Alpaca keys.

`pip install -r requirements-yahoo.txt` adds yfinance (Apache-2.0). The data itself is Yahoo's: Yahoo's terms allow
personal, non-commercial use, and yfinance is not made or endorsed by Yahoo. So the files stay on your machine under
the gitignored ml/data/ and are never committed or served.

What Yahoo serves, and so what each check can use (Yahoo's limits as of December 2026):
- one-minute bars for the last 30 days (7 days a request) and daily bars for any date. The intraday market rules
  (bars-bench) need one-minute bars, so they score only episodes from the last 30 days; the dump signal is checked on
  daily bars for every episode (dump-bench --daily). Five-minute bars are not used: one bar per 5 minute window has no
  return inside the window.
- recent headlines per ticker (about the last few weeks, a few dozen stories). Only each story's id, ticker, time and
  publisher are kept, as with Alpaca news.
- no trade prints. The buy-burst check (trades-bench) needs every print with its millisecond, which no free keyless
  source offers, so it stays on the optional Alpaca path.
Tickers Yahoo no longer lists (many old OTC pump cases) come back empty; coverage.json lists them.
"""
import csv
import datetime as dt
from pathlib import Path

import pandas as pd

from . import bars as B
from . import news as N

ONE_MINUTE_DAYS, ONE_MINUTE_CHUNK = 29, 7
DEFAULT_DAILY = B.DEFAULT_OUT / "daily.csv"
NEWS_COUNT = 50
INSTALL = "yfinance is not installed: pip install -r requirements-yahoo.txt"


def _yf():
    try:
        import yfinance
    except ImportError as e:  # pragma: no cover - exercised on machines without the extra
        raise SystemExit(INSTALL) from e
    return yfinance


def _rows(df: pd.DataFrame, ticker: str) -> list[dict]:
    if df is None or df.empty:
        return []
    df = df.dropna(subset=["Close"])
    idx = df.index.tz_localize("UTC") if df.index.tz is None else df.index.tz_convert("UTC")
    return [{"ticker": ticker, "timestamp": t.strftime("%Y-%m-%dT%H:%M:%SZ"), "open": float(r["Open"]),
             "high": float(r["High"]), "low": float(r["Low"]), "close": float(r["Close"]),
             "volume": float(r["Volume"] if pd.notna(r["Volume"]) else 0)} for t, (_, r) in zip(idx, df.iterrows())]


def history(yf, ticker, start: dt.datetime, end: dt.datetime, interval) -> list[dict]:
    df = yf.Ticker(ticker).history(start=start, end=end, interval=interval, auto_adjust=False, actions=False,
                                   prepost=False, raise_errors=False)
    return _rows(df, ticker)


def intraday(yf, ticker, start: dt.datetime, end: dt.datetime, now: dt.datetime) -> tuple[list[dict], str | None]:
    """One-minute bars for the part of the span within Yahoo's last 30 days; none before that."""
    start = max(start, now - dt.timedelta(days=ONE_MINUTE_DAYS))
    if start >= end:
        return [], None
    rows, s = [], start
    while s < end:
        e = min(end, s + dt.timedelta(days=ONE_MINUTE_CHUNK))
        rows += history(yf, ticker, s, e, "1m")
        s = e
    return rows, "1m"


def fetch_bars(episodes, out_dir=B.DEFAULT_OUT, pad_days=B.PAD_DAYS, yf=None, now=None):
    """bars.csv (intraday, where Yahoo still has it), daily.csv (every episode) and coverage.json. No keys."""
    yf = yf or _yf()
    now = now or dt.datetime.now(dt.UTC)
    out = Path(out_dir)
    out.mkdir(parents=True, exist_ok=True)
    coverage, seen, seen_d = [], set(), set()
    with B.replacing(out / "bars.csv", newline="", encoding="utf-8") as f, \
            B.replacing(out / "daily.csv", newline="", encoding="utf-8") as d:
        w, wd = csv.DictWriter(f, fieldnames=B.COLUMNS), csv.DictWriter(d, fieldnames=B.COLUMNS)
        w.writeheader()
        wd.writeheader()
        for ep in episodes:
            s = dt.datetime.combine(dt.date.fromisoformat(ep["start"]) - dt.timedelta(days=pad_days), dt.time(), dt.UTC)
            e = dt.datetime.combine(dt.date.fromisoformat(ep["end"]) + dt.timedelta(days=pad_days + 1), dt.time(), dt.UTC)
            e = min(e, now)
            item = {"id": ep["id"], "ticker": ep["ticker"], "class": ep["class"], "start": s.date().isoformat(),
                    "end": e.date().isoformat(), "source": "yahoo"}
            try:
                daily = history(yf, ep["ticker"], s - dt.timedelta(days=7), e, "1d")  # a week more for the last close
                rows, interval = intraday(yf, ep["ticker"], s, e, now)
            except Exception as ex:  # noqa: BLE001 - one bad symbol must not stop the run
                item.update(bars=0, daily_bars=0, error=type(ex).__name__)
                coverage.append(item)
                continue
            for r in rows:
                if (r["ticker"], r["timestamp"]) not in seen:
                    seen.add((r["ticker"], r["timestamp"]))
                    w.writerow(r)
            for r in daily:
                if (r["ticker"], r["timestamp"]) not in seen_d:
                    seen_d.add((r["ticker"], r["timestamp"]))
                    wd.writerow(r)
            item.update(bars=len(rows), interval=interval, daily_bars=len(daily))
            coverage.append(item)
        B.write_json(out / "coverage.json", coverage)
    return coverage


def _story(item: dict, ticker: str) -> dict | None:
    """One news item from yfinance (the {"id", "content"} shape, or the older flat one) as a news.csv row."""
    c = item.get("content") or item
    when = c.get("pubDate") or c.get("displayTime")
    if not when and item.get("providerPublishTime"):
        when = dt.datetime.fromtimestamp(int(item["providerPublishTime"]), dt.UTC).isoformat()
    sid = item.get("id") or c.get("id") or item.get("uuid")
    if not when or not sid:
        return None
    provider = c.get("provider") or {}
    source = provider.get("displayName") if isinstance(provider, dict) else None
    try:
        t = pd.Timestamp(when)
        t = t.tz_localize("UTC") if t.tzinfo is None else t.tz_convert("UTC")
    except (ValueError, TypeError):
        return None
    return {"id": str(sid), "ticker": ticker, "created_at": t.strftime("%Y-%m-%dT%H:%M:%SZ"),
            "source": str(source or item.get("publisher") or "")}


def fetch_news(symbols, out_dir=N.DEFAULT_OUT, days=N.DAYS, yf=None, now=None, progress=None):
    """news.csv, bars.csv (intraday bars of each news day) and coverage.json for the watchlist. No keys."""
    yf = yf or _yf()
    now = now or dt.datetime.now(dt.UTC)
    symbols = [s.strip().upper() for s in symbols if s.strip()]
    if not symbols:
        raise SystemExit("no symbols: set WATCHLIST in your environment or pass --symbols")
    since = now - dt.timedelta(days=days)
    out = Path(out_dir)
    out.mkdir(parents=True, exist_ok=True)
    stories, errors, seen = [], [], set()
    for sym in symbols:
        try:
            items = yf.Ticker(sym).get_news(count=NEWS_COUNT, tab="news") or []
        except Exception as ex:  # noqa: BLE001 - one failed symbol must not stop the others
            errors.append({"symbols": [sym], "error": type(ex).__name__})
            continue
        for it in items:
            r = _story(it, sym) if isinstance(it, dict) else None
            if r and pd.Timestamp(r["created_at"]) >= since and (r["id"], sym) not in seen:
                seen.add((r["id"], sym))
                stories.append(r)
    with B.replacing(out / "news.csv", newline="", encoding="utf-8") as f:
        w = csv.DictWriter(f, fieldnames=N.NEWS_COLUMNS)
        w.writeheader()
        w.writerows(stories)
    coverage = {"symbols": symbols, "start": since.isoformat(), "end": now.isoformat(), "stories": len(stories),
                "news_truncated": False, "news_errors": errors, "source": "yahoo", "days": []}
    with B.replacing(out / "bars.csv", newline="", encoding="utf-8") as f:
        w = csv.DictWriter(f, fieldnames=B.COLUMNS)
        w.writeheader()
        seen_bars = set()
        for ticker, day in N.market_days(stories):
            item = {"ticker": ticker, "day": day.isoformat()}
            # a week back, so the morning's windows have the pipeline's seven-day volume baseline
            s = dt.datetime.combine(day - dt.timedelta(days=N.BASELINE_DAYS), dt.time(20, 0), N.NY).astimezone(dt.UTC)
            e = dt.datetime.combine(day, dt.time(20, 0), N.NY).astimezone(dt.UTC)
            try:
                rows, interval = intraday(yf, ticker, s, min(e, now), now)
            except Exception as ex:  # noqa: BLE001 - one bad day must not stop the run
                item.update(bars=0, error=type(ex).__name__)
                coverage["days"].append(item)
                continue
            fresh = [r for r in rows if (r["ticker"], r["timestamp"]) not in seen_bars]  # days of one ticker overlap
            seen_bars.update((r["ticker"], r["timestamp"]) for r in fresh)
            w.writerows(fresh)
            item.update(bars=len(rows), interval=interval)
            coverage["days"].append(item)
            if progress:
                progress(item)
        B.write_json(out / "coverage.json", coverage)
    return coverage
