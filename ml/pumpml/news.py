"""Real news moves, and a test of the opt-in stale-news setting (pipeline.stale-news) before anyone turns it on.

Stale news stops the news and filing deductions once a view began 20 minutes or more after the latest story. On the
synthetic replay that caught most press-release pumps, but it also flagged news moves that kept climbing for an hour
(docs/ml/pump-detection-findings.md). The open question is how often real news moves on the watchlist keep climbing
that long. This answers it with real prices.

`python -m pumpml news-fetch` downloads Alpaca news for the watchlist (WATCHLIST in your environment, or --symbols)
over the last few weeks, then one-minute bars for every day that had a story during market hours. It uses the keys in
your environment (ALPACA_KEY_ID, ALPACA_SECRET_KEY), which are never printed or written. Only each story's id, symbol,
time and source are kept, not its headline or text. Output goes to ml/data/news/ (gitignored).

`python -m pumpml news-bench` scores every 5 minute window after each story with the market and catalyst terms of
rules-v1, once as the pipeline runs today and once with stale news on, and counts the stories that reach the flag level
in the three hours after they land. These are real news moves, so every extra flag with stale news on is a false flag.
There is no social data in bars, so a pump's mention surge is not here: this measures what stale news costs, not
what it gains.

Decision rule, written before any real data was seen: turn pipeline.stale-news on only if it adds flags on at most
5% of the stories (DECISION_MAX_EXTRA). On the synthetic replay it added 21 press-release pumps out of 40; a cost above
one false flag in twenty real stories would outweigh that on a watchlist that sees far more news than pumps.
"""
import csv
import datetime as dt
import os
import urllib.parse
import urllib.request
from pathlib import Path
from zoneinfo import ZoneInfo

import numpy as np
import pandas as pd

from . import bars as B
from .features import RULES
from .replay_bench import VIEWS, table_score

API = "https://data.alpaca.markets/v1beta1/news"
DEFAULT_OUT = Path(__file__).resolve().parents[1] / "data" / "news"
MIN_STORIES = 40  # fewer and a turn-on verdict rests on one or two stories (one extra flag in 20 is the 5% line)
BASELINE_DAYS = 7  # bars before each news day, for the volume baseline
NEWS_COLUMNS = ["id", "ticker", "created_at", "source"]
DAYS = 30
MAX_PAGES = 20  # 50 stories a page
AFTER = pd.Timedelta(hours=3)  # how long after a story its windows count toward it
NEWS_LOOKBACK = pd.Timedelta(hours=6)  # Ctx.NEWS_LOOKBACK
NO_CATALYST_MINUTES = 1440.0  # Ctx.NO_CATALYST_MINUTES
FLAG_LEVEL = B.FLAG_LEVEL
DECISION_MAX_EXTRA = 0.05
NY = ZoneInfo("America/New_York")
OPEN, CLOSE = dt.time(9, 30), dt.time(16, 0)
CATALYST_FEATURES = ("newsOutlets6h", "catalystPrecededMove")
RULES_USED = [r for r in RULES if r[0] in ("return", "volume", "volumeRatio") + CATALYST_FEATURES]


def fetch_news(symbols, start, end, key, secret, max_pages=MAX_PAGES, opener=urllib.request.urlopen):
    """Stories for the symbols between two ISO times. A story naming several watchlist symbols gives one row each."""
    headers = {"APCA-API-KEY-ID": key, "APCA-API-SECRET-KEY": secret, "Accept": "application/json"}
    wanted = set(symbols)
    rows, token, pages = [], None, 0
    while pages < max_pages:
        q = {"symbols": ",".join(symbols), "start": start, "end": end, "limit": 50, "sort": "asc",
             "include_content": "false", "exclude_contentless": "false"}
        if token:
            q["page_token"] = token
        body = B._get(API + "?" + urllib.parse.urlencode(q), headers, opener)
        pages += 1
        for n in body.get("news") or []:
            for s in n.get("symbols") or []:
                if s in wanted:
                    rows.append({"id": n.get("id"), "ticker": s, "created_at": n.get("created_at"),
                                 "source": n.get("source") or ""})
        token = body.get("next_page_token")
        if not token:
            break
    return rows, bool(token)


def market_days(stories):
    """(ticker, New York date) pairs that had a story during regular hours, the only ones the bench can score."""
    out = set()
    for r in stories:
        t = pd.Timestamp(r["created_at"]).tz_convert(NY)
        if t.weekday() < 5 and OPEN <= t.time() < CLOSE:
            out.add((r["ticker"], t.date()))
    return sorted(out)


