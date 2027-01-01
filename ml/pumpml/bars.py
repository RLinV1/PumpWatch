"""Real minute bars for the labeled episodes: a recorder you run on your own machine, and a market-only benchmark.

`python -m pumpml bars-fetch` downloads Alpaca one-minute bars around every episode in data/labels/episodes.csv with
the keys in your environment (ALPACA_KEY_ID, ALPACA_SECRET_KEY) and writes them under ml/data/bars/ (gitignored).
Keys are read from the environment only and never printed or written. Run it on your machine; the data stays there.

`python -m pumpml bars-bench` scores those bars with the market terms of rules-v1 (5, 30 and 60 minute views) and
reports, per label class, how many episodes reached the flag level inside their window. There is no social data in
bars, so this measures the market half of the detector only: a pump flagged here would flag live too, but a pump
missed here might still flag live once mention surges are added.

Coverage: Alpaca serves US-listed stocks only. Most SEC pump cases are OTC tickers, which come back empty; the
coverage file lists them so the gap is visible rather than silent.
"""
import contextlib
import csv
import datetime as dt
import json
import os
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path
from zoneinfo import ZoneInfo

import numpy as np
import pandas as pd

from .features import RULES
from .replay_bench import VIEWS, table_score

API = "https://data.alpaca.markets/v2/stocks/{symbol}/bars"
COLUMNS = ["ticker", "timestamp", "open", "high", "low", "close", "volume"]
DEFAULT_OUT = Path(__file__).resolve().parents[1] / "data" / "bars"
PAD_DAYS = 5  # bars before the episode give the volume baseline; bars after show the dump
FLAG_LEVEL = 60
MARKET_RULES = [r for r in RULES if r[0] in ("return", "volume", "volumeRatio")]
MAX_PAGES = 100  # 10,000 bars a page: a padded episode needs 2 or 3
RETRIES = 5  # attempts after the first for a 429, a 5xx or a dropped connection
MAX_BACKOFF = 30.0
NY = ZoneInfo("America/New_York")


class Truncated(Exception):
    """A page loop that did not end: the page cap was reached or the server repeated its page token."""


class _Pacer:
    """Spaces requests at least 60 / ALPACA_REQUESTS_PER_MINUTE seconds apart (default 180, as the connectors use),
    so a long fetch stays under Alpaca's per-minute limit instead of hitting it and retrying."""

    def __init__(self):
        self.lock, self.last = threading.Lock(), 0.0

    def wait(self, sleep=time.sleep, clock=time.monotonic):
        try:
            per_minute = max(1, int(os.environ.get("ALPACA_REQUESTS_PER_MINUTE", "180")))
        except ValueError:
            per_minute = 180
        gap = 60.0 / per_minute
        with self.lock:
            delay = self.last + gap - clock()
            if delay > 0:
                sleep(delay)
            self.last = clock()


_pacer = _Pacer()
_sleep = time.sleep  # tests replace this


def _retry_after(error, attempt):
    """Seconds to wait before the next try: the server's Retry-After when it gives one, else 1, 2, 4 ... capped."""
    headers = getattr(error, "headers", None)
    value = headers.get("Retry-After") if headers is not None else None
    try:
        if value is not None:
            return min(MAX_BACKOFF, max(0.0, float(value)))
    except (TypeError, ValueError):
        pass
    return min(MAX_BACKOFF, 2.0 ** attempt)


def _retryable(error):
    if isinstance(error, urllib.error.HTTPError):
        return error.code == 429 or error.code >= 500
    return isinstance(error, (urllib.error.URLError, TimeoutError, ConnectionError))


def _get(url, headers, opener=urllib.request.urlopen):
    """One JSON GET. A rate limit, a server error or a dropped connection is retried with backoff, so page 7 of a
    day failing once does not throw away pages 1 to 6. Only the real network opener is paced; tests inject their own."""
    for attempt in range(RETRIES + 1):
        if opener is urllib.request.urlopen:
            _pacer.wait()
        req = urllib.request.Request(url, headers=headers)
        try:
            with opener(req, timeout=60) as r:
                return json.loads(r.read().decode("utf-8"))
        except Exception as e:  # noqa: BLE001 - re-raised unless it is worth another try
            if attempt == RETRIES or not _retryable(e):
                raise
            _sleep(_retry_after(e, attempt))


