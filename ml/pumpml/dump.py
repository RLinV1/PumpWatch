"""The opt-in dump signal (PIPELINE_SIGNALS_DUMP_ENABLED) replayed on real one-minute bars, with the rule that decides
whether to turn it on. Run on your own machine after bars-fetch: `python -m pumpml dump-bench` (real-bench runs it too).

The pipeline fires `dump` once per New York trading day when the day's high is at least 30% above the last close and a
trade of $2,000 or more is at least 25% below that high (SignalRules.onTick). Bars stand in for trades here: the day's
high is the running high of the bars so far, and a bar counts as the trade when its close times its volume is $2,000 or
more, at its close price. That is a little more lenient than the pipeline, which needs one trade of that size.

Each episode is checked from its start through PAD_DAYS after its end, since a dump follows the pump. The decision rule
was written before any stock bar was seen (docs/ml/market-signals.md):
turn it on only if it fires on at least one pump episode, the share of pump episodes it fires on is at least twice the
share of control, news-mover and hype episodes it fires on, and it fires on at most 1 in 100 control trading days.
"""
import json
from pathlib import Path

import numpy as np
import pandas as pd

from .bars import NY, PAD_DAYS

# SignalConfig defaults; tests/test_dump.py checks they match the Java.
RUN_UP = 0.30
DRAWDOWN = 0.25
MIN_TRADE_DOLLARS = 2000.0
FALSE_ALARM_CLASSES = ("control", "news_mover", "hype_no_manipulation")
MAX_CONTROL_DAY_RATE = 0.01
MIN_PUMP_EPISODES = 5  # one pump firing out of one says nothing about the rate
MIN_CONTROL_DAYS = 100  # a 1-in-100 day rate needs at least 100 days to be seen


def fires(bars: pd.DataFrame) -> pd.DataFrame:
    """One row per (ticker, New York day) the dump signal would fire, with the time and the measures it reports."""
    out = []
    for t, g in bars.sort_values("timestamp").groupby("ticker"):
        day = g["timestamp"].dt.tz_convert(NY).dt.date
        high = g.groupby(day)["high"].cummax().to_numpy(float)
        last_close = g.groupby(day)["close"].last()
        prev = pd.Series(last_close.shift(1).to_numpy(), index=last_close.index)  # previous day that had bars
        ref = day.map(prev).to_numpy(float)
        close = g["close"].to_numpy(float)
        big = close * g["volume"].to_numpy(float) >= MIN_TRADE_DOLLARS
        with np.errstate(divide="ignore", invalid="ignore"):
            rose = high / ref - 1
            fell = close / high - 1
        hit = big & (ref > 0) & (high > 0) & (rose >= RUN_UP) & (fell <= -DRAWDOWN)
        if not hit.any():
            continue
        h = pd.DataFrame({"ticker": t, "day": day.to_numpy()[hit], "at": g["timestamp"].to_numpy()[hit],
                          "high_over_close": rose[hit], "from_high": fell[hit]})
        out.append(h.drop_duplicates("day", keep="first"))  # once per trading day
    cols = ["ticker", "day", "at", "high_over_close", "from_high"]
    return pd.concat(out, ignore_index=True) if out else pd.DataFrame(columns=cols)


def bench(bars_csv, episodes, pad_days=PAD_DAYS) -> dict:
    bars = pd.read_csv(bars_csv)
    bars["timestamp"] = pd.to_datetime(bars["timestamp"], utc=True)
    f = fires(bars)
    days_with_bars = bars.assign(day=bars["timestamp"].dt.tz_convert(NY).dt.date)[["ticker", "day"]].drop_duplicates()
    rows = []
    for ep in episodes:
        s = pd.Timestamp(ep["start"]).date()
        e = (pd.Timestamp(ep["end"]) + pd.Timedelta(days=pad_days)).date()
        d = days_with_bars[(days_with_bars["ticker"] == ep["ticker"]) & (days_with_bars["day"] >= s) & (days_with_bars["day"] <= e)]
        if d.empty:
            continue
        hit = f[(f["ticker"] == ep["ticker"]) & (f["day"] >= s) & (f["day"] <= e)]
        rows.append({"id": ep["id"], "ticker": ep["ticker"], "class": ep["class"], "days": len(d), "fires": len(hit),
                     "first_fire": str(hit["at"].min()) if len(hit) else None})
    by_class = {}
    for c in sorted({r["class"] for r in rows}):
        rs = [r for r in rows if r["class"] == c]
        n_fired = sum(r["fires"] > 0 for r in rs)
        days = sum(r["days"] for r in rs)
        by_class[c] = {"episodes": len(rs), "fired": n_fired, "fire_rate": round(n_fired / len(rs), 3),
                       "days": days, "fires": sum(r["fires"] for r in rs),
                       "fires_per_day": round(sum(r["fires"] for r in rs) / days, 4) if days else 0.0}
    r = {"bars": str(bars_csv), "pad_days": pad_days, "episodes_total": len(episodes), "episodes_with_bars": len(rows),
         "by_class": by_class, "episodes": rows}
    r["decision"] = decision(r)
    return r


def decision(r: dict) -> str:
    bc = r["by_class"]
    if not bc.get("pump"):
        return "undecided: no pump episode had bars; fetch more before deciding"
    if not bc.get("control"):
        return "undecided: no control episode had bars, so the false alarm rate is unknown"
    p = bc["pump"]
    neg = [bc[c] for c in FALSE_ALARM_CLASSES if c in bc]
    neg_rate = sum(v["fired"] for v in neg) / sum(v["episodes"] for v in neg)
    ctrl = bc["control"]["fires_per_day"]
    why = (f"fires on {p['fired']} of {p['episodes']} pump episodes ({p['fire_rate']:.0%}) against {neg_rate:.0%} of "
           f"control, news-mover and hype episodes, and {ctrl:.2%} of control trading days")
    if p["fired"] >= 1 and p["fire_rate"] >= 2 * neg_rate and ctrl <= MAX_CONTROL_DAY_RATE:
        if p["episodes"] < MIN_PUMP_EPISODES or bc["control"]["days"] < MIN_CONTROL_DAYS:
            return (f"undecided: {why}, but turning it on needs at least {MIN_PUMP_EPISODES} pump episodes and "
                    f"{MIN_CONTROL_DAYS} control trading days with bars")
        return f"turn on: {why}"
    return f"keep off: {why}"


def markdown(r: dict) -> str:
    lines = [(f"{r['episodes_with_bars']} of {r['episodes_total']} episodes have bars from their start to "
              f"{r['pad_days']} days after their end."), "",
             "| Class | Episodes | Fired on | Rate | Trading days | Fires | Fires a day |", "| --- | --- | --- | --- | --- | --- | --- |"]
    for c, v in r["by_class"].items():
        lines.append(f"| {c} | {v['episodes']} | {v['fired']} | {v['fire_rate']:.0%} | {v['days']} | {v['fires']} "
                     f"| {v['fires_per_day']:.2%} |")
    lines += ["", f"Decision: {r.get('decision') or decision(r)}."]
    return "\n".join(lines)


def run(bars_csv, episodes, out):
    r = bench(bars_csv, episodes)
    Path(out).parent.mkdir(parents=True, exist_ok=True)
    Path(out).write_text(json.dumps(r, indent=1, default=str), encoding="utf-8")
    print(markdown(r))
    return r