def fetch(symbols, out_dir=DEFAULT_OUT, days=DAYS, key=None, secret=None, feed=None, today=None,
          opener=urllib.request.urlopen, progress=None):
    """Writes news.csv, bars.csv and coverage.json; a failed day is recorded, not fatal."""
    key = key or os.environ.get("ALPACA_KEY_ID")
    secret = secret or os.environ.get("ALPACA_SECRET_KEY")
    feed = feed or os.environ.get("ALPACA_FEED", "iex")
    if not key or not secret:
        raise SystemExit("set ALPACA_KEY_ID and ALPACA_SECRET_KEY in your environment (see .env.example)")
    symbols = [s.strip().upper() for s in symbols if s.strip()]
    if not symbols:
        raise SystemExit("no symbols: set WATCHLIST in your environment or pass --symbols")
    today = today or dt.date.today()
    start = (today - dt.timedelta(days=days)).isoformat() + "T00:00:00Z"
    end = today.isoformat() + "T00:00:00Z"
    out = Path(out_dir)
    out.mkdir(parents=True, exist_ok=True)
    stories, truncated = [], False
    news_errors = []
    for i in range(0, len(symbols), 10):  # a short symbols list per request keeps each page about those symbols
        chunk = symbols[i:i + 10]
        try:
            rows, cut = fetch_news(chunk, start, end, key, secret, opener=opener)
        except Exception as ex:  # noqa: BLE001 - one failed chunk must not stop the other symbols
            news_errors.append({"symbols": chunk, "error": type(ex).__name__})
            continue
        stories += rows
        truncated = truncated or cut
    seen, unique = set(), []
    for r in stories:
        if (r["id"], r["ticker"]) not in seen:
            seen.add((r["id"], r["ticker"]))
            unique.append(r)
    with B.replacing(out / "news.csv", newline="", encoding="utf-8") as f:
        w = csv.DictWriter(f, fieldnames=NEWS_COLUMNS)
        w.writeheader()
        w.writerows(unique)
    coverage = {"symbols": symbols, "start": start, "end": end, "stories": len(unique), "news_truncated": truncated,
                "news_errors": news_errors, "days": []}
    with B.replacing(out / "bars.csv", newline="", encoding="utf-8") as f:
        w = csv.DictWriter(f, fieldnames=B.COLUMNS)
        w.writeheader()
        seen_bars = set()
        for ticker, day in market_days(unique):
            item = {"ticker": ticker, "day": day.isoformat()}
            # a week back, so the morning's windows have the pipeline's seven-day volume baseline
            s = dt.datetime.combine(day - dt.timedelta(days=BASELINE_DAYS), dt.time(20, 0), NY).astimezone(dt.UTC)
            e = dt.datetime.combine(day, dt.time(20, 0), NY).astimezone(dt.UTC)
            try:
                rows = B.fetch_symbol(ticker, s.strftime("%Y-%m-%dT%H:%M:%SZ"), e.strftime("%Y-%m-%dT%H:%M:%SZ"),
                                      key, secret, feed, opener)
            except Exception as ex:  # noqa: BLE001 - one bad day must not stop the run
                item.update(bars=0, error=type(ex).__name__)
                coverage["days"].append(item)
                continue
            fresh = [r for r in rows if (r["ticker"], r["timestamp"]) not in seen_bars]  # days of one ticker overlap
            seen_bars.update((r["ticker"], r["timestamp"]) for r in fresh)
            w.writerows(fresh)
            item["bars"] = len(rows)
            coverage["days"].append(item)
            if progress:
                progress(item)
        B.write_json(out / "coverage.json", coverage)
    return coverage


def _naive(s: pd.Series) -> np.ndarray:
    """UTC datetime64 values, so numpy can do the time arithmetic."""
    s = pd.to_datetime(s, utc=True)
    return s.dt.tz_localize(None).to_numpy()


def catalyst_columns(w: pd.DataFrame, news: pd.DataFrame) -> pd.DataFrame:
    """Ctx.catalystFeatures from news alone: distinct outlets in the last 6 hours, minutes since the latest story at or
    before the window's end, and whether a story landed at or before the window's start."""
    w = w.copy()
    w["newsOutlets6h"], w["minutesSinceCatalyst"], w["catalystPrecededMove"] = 0.0, NO_CATALYST_MINUTES, 0.0
    for t, g in w.groupby("ticker"):
        n = news[news["ticker"] == t].sort_values("created_at")
        if n.empty:
            continue
        times = _naive(n["created_at"])
        ends = _naive(g["window_end"])
        starts = ends - np.timedelta64(5, "m")
        last = np.searchsorted(times, ends, side="right") - 1
        since = np.where(last >= 0, (ends - times[np.maximum(last, 0)]) / np.timedelta64(1, "m"), NO_CATALYST_MINUTES)
        since = np.where(since < NO_CATALYST_MINUTES, since, NO_CATALYST_MINUTES)
        preceded = np.searchsorted(times, starts, side="right") > np.searchsorted(times, ends - np.timedelta64(1, "D"),
                                                                                    side="right")
        src = n["source"].to_numpy()
        outlets = np.array([len(set(src[(times > e - np.timedelta64(6, "h")) & (times <= e)])) for e in ends])
        w.loc[g.index, "newsOutlets6h"] = outlets.astype(float)
        w.loc[g.index, "minutesSinceCatalyst"] = since
        w.loc[g.index, "catalystPrecededMove"] = preceded.astype(float)
    return w