@contextlib.contextmanager
def replacing(path, mode="w", **kw):
    """Writes to path.tmp and moves it over path only when the block finishes, so a crash or Ctrl-C keeps the last
    complete file instead of leaving a partial one beside an older coverage.json."""
    path = Path(path)
    tmp = path.with_name(path.name + ".tmp")
    try:
        with open(tmp, mode, **kw) as f:
            yield f
        os.replace(tmp, path)
    finally:
        if tmp.exists():
            tmp.unlink()


def write_json(path, data):
    with replacing(path, encoding="utf-8") as f:
        json.dump(data, f, indent=1, default=str)


def fetch_symbol(symbol, start, end, key, secret, feed="iex", opener=urllib.request.urlopen, max_pages=MAX_PAGES):
    """All one-minute bars for one symbol between two ISO times, following next_page_token."""
    headers = {"APCA-API-KEY-ID": key, "APCA-API-SECRET-KEY": secret, "Accept": "application/json"}
    rows, token, seen = [], None, set()
    for _ in range(max_pages):
        q = {"timeframe": "1Min", "start": start, "end": end, "feed": feed, "limit": 10000, "adjustment": "split"}
        if token:
            q["page_token"] = token
        body = _get(API.format(symbol=urllib.parse.quote(symbol)) + "?" + urllib.parse.urlencode(q), headers, opener)
        for b in body.get("bars") or []:
            rows.append({"ticker": symbol, "timestamp": b["t"], "open": b["o"], "high": b["h"], "low": b["l"],
                         "close": b["c"], "volume": b["v"]})
        token = body.get("next_page_token")
        if not token:
            return rows
        if token in seen:
            raise Truncated("repeated page token")
        seen.add(token)
    raise Truncated(f"more than {max_pages} pages")


def fetch(episodes, out_dir=DEFAULT_OUT, key=None, secret=None, feed=None, pad_days=PAD_DAYS,
          opener=urllib.request.urlopen):
    """Writes bars.csv and coverage.json for every episode; a failed symbol is recorded, not fatal."""
    key = key or os.environ.get("ALPACA_KEY_ID")
    secret = secret or os.environ.get("ALPACA_SECRET_KEY")
    feed = feed or os.environ.get("ALPACA_FEED", "iex")
    if not key or not secret:
        raise SystemExit("set ALPACA_KEY_ID and ALPACA_SECRET_KEY in your environment (see .env.example)")
    out = Path(out_dir)
    out.mkdir(parents=True, exist_ok=True)
    coverage, seen = [], set()
    with replacing(out / "bars.csv", newline="", encoding="utf-8") as f:
        w = csv.DictWriter(f, fieldnames=COLUMNS)
        w.writeheader()
        for ep in episodes:
            start = (dt.date.fromisoformat(ep["start"]) - dt.timedelta(days=pad_days)).isoformat() + "T00:00:00Z"
            end = (dt.date.fromisoformat(ep["end"]) + dt.timedelta(days=pad_days)).isoformat() + "T23:59:59Z"
            item = {"id": ep["id"], "ticker": ep["ticker"], "class": ep["class"], "start": start, "end": end}
            try:
                rows = fetch_symbol(ep["ticker"], start, end, key, secret, feed, opener)
            except Exception as e:  # noqa: BLE001 - one bad symbol must not stop the run
                item.update(bars=0, error=type(e).__name__)
                coverage.append(item)
                continue
            for r in rows:
                if (r["ticker"], r["timestamp"]) not in seen:  # overlapping episodes of one ticker
                    seen.add((r["ticker"], r["timestamp"]))
                    w.writerow(r)
            item["bars"] = len(rows)
            coverage.append(item)
        write_json(out / "coverage.json", coverage)  # inside the block: both files land together
    return coverage


