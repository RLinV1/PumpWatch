"""Real trade prints for the labeled episodes, and a test of the opt-in buy-burst input (pipeline.buy-bursts).

`python -m pumpml trades-fetch` downloads Alpaca trade prints for a few days of every episode in
data/labels/episodes.csv with the keys in your environment (ALPACA_KEY_ID, ALPACA_SECRET_KEY). Keys are read from the
environment only and never printed or written. Raw prints are not kept: each minute is reduced on the fly to its first,
last, high and low price, volume, print count and burst count, and written to ml/data/trades/minutes.csv (gitignored).
A burst is a millisecond with at least two prints (Agg.BURST_PRINTS), the same count the pipeline makes.

Which days: a trade tape is large, and many episode windows run for months. With ml/data/bars/bars.csv from
`bars-fetch` present, the busiest days of each episode by dollar volume are taken (the same rule for every class, so
controls are not picked differently from pumps); without it, the first trading days of the window.

`python -m pumpml trades-bench` scores the minutes twice with the market terms of rules-v1, once as the pipeline does
today and once with the buy-burst rows added (RuleScorer.BURST_TERMS, scored only while the 5 minute return is above
0), and reports per label class how many episodes reach the flag level and how many windows flag per day. The burst
thresholds were set before any stock data was seen; do not tune them on this run, or the result stops being a test.
"""
import csv
import datetime as dt
import json
import os
import urllib.parse
import urllib.request
from pathlib import Path
from zoneinfo import ZoneInfo

import numpy as np
import pandas as pd

from . import bars as B
from .features import BURST_RULES
from .replay_bench import table_score

API = "https://data.alpaca.markets/v2/stocks/{symbol}/trades"
COLUMNS = ["ticker", "minute", "open", "high", "low", "close", "volume", "trades", "bursts"]
DEFAULT_OUT = Path(__file__).resolve().parents[1] / "data" / "trades"
DEFAULT_BARS = B.DEFAULT_OUT / "bars.csv"
BURST_PRINTS = 2  # Agg.BURST_PRINTS
BURST_HISTORY = 6  # LongView.BURST_HISTORY: windows of the previous 12 needed before burstRatio leaves 1
KEEP = 12  # LongView.KEEP
DAYS = 5
MAX_PAGES = 50  # 10,000 prints a page; a day past this is marked truncated
FLAG_LEVEL = B.FLAG_LEVEL
NY = ZoneInfo("America/New_York")


def _ms(t: str, cache: dict) -> int:
    """Epoch milliseconds of an RFC 3339 time with any number of fraction digits (Alpaca sends nanoseconds)."""
    head, frac, tz = t, "", ""
    if "." in t:
        head, rest = t.split(".", 1)
        n = 0
        while n < len(rest) and rest[n].isdigit():
            n += 1
        frac, tz = rest[:n], rest[n:]
    else:
        for i in range(len(t) - 1, 9, -1):
            if t[i] in "Z+-":
                head, tz = t[:i], t[i:]
                break
    key = head + tz
    sec = cache.get(key)
    if sec is None:
        sec = int(dt.datetime.fromisoformat(key).timestamp())
        cache[key] = sec
    return sec * 1000 + int((frac + "000")[:3])