def score(w: pd.DataFrame, stale: bool) -> np.ndarray:
    """Highest of the 5, 30 and 60 minute tables with the market and catalyst rows, as RuleScorer does."""
    s = table_score(w, RULES_USED, stale=5 if stale else None)
    for m in VIEWS:
        d = w.drop(columns=["return", "volume", "volumeRatio"]).rename(
            columns={f"return{m}": "return", f"volume{m}": "volume", f"volumeRatio{m}": "volumeRatio"})
        s = np.maximum(s, table_score(d, RULES_USED, stale=m if stale else None))
    return s


def load_news(path) -> pd.DataFrame:
    n = pd.read_csv(path, dtype={"id": str, "ticker": str, "source": str}, keep_default_na=False)
    n["created_at"] = pd.to_datetime(n["created_at"], utc=True, format="ISO8601")
    return n


def bench(news_csv, bars_csv, level=FLAG_LEVEL) -> dict:
    news = load_news(news_csv)
    bars = pd.read_csv(bars_csv)
    bars["timestamp"] = pd.to_datetime(bars["timestamp"], utc=True, format="ISO8601")
    w = B.windows(bars)
    if len(w) == 0:
        return {"stories": 0, "level": level, "decision": "no bars: run news-fetch first", "rows": []}
    w = catalyst_columns(w, news)
    w["off"], w["on"] = score(w, False), score(w, True)
    stories, rows = [], []
    for _, r in news.drop_duplicates(["ticker", "created_at"]).iterrows():
        t = r["created_at"].tz_convert(NY)
        if not (t.weekday() < 5 and OPEN <= t.time() < CLOSE):
            continue
        g = w[(w["ticker"] == r["ticker"]) & (w["window_end"] > r["created_at"])
              & (w["window_end"] <= r["created_at"] + AFTER)]
        if g.empty:
            continue
        price = g.set_index("window_end")["last"]
        at20 = price[price.index >= r["created_at"] + pd.Timedelta(minutes=20)]
        at60 = price[price.index >= r["created_at"] + pd.Timedelta(minutes=60)]
        climbing = bool(len(at20) and len(at60) and at60.iloc[0] / at20.iloc[0] - 1 >= 0.05)
        rows.append({"ticker": r["ticker"], "time": str(r["created_at"]), "windows": len(g),
                     "max_off": float(g["off"].max()), "max_on": float(g["on"].max()),
                     "flag_off": bool(g["off"].max() >= level), "flag_on": bool(g["on"].max() >= level),
                     "climbing_20_to_60": climbing})
    n = len(rows)
    off = sum(x["flag_off"] for x in rows)
    on = sum(x["flag_on"] for x in rows)
    extra = sum(x["flag_on"] and not x["flag_off"] for x in rows)
    climbing = sum(x["climbing_20_to_60"] for x in rows)
    share = extra / n if n else 0.0
    if not n:
        decision = "no stories during market hours had bars"
    elif share > DECISION_MAX_EXTRA:
        decision = f"keep off: stale news adds flags on {share:.1%} of real stories, over {DECISION_MAX_EXTRA:.0%}"
    elif n < MIN_STORIES:
        decision = (f"undecided: stale news adds flags on {share:.1%} of real stories, but only {n} had bars and at "
                    f"least {MIN_STORIES} are needed to turn it on; fetch more days or symbols")
    else:
        decision = f"turn on: stale news adds flags on {share:.1%} of real stories, at or under {DECISION_MAX_EXTRA:.0%}"
    stories = {"stories": n, "flagged_off": off, "flagged_on": on, "extra_with_stale": extra,
               "extra_share": round(share, 4), "climbing_20_to_60": climbing}
    return {"level": level, **stories, "decision": decision, "rows": rows}


def markdown(r: dict) -> str:
    if not r.get("stories"):
        return r["decision"]
    return "\n".join([
        f"{r['stories']} news stories during market hours with bars.", "",
        "| Setting | Stories flagged | Rate |", "| --- | --- | --- |",
        f"| stale news off (today) | {r['flagged_off']} | {r['flagged_off'] / r['stories']:.1%} |",
        f"| stale news on | {r['flagged_on']} | {r['flagged_on'] / r['stories']:.1%} |", "",
        f"Still up 5% or more between 20 and 60 minutes after the story: {r['climbing_20_to_60']}.",
        f"Decision: {r['decision']}."])