FIRST_HOUR_MIN_COVER = 1 / 6  # Ctx.MIN_FIRST_HOUR_COVER


OPEN_HOUR, OPEN_MINUTE = 9, 30  # Ctx.OPEN_HOUR, Ctx.OPEN_MINUTE: regular trading opens at 9:30 New York time


def close_minute(day) -> int:
    """Session.closeMinute: 13:00 on the NYSE's standing early-close days (the day after Thanksgiving, and July 3 and
    December 24 from Monday to Thursday), 16:00 otherwise."""
    mon_to_thu = day.weekday() <= 3
    if day.month == 7 and day.day == 3 and mon_to_thu:
        return 13 * 60
    if day.month == 12 and day.day == 24 and mon_to_thu:
        return 13 * 60
    # the fourth Thursday of November falls on the 22nd to 28th, so the Friday after it on the 23rd to 29th
    if day.month == 11 and day.weekday() == 4 and 23 <= day.day <= 29:
        return 13 * 60
    return 16 * 60


def regular_session(index: pd.DatetimeIndex) -> np.ndarray:
    """Session.regular in the pipeline: 9:30 to the close (16:00, 13:00 on half days) New York time on weekdays.
    Pre-market and after-hours bars stay out of the volume baseline, as they do live."""
    ny = index.tz_convert(NY)
    minute = ny.hour * 60 + ny.minute
    close = np.fromiter((close_minute(d) for d in ny.date), dtype=int, count=len(ny))
    return np.asarray((ny.dayofweek < 5) & (minute >= 9 * 60 + 30) & (minute < close))


def session_cover(hourly_index: pd.DatetimeIndex, first_minute: np.ndarray) -> np.ndarray:
    """Ctx.sessionCover: 0.5 for the 9 o'clock New York hour when its first trade came at 9:30 or later (no
    pre-market trades, so it held only the session's first 30 minutes), 1 for every other hour."""
    ny = hourly_index.tz_convert(NY)
    opening = (ny.hour == OPEN_HOUR) & (ny.minute == 0) & (first_minute >= OPEN_MINUTE) & (first_minute < 60)
    return np.where(opening, (60 - OPEN_MINUTE) / 60, 1.0)


def hourly_baseline(volume: pd.Series, starts: pd.DatetimeIndex, step: int, opening_half=True):
    """Volume a ``step``-minute window would hold at the trailing rate, and whether any history exists, per start.

    As Ctx.baseline does in the pipeline: completed clock hours with volume from the seven days before the window,
    divided by active hours only, so nights and weekends do not dilute it. The hour the data began in counts only for
    the part it covers, and not at all under ten minutes. Only regular-session bars count (pre-market and after-hours
    trading is thin and made the rate read low). The 9 o'clock New York hour counts as half an hour when its first
    trade came at 9:30 or later (#202); ``opening_half=False`` gives the baseline from before that change, which
    bars-bench reports beside it."""
    traded = volume[(volume > 0) & regular_session(volume.index)]
    hourly = traded.resample("h").sum()
    hourly = hourly[hourly > 0]
    weights = np.ones(len(hourly))
    if len(hourly):
        if opening_half:
            first_min = traded.index.to_series().groupby(traded.index.floor("h")).min()
            first_min = ((first_min - first_min.index) / pd.Timedelta(minutes=1)).reindex(hourly.index)
            weights = session_cover(hourly.index, first_min.to_numpy())
        first = traded.index.min()
        cover = 1 - (first - first.floor("h")) / pd.Timedelta(hours=1)
        if hourly.index[0] == first.floor("h"):
            if cover < FIRST_HOUR_MIN_COVER:
                hourly, weights = hourly.iloc[1:], weights[1:]
            else:
                weights[0] = min(weights[0], cover)
    lo = hourly.index.searchsorted(starts - pd.Timedelta(days=7))
    hi = hourly.index.searchsorted(starts.floor("h"))
    total = np.r_[0.0, hourly.to_numpy(dtype=float).cumsum()]
    hours = np.r_[0.0, weights.cumsum()]
    active = hours[hi] - hours[lo]
    prior = (total[hi] - total[lo]) * step / (60 * np.where(active > 0, active, 1.0))
    return prior, active > 0