class MinuteBook:
    """Reduces a time-ordered stream of prints to per-minute rows, counting burst milliseconds as they close."""

    def __init__(self, ticker):
        self.ticker = ticker
        self.rows = {}
        self.cur_ms, self.cur_n = None, 0
        self._cache = {}

    def add(self, t: str, price: float, size: float):
        ms = _ms(t, self._cache)
        if ms != self.cur_ms:
            self._close_ms()
            self.cur_ms, self.cur_n = ms, 0
        self.cur_n += 1
        m = ms // 60_000
        r = self.rows.get(m)
        if r is None:
            self.rows[m] = [price, price, price, price, size, 1, 0]
        else:
            r[1], r[2], r[3] = max(r[1], price), min(r[2], price), price
            r[4] += size
            r[5] += 1

    def _close_ms(self):
        if self.cur_ms is not None and self.cur_n >= BURST_PRINTS:
            self.rows[self.cur_ms // 60_000][6] += 1

    def finish(self):
        self._close_ms()
        self.cur_ms, self.cur_n = None, 0
        out = []
        for m in sorted(self.rows):
            o, h, lo, c, v, n, b = self.rows[m]
            stamp = dt.datetime.fromtimestamp(m * 60, dt.UTC).strftime("%Y-%m-%dT%H:%M:%SZ")
            out.append({"ticker": self.ticker, "minute": stamp, "open": o, "high": h, "low": lo, "close": c,
                        "volume": v, "trades": n, "bursts": b})
        return out


def day_range(day: dt.date):
    """4 am to 8 pm New York time, as UTC, so pre-market and after-hours prints are included."""
    s = dt.datetime.combine(day, dt.time(4, 0), NY).astimezone(dt.UTC)
    e = dt.datetime.combine(day, dt.time(20, 0), NY).astimezone(dt.UTC)
    return s.strftime("%Y-%m-%dT%H:%M:%SZ"), e.strftime("%Y-%m-%dT%H:%M:%SZ")


def fetch_day(symbol, day, key, secret, feed="iex", max_pages=MAX_PAGES, opener=urllib.request.urlopen):
    """Minute rows for one symbol and New York trading day; returns (rows, prints, truncated)."""
    headers = {"APCA-API-KEY-ID": key, "APCA-API-SECRET-KEY": secret, "Accept": "application/json"}
    start, end = day_range(day)
    book, token, prints = MinuteBook(symbol), None, 0
    for _ in range(max_pages):
        q = {"start": start, "end": end, "feed": feed, "limit": 10000, "sort": "asc"}
        if token:
            q["page_token"] = token
        body = B._get(API.format(symbol=urllib.parse.quote(symbol)) + "?" + urllib.parse.urlencode(q), headers, opener)
        for p in body.get("trades") or []:
            book.add(p["t"], float(p["p"]), float(p["s"]))
            prints += 1
        token = body.get("next_page_token")
        if not token:
            return book.finish(), prints, False
    return book.finish(), prints, True


def _weekdays(start: dt.date, end: dt.date):
    d = start
    while d <= end:
        if d.weekday() < 5:
            yield d
        d += dt.timedelta(days=1)


def pick_days(episodes, bars_csv=None, days=DAYS):
    """Per episode id, the days to fetch: the busiest by dollar volume when minute bars exist, else the first ones."""
    daily = None
    if bars_csv and Path(bars_csv).exists():
        b = pd.read_csv(bars_csv)
        if len(b):
            b["day"] = pd.to_datetime(b["timestamp"], utc=True).dt.tz_convert(NY).dt.date
            b["dollars"] = b["close"] * b["volume"]
            daily = b.groupby(["ticker", "day"])["dollars"].sum()
    out = {}
    for ep in episodes:
        s, e = dt.date.fromisoformat(ep["start"]), dt.date.fromisoformat(ep["end"])
        picked = []
        if daily is not None and ep["ticker"] in daily.index.get_level_values(0):
            d = daily.loc[ep["ticker"]]
            d = d[(d.index >= s) & (d.index <= e)].sort_values(ascending=False, kind="stable")
            picked = sorted(d.index[:days])
        if not picked:
            picked = list(_weekdays(s, e))[:days]
        out[ep["id"]] = picked
    return out


def fetch(episodes, out_dir=DEFAULT_OUT, key=None, secret=None, feed=None, days=DAYS, bars_csv=DEFAULT_BARS,
          max_pages=MAX_PAGES, opener=urllib.request.urlopen, progress=None):
    """Writes minutes.csv and coverage.json; a failed symbol or day is recorded, not fatal."""
    key = key or os.environ.get("ALPACA_KEY_ID")
    secret = secret or os.environ.get("ALPACA_SECRET_KEY")
    feed = feed or os.environ.get("ALPACA_FEED", "iex")
    if not key or not secret:
        raise SystemExit("set ALPACA_KEY_ID and ALPACA_SECRET_KEY in your environment (see .env.example)")
    out = Path(out_dir)
    out.mkdir(parents=True, exist_ok=True)
    plan = pick_days(episodes, bars_csv, days)
    done = {}  # (ticker, day) -> (prints, truncated, error)
    coverage = []
    with B.replacing(out / "minutes.csv", newline="", encoding="utf-8") as f:
        w = csv.DictWriter(f, fieldnames=COLUMNS)
        w.writeheader()
        for ep in episodes:
            item = {"id": ep["id"], "ticker": ep["ticker"], "class": ep["class"], "days": [], "prints": 0,
                    "truncated_days": 0, "errors": 0, "incomplete_days": []}
            for day in plan[ep["id"]]:
                k = (ep["ticker"], day)
                if k not in done:
                    try:
                        rows, prints, cut = fetch_day(ep["ticker"], day, key, secret, feed, max_pages, opener)
                        w.writerows(rows)
                        done[k] = (prints, cut, None)
                    except Exception as e:  # noqa: BLE001 - one bad symbol or day must not stop the run
                        done[k] = (0, False, type(e).__name__)
                    if progress:
                        progress(ep["ticker"], day, done[k])
                prints, cut, err = done[k]
                item["days"].append(day.isoformat())
                item["prints"] += prints
                item["truncated_days"] += int(cut)
                item["errors"] += int(err is not None)
                if cut or err:
                    item["incomplete_days"].append(day.isoformat())
                if err:
                    item["error"] = err
            coverage.append(item)
        B.write_json(out / "coverage.json", coverage)
    return coverage


def windows(minutes: pd.DataFrame, step=5) -> pd.DataFrame:
    """Build the market and burst inputs for consecutive windows, then their 30- and 60-minute views.

    Like the live feature stage, the volume baseline uses completed, active clock hours from the last seven days.
    """
    out = []
    for t, g in minutes.sort_values("minute").groupby("ticker"):
        g = g.set_index("minute")
        r = g.resample(f"{step}min")
        w = pd.DataFrame({"first": r["open"].first(), "last": r["close"].last(), "volume": r["volume"].sum(),
                          "bursts": r["bursts"].sum(), "trades": r["trades"].sum()})
        traded = w["first"].notna()
        w["return"] = np.where(traded, w["last"] / w["first"] - 1, 0.0)
        hourly = g["volume"].resample("h").sum()
        hourly = hourly[hourly > 0]
        first = hourly.index.searchsorted(w.index - pd.Timedelta(days=7))
        stop = hourly.index.searchsorted(w.index.floor("h"))
        total = np.r_[0.0, hourly.to_numpy(dtype=float).cumsum()]
        hours = stop - first
        prior = (total[stop] - total[first]) * step / (60 * np.maximum(1, hours))
        w["volumeRatio"] = np.where(hours > 0, w["volume"] / np.maximum(1.0, prior), 1.0)
        # LongView: only emitted windows (ones with prints) count as history; at least BURST_HISTORY of the last 12
        seen = traded.astype(float).rolling(KEEP, min_periods=1, closed="left").sum().fillna(0)
        before = w["bursts"].where(traded, 0.0).rolling(KEEP, min_periods=1, closed="left").sum().fillna(0)
        w["burstRatio"] = np.where(seen >= BURST_HISTORY, w["bursts"] / np.maximum(1.0, before / KEEP), 1.0)
        w = w[traded].copy()
        w["ticker"] = t
        w["window_end"] = w.index + pd.Timedelta(minutes=step)
        out.append(w.reset_index(drop=True))
    if not out:
        return pd.DataFrame(columns=["ticker", "window_end", "return", "volume", "volumeRatio", "bursts", "burstRatio"])
    return B.add_views(pd.concat(out, ignore_index=True))


def burst_points(df: pd.DataFrame) -> np.ndarray:
    """RuleScorer.BURST_TERMS: added to every table, only while the 5 minute window's return is above 0."""
    pts = table_score(df, BURST_RULES)
    return np.where(df["return"].to_numpy() > 0, pts, 0)


def scores(df: pd.DataFrame):
    base = B.market_score(df)
    return base, np.clip(base + burst_points(df), 0, 100)


def load_minutes(path) -> pd.DataFrame:
    m = pd.read_csv(path)
    m["minute"] = pd.to_datetime(m["minute"], utc=True)
    return m


def incomplete_days(coverage) -> set:
    """(ticker, New York date) pairs that trades-fetch cut off at the page cap or failed part way: a cut day holds only
    its early hours, so counting it as a full day would understate flag windows a day."""
    return {(c["ticker"], dt.date.fromisoformat(d)) for c in coverage or [] for d in c.get("incomplete_days", [])}


def bench(minutes_csv, episodes, level=FLAG_LEVEL, coverage=None) -> dict:
    if coverage is None:
        path = Path(minutes_csv).with_name("coverage.json")
        coverage = json.loads(path.read_text(encoding="utf-8")) if path.exists() else []
    skip = incomplete_days(coverage)
    minutes = load_minutes(minutes_csv)
    if skip and len(minutes):
        day = minutes["minute"].dt.tz_convert(NY).dt.date
        minutes = minutes[[(t, d) not in skip for t, d in zip(minutes["ticker"], day)]]
    w = windows(minutes)
    if len(w):
        w["score"], w["score_bursts"] = scores(w)
    w["day"] = pd.to_datetime(w["window_end"], utc=True).dt.tz_convert(NY).dt.date if len(w) else []
    rows = []
    for ep in episodes:
        s = dt.date.fromisoformat(ep["start"])
        e = dt.date.fromisoformat(ep["end"])
        inside = w[(w["ticker"] == ep["ticker"]) & (w["day"] >= s) & (w["day"] <= e)]
        if inside.empty:
            continue
        rows.append({
            "id": ep["id"], "ticker": ep["ticker"], "class": ep["class"], "days": int(inside["day"].nunique()),
            "windows": len(inside), "max_score": float(inside["score"].max()),
            "max_score_bursts": float(inside["score_bursts"].max()),
            "flagged": bool(inside["score"].max() >= level), "flagged_bursts": bool(inside["score_bursts"].max() >= level),
            "flag_windows": int((inside["score"] >= level).sum()),
            "flag_windows_bursts": int((inside["score_bursts"] >= level).sum()),
            "burst_windows": int(((inside["burstRatio"] >= BURST_RULES[0][1]) & (inside["return"] > 0)).sum()),
            "max_burst_ratio": float(inside["burstRatio"].max()),
            "bursts_per_window": float(inside["bursts"].mean()),
        })
    by_class = {}
    for c in sorted({r["class"] for r in rows}):
        rs = [r for r in rows if r["class"] == c]
        days = sum(r["days"] for r in rs)
        by_class[c] = {
            "episodes": len(rs), "days": days,
            "flagged": sum(r["flagged"] for r in rs), "flagged_bursts": sum(r["flagged_bursts"] for r in rs),
            "newly_flagged": sum(r["flagged_bursts"] and not r["flagged"] for r in rs),
            "flag_windows_per_day": round(sum(r["flag_windows"] for r in rs) / max(days, 1), 3),
            "flag_windows_per_day_bursts": round(sum(r["flag_windows_bursts"] for r in rs) / max(days, 1), 3),
            "burst_windows_per_day": round(sum(r["burst_windows"] for r in rs) / max(days, 1), 3),
            "median_bursts_per_window": round(float(np.median([r["bursts_per_window"] for r in rs])), 2),
            "median_max_burst_ratio": round(float(np.median([r["max_burst_ratio"] for r in rs])), 2),
        }
    r = {"minutes": str(minutes_csv), "level": level, "episodes_total": len(episodes), "incomplete_days_left_out": len(skip),
         "episodes_with_trades": len(rows), "by_class": by_class, "episodes": rows}
    r["decision"] = decision(r)
    return r


# The rule in docs/ml/buy-bursts.md, written before any stock data was seen.
FALSE_ALARM_CLASSES = ("control", "hype_no_manipulation")
MAX_CONTROL_RISE = 0.1


def decision(r: dict) -> str:
    """Turn pipeline.buy-bursts on only if new pump flags are at least twice the new control and hype flags combined
    (and at least one), and control flag windows a day rise by less than 0.1."""
    bc = r["by_class"]
    if not bc.get("pump"):
        return "undecided: no pump episode had trades; fetch more before deciding"
    if not bc.get("control"):
        return "undecided: no control episode had trades, so false alarms cannot be measured"
    new_pump = bc["pump"]["newly_flagged"]
    new_bad = sum(bc[c]["newly_flagged"] for c in FALSE_ALARM_CLASSES if c in bc)
    # both inputs are rounded to 3 places; round the difference too so 0.30 - 0.20 reads as 0.1, not 0.0999...
    rise = round(bc["control"]["flag_windows_per_day_bursts"] - bc["control"]["flag_windows_per_day"], 3)
    facts = f"{new_pump} new pump flags, {new_bad} new control and hype flags, control flag windows a day up {rise:.2f}"
    if new_pump >= 1 and new_pump >= 2 * new_bad and rise < MAX_CONTROL_RISE:
        return f"turn on: {facts}"
    return f"keep off: {facts}"


def markdown(r: dict) -> str:
    lines = [f"{r['episodes_with_trades']} of {r['episodes_total']} episodes have trade prints on the days fetched.",
             f"Flag level {r['level']}. 'Without' is rules-v1 market terms as today; 'with' adds the buy-burst rows.", "",
             ("| Class | Episodes | Days | Flagged without | Flagged with | New | Flag windows a day, without | with |"
             " Burst windows a day | Median bursts a window |"),
             "| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |"]
    for c, v in r["by_class"].items():
        lines.append(f"| {c} | {v['episodes']} | {v['days']} | {v['flagged']} | {v['flagged_bursts']} | "
                     f"{v['newly_flagged']} | {v['flag_windows_per_day']:.2f} | {v['flag_windows_per_day_bursts']:.2f} | "
                     f"{v['burst_windows_per_day']:.2f} | {v['median_bursts_per_window']:.1f} |")
    if r.get("incomplete_days_left_out"):
        lines += ["", f"{r['incomplete_days_left_out']} episode days were left out because the fetch cut them off or "
                      "failed part way (see coverage.json)."]
    lines += ["", f"Decision: {r.get('decision') or decision(r)}."]
    return "\n".join(lines)


def per_day_progress(ticker, day, res):
    prints, cut, err = res
    note = f"error {err}" if err else ("truncated" if cut else "")
    print(f"{ticker} {day} {prints} prints {note}".rstrip(), flush=True)