def windows(bars: pd.DataFrame, minutes=5, opening_half=True) -> pd.DataFrame:
    """5 minute windows per ticker with the pipeline's market features, then the 30 and 60 minute views.
    volumeRatio compares the window's volume with the trailing seven-day rate of active hours (see
    :func:`hourly_baseline`), as FeatureStage does, and is 1 until a completed hour with volume exists. A trailing
    sixty minutes read the open as a surge every morning (the overnight zeros sat in the hour before it) and adapted
    to a pump within the hour."""
    out = []
    for t, g in bars.sort_values("timestamp").groupby("ticker"):
        g = g.set_index("timestamp")
        r = g.resample(f"{minutes}min")
        w = pd.DataFrame({"first": r["open"].first(), "last": r["close"].last(), "volume": r["volume"].sum()})
        traded = w["first"].notna()
        w["return"] = np.where(traded, w["last"] / w["first"] - 1, 0.0)
        prior, known = hourly_baseline(g["volume"], w.index, minutes, opening_half)
        w["volumeRatio"] = np.where(known, w["volume"] / np.maximum(1.0, prior), 1.0)
        w = w[traded].copy()
        w["ticker"] = t
        w["window_end"] = w.index + pd.Timedelta(minutes=minutes)
        out.append(w.reset_index(drop=True))
    df = pd.concat(out, ignore_index=True) if out else pd.DataFrame(columns=["ticker", "window_end"])
    return add_views(df)


def add_views(df: pd.DataFrame) -> pd.DataFrame:
    """return/volume/volumeRatio over the 30 and 60 minute views, chaining the 5 minute windows on the time grid."""
    df = df.copy()
    for m, n in VIEWS.items():
        df[f"return{m}"], df[f"volume{m}"], df[f"volumeRatio{m}"] = 0.0, 0.0, 1.0
    for t, g in df.groupby("ticker"):
        s = g.set_index("window_end")
        for m, n in VIEWS.items():
            grid = pd.date_range(s.index.min() - pd.Timedelta(minutes=5 * (n - 1)), s.index.max(), freq="5min")
            r = s["return"].reindex(grid, fill_value=0.0)
            v = s["volume"].reindex(grid, fill_value=0.0)
            q = s["volumeRatio"].reindex(grid, fill_value=1.0)
            lr = np.log1p(r).rolling(n, min_periods=1).sum()
            df.loc[g.index, f"return{m}"] = np.expm1(lr.reindex(s.index)).to_numpy()
            df.loc[g.index, f"volume{m}"] = v.rolling(n, min_periods=1).sum().reindex(s.index).to_numpy()
            df.loc[g.index, f"volumeRatio{m}"] = (q.rolling(n, min_periods=1).sum() / n).reindex(s.index).to_numpy()
    return df


def market_score(df: pd.DataFrame) -> np.ndarray:
    """Highest of the 5, 30 and 60 minute market tables, as rules-v1 does with no social or catalyst data."""
    scores = [table_score(df, MARKET_RULES)]
    for m in VIEWS:
        renamed = df.rename(columns={f"return{m}": "r", f"volume{m}": "v", f"volumeRatio{m}": "q"})
        renamed = renamed.drop(columns=["return", "volume", "volumeRatio"]).rename(
            columns={"r": "return", "v": "volume", "q": "volumeRatio"})
        scores.append(table_score(renamed, MARKET_RULES))
    return np.max(np.vstack(scores), axis=0)


def _episodes(w: pd.DataFrame, episodes, level):
    rows = []
    for ep in episodes:
        # New York days, as trades-bench uses: 00:00 UTC is the previous evening in New York
        s = pd.Timestamp(ep["start"]).tz_localize(NY)
        e = pd.Timestamp(ep["end"]).tz_localize(NY) + pd.Timedelta(days=1)
        inside = w[(w["ticker"] == ep["ticker"]) & (w["window_end"] > s) & (w["window_end"] <= e)]
        if inside.empty:
            continue
        top = inside.loc[inside["score"].idxmax()]
        rows.append({"id": ep["id"], "ticker": ep["ticker"], "class": ep["class"], "windows": len(inside),
                     "max_score": float(top["score"]), "flagged": bool(top["score"] >= level),
                     "first_flag": str(inside[inside["score"] >= level]["window_end"].min()) if top["score"] >= level else None})
    by_class = {}
    for c in sorted({r["class"] for r in rows}):
        rs = [r for r in rows if r["class"] == c]
        by_class[c] = {"episodes_with_bars": len(rs), "flagged": sum(r["flagged"] for r in rs),
                       "flag_rate": round(sum(r["flagged"] for r in rs) / len(rs), 3)}
    return rows, by_class


def opening_decision(half: dict, full: dict) -> str:
    """Verdict on the #202 opening-hour baseline, written before any real run: keep it unless counting the opening
    hour as a full hour (the old baseline) flags more pump episodes without flagging more of the other classes. The
    shipped baseline is never lower than the old one, so it can only flag fewer episodes, never more."""
    def count(by_class, pumps):
        return sum(v["flagged"] for c, v in by_class.items() if (c == "pump") == pumps)
    if not half.get("pump", {}).get("episodes_with_bars"):
        return "not measured: no pump episode has minute bars (Yahoo keeps the last 30 days only)"
    hp, fp, hn, fn = count(half, True), count(full, True), count(half, False), count(full, False)
    line = (f"half-hour opening (shipped) flags {hp} pump and {hn} other episodes; full hour (before #202) "
            f"{fp} and {fn}")
    if fp > hp and fn <= hn:
        return line + ": revisit, the old baseline caught more pumps at no false-flag cost"
    return line + ": keep"


def bench(bars_csv, episodes, level=FLAG_LEVEL) -> dict:
    bars = pd.read_csv(bars_csv)
    bars["timestamp"] = pd.to_datetime(bars["timestamp"], utc=True)
    w = windows(bars)
    w["score"] = market_score(w) if len(w) else []
    rows, by_class = _episodes(w, episodes, level)
    old = windows(bars, opening_half=False)
    old["score"] = market_score(old) if len(old) else []
    old_rows, old_by_class = _episodes(old, episodes, level)
    was = {r["id"]: r for r in old_rows}
    changed = [{"id": r["id"], "class": r["class"], "max_score": r["max_score"],
                "max_score_full_hour": was[r["id"]]["max_score"]}
               for r in rows if r["id"] in was and r["flagged"] != was[r["id"]]["flagged"]]
    opening = {"full_hour_by_class": old_by_class, "flag_changed": changed,
               "decision": opening_decision(by_class, old_by_class)}
    return {"bars": str(bars_csv), "level": level, "episodes_total": len(episodes), "episodes_with_bars": len(rows),
            "by_class": by_class, "episodes": rows, "opening_hour": opening}


def markdown(r: dict) -> str:
    lines = [f"{r['episodes_with_bars']} of {r['episodes_total']} episodes have bars inside their window.", "",
             "| Class | Episodes with bars | Flagged | Rate |", "| --- | --- | --- | --- |"]
    for c, v in r["by_class"].items():
        lines.append(f"| {c} | {v['episodes_with_bars']} | {v['flagged']} | {v['flag_rate']:.0%} |")
    if "opening_hour" in r:
        o = r["opening_hour"]
        lines += ["", f"Opening hour in the volume baseline: {o['decision']}."]
        if o["flag_changed"]:
            lines.append("Episodes whose flag differs: " + ", ".join(
                f"{e['id']} ({e['class']}, {e['max_score_full_hour']:.0f} to {e['max_score']:.0f})" for e in o["flag_changed"]))
    return "\n".join(lines)
